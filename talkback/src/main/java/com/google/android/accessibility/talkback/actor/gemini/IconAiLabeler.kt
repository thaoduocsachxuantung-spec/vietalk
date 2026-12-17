/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License.
 */

package com.google.android.accessibility.talkback.actor.gemini

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import com.google.android.accessibility.talkback.BuildConfig
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger
import com.google.android.accessibility.talkback.actor.gemini.GeminiRestRequestPerformer.GeminiRestResponseCallback
import com.google.android.accessibility.talkback.actor.gemini.local.LocalModelManager
import com.google.android.accessibility.talkback.actor.gemini.local.LocalModelTask
import com.google.android.accessibility.talkback.actor.gemini.local.OnDeviceAiSettings
import com.google.android.accessibility.utils.SharedPreferencesUtils
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * Gives a short label to an otherwise unlabeled screen icon.
 *
 * Gemini is tried first when the user has supplied a Gemini key. The configured OpenAI-compatible
 * service (for example OpenRouter) is used when Gemini is unavailable or cannot provide a label.
 * No built-in key is used, so this background feature cannot silently consume a paid app key.
 */
object IconAiLabeler {
  private const val GEMINI_URL =
    "https://generativelanguage.googleapis.com/v1beta/models/%s:generateContent"
  private const val PROMPT =
    "Look at this UI element. If it contains readable text (even alongside an icon), reply with " +
      "only the exact text written on it. If it has only an icon or image without text, reply with " +
      "only a brief Vietnamese description of the icon itself (for example: 'biểu tượng điện thoại', " +
      "'biểu tượng kính lúp'), 2 to 5 words, without guessing an action. If unrecognizable, " +
      "reply exactly UNKNOWN."

  private val fallbackHandler = Handler(Looper.getMainLooper())

  @Volatile private var geminiPerformer: GeminiRestRequestPerformer? = null
  @Volatile private var aiServicePerformer: AiServiceRequestPerformer? = null
  @Volatile private var localPerformer: LocalGemmaRequestPerformer? = null

  private data class LocalLabelRequest(
    val context: Context,
    val prefs: SharedPreferences,
    val request: JSONObject,
    val orderedGeminiKeys: List<String>,
    val geminiModel: String,
    val useGemini: Boolean,
    val useAiService: Boolean,
    val apiAlreadyTried: Boolean,
    val callback: (String?) -> Unit,
  )

  // LocalGemmaRunner deliberately runs one inference at a time and cancels a replaced request.
  // VirtualScreen can discover several distinct icons in one scan, so serialize those requests
  // here rather than allowing each new icon to cancel the previous one.
  private val localQueueLock = Any()
  private val localQueue = ArrayDeque<LocalLabelRequest>()
  private var localRequestInFlight = false

