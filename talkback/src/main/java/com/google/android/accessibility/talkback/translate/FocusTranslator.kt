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
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */

package com.google.android.accessibility.talkback.translate

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.LocaleSpan
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.android.volley.DefaultRetryPolicy
import com.android.volley.Request
import com.android.volley.RequestQueue
import com.android.volley.toolbox.JsonObjectRequest
import com.android.volley.toolbox.StringRequest
import com.android.volley.toolbox.Volley
import com.google.android.accessibility.talkback.BuildConfig
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.TalkBackService
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.actor.gemini.DataFieldUtils.GeminiResponse
import com.google.android.accessibility.talkback.actor.gemini.OpenRouterTranslationKeyPreference
import com.google.android.accessibility.talkback.imagecaption.CaptionLabelMemory
import com.google.android.accessibility.talkback.labeling.TalkBackLabelManager
import com.google.android.accessibility.talkback.actor.gemini.OpenRouterTranslationModel
import com.google.android.accessibility.talkback.actor.gemini.AiProviderPreferences
import com.google.android.accessibility.talkback.actor.gemini.AiRequestController
import com.google.android.accessibility.talkback.actor.gemini.ApiKeyRotator
import com.google.android.accessibility.talkback.actor.gemini.GeminiApiKey
import com.google.android.accessibility.talkback.actor.gemini.GeminiTranslationModel
import com.google.android.accessibility.talkback.actor.gemini.local.OnDeviceAiSettings
import com.google.android.accessibility.talkback.actor.gemini.local.LocalModelTask
import com.google.android.accessibility.talkback.actor.gemini.local.LocalModelManager
import com.google.android.accessibility.talkback.actor.gemini.GeminiFailure
import com.google.android.accessibility.talkback.actor.gemini.GeminiRestRequestPerformer.GeminiRestResponseCallback
import com.google.android.accessibility.talkback.actor.gemini.LocalGemmaRequestPerformer
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import com.google.android.accessibility.utils.SharedPreferencesUtils
import com.google.android.libraries.accessibility.utils.log.LogUtils
import java.util.Locale
import java.util.HashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer
import org.json.JSONArray
import org.json.JSONObject

/**
 * Translates up to 800 Unicode code points from the currently focused accessibility node.
 * Provider order follows the user's local-first/API-first choice. Local-first tries the local model,
 * then an installed ML Kit pair, then cloud providers. API-first tries cloud providers before local
 * model and ML Kit fallbacks.
 */
class FocusTranslator private constructor(context: Context) {

  // Cancellation is not a provider failure: it must finish the caller without triggering fallback
  // to another provider or retrying a request that the user has already superseded.
  private object CancelledTranslation : CharSequence {
    override val length: Int
      get() = 0

