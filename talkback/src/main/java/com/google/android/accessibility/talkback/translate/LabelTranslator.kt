/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.google.android.accessibility.talkback.translate

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.android.volley.DefaultRetryPolicy
import com.android.volley.Request
import com.android.volley.RequestQueue
import com.android.volley.toolbox.StringRequest
import com.android.volley.toolbox.Volley
import com.google.android.accessibility.talkback.actor.gemini.IconAiLabeler
import com.google.android.accessibility.utils.SharedPreferencesUtils
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Consumer
import org.json.JSONArray

/**
 * Lightweight, non-blocking translator for automatic icon labels and short interactive OCR labels.
 *
 * <p>Uses its own Volley queue so background label translation never cancels the user's manual
 * {@link FocusTranslator} request. Prefers cached translations and installed ML Kit offline pairs
 * before falling back to a short-timeout Google Translate request.
 */
object LabelTranslator {
  const val PREF_AUTO_TRANSLATE_OCR = "pref_auto_translate_ocr"
  const val MAX_AUTO_TRANSLATE_OCR_CHARS = 80
  private const val TARGET_VI = "vi"
  private const val HTTP_TIMEOUT_MS = 3500
  private const val MAX_CONCURRENT_HTTP = 2

  private val mainHandler = Handler(Looper.getMainLooper())
  private val inFlightHttp = AtomicInteger(0)

  @Volatile private var requestQueue: RequestQueue? = null
  @Volatile private var translationCache: TranslationCache? = null
  @Volatile private var offlineTranslation: OfflineTranslationManager? = null

  private fun queue(context: Context): RequestQueue =
    requestQueue ?: synchronized(this) {
      requestQueue ?: Volley.newRequestQueue(context.applicationContext).also { requestQueue = it }
    }

  private fun cache(context: Context): TranslationCache =
    translationCache ?: synchronized(this) {
      translationCache ?: TranslationCache(context.applicationContext).also { translationCache = it }
    }

  private fun offline(): OfflineTranslationManager =
    offlineTranslation ?: synchronized(this) {
      offlineTranslation ?: OfflineTranslationManager().also { offlineTranslation = it }
    }

  /** Whether automatic translation of short interactive OCR labels is enabled (default ON). */
  @JvmStatic
  fun isAutoTranslateOcrEnabled(context: Context): Boolean =
    SharedPreferencesUtils.getSharedPreferences(context.applicationContext)
      .getBoolean(PREF_AUTO_TRANSLATE_OCR, true)

  /**
   * Strips special characters, emojis, symbols, and punctuation before translation while keeping
   * all Unicode letters (including Vietnamese diacritics and CJK), combining marks, and digits.
   */
  @JvmStatic
  fun sanitizeForTranslation(raw: String): String =
    raw.replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]+"), " ")
      .replace(Regex("\\s+"), " ")
      .trim()

  /** Returns true when text already contains Vietnamese diacritics. */
  @JvmStatic
  fun isVietnameseReady(text: CharSequence?): Boolean =
    !text.isNullOrEmpty() && IconAiLabeler.hasVietnameseMarks(text.toString())

  /** Returns true when text has at least two letters worth sending to a translator. */
  private fun hasTranslatableLetters(text: String): Boolean {
    var letters = 0
    for (i in 0 until text.length) {
      if (Character.isLetter(text[i])) {
        letters++
        if (letters >= 2) return true
      }
    }
    return false
  }

  /**
   * Translates [rawText] into Vietnamese if needed, stripping special characters before translating.
   *
   * <p>Always invokes [callback] exactly once on the main thread with a usable string (falls back
   * to the sanitized text on error, timeout, or concurrency cap so labels are never dropped).
   */
  @JvmStatic
  fun translateToVietnameseIfNeeded(
    context: Context,
    rawText: String,
    isIconLabel: Boolean,
    callback: Consumer<String>,
  ) {
    val delivered = AtomicBoolean(false)
    fun finish(value: String) {
      if (!delivered.compareAndSet(false, true)) return
      if (Looper.myLooper() == Looper.getMainLooper()) {
        callback.accept(value)
      } else {
        mainHandler.post { callback.accept(value) }
      }
    }

    val trimmed = rawText.trim()
    if (trimmed.isEmpty()) {
      finish("")
      return
    }

    val clean = sanitizeForTranslation(trimmed)
    if (clean.isEmpty()) {
      finish(if (isIconLabel) "" else trimmed)
      return
    }

    // Already Vietnamese or no translatable words (numbers/single-letter badges).
    if (isVietnameseReady(clean) || !hasTranslatableLetters(clean)) {
      finish(if (isIconLabel) clean else if (isVietnameseReady(trimmed)) trimmed else clean)
      return
    }

    val appContext = context.applicationContext
    val store = cache(appContext)
    store.get("auto", TARGET_VI, clean)?.takeIf { it.isNotBlank() }?.let {
      finish(it)
      return
    }
    store.get("mlkit", TARGET_VI, clean)?.takeIf { it.isNotBlank() }?.let {
      finish(it)
      return
    }

    // Prefer an already-downloaded on-device ML Kit pair (zero network, low latency).
    offline().translateIfReady(clean, TARGET_VI) { offlineResult ->
      val safeOffline = offlineResult?.trim()
      if (!safeOffline.isNullOrEmpty()) {
        store.put("mlkit", TARGET_VI, clean, safeOffline)
        finish(safeOffline)
        return@translateIfReady
      }

      val prefs = SharedPreferencesUtils.getSharedPreferences(appContext)
      if (!TranslateSettings.isGoogleEnabled(prefs) || inFlightHttp.get() >= MAX_CONCURRENT_HTTP) {
        finish(clean)
        return@translateIfReady
      }

      inFlightHttp.incrementAndGet()
      val url =
        Uri.parse("https://translate.googleapis.com/translate_a/single")
          .buildUpon()
          .appendQueryParameter("client", "gtx")
          .appendQueryParameter("sl", "auto")
          .appendQueryParameter("tl", TARGET_VI)
          .appendQueryParameter("dt", "t")
          .appendQueryParameter("q", clean)
          .build()
          .toString()
      val request =
        StringRequest(
          Request.Method.GET,
          url,
          { response ->
            inFlightHttp.decrementAndGet()
            val translated = parseGoogleSegments(response)?.trim()
            if (!translated.isNullOrEmpty()) {
              store.put("auto", TARGET_VI, clean, translated)
              finish(translated)
            } else {
              finish(clean)
            }
          },
          {
            inFlightHttp.decrementAndGet()
            finish(clean)
          },
        )
      request.retryPolicy =
        DefaultRetryPolicy(HTTP_TIMEOUT_MS, 0, DefaultRetryPolicy.DEFAULT_BACKOFF_MULT)
      request.tag = "label_translate"
      try {
        queue(appContext).add(request)
      } catch (_: Exception) {
        inFlightHttp.decrementAndGet()
        finish(clean)
      }
    }
  }

  private fun parseGoogleSegments(response: String?): String? {
    if (response.isNullOrBlank()) return null
    return try {
      val root = JSONArray(response)
      val segments = root.optJSONArray(0) ?: return null
      val builder = StringBuilder()
      for (i in 0 until segments.length()) {
        val part = segments.optJSONArray(i)?.optString(0).orEmpty()
        builder.append(part)
      }
      builder.toString().trim().takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
      null
    }
  }
}