  /** Returns whether an explicitly configured provider can be used for icon labeling. */
  @JvmStatic
  fun isConfigured(context: Context): Boolean {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context.applicationContext)
    val hasGeminiKey = GeminiApiKey.hasKey(prefs, "")
    val geminiModel = GeminiModel.effectiveModel(prefs, BuildConfig.GEMINI_MODEL)
    val useGemini = hasGeminiKey && geminiModel.isNotEmpty()
    // Icon labeling always sends an image. Only OpenRouter's free router is currently
    // verified to select image-capable endpoints; a generic chat-completions URL is not enough.
    val useAiService =
      isAiServiceEligible(AiService.address(prefs), AiService.isSetUp(prefs), imageRequest = null)
    val hasLocalModel =
      OnDeviceAiSettings.isOnDevice(prefs) &&
        LocalModelManager.get(context.applicationContext)
          .modelForTask(LocalModelTask.ICON_DESCRIPTION) != null
    return hasLocalModel || useGemini || useAiService
  }

  @JvmStatic
  fun labelWithProvider(
    context: Context,
    image: Bitmap,
    providerId: String,
    callback: (String?) -> Unit,
  ) {
    val appContext = context.applicationContext
    val prefs = SharedPreferencesUtils.getSharedPreferences(appContext)
    val callbackDelivered = AtomicBoolean(false)
    val deliver: (String?) -> Unit = { label ->
      if (callbackDelivered.compareAndSet(false, true)) {
        DiagnosticLogger.logEvent(
          appContext,
          "icon_ai",
          "provider=$providerId " + if (label != null) "labeled len=${label.length}" else "empty_or_failed",
        )
        callback(label)
      }
    }

    val request =
      try {
        val encoded = DataFieldUtils.encodeImage(image)
        if (encoded.isEmpty()) {
          deliver(null)
          return
        }
        val parts =
          JSONArray()
            .put(JSONObject().put("text", PROMPT))
            .put(
              JSONObject().put(
                "inlineData",
                JSONObject().put("mimeType", "image/jpeg").put("data", encoded),
              )
            )
        JSONObject()
          .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
          .put(
            "safetySettings",
            DataFieldUtils.createSafetySettingsJson(
              "BLOCK_MEDIUM_AND_ABOVE",
              "BLOCK_MEDIUM_AND_ABOVE",
              "BLOCK_MEDIUM_AND_ABOVE",
              "BLOCK_MEDIUM_AND_ABOVE",
            ),
          )
          .put(
            "generationConfig",
            JSONObject().put("temperature", 0.0).put("topP", 0.85).put("topK", 1),
          )
      } catch (e: Exception) {
        deliver(null)
        return
      }

    if (providerId.startsWith("local:")) {
      val hasLocal =
        LocalModelManager.get(appContext).modelForTask(LocalModelTask.ICON_DESCRIPTION) != null
      if (!hasLocal) {
        deliver(null)
        return
      }
      enqueueLocalRequest(
        LocalLabelRequest(
          appContext,
          prefs,
          request,
          orderedGeminiKeys = emptyList(),
          geminiModel = "",
          useGemini = false,
          useAiService = false,
          apiAlreadyTried = true,
          callback = deliver,
        )
      )
      return
    }

    val geminiKey = GeminiApiKey.effectiveKey(prefs, "")
    val geminiKeys = ApiKeyRotator.parseKeys(GeminiApiKey.rawUserKeys(prefs))
    val orderedGeminiKeys =
      if (geminiKey.isEmpty()) emptyList()
      else listOf(geminiKey) + geminiKeys.filterNot { it == geminiKey }
    val geminiModel = GeminiModel.effectiveModel(prefs, BuildConfig.GEMINI_MODEL)

    if (providerId == "api_gemini") {
      if (orderedGeminiKeys.isEmpty() || geminiModel.isEmpty()) {
        deliver(null)
        return
      }
      fallbackHandler.postDelayed({ deliver(null) }, 6000L)
      requestApiProviders(
        appContext,
        prefs,
        request,
        orderedGeminiKeys,
        geminiModel,
        useGemini = true,
        useAiService = false,
        keyIndex = 0,
        allowLocalFallback = false,
        callback = deliver,
      )
      return
    }

    if (providerId == "api_openrouter") {
      val useAiService =
        isAiServiceEligible(AiService.address(prefs), AiService.isSetUp(prefs), request)
      if (!useAiService) {
        deliver(null)
        return
      }
      fallbackHandler.postDelayed({ deliver(null) }, 6000L)
      requestApiProviders(
        appContext,
        prefs,
        request,
        orderedGeminiKeys = emptyList(),
        geminiModel = "",
        useGemini = false,
        useAiService = true,
        keyIndex = 0,
        allowLocalFallback = false,
        callback = deliver,
      )
      return
    }

    label(context, image, callback)
  }

  @JvmStatic
  fun label(context: Context, image: Bitmap, callback: (String?) -> Unit) {
    val appContext = context.applicationContext
    val prefs = SharedPreferencesUtils.getSharedPreferences(appContext)
    val callbackDelivered = AtomicBoolean(false)
    val deliver: (String?) -> Unit = { label ->
      if (callbackDelivered.compareAndSet(false, true)) {
        DiagnosticLogger.logEvent(
          appContext,
          "icon_ai",
          if (label != null) "labeled len=${label.length}" else "empty_or_failed",
        )
        callback(label)
      }
    }
    val geminiKey = GeminiApiKey.effectiveKey(prefs, "")
    val geminiKeys = ApiKeyRotator.parseKeys(GeminiApiKey.rawUserKeys(prefs))
    val orderedGeminiKeys =
      if (geminiKey.isEmpty()) emptyList()
      else listOf(geminiKey) + geminiKeys.filterNot { it == geminiKey }
    val geminiModel = GeminiModel.effectiveModel(prefs, BuildConfig.GEMINI_MODEL)
    val useGemini = orderedGeminiKeys.isNotEmpty() && geminiModel.isNotEmpty()
    // The request is image-bearing, so eligibility is checked again against its actual payload.
    val request =
      try {
        val encoded = DataFieldUtils.encodeImage(image)
        if (encoded.isEmpty()) {
          deliver(null)
          return
        }
        // Build the body directly: DataFieldUtils.createPostDataJson logs its parts, which
        // would include the base64 screenshot in verbose log output.
        val parts =
          JSONArray()
            .put(JSONObject().put("text", PROMPT))
            .put(
              JSONObject().put(
                "inlineData",
                JSONObject().put("mimeType", "image/jpeg").put("data", encoded),
              )
            )
        JSONObject()
          .put(
            "contents",
            JSONArray().put(JSONObject().put("role", "user").put("parts", parts)),
          )
          .put(
            "safetySettings",
            DataFieldUtils.createSafetySettingsJson(
              "BLOCK_MEDIUM_AND_ABOVE",
              "BLOCK_MEDIUM_AND_ABOVE",
              "BLOCK_MEDIUM_AND_ABOVE",
              "BLOCK_MEDIUM_AND_ABOVE",
            ),
          )
          .put(
            "generationConfig",
            JSONObject().put("temperature", 0.0).put("topP", 0.85).put("topK", 1),
          )
      } catch (e: Exception) {
        deliver(null)
        return
      }

    val useAiService =
      isAiServiceEligible(
        AiService.address(prefs),
        AiService.isSetUp(prefs),
        request,
      )
    val hasLocalModel =
      OnDeviceAiSettings.isOnDevice(prefs) &&
        LocalModelManager.get(appContext).modelForTask(LocalModelTask.ICON_DESCRIPTION) != null
    val useLocal =
      hasLocalModel &&
        AiProviderPreferences.isLocalFirst(
          prefs, AiProviderPreferences.PREF_ICON_DESCRIPTION_PRIORITY)

    if (useLocal) {
      enqueueLocalRequest(
        LocalLabelRequest(
          appContext,
          prefs,
          request,
          orderedGeminiKeys,
          geminiModel,
          useGemini,
          useAiService,
          apiAlreadyTried = false,
          callback = deliver,
        )
      )
      return
    }

    requestApiProviders(
      appContext,
      prefs,
      request,
      orderedGeminiKeys,
      geminiModel,
      useGemini,
      useAiService,
    ) { label, cancelled ->
      if (label != null) {
        deliver(label)
      } else if (cancelled) {
        deliver(null)
      } else if (hasLocalModel) {
        // API-first is a preference, not a prohibition: if the cloud providers cannot label the
        // icon, use the installed local model as the secondary provider.
        enqueueLocalRequest(
          LocalLabelRequest(
            appContext,
            prefs,
            request,
            orderedGeminiKeys,
            geminiModel,
            useGemini,
            useAiService,
            apiAlreadyTried = true,
            callback = deliver,
          )
        )
      } else {
        deliver(null)
      }
    }
  }


  private fun enqueueLocalRequest(request: LocalLabelRequest) {
    val shouldStart = synchronized(localQueueLock) {
      localQueue.addLast(request)
      if (localRequestInFlight) {
        false
      } else {
        localRequestInFlight = true
        true
      }
    }
    if (shouldStart) runNextLocalRequest()
  }

  /** Runs queued local icon requests serially because the local runner owns one inference slot. */
  private fun runNextLocalRequest() {
    val pending = synchronized(localQueueLock) {
      if (localQueue.isEmpty()) {
        localRequestInFlight = false
        null
      } else {
        localQueue.removeFirst()
      }
    } ?: return

    val resolved = AtomicBoolean(false)
    val finish: (String?) -> Unit = { label ->
      if (resolved.compareAndSet(false, true)) {
        try {
          pending.callback(label)
        } finally {
          runNextLocalRequest()
        }
      }
    }

    try {
      val performer =
        localPerformer
          ?: synchronized(this) {
            localPerformer
              ?: LocalGemmaRequestPerformer(
                  pending.context,
                  AiRequestController.policy(AiRequestController.Task.ICON_RECOGNITION).timeoutMs,
                  AiRequestController.policy(AiRequestController.Task.ICON_RECOGNITION).maxBusyRetries,
                  LocalModelTask.ICON_DESCRIPTION,
                ).also { localPerformer = it }
          }
      val localCallback = object : GeminiRestResponseCallback {
          override fun onResponse(response: DataFieldUtils.GeminiResponse) {
            val label = cleanLabel(response.text())
            if (label != null) {
              finish(label)
            } else if (pending.apiAlreadyTried) {
              finish(null)
            } else {
              // Local-first received no usable label. Try the configured cloud providers once
              // before advancing to the next queued icon.
              try {
                requestApiProviders(
                  pending.context,
                  pending.prefs,
                  pending.request,
                  pending.orderedGeminiKeys,
                  pending.geminiModel,
                  pending.useGemini,
                  pending.useAiService,
                ) { label, cancelled -> finish(if (cancelled) null else label) }
              } catch (_: Exception) {
                finish(null)
              }
            }
          }

          override fun onFailure(failure: GeminiFailure) {
            if (pending.apiAlreadyTried || !shouldFallbackToApiAfterLocalFailure(failure.kind)) {
              // A local resource/device failure is terminal in local-first mode. Do not upload
              // the icon screenshot to a cloud provider when the phone reports that local
              // inference could not safely run (for example, insufficient memory).
              finish(null)
            } else {
              // Ordinary local inference failures may try the configured API providers once.
              try {
                requestApiProviders(
                  pending.context,
                  pending.prefs,
                  pending.request,
                  pending.orderedGeminiKeys,
                  pending.geminiModel,
                  pending.useGemini,
                  pending.useAiService,
                ) { label, cancelled -> finish(if (cancelled) null else label) }
              } catch (_: Exception) {
                finish(null)
              }
            }
          }

          override fun onCancelled() {
            finish(null)
          }
        }
      performer.performLocalFallback(pending.request, localCallback)
    } catch (_: Exception) {
      finish(null)
    }
  }

  private fun requestApiProviders(
    context: Context,
    prefs: android.content.SharedPreferences,
    request: JSONObject,
    orderedGeminiKeys: List<String>,
    geminiModel: String,
    useGemini: Boolean,
    useAiService: Boolean,
    callback: (String?, Boolean) -> Unit,
  ) {
    if (!useGemini && !useAiService) {
      callback(null, false)
      return
    }
    val providerOrder =
      AiRequestController.providerOrder(
        AiRequestController.Provider.GEMINI,
        geminiAvailable = useGemini,
        openRouterAvailable = useAiService,
      )
    when (providerOrder.firstOrNull()) {
      AiRequestController.Provider.GEMINI ->
        requestGemini(context, orderedGeminiKeys, geminiModel, request) { label, canFallback, cancelled ->
          if (label != null || cancelled) {
            callback(label, cancelled)
          } else if (
            canFallback && AiRequestController.Provider.OPENROUTER in providerOrder
          ) {
            fallbackHandler.postDelayed(
              { requestAiService(context, prefs, request, callback) },
              AiRequestController.PROVIDER_SWITCH_DELAY_MS,
            )
          } else {
            callback(null, false)
          }
        }
      AiRequestController.Provider.OPENROUTER ->
        requestAiService(context, prefs, request, callback)
      null -> callback(null, false)
    }
  }

  private fun requestGemini(
    context: Context,
    orderedKeys: List<String>,
    model: String,
    request: JSONObject,
    callback: (String?, Boolean, Boolean) -> Unit,
  ) {
    val performer =
      geminiPerformer
        ?: synchronized(this) {
          geminiPerformer ?: GeminiRestRequestPerformer(
              context,
              AiRequestController.policy(AiRequestController.Task.ICON_RECOGNITION).timeoutMs,
              AiRequestController.policy(AiRequestController.Task.ICON_RECOGNITION).maxBusyRetries,
            ).also { geminiPerformer = it }
        }

    fun attempt(index: Int, canFallback: Boolean = false) {
      if (index >= orderedKeys.size) {
        callback(null, canFallback, false)
        return
      }
      val apiKey = orderedKeys[index]
      val cooldownMs = ApiKeyRotator.cooldownDelayMs(apiKey)
      if (cooldownMs > 0L) {
        fallbackHandler.postDelayed({ attempt(index, canFallback) }, cooldownMs)
        return
      }
      val requestWithSystemInstruction =
        ApiKeyRotator.injectSystemInstruction(
          request, ApiKeyRotator.getSystemInstruction(SharedPreferencesUtils.getSharedPreferences(context)))
      performer.performRequest(
        GEMINI_URL.format(model),
        apiKey,
        requestWithSystemInstruction,
        object : GeminiRestResponseCallback {
          override fun onResponse(response: DataFieldUtils.GeminiResponse) {
            val label = cleanLabel(response.text())
            // An empty/uncertain label is not a usable result. Give the next provider one chance.
            callback(label, label == null, false)
          }

          override fun onFailure(failure: GeminiFailure) {
            val shouldFallback = AiRequestController.shouldSwitchProvider(failure)
            val canRotate =
              (failure.kind == GeminiFailure.Kind.API_KEY ||
                failure.kind == GeminiFailure.Kind.QUOTA) &&
                index + 1 < orderedKeys.size
            if (failure.kind == GeminiFailure.Kind.QUOTA) {
              ApiKeyRotator.markRateLimited(apiKey)
            }
            if (canRotate) {
              val delayMs =
                AiRequestController.keySwitchDelayMs(
                  failure.kind == GeminiFailure.Kind.QUOTA
                )
              fallbackHandler.postDelayed({ attempt(index + 1, shouldFallback) }, delayMs)
            } else {
              callback(null, shouldFallback, false)
            }
          }

          override fun onCancelled() {
            callback(null, false, true)
          }
        },
      )
    }

    attempt(0)
  }

  private fun requestAiService(
    context: Context,
    prefs: android.content.SharedPreferences,
    request: JSONObject,
    callback: (String?, Boolean) -> Unit,
  ) {
    val performer =
      aiServicePerformer
        ?: synchronized(this) {
          aiServicePerformer ?: AiServiceRequestPerformer(
              context,
              AiRequestController.policy(AiRequestController.Task.ICON_RECOGNITION).timeoutMs,
              AiRequestController.policy(AiRequestController.Task.ICON_RECOGNITION).maxBusyRetries,
            ).also { aiServicePerformer = it }
        }
    val requestWithSystemInstruction =
      ApiKeyRotator.injectSystemInstruction(
        request, ApiKeyRotator.getSystemInstruction(prefs))
    performer.performRequest(
      AiService.address(prefs),
      AiService.model(prefs),
      AiService.rawApiKeys(prefs),
      requestWithSystemInstruction,
      object : GeminiRestResponseCallback {
        override fun onResponse(response: DataFieldUtils.GeminiResponse) {
          callback(cleanLabel(response.text()), false)
        }

        override fun onFailure(failure: GeminiFailure) {
          callback(null, false)
        }

        override fun onCancelled() {
          callback(null, true)
        }
      },
    )
  }

  /**
   * Icon labeling always contains inline image data. Do not send it to arbitrary compatible
   * endpoints: only the OpenRouter free router has the image-capability routing guarantee used
   * by the shared AI-service adapter.
   *
   * A null request is used by [isConfigured] as a provider-level capability check.
   */
  internal fun isAiServiceEligible(
    address: String,
    isSetUp: Boolean,
    imageRequest: JSONObject?,
  ): Boolean {
    if (!isSetUp || !AiService.isValidAddress(address) || !AiService.isOpenRouterAddress(address)) {
      return false
    }
    return imageRequest == null || AiService.canRouteRequest(address, imageRequest)
  }


  /** Device/resource failures must not turn a local-first image request into a cloud upload. */
  internal fun shouldFallbackToApiAfterLocalFailure(kind: GeminiFailure.Kind): Boolean =
    kind != GeminiFailure.Kind.ON_DEVICE

  /** Rejects uncertain, verbose, or instruction-like answers instead of inventing a label. */
  internal fun cleanLabel(answer: String?): String? {
    val value = answer.orEmpty().trim().trim('"', '\'', '.', ':', ';')
    if (
      value.isEmpty() ||
        value.equals("UNKNOWN", ignoreCase = true) ||
        value.equals("N/A", ignoreCase = true) ||
        value.equals("UNCLEAR", ignoreCase = true) ||
        value.equals("Không rõ", ignoreCase = true) ||
        value.equals("Không xác định", ignoreCase = true)
    ) return null
    if (value.length > 32 || value.any { it == '\n' || it == '\r' }) return null
    if (value.split(Regex("\\s+")).size > 6) return null
    if (!value.any { it.isLetterOrDigit() }) return null
    if (value == PROMPT) return null
    return value
  }
}