    override fun get(index: Int): Char = throw IndexOutOfBoundsException(index)

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
      require(startIndex == 0 && endIndex == 0)
      return ""
    }
  }

  private val appContext: Context = context.applicationContext
  private val prefs: SharedPreferences = SharedPreferencesUtils.getSharedPreferences(appContext)
  private val requestQueue: RequestQueue = Volley.newRequestQueue(appContext)
  private val translationCache by lazy { TranslationCache(appContext) }
  private val offlineTranslation by lazy { OfflineTranslationManager() }
  private val translationPolicy =
    AiRequestController.policy(
      AiRequestController.Task.TRANSLATION_SEGMENT)
  private val aiPerformerDelegate = lazy {
    LocalGemmaRequestPerformer(
      appContext, translationPolicy.timeoutMs, translationPolicy.maxBusyRetries, LocalModelTask.TRANSLATION)
  }
  private val aiPerformer: LocalGemmaRequestPerformer by aiPerformerDelegate
  private val mainHandler = Handler(Looper.getMainLooper())
  @Volatile private var activeSessionId = 0

  /** Starts a new user translation and invalidates all delayed or in-flight work from the last one. */
  private fun beginSession(): Int {
    val previousSessionId = activeSessionId
    val sessionId = previousSessionId + 1
    activeSessionId = sessionId
    if (previousSessionId != 0) {
      requestQueue.cancelAll(previousSessionId)
      if (aiPerformerDelegate.isInitialized()) aiPerformer.cancelExistingRequestIfNeeded()
    }
    return sessionId
  }

  private fun isCurrentSession(sessionId: Int): Boolean = activeSessionId == sessionId

  /** No catalog model is currently verified for translation, so local-first safely uses APIs. */
  private fun isLocalTranslationAvailable(): Boolean =
    prefs.getBoolean(TranslateSettings.PREF_LOCAL_AI_ENABLED, false) &&
      OnDeviceAiSettings.isOnDevice(prefs) &&
      LocalModelManager.get(appContext).modelForTask(LocalModelTask.TRANSLATION) != null

  /**
   * Extracts text from [focusedNode], applies the short-translation limit, and speaks via [pipeline].
   */
  fun translateAndSpeak(
    focusedNode: AccessibilityNodeInfoCompat?,
    pipeline: Pipeline.FeedbackReturner,
  ) {
    val text = extractNodeText(focusedNode)
    translateTextAndSpeak(text, pipeline)
  }

  /** Translates only the first short-text limit and speaks the result. */
  fun translateTextAndSpeak(text: String, pipeline: Pipeline.FeedbackReturner) {
    val sessionId = beginSession()
    if (text.isBlank()) {
      pipeline.returnFeedback(
        EVENT_ID_UNTRACKED,
        Feedback.requestedSpeech(appContext.getString(R.string.translate_no_text)),
      )
      return
    }
    pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.sound(R.raw.tick))
    val limitedText = TranslateSettings.limitTranslationText(text)
    val hasMore = TranslateSettings.exceedsTranslationLimit(text)
    val targetLang = TranslateSettings.resolvedTargetLanguage(prefs)
    translateRequest(limitedText, targetLang, sessionId) { result, ok ->
      if (sessionId != activeSessionId || result === CancelledTranslation) return@translateRequest
      pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.requestedSpeech(result))
      if (ok && hasMore) {
        pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.sound(R.raw.scroll_tone))
      }
    }
  }

  /** Extracts text from [focusedNode], translates it, and passes the spoken result to [callback]. */
  fun translate(focusedNode: AccessibilityNodeInfoCompat?, callback: Consumer<CharSequence>) {
    val text = extractNodeText(focusedNode)
    translateText(text, callback)
  }

  /** Translates raw [text], limited to 800 Unicode code points, and passes the result to [callback]. */
  fun translateText(text: String, callback: Consumer<CharSequence>) {
    val sessionId = beginSession()
    if (text.isBlank()) {
      postResult(callback, appContext.getString(R.string.translate_no_text))
      return
    }

    val safeText = TranslateSettings.limitTranslationText(text)
    val targetLang = TranslateSettings.resolvedTargetLanguage(prefs)
    translateRequest(safeText, targetLang, sessionId) { result, _ ->
      if (isCurrentSession(sessionId) && result !== CancelledTranslation) callback.accept(result)
    }
  }


  private fun normalizeSpecialSeparators(rawText: String): String {
    var s = rawText.replace('_', ' ')
    // Replace '@' with a space when not part of a standard email address.
    s = s.replace(Regex("(?<![A-Za-z0-9._+-])@|@(?![A-Za-z0-9-]+\\.[A-Za-z]{2,})"), " ")
    return s.replace(Regex("[ \\t\\x0B\\f\\r]+"), " ").trim()
  }

  private fun translateRequest(
    rawText: String,
    targetLang: String,
    sessionId: Int,
    callback: (CharSequence, Boolean) -> Unit,
  ) {
    // Enforce the short-text limit at the provider boundary as well as at public entry points.
    // This prevents any future caller from accidentally restoring chunked/long-text translation.
    val text = TranslateSettings.limitTranslationText(normalizeSpecialSeparators(rawText))
    if (text.isBlank()) {
      callback(appContext.getString(R.string.translate_no_text), false)
      return
    }

    // Several provider callbacks can race when a timed-out request answers after a fallback starts.
    // Deliver at most one result for this translation request.
    val delivered = AtomicBoolean(false)
    fun complete(result: CharSequence, ok: Boolean) {
      if (isCurrentSession(sessionId) && delivered.compareAndSet(false, true)) callback(result, ok)
    }

    val localAiEnabled = isLocalTranslationAvailable()
    val localFirst =
      AiProviderPreferences.isLocalFirst(prefs, AiProviderPreferences.PREF_TRANSLATION_PRIORITY)

    if (localFirst) {
      if (localAiEnabled) {
        val cachedLocal = translationCache.get("local", targetLang, text)
        if (!cachedLocal.isNullOrBlank()) {
          complete(withLocaleSpan(cachedLocal, targetLang), true)
          return
        }
        // Local-first means local inference first, then an installed ML Kit pair, then cloud APIs.
        // Device/resource failures are terminal and must not silently upload screen text.
        translateWithLocalAi(text, targetLang, sessionId) { result, ok, failure ->
          when {
            result === CancelledTranslation -> complete(CancelledTranslation, false)
            ok -> {
              translationCache.put("local", targetLang, text, result.toString())
              complete(withLocaleSpan(result.toString(), targetLang), true)
            }
            failure?.kind == GeminiFailure.Kind.ON_DEVICE -> complete(result, false)
            else -> translateAfterLocalFirstFailure(text, targetLang, sessionId, ::complete)
          }
        }
      } else {
        // If no compatible local LLM is installed, use an installed ML Kit pair before cloud APIs.
        translateAfterLocalFirstFailure(text, targetLang, sessionId, ::complete)
      }
      return
    }

    // API-first must not be bypassed by an already-downloaded ML Kit pack. Cloud results are
    // reusable immediately; ML Kit/local results are considered only after configured APIs fail.
    val cachedCloud = translationCache.get("auto", targetLang, text)
    if (!cachedCloud.isNullOrBlank()) {
      complete(withLocaleSpan(cachedCloud, targetLang), true)
      return
    }
    translateWithOnlineProviders(
      text,
      targetLang,
      sessionId,
      ::complete,
      skipLocalProvider = false,
      offlineFallbackAfterProviders = true,
    )
  }

  /** Local-first fallback: installed ML Kit pair first, followed by configured cloud providers. */
  private fun translateAfterLocalFirstFailure(
    text: String,
    targetLang: String,
    sessionId: Int,
    callback: (CharSequence, Boolean) -> Unit,
    skipLocalProvider: Boolean = true,
  ) {
    val cachedOffline = translationCache.get("mlkit", targetLang, text)
    if (!cachedOffline.isNullOrBlank()) {
      callback(withLocaleSpan(cachedOffline, targetLang), true)
      return
    }
    // In local-first mode, use an installed Google ML Kit pair before uploading text to cloud APIs.
    offlineTranslation.translateIfReady(text, targetLang) { offlineResult ->
      if (!isCurrentSession(sessionId)) return@translateIfReady
      if (!offlineResult.isNullOrBlank()) {
        translationCache.put("mlkit", targetLang, text, offlineResult)
        callback(withLocaleSpan(offlineResult, targetLang), true)
      } else {
        val localAiEnabled = isLocalTranslationAvailable() && !skipLocalProvider
        val localFirst =
          AiProviderPreferences.isLocalFirst(prefs, AiProviderPreferences.PREF_TRANSLATION_PRIORITY)
        val cacheSources = TranslateSettings.cacheLookupOrder(localAiEnabled, localFirst)
        var cached: String? = null
        for (source in cacheSources) {
          cached = translationCache.get(source, targetLang, text)
          if (!cached.isNullOrBlank()) break
        }
        if (!cached.isNullOrBlank()) {
          callback(withLocaleSpan(cached, targetLang), true)
        } else {
          translateWithOnlineProviders(
            text,
            targetLang,
            sessionId,
            callback,
            skipLocalProvider = skipLocalProvider,
          )
        }
      }
    }
  }

  private fun translateWithOnlineProviders(
    text: String,
    targetLang: String,
    sessionId: Int,
    callback: (CharSequence, Boolean) -> Unit,
    skipLocalProvider: Boolean = false,
    offlineFallbackAfterProviders: Boolean = false,
  ) {
    val completed = AtomicBoolean(false)
    fun finish(result: CharSequence, ok: Boolean) {
      if (isCurrentSession(sessionId) && completed.compareAndSet(false, true)) {
        callback(result, ok)
      }
    }
    val localAiEnabled = isLocalTranslationAvailable() && !skipLocalProvider
    val localFirst = AiProviderPreferences.isLocalFirst(prefs, AiProviderPreferences.PREF_TRANSLATION_PRIORITY)
    val providers =
      TranslateSettings.providerOrder(
        localAiEnabled = localAiEnabled,
        googleEnabled = TranslateSettings.isGoogleEnabled(prefs),
        geminiEnabled = TranslateSettings.isGeminiEnabled(prefs),
        openRouterEnabled = TranslateSettings.isOpenRouterEnabled(prefs),
        localFirst = localFirst,
      )
    fun tryProvider(index: Int) {
      if (!isCurrentSession(sessionId) || completed.get()) return
      if (index >= providers.size) {
        if (!offlineFallbackAfterProviders) {
          finish(appContext.getString(R.string.translate_network_error), false)
          return
        }
        val cachedOffline = translationCache.get("mlkit", targetLang, text)
        if (!cachedOffline.isNullOrBlank()) {
          finish(withLocaleSpan(cachedOffline, targetLang), true)
          return
        }
        offlineTranslation.translateIfReady(text, targetLang) { offlineResult ->
          if (!isCurrentSession(sessionId) || completed.get()) return@translateIfReady
          if (offlineResult.isNullOrBlank()) {
            finish(appContext.getString(R.string.translate_network_error), false)
          } else {
            translationCache.put("mlkit", targetLang, text, offlineResult)
            finish(withLocaleSpan(offlineResult, targetLang), true)
          }
        }
        return
      }
      when (providers[index]) {
        TranslateSettings.PROVIDER_LOCAL -> {
          // API-first mode reaches the local provider only after cloud providers fail. Reuse a
          // previous local result here without letting it bypass the preferred API providers.
          val cachedLocal = translationCache.get("local", targetLang, text)
          if (!cachedLocal.isNullOrBlank()) {
            finish(withLocaleSpan(cachedLocal, targetLang), true)
          } else {
            translateWithLocalAi(text, targetLang, sessionId) { result, ok, failure ->
              when {
                result === CancelledTranslation -> finish(CancelledTranslation, false)
                ok -> {
                  translationCache.put("local", targetLang, text, result.toString())
                  finish(withLocaleSpan(result.toString(), targetLang), true)
                }
                !TranslateSettings.shouldContinueProviderFallback(
                  cancelled = false,
                  terminalLocalFailure =
                    localFirst && failure?.kind == GeminiFailure.Kind.ON_DEVICE,
                ) -> finish(result, false)
                else -> {
                  // Reuse a prior cloud result before moving to another provider.
                  val cachedCloud = translationCache.get("auto", targetLang, text)
                  if (!cachedCloud.isNullOrBlank()) {
                    finish(withLocaleSpan(cachedCloud, targetLang), true)
                  } else {
                    mainHandler.postDelayed(
                      { if (isCurrentSession(sessionId)) tryProvider(index + 1) },
                      AiRequestController.PROVIDER_SWITCH_DELAY_MS,
                    )
                  }
                }
              }
            }
          }
        }
        TranslateSettings.PROVIDER_GOOGLE -> translateWithGoogle(text, targetLang, sessionId) { result, ok ->
          if (ok) {
            translationCache.put("auto", targetLang, text, result.toString())
            finish(withLocaleSpan(result.toString(), targetLang), true)
          } else {
            mainHandler.postDelayed({ if (isCurrentSession(sessionId)) tryProvider(index + 1) }, AiRequestController.PROVIDER_SWITCH_DELAY_MS)
          }
        }
        TranslateSettings.PROVIDER_GEMINI -> translateWithGemini(text, targetLang, sessionId) { result, ok ->
          when {
            ok -> {
              translationCache.put("auto", targetLang, text, result.toString())
              finish(withLocaleSpan(result.toString(), targetLang), true)
            }
            !TranslateSettings.shouldFallbackAfterGeminiFailure(
              cancelled = result === CancelledTranslation,
              localAiEnabled = false,
            ) -> finish(result, false)
            else ->
              mainHandler.postDelayed(
                { if (isCurrentSession(sessionId)) tryProvider(index + 1) },
                AiRequestController.PROVIDER_SWITCH_DELAY_MS,
              )
          }
        }
        TranslateSettings.PROVIDER_OPENROUTER -> translateWithOpenRouter(text, targetLang, sessionId) { result, ok ->
          when {
            result === CancelledTranslation -> finish(CancelledTranslation, false)
            ok -> {
              translationCache.put("auto", targetLang, text, result.toString())
              finish(withLocaleSpan(result.toString(), targetLang), true)
            }
            else ->
              mainHandler.postDelayed(
                { if (isCurrentSession(sessionId)) tryProvider(index + 1) },
                AiRequestController.PROVIDER_SWITCH_DELAY_MS,
              )
          }
        }
        else -> tryProvider(index + 1)
      }
    }
    tryProvider(0)
  }

  /** Tries the known Google web interfaces in sequence, allowing each request up to 12 seconds. */
  private fun translateWithGoogle(
    text: String,
    targetLang: String,
    sessionId: Int,
    callback: (CharSequence, Boolean) -> Unit,
  ) {
    data class Endpoint(val url: String, val client: String)
    val endpoints = listOf(
      Endpoint("https://translate.googleapis.com/translate_a/single", "gtx"),
      Endpoint("https://translate.googleapis.com/translate_a/single", "dict-chrome-ex"),
      Endpoint("https://translate.googleapis.com/translate_a/t", "gtx"),
      Endpoint("https://clients5.google.com/translate_a/t", "dict-chrome-ex"),
    )
    val deadline = SystemClock.elapsedRealtime() + GOOGLE_TOTAL_TIMEOUT_MS
    lateinit var attempt: (Int) -> Unit

    fun retryOrFinish(nextIndex: Int) {
      if (!isCurrentSession(sessionId)) return
      val remainingMs = deadline - SystemClock.elapsedRealtime()
      if (nextIndex >= endpoints.size || remainingMs <= GOOGLE_ENDPOINT_SWITCH_DELAY_MS) {
        callback(appContext.getString(R.string.translate_network_error), false)
      } else {
        mainHandler.postDelayed(
          { if (isCurrentSession(sessionId)) attempt(nextIndex) },
          GOOGLE_ENDPOINT_SWITCH_DELAY_MS,
        )
      }
    }

    attempt = attempt@ { index ->
      if (!isCurrentSession(sessionId)) return@attempt
      val remainingMs = deadline - SystemClock.elapsedRealtime()
      if (index >= endpoints.size || remainingMs <= 0L) {
        callback(appContext.getString(R.string.translate_network_error), false)
      } else {
        val endpoint = endpoints[index]
        val url = Uri.parse(endpoint.url).buildUpon()
          .appendQueryParameter("client", endpoint.client)
          .appendQueryParameter("sl", "auto")
          .appendQueryParameter("tl", targetLang)
          .appendQueryParameter("dt", "t")
          .appendQueryParameter("q", text)
          .build().toString()
        val request = StringRequest(
          Request.Method.GET, url,
          { response ->
            if (!isCurrentSession(sessionId)) return@StringRequest
            val translated = parseGoogleTranslateResponse(response)
            if (translated.isNullOrBlank()) retryOrFinish(index + 1)
            else callback(translated, true)
          },
          { error ->
            if (!isCurrentSession(sessionId)) return@StringRequest
            LogUtils.w(TAG, "Google interface %d failed: %s", index + 1, error.toString())
            retryOrFinish(index + 1)
          },
        )
        request.retryPolicy = DefaultRetryPolicy(
          minOf(GOOGLE_TIMEOUT_MS.toLong(), remainingMs).toInt(),
          0,
          DefaultRetryPolicy.DEFAULT_BACKOFF_MULT,
        )
        request.tag = sessionId
        requestQueue.add(request)
      }
    }
    attempt(0)
  }

  private fun translateWithLocalAi(
    text: String,
    targetLang: String,
    sessionId: Int,
    callback: (CharSequence, Boolean, GeminiFailure?) -> Unit,
  ) {
    val languageName = Locale.forLanguageTag(targetLang).getDisplayName(Locale.ENGLISH)
    val prompt = "Translate the following text into " + languageName + " (" + targetLang +
      "). Automatically identify its source language. Output ONLY the translation, without explanation:\\n\\n" + text
    val postData = JSONObject().apply {
      put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
    }
    aiPerformer.performLocalFallback(postData, object : GeminiRestResponseCallback {
      override fun onResponse(response: GeminiResponse) {
        if (!isCurrentSession(sessionId)) return
        val translated = response.text()?.trim()
        if (translated.isNullOrEmpty()) callback(appContext.getString(R.string.translate_error), false, null)
        else callback(translated, true, null)
      }

      override fun onFailure(failure: GeminiFailure) {
        if (!isCurrentSession(sessionId)) return
        LogUtils.w(TAG, "Local AI translation failed: %s", failure.logMessage)
        callback(failure.userMessage(appContext), false, failure)
      }

      override fun onCancelled() {
        if (isCurrentSession(sessionId)) callback(CancelledTranslation, false, null)
      }
    })
  }

  private fun translateWithGemini(
    text: String,
    targetLang: String,
    sessionId: Int,
    callback: (CharSequence, Boolean) -> Unit,
  ) {
    // This provider is Gemini API only. Local inference has its own provider route.
    val localAiEnabled = false
    val rawKeys = GeminiApiKey.rawUserKeys(prefs)
    val configuredKeys = ApiKeyRotator.parseKeys(rawKeys)
    val builtInKey = GeminiApiKey.clean(BuildConfig.GEMINI_API_KEY)
    val keylessProviderReady = false
    if (localAiEnabled && !keylessProviderReady) {
      callback(appContext.getString(R.string.translate_local_ai_not_ready), false)
      return
    }
    if (configuredKeys.isEmpty() && builtInKey.isEmpty() && !keylessProviderReady) {
      callback(appContext.getString(R.string.translate_ai_not_configured), false)
      return
    }
    val selectedKey =
      if (configuredKeys.isNotEmpty()) {
        ApiKeyRotator.pickKey(rawKeys, ApiKeyRotator.getRpmLimit(prefs))
      } else {
        builtInKey
      }
    val orderedKeys =
      if (selectedKey.isEmpty()) {
        configuredKeys + listOf(builtInKey).filter { it.isNotEmpty() && it !in configuredKeys }
      } else {
        listOf(selectedKey) +
          configuredKeys.filterNot { it == selectedKey } +
          listOf(builtInKey).filter { it.isNotEmpty() && it != selectedKey && it !in configuredKeys }
      }
    // Local AI and a configured OpenAI-compatible service are keyless routes. Do not
    // repeat them once for every unrelated Gemini key in the user's key pool.
    val requestKeys = TranslateSettings.resolveRequestKeys(localAiEnabled, keylessProviderReady, orderedKeys)
    if (requestKeys.isEmpty()) {
      callback(appContext.getString(R.string.translate_ai_not_configured), false)
      return
    }

    val languageName = Locale.forLanguageTag(targetLang).getDisplayName(Locale.ENGLISH)
    val prompt = "Translate the following text into " + languageName + " (" + targetLang +
      "). Automatically identify its source language. Output ONLY the translation, without explanation:\n\n" + text
    val postData = JSONObject().apply {
      put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
    }
    val modelSequence = GeminiTranslationModel.modelSequence(prefs)

    fun attempt(modelIndex: Int, keyIndex: Int) {
      if (!isCurrentSession(sessionId)) return
      if (modelIndex >= modelSequence.size) {
        callback(appContext.getString(R.string.translate_network_error), false)
        return
      }
      if (keyIndex >= requestKeys.size) {
        callback(appContext.getString(R.string.translate_network_error), false)
        return
      }
      val apiKey = requestKeys[keyIndex]
      val model = modelSequence[modelIndex]
      val url = GEMINI_URL + model + GEMINI_URL_SUFFIX
      val cooldownMs = if (apiKey.isEmpty()) 0L else ApiKeyRotator.cooldownDelayMs(apiKey)
      if (cooldownMs > 0L) {
        mainHandler.postDelayed(
          { if (isCurrentSession(sessionId)) attempt(modelIndex, keyIndex) }, cooldownMs)
        return
      }
      aiPerformer.performGeminiApiRequest(url, apiKey, postData, object : GeminiRestResponseCallback {
        override fun onResponse(response: GeminiResponse) {
          if (!isCurrentSession(sessionId)) return
          val translated = response.text()?.trim()
          if (translated.isNullOrEmpty()) {
            callback(appContext.getString(R.string.translate_error), false)
          } else {
            callback(translated, true)
          }
        }

        override fun onFailure(failure: GeminiFailure) {
          if (!isCurrentSession(sessionId)) return
          LogUtils.w(TAG, "Gemini translation model %s failed: %s", model, failure.logMessage)
          val keySpecificFailure =
            failure.kind == GeminiFailure.Kind.API_KEY || failure.kind == GeminiFailure.Kind.QUOTA
          if (failure.kind == GeminiFailure.Kind.QUOTA && apiKey in configuredKeys) {
            ApiKeyRotator.markRateLimited(apiKey)
          }
          if (keySpecificFailure && keyIndex + 1 < requestKeys.size) {
            val delayMs =
              AiRequestController.keySwitchDelayMs(failure.kind == GeminiFailure.Kind.QUOTA)
            mainHandler.postDelayed(
              { if (isCurrentSession(sessionId)) attempt(modelIndex, keyIndex + 1) }, delayMs)
          } else if (GeminiTranslationModel.shouldTryNextModel(prefs, failure) &&
            modelIndex + 1 < modelSequence.size) {
            mainHandler.postDelayed(
              { if (isCurrentSession(sessionId)) attempt(modelIndex + 1, 0) },
              AiRequestController.PROVIDER_SWITCH_DELAY_MS)
          } else {
            callback(failure.userMessage(appContext), false)
          }
        }

        override fun onCancelled() {
          if (!isCurrentSession(sessionId)) return
          // Cancellation must not start another model or provider.
          callback(CancelledTranslation, false)
        }
      })
    }

    val firstKey = requestKeys.first()
    val initialDelayMs =
      if (firstKey.isEmpty()) 0L
      else maxOf(
        ApiKeyRotator.cooldownDelayMs(firstKey),
        if (firstKey in configuredKeys) {
          ApiKeyRotator.computeDelayMs(rawKeys, firstKey, ApiKeyRotator.getRpmLimit(prefs))
        } else 0L,
      )
    if (initialDelayMs > 0L) {
      mainHandler.postDelayed({ if (isCurrentSession(sessionId)) attempt(0, 0) }, initialDelayMs)
    } else {
      attempt(0, 0)
    }
  }

  /** Uses the shared OpenRouter key pool and its free-model router for translation. */
  private fun translateWithOpenRouter(
    text: String,
    targetLang: String,
    sessionId: Int,
    callback: (CharSequence, Boolean) -> Unit,
  ) {
    val rawKeys = prefs.getString(OpenRouterTranslationKeyPreference.PREF_KEY, "")?.orEmpty()
    val keys = ApiKeyRotator.parseKeys(rawKeys)
    if (keys.isEmpty()) {
      callback(appContext.getString(R.string.translate_ai_not_configured), false)
      return
    }
    val firstKey = ApiKeyRotator.pickKey(rawKeys, ApiKeyRotator.getRpmLimit(prefs))
    val orderedKeys = listOf(firstKey) + keys.filterNot { it == firstKey }
    val languageName = Locale.forLanguageTag(targetLang).getDisplayName(Locale.ENGLISH)
    val prompt = "Translate the following text into " + languageName + " (" + targetLang +
      "). Automatically identify its source language. Output only the translation, without explanation:\n\n" + text
    // Keep the same global instruction on the OpenRouter route as on Gemini and local AI.
    val messages = JSONArray()
    val systemInstruction = ApiKeyRotator.getSystemInstruction(prefs)
    if (systemInstruction.isNotBlank()) {
      messages.put(JSONObject().put("role", "system").put("content", systemInstruction))
    }
    messages.put(JSONObject().put("role", "user").put("content", prompt))
    val body = JSONObject()
      .put("model", OpenRouterTranslationModel.modelId(prefs))
      .put("messages", messages)

    fun attempt(index: Int, busyAttempt: Int = 0) {
      if (!isCurrentSession(sessionId)) return
      val apiKey = orderedKeys[index]
      // Every key in the pool may already be cooling down from another AI feature. Apply the
      // cooldown to fallback keys too, not only to the first key selected for this translation.
      val cooldownMs = ApiKeyRotator.cooldownDelayMs(apiKey)
      if (cooldownMs > 0L) {
        mainHandler.postDelayed(
          { if (isCurrentSession(sessionId)) attempt(index, busyAttempt) },
          cooldownMs,
        )
        return
      }
      val request = object : JsonObjectRequest(
        Request.Method.POST,
        "https://openrouter.ai/api/v1/chat/completions",
        JSONObject(body.toString()),
        response@{ response ->
          if (!isCurrentSession(sessionId)) return@response
          val content = response.optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message")?.optString("content")?.trim()
          if (content.isNullOrBlank()) callback(appContext.getString(R.string.translate_error), false)
          else callback(content, true)
        },
        error@{ error ->
          if (!isCurrentSession(sessionId)) return@error
          val status = error.networkResponse?.statusCode ?: 0
          val retryWithAnotherKey = status == 401 || status == 402 || status == 403 || status == 429
          val quotaLimited = status == 402 || status == 429
          if (quotaLimited) ApiKeyRotator.markRateLimited(apiKey)
          val canRetryBusy =
            (status == 408 || status == 500 || status == 502 || status == 503 || status == 504) &&
              busyAttempt < minOf(
                OPENROUTER_BUSY_RETRY_DELAYS_MS.size,
                translationPolicy.maxBusyRetries,
              )
          if (canRetryBusy) {
            mainHandler.postDelayed(
              { if (isCurrentSession(sessionId)) attempt(index, busyAttempt + 1) },
              OPENROUTER_BUSY_RETRY_DELAYS_MS[busyAttempt],
            )
          } else if (retryWithAnotherKey && index + 1 < orderedKeys.size) {
            val delayMs =
              AiRequestController
                .keySwitchDelayMs(quotaLimited)
            mainHandler.postDelayed({ if (isCurrentSession(sessionId)) attempt(index + 1) }, delayMs)
          } else {
            LogUtils.w(TAG, "OpenRouter translation failed (HTTP %d): %s", status, error.toString())
            callback(appContext.getString(R.string.translate_network_error), false)
          }
        },
      ) {
        override fun getHeaders(): Map<String, String> = HashMap<String, String>().apply {
          put("Authorization", "Bearer " + apiKey)
          put("Content-Type", "application/json")
          put("HTTP-Referer", "https://thaoduocsachxuantung-spec.github.io/vietalk-web/")
          put("X-Title", "VieTalk")
        }
      }
      request.retryPolicy =
        DefaultRetryPolicy(
          translationPolicy.timeoutMs, 0, DefaultRetryPolicy.DEFAULT_BACKOFF_MULT)
      request.tag = sessionId
      requestQueue.add(request)
    }
    val initialDelayMs =
      maxOf(
        ApiKeyRotator.cooldownDelayMs(firstKey),
        ApiKeyRotator.computeDelayMs(rawKeys, firstKey, ApiKeyRotator.getRpmLimit(prefs)),
      )
    if (initialDelayMs > 0L) {
      mainHandler.postDelayed({ if (isCurrentSession(sessionId)) attempt(0) }, initialDelayMs)
    } else {
      attempt(0)
    }
  }

  private fun postResult(callback: Consumer<CharSequence>, text: CharSequence) {
    mainHandler.post { callback.accept(text) }
  }

  private fun withLocaleSpan(text: String, languageTag: String): CharSequence {
    val locale = Locale.forLanguageTag(languageTag)
    return SpannableString(text).apply {
      setSpan(LocaleSpan(locale), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
  }

  companion object {
    private const val TAG = "FocusTranslator"
    private const val GOOGLE_TIMEOUT_MS = 12_000
    // Bound the complete Google endpoint fallback sequence, not just each HTTP request.
    private const val GOOGLE_TOTAL_TIMEOUT_MS = 25_000L
    // Short pauses separate fallback attempts without making translation feel unresponsive.
    private const val GOOGLE_ENDPOINT_SWITCH_DELAY_MS = 300L
    private val OPENROUTER_BUSY_RETRY_DELAYS_MS = longArrayOf(1_000L, 2_000L)
    private const val GEMINI_URL = "https://generativelanguage.googleapis.com/v1beta/models/"
    private const val GEMINI_URL_SUFFIX = ":generateContent"
    private const val MAX_TRAVERSAL_NODES = 100
    @Volatile private var instance: FocusTranslator? = null

    @JvmStatic
    fun get(context: Context): FocusTranslator =
      instance
        ?: synchronized(this) {
          instance ?: FocusTranslator(context).also { instance = it }
        }

    /** Returns the exact text of the last phrase spoken by TalkBack, or an empty string. */
    @JvmStatic
    fun extractLastSpokenText(service: TalkBackService): String =
      service.speechController?.lastUtterance?.aggregateText?.toString()?.trim().orEmpty()

    internal fun parseGoogleTranslateResponse(raw: String): String? =
      try {
        val root = JSONArray(raw)
        val segments = root.optJSONArray(0) ?: return null
        buildString {
          for (i in 0 until segments.length()) {
            val part = segments.optJSONArray(i)?.optString(0)
            if (!part.isNullOrEmpty()) {
              append(part)
            }
          }
        }.trim()
      } catch (e: Exception) {
        LogUtils.e(TAG, "Failed to parse Google Translate response: %s", e.toString())
        null
      }

    internal fun extractNodeText(node: AccessibilityNodeInfoCompat?): String {
      if (node == null) return ""
      val direct = AccessibilityNodeInfoUtils.getNodeText(node)?.toString()?.trim()
      if (!direct.isNullOrEmpty()) {
        return direct
      }
      // An element with no text is named by its label: one the user wrote (or that the app copied
      // into the manual labels), or the one recognition last read aloud for it.
      val label =
        TalkBackLabelManager.getNodeText(node, TalkBackService.getInstance()?.labelManager)
          ?.toString()
          ?.trim()
          ?: CaptionLabelMemory.recall(node)
      if (!label.isNullOrEmpty()) {
        return label
      }
      val parts = ArrayList<String>()
      var visited = 0
      fun collect(current: AccessibilityNodeInfoCompat) {
        if (visited >= MAX_TRAVERSAL_NODES) return
        visited++
        val itemText = AccessibilityNodeInfoUtils.getNodeText(current)?.toString()?.trim()
        if (!itemText.isNullOrEmpty() && parts.lastOrNull() != itemText) {
          parts.add(itemText)
        }
        for (i in 0 until current.childCount) {
          val child = current.getChild(i) ?: continue
          if (child.isVisibleToUser) {
            collect(child)
          }
        }
      }
      collect(node)
      return parts.joinToString("\n")
    }
  }
}

object TranslateSettings {
  const val PREF_GOOGLE_ENABLED = "pref_translate_google_enabled"
  const val PREF_GEMINI_ENABLED = "pref_translate_gemini_enabled"
  const val PREF_LOCAL_AI_ENABLED = "pref_translate_local_ai_enabled"
  const val PREF_OPENROUTER_ENABLED = "pref_translate_openrouter_enabled"
  const val PREF_TARGET_LANGUAGE = "pref_translate_target_language"

  const val PROVIDER_GOOGLE = "google"
  const val PROVIDER_LOCAL = "local"
  const val PROVIDER_GEMINI = "gemini"
  const val PROVIDER_OPENROUTER = "openrouter"

  const val DEFAULT_TARGET_LANGUAGE = "vi"
  const val LANGUAGE_SYSTEM = "system"
  const val MAX_TRANSLATE_TEXT_CHARS = 800

  /**
   * Retains the short-translation behavior: trim input and prefer a sentence or word boundary
   * within the first 800 Unicode code points. The remaining text is never segmented or submitted.
   */
  internal fun limitTranslationText(text: String): String {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return ""
    val count = trimmed.codePointCount(0, trimmed.length)
    if (count <= MAX_TRANSLATE_TEXT_CHARS) return trimmed

    val hardLimit = trimmed.offsetByCodePoints(0, MAX_TRANSLATE_TEXT_CHARS)
    var splitAt = -1
    for (indexInCodePoints in MAX_TRANSLATE_TEXT_CHARS downTo (MAX_TRANSLATE_TEXT_CHARS / 3)) {
      val index = trimmed.offsetByCodePoints(0, indexInCodePoints)
      val codePoint = trimmed.codePointBefore(index)
      if (codePoint == '\n'.code || codePoint == '.'.code ||
        codePoint == '!'.code || codePoint == '?'.code) {
        splitAt = index
        break
      }
    }
    if (splitAt == -1) {
      for (indexInCodePoints in MAX_TRANSLATE_TEXT_CHARS downTo (MAX_TRANSLATE_TEXT_CHARS / 2)) {
        val index = trimmed.offsetByCodePoints(0, indexInCodePoints)
        if (Character.isWhitespace(trimmed.codePointBefore(index))) {
          splitAt = index
          break
        }
      }
    }
    if (splitAt <= 0) splitAt = hardLimit
    return trimmed.substring(0, splitAt).trim()
  }

  internal fun exceedsTranslationLimit(text: String): Boolean {
    val trimmed = text.trim()
    return trimmed.codePointCount(0, trimmed.length) > MAX_TRANSLATE_TEXT_CHARS
  }

  fun isGoogleEnabled(prefs: SharedPreferences): Boolean = prefs.getBoolean(PREF_GOOGLE_ENABLED, true)
  fun isGeminiEnabled(prefs: SharedPreferences): Boolean = prefs.getBoolean(PREF_GEMINI_ENABLED, true)
  fun isOpenRouterEnabled(prefs: SharedPreferences): Boolean = prefs.getBoolean(PREF_OPENROUTER_ENABLED, true)

  /** Keep local-model results separate from translations returned by cloud providers. */
  internal fun cacheNamespace(localAiEnabled: Boolean): String =
    if (localAiEnabled) "local" else "auto"

  /** Reuse the cache in the same order as the selected provider priority. */
  internal fun cacheLookupOrder(localAiEnabled: Boolean, localFirst: Boolean): List<String> =
    when {
      !localAiEnabled -> listOf("auto")
      localFirst -> listOf("local", "auto")
      else -> listOf("auto", "local")
    }

  /** Cancellation and local device/resource failures must not trigger another provider. */
  internal fun shouldContinueProviderFallback(
    cancelled: Boolean,
    terminalLocalFailure: Boolean = false,
  ): Boolean = !cancelled && !terminalLocalFailure

  /**
   * Local AI and a configured AI service are keyless routes. A selected but unready local model
   * must not fall through to Gemini keys or any other cloud provider.
   */
  internal fun resolveRequestKeys(
    localAiEnabled: Boolean,
    keylessProviderReady: Boolean,
    configuredKeys: List<String>,
  ): List<String> =
    when {
      localAiEnabled && !keylessProviderReady -> emptyList()
      localAiEnabled || keylessProviderReady -> listOf("")
      else -> configuredKeys
    }

  /** Cancellation and strict local routing must never start another cloud provider. */
  internal fun shouldFallbackAfterGeminiFailure(
    cancelled: Boolean,
    localAiEnabled: Boolean,
  ): Boolean = !cancelled && !localAiEnabled

  /** Returns distinct local and cloud routes in the selected provider priority. */
  internal fun providerOrder(
    localAiEnabled: Boolean,
    googleEnabled: Boolean,
    geminiEnabled: Boolean,
    openRouterEnabled: Boolean,
    localFirst: Boolean = false,
  ): List<String> {
    val cloudOrder =
      buildList {
        if (googleEnabled) add(PROVIDER_GOOGLE)
        AiRequestController.providerOrder(
          AiRequestController.Provider.GEMINI,
          geminiAvailable = geminiEnabled,
          openRouterAvailable = openRouterEnabled,
        ).forEach { provider ->
          when (provider) {
            AiRequestController.Provider.GEMINI -> add(PROVIDER_GEMINI)
            AiRequestController.Provider.OPENROUTER -> add(PROVIDER_OPENROUTER)
          }
        }
      }
    if (!localAiEnabled) return cloudOrder
    return if (localFirst) listOf(PROVIDER_LOCAL) + cloudOrder else cloudOrder + PROVIDER_LOCAL
  }

  fun targetLanguage(prefs: SharedPreferences): String =
    prefs.getString(PREF_TARGET_LANGUAGE, DEFAULT_TARGET_LANGUAGE) ?: DEFAULT_TARGET_LANGUAGE

  fun resolvedTargetLanguage(prefs: SharedPreferences): String {
    val lang = targetLanguage(prefs)
    if (lang == LANGUAGE_SYSTEM) {
      val sys = Locale.getDefault().toLanguageTag()
      return sys.ifEmpty { DEFAULT_TARGET_LANGUAGE }
    }
    return lang
  }
}
