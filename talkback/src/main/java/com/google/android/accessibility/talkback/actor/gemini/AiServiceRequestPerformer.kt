/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.android.accessibility.talkback.actor.gemini

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.android.volley.DefaultRetryPolicy
import com.android.volley.Request
import com.android.volley.RequestQueue
import java.util.Collections
import com.android.volley.toolbox.JsonObjectRequest
import com.android.volley.toolbox.Volley
import com.google.android.accessibility.talkback.actor.gemini.GeminiRestRequestPerformer.GeminiRestResponseCallback
import org.json.JSONException
import org.json.JSONObject

/** Sends requests to an OpenAI-compatible service, rotating keys on quota or key errors. */
internal class AiServiceRequestPerformer(
  context: Context,
  private val timeoutMs: Int =
    AiRequestController.policy(AiRequestController.Task.SCREEN_QA).timeoutMs,
  private val maxBusyRetries: Int =
    AiRequestController.policy(AiRequestController.Task.SCREEN_QA).maxBusyRetries,
) {
  private val requestQueue: RequestQueue = Volley.newRequestQueue(context)
  private val handler = Handler(Looper.getMainLooper())
  private val operations = Collections.synchronizedSet(mutableSetOf<Operation>())

  private class Operation(val callback: GeminiRestResponseCallback) {
    @Volatile var cancelled = false
    @Volatile var completed = false
    val pendingCallbacks = Collections.synchronizedSet(mutableSetOf<Runnable>())
  }

  private fun finish(operation: Operation, action: () -> Unit) {
    synchronized(operation) {
      if (operation.cancelled || operation.completed) return
      operation.completed = true
    }
    operations.remove(operation)
    action()
  }

  private fun schedule(operation: Operation, delayMs: Long, action: () -> Unit) {
    lateinit var task: Runnable
    task = Runnable {
      operation.pendingCallbacks.remove(task)
      if (!operation.cancelled && !operation.completed) action()
    }
    synchronized(operation) {
      if (operation.cancelled || operation.completed) return
      operation.pendingCallbacks.add(task)
      handler.postDelayed(task, delayMs)
    }
  }

  /** Cancels queued retries and active Volley requests. */
  fun cancelExistingRequests() {
    val snapshot = synchronized(operations) { operations.toList() }
    snapshot.forEach { operation ->
      synchronized(operation) {
        if (operation.cancelled || operation.completed) return@forEach
        operation.cancelled = true
      }
      val pending = synchronized(operation.pendingCallbacks) {
        operation.pendingCallbacks.toList().also { operation.pendingCallbacks.clear() }
      }
      pending.forEach { handler.removeCallbacks(it) }
      requestQueue.cancelAll(operation)
      operations.remove(operation)
      val shouldNotifyCancellation =
        synchronized(operation) {
          if (operation.completed) {
            false
          } else {
            operation.completed = true
            true
          }
        }
      if (shouldNotifyCancellation) {
        // A client callback must not prevent the remaining operations from being cancelled.
        runCatching { operation.callback.onCancelled() }
      }
    }
  }

  /** Stops active requests and releases the Volley queue when the owner is destroyed. */
  fun shutdown() {
    cancelExistingRequests()
    requestQueue.stop()
  }

  fun hasPendingTransaction(): Boolean = operations.isNotEmpty()

  fun performRequest(
    address: String,
    model: String,
    rawApiKeys: String,
    geminiRequest: JSONObject,
    callback: GeminiRestResponseCallback,
  ) {
    if (!AiService.isValidAddress(address)) {
      callback.onFailure(GeminiFailure.other("The AI service address must start with https"))
      return
    }
    if (!AiService.canRouteRequest(address, geminiRequest)) {
      callback.onFailure(
        GeminiFailure.other(
          "This image reference cannot be transferred safely to the configured AI service."
        )
      )
      return
    }
    val chatRequest =
      try {
        AiService.toChatRequest(geminiRequest, model)
      } catch (e: JSONException) {
        callback.onFailure(GeminiFailure.other("Could not make the request: $e"))
        return
      }
    val operation = Operation(callback)
    operations.add(operation)
    val wantsJson = AiService.wantsJson(geminiRequest)
    val keys = ApiKeyRotator.parseKeys(rawApiKeys)
    val firstKey =
      if (keys.isEmpty()) ""
      else ApiKeyRotator.pickKey(rawApiKeys, ApiKeyRotator.DEFAULT_RPM_LIMIT)
    val orderedKeys = if (firstKey.isEmpty()) listOf("") else listOf(firstKey) + keys.filterNot { it == firstKey }

    fun sendWithKey(index: Int, busyAttempt: Int = 0) {
      if (operation.cancelled || operation.completed) return
      val key = orderedKeys[index]
      // A fallback key may still be cooling down from an earlier request. Never send it early.
      val cooldownMs = ApiKeyRotator.cooldownDelayMs(key)
      if (cooldownMs > 0L) {
        schedule(operation, cooldownMs) { sendWithKey(index, busyAttempt) }
        return
      }
      val request =
        object :
          JsonObjectRequest(
            Request.Method.POST,
            AiService.chatUrl(address),
            JSONObject(chatRequest.toString()),
            { response ->
              try {
                val rawModel = response.optString("model", "").trim().ifBlank { model }
                val shortModel = rawModel.substringAfterLast('/').ifBlank { rawModel }
                val parsedResponse =
                  AiService.parseChatResponse(response, wantsJson).withModelName(shortModel)
                finish(operation) { callback.onResponse(parsedResponse) }
              } catch (e: JSONException) {
                finish(operation) {
                  callback.onFailure(GeminiFailure.other("Could not read the answer: $e"))
                }
              }
            },
            { error ->
              val failure = GeminiFailure.fromVolleyError(error).fromAiService()
              var terminal = false
              synchronized(operation) {
                // Keep quota bookkeeping and retry scheduling atomic with cancellation.
                if (!operation.cancelled && !operation.completed) {
                  val keyRejectedOrLimited =
                    failure.kind == GeminiFailure.Kind.QUOTA ||
                      failure.kind == GeminiFailure.Kind.API_KEY ||
                      failure.statusCode == 402
                  val canTryAnotherKey =
                    key.isNotEmpty() && keyRejectedOrLimited && index + 1 < orderedKeys.size
                  val isQuota =
                    failure.kind == GeminiFailure.Kind.QUOTA || failure.statusCode == 402
                  if (isQuota) ApiKeyRotator.markRateLimited(key)
                  val canRetryBusy =
                    failure.kind == GeminiFailure.Kind.BUSY &&
                      busyAttempt < minOf(BUSY_RETRY_DELAYS_MS.size, maxBusyRetries)
                  if (canRetryBusy) {
                    val delayMs = BUSY_RETRY_DELAYS_MS[busyAttempt]
                    schedule(operation, delayMs) { sendWithKey(index, busyAttempt + 1) }
                  } else if (canTryAnotherKey) {
                    // Give quota/billing failures a pause; invalid credentials can switch quickly.
                    val delayMs = AiRequestController.keySwitchDelayMs(isQuota)
                    schedule(operation, delayMs) { sendWithKey(index + 1) }
                  } else {
                    terminal = true
                  }
                }
              }
              if (terminal) finish(operation) { callback.onFailure(failure) }
            },
          ) {
          override fun getHeaders(): MutableMap<String, String> {
            val headers = HashMap(super.getHeaders())
            if (key.isNotEmpty()) headers["Authorization"] = "Bearer $key"
            return headers
          }
        }
      request.retryPolicy =
        DefaultRetryPolicy(timeoutMs.coerceAtLeast(1_000), MAX_RETRIES, DefaultRetryPolicy.DEFAULT_BACKOFF_MULT)
      synchronized(operation) {
        if (!operation.cancelled && !operation.completed) {
          request.tag = operation
          requestQueue.add(request)
        }
      }
    }
    val initialDelayMs =
      maxOf(
        ApiKeyRotator.cooldownDelayMs(firstKey),
        ApiKeyRotator.computeDelayMs(rawApiKeys, firstKey, ApiKeyRotator.DEFAULT_RPM_LIMIT),
      )
    if (initialDelayMs > 0L) {
      schedule(operation, initialDelayMs) { sendWithKey(0) }
    } else {
      sendWithKey(0)
    }
  }

  private companion object {
    // Icon labels are short background requests; avoid a one-minute accessibility stall.
    const val MAX_RETRIES = 0
    val BUSY_RETRY_DELAYS_MS = longArrayOf(1_000L, 2_000L)
  }
}
