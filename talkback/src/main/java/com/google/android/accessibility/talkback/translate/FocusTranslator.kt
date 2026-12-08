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
import android.text.SpannableString
import android.text.Spanned
import android.text.style.LocaleSpan
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.android.volley.DefaultRetryPolicy
import com.android.volley.Request
import com.android.volley.RequestQueue
import com.android.volley.toolbox.StringRequest
import com.android.volley.toolbox.Volley
import com.google.android.accessibility.talkback.BuildConfig
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.actor.gemini.DataFieldUtils.GeminiResponse
import com.google.android.accessibility.talkback.actor.gemini.GeminiApiKey
import com.google.android.accessibility.talkback.actor.gemini.GeminiConfiguration
import com.google.android.accessibility.talkback.actor.gemini.GeminiFailure
import com.google.android.accessibility.talkback.actor.gemini.GeminiRestRequestPerformer.GeminiRestResponseCallback
import com.google.android.accessibility.talkback.actor.gemini.LocalGemmaRequestPerformer
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils
import com.google.android.accessibility.utils.SharedPreferencesUtils
import com.google.android.libraries.accessibility.utils.log.LogUtils
import java.util.Locale
import java.util.function.Consumer
import org.json.JSONArray
import org.json.JSONObject

/**
 * Translates the text of the currently focused accessibility node using either Google Translate
 * (default) or Backtalk's configured AI backend (On-device Gemma, custom AI service, or Gemini).
 */
class FocusTranslator private constructor(context: Context) {

  private val appContext: Context = context.applicationContext
  private val prefs: SharedPreferences = SharedPreferencesUtils.getSharedPreferences(appContext)
  private val requestQueue: RequestQueue = Volley.newRequestQueue(appContext)
  private val aiPerformer: LocalGemmaRequestPerformer by lazy {
    LocalGemmaRequestPerformer(appContext)
  }
  private val mainHandler = Handler(Looper.getMainLooper())

  /** Extracts text from [focusedNode], translates it, and passes the spoken result to [callback]. */
  fun translate(focusedNode: AccessibilityNodeInfoCompat?, callback: Consumer<CharSequence>) {
    val text = extractNodeText(focusedNode)
    translateText(text, callback)
  }

  /** Translates raw [text] directly and passes the spoken result to [callback]. */
  fun translateText(text: String, callback: Consumer<CharSequence>) {
    if (text.isBlank()) {
      postResult(callback, appContext.getString(R.string.translate_no_text))
      return
    }

    val targetLang = TranslateSettings.resolvedTargetLanguage(prefs)
    val engine = TranslateSettings.engine(prefs)
    if (engine == TranslateSettings.ENGINE_AI) {
      translateWithAi(text, targetLang, callback)
    } else {
      translateWithGoogle(text, targetLang, callback)
    }
  }

  private fun translateWithGoogle(
    text: String,
    targetLang: String,
    callback: Consumer<CharSequence>,
  ) {
    val url =
      Uri.parse(GOOGLE_TRANSLATE_URL)
        .buildUpon()
        .appendQueryParameter("client", "gtx")
        .appendQueryParameter("sl", "auto")
        .appendQueryParameter("tl", targetLang)
        .appendQueryParameter("dt", "t")
        .appendQueryParameter("q", text)
        .build()
        .toString()

    val request =
      StringRequest(
        Request.Method.GET,
        url,
        { response ->
          val translated = parseGoogleTranslateResponse(response)
          if (translated.isNullOrBlank()) {
            postResult(callback, appContext.getString(R.string.translate_error))
          } else {
            postResult(callback, withLocaleSpan(translated, targetLang))
          }
        },
        { error ->
          LogUtils.e(TAG, "Google Translate request failed: %s", error.toString())
          postResult(callback, appContext.getString(R.string.translate_network_error))
        },
      )
    request.retryPolicy =
      DefaultRetryPolicy(GOOGLE_TIMEOUT_MS, 0, DefaultRetryPolicy.DEFAULT_BACKOFF_MULT)
    requestQueue.add(request)
  }

  private fun translateWithAi(
    text: String,
    targetLang: String,
    callback: Consumer<CharSequence>,
  ) {
    val apiKey = GeminiApiKey.effectiveKey(prefs, BuildConfig.GEMINI_API_KEY)
    if (apiKey.isEmpty() && !aiPerformer.isKeylessInitialized) {
      postResult(callback, appContext.getString(R.string.translate_ai_not_configured))
      return
    }

    val model = GeminiConfiguration.getGeminiModel(appContext)
    val url = GEMINI_URL + model + GEMINI_URL_SUFFIX
    val languageName = Locale.forLanguageTag(targetLang).getDisplayName(Locale.ENGLISH)
    val prompt =
      "Translate the following text into $languageName ($targetLang). " +
        "Output ONLY the translation with no quotes, explanation, or extra text:\n\n$text"

    val postData =
      JSONObject().apply {
        put(
          "contents",
          JSONArray()
            .put(
              JSONObject()
                .put("parts", JSONArray().put(JSONObject().put("text", prompt)))
            ),
        )
      }

    aiPerformer.performRequest(
      url,
      apiKey,
      postData,
      object : GeminiRestResponseCallback {
        override fun onResponse(response: GeminiResponse) {
          val translated = response.text()?.trim()
          if (translated.isNullOrEmpty()) {
            postResult(callback, appContext.getString(R.string.translate_error))
          } else {
            postResult(callback, withLocaleSpan(translated, targetLang))
          }
        }

        override fun onFailure(failure: GeminiFailure) {
          LogUtils.e(TAG, "AI translation failed: %s", failure.logMessage)
          postResult(callback, failure.userMessage(appContext))
        }

        override fun onCancelled() {}
      },
    )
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
    private const val GOOGLE_TRANSLATE_URL = "https://translate.googleapis.com/translate_a/single"
    private const val GOOGLE_TIMEOUT_MS = 10_000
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
  const val PREF_ENGINE = "pref_translate_engine"
  const val PREF_TARGET_LANGUAGE = "pref_translate_target_language"

  const val ENGINE_GOOGLE = "google"
  const val ENGINE_AI = "ai"

  const val DEFAULT_TARGET_LANGUAGE = "vi"
  const val LANGUAGE_SYSTEM = "system"

  fun engine(prefs: SharedPreferences): String =
    prefs.getString(PREF_ENGINE, ENGINE_GOOGLE) ?: ENGINE_GOOGLE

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
