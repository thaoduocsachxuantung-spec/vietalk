/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at http://www.apache.org/licenses/LICENSE-2.0
 */

package com.google.android.accessibility.talkback.actor.gemini

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import com.android.volley.DefaultRetryPolicy
import com.android.volley.Request
import com.android.volley.RequestQueue
import com.android.volley.toolbox.JsonObjectRequest
import com.android.volley.toolbox.Volley
import com.google.android.accessibility.talkback.actor.gemini.local.LocalModelTask
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * Automatically selects and ranks free Gemini and OpenRouter models per task, discovers live
 * model catalogs in the background, and tracks short cooldowns when a model times out or hits
 * quota.
 */
object AutoModelSelector {
  private const val OPENROUTER_MODELS_URL = "https://openrouter.ai/api/v1/models"
  private const val OPENROUTER_CATALOG_TIMEOUT_MS = 10_000
  private const val CACHE_TTL_MS = 24L * 60L * 60L * 1000L

  private const val PREF_GEMINI_MODELS = "auto_gemini_models_cache"
  private const val PREF_GEMINI_MODELS_TS = "auto_gemini_models_ts"
  private const val PREF_OR_VISION_MODELS = "auto_or_vision_models_cache"
  private const val PREF_OR_TEXT_MODELS = "auto_or_text_models_cache"
  private const val PREF_OR_MODELS_TS = "auto_or_models_ts"

  private const val COOLDOWN_QUOTA_MS = 5L * 60L * 1000L
  private const val COOLDOWN_TIMEOUT_OR_BUSY_MS = 2L * 60L * 1000L
  private const val COOLDOWN_NOT_FOUND_MS = 24L * 60L * 60L * 1000L

  private val builtinHeavyGeminiModels =
    listOf("gemini-3.5-flash", "gemini-3.8-flash", "gemini-3.5-flash-lite")
  private val builtinLightGeminiModels =
    listOf("gemini-3.5-flash-lite", "gemini-3.5-flash", "gemini-3.8-flash")

  private val builtinOpenRouterVisionModels =
    listOf(
      "google/gemma-3-27b-it:free",
      "google/gemma-4-31b-it:free",
      "openrouter/free",
    )
  private val builtinOpenRouterTextModels =
    listOf(
      "google/gemma-4-26b-a4b-it:free",
      "google/gemma-3-27b-it:free",
      "nvidia/nemotron-3.5-lightning:free",
      "openrouter/free",
    )

  private val excludedGeminiKeywords =
    listOf(
      "embedding",
      "aqa",
      "tts",
      "imagen",
      "veo",
      "lyria",
      "robotics",
      "computer-use",
      "deep-research",
      "native-audio",
      "live",
      "bisheng",
    )

  private val cooldownUntilMs = ConcurrentHashMap<String, Long>()
  private val geminiRefreshInFlight = AtomicBoolean(false)
  private val openRouterRefreshInFlight = AtomicBoolean(false)
  @Volatile private var requestQueue: RequestQueue? = null

  private fun queue(context: Context): RequestQueue =
    requestQueue
      ?: synchronized(this) {
        requestQueue
          ?: Volley.newRequestQueue(context.applicationContext).also { requestQueue = it }
      }

  /** Triggers a non-blocking Gemini catalog refresh if the 24h cache is missing or stale. */
  @JvmStatic
  fun refreshGeminiIfNeeded(context: Context, prefs: SharedPreferences, apiKey: String?) {
    if (apiKey.isNullOrBlank()) return
    val now = System.currentTimeMillis()
    val lastTs = prefs.getLong(PREF_GEMINI_MODELS_TS, 0L)
    if (now - lastTs < CACHE_TTL_MS && !prefs.getString(PREF_GEMINI_MODELS, "").isNullOrBlank()) {
      return
    }
    if (!geminiRefreshInFlight.compareAndSet(false, true)) return
    GeminiModelCatalog.fetch(context.applicationContext, apiKey) { models, failure ->
      geminiRefreshInFlight.set(false)
      if (!models.isNullOrEmpty()) {
        prefs.edit()
          .putString(PREF_GEMINI_MODELS, models.joinToString("\n"))
          .putLong(PREF_GEMINI_MODELS_TS, System.currentTimeMillis())
          .apply()
        DiagnosticLogger.logEvent(
          context.applicationContext,
          "ai_api",
          "gemini_catalog_refreshed count=${models.size}",
        )
      } else if (failure != null) {
        DiagnosticLogger.logEvent(
          context.applicationContext,
          "ai_api",
          "gemini_catalog_refresh_failed kind=${failure.kind}",
        )
      }
    }
  }

  /** Triggers a non-blocking OpenRouter free-model catalog refresh if stale. */
  @JvmStatic
  fun refreshOpenRouterIfNeeded(context: Context, prefs: SharedPreferences) {
    val now = System.currentTimeMillis()
    val lastTs = prefs.getLong(PREF_OR_MODELS_TS, 0L)
    if (now - lastTs < CACHE_TTL_MS &&
      !prefs.getString(PREF_OR_TEXT_MODELS, "").isNullOrBlank()
    ) {
      return
    }
    if (!openRouterRefreshInFlight.compareAndSet(false, true)) return
    val app = context.applicationContext
    val request =
      JsonObjectRequest(
        Request.Method.GET,
        OPENROUTER_MODELS_URL,
        null,
        { response ->
          openRouterRefreshInFlight.set(false)
          val parsed = parseOpenRouterFreeModels(response)
          if (parsed.textModels.isNotEmpty() || parsed.visionModels.isNotEmpty()) {
            prefs.edit()
              .putString(PREF_OR_VISION_MODELS, parsed.visionModels.joinToString("\n"))
              .putString(PREF_OR_TEXT_MODELS, parsed.textModels.joinToString("\n"))
              .putLong(PREF_OR_MODELS_TS, System.currentTimeMillis())
              .apply()
            DiagnosticLogger.logEvent(
              app,
              "ai_api",
              "openrouter_catalog_refreshed vision=${parsed.visionModels.size} text=${parsed.textModels.size}",
            )
          }
        },
        {
          openRouterRefreshInFlight.set(false)
        },
      )
    request.retryPolicy =
      DefaultRetryPolicy(OPENROUTER_CATALOG_TIMEOUT_MS, 0, DefaultRetryPolicy.DEFAULT_BACKOFF_MULT)
    queue(app).add(request)
  }

  /** Returns the ranked list of Gemini models to try for [task], putting non-cooldown models first. */
  @JvmStatic
  fun geminiModelsForTask(
    prefs: SharedPreferences,
    task: LocalModelTask,
    requestedModel: String?,
  ): List<String> {
    val cached =
      prefs.getString(PREF_GEMINI_MODELS, "")
        ?.split('\n')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        .orEmpty()
    val fallback =
      if (task == LocalModelTask.IMAGE_DESCRIPTION) builtinHeavyGeminiModels
      else builtinLightGeminiModels
    val pool =
      buildList {
        addAll(cached)
        addAll(fallback)
        if (!requestedModel.isNullOrBlank() && requestedModel != "unknown") {
          add(requestedModel.trim())
        }
      }.distinct()
    val ranked = rankGeminiModels(pool, preferLite = task != LocalModelTask.IMAGE_DESCRIPTION)
    return orderByCooldown("gemini", ranked).take(8)
  }

  /** Returns the ranked list of OpenRouter free models to try for [task]. */
  @JvmStatic
  fun openRouterModelsForTask(
    prefs: SharedPreferences,
    task: LocalModelTask,
    hasImage: Boolean,
  ): List<String> {
    val needVision = hasImage || task == LocalModelTask.IMAGE_DESCRIPTION
    val prefKey = if (needVision) PREF_OR_VISION_MODELS else PREF_OR_TEXT_MODELS
    val cached =
      prefs.getString(prefKey, "")
        ?.split('\n')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        .orEmpty()
    val builtin = if (needVision) builtinOpenRouterVisionModels else builtinOpenRouterTextModels
    val merged =
      buildList {
        addAll(cached)
        addAll(builtin)
        add(OpenRouterTranslationModel.AUTO_MODEL_ID)
      }.distinct()
    return orderByCooldown("openrouter", merged).take(6)
  }

  /** Records a transient failure cooldown for [model] under [provider]. */
  @JvmStatic
  fun markFailed(provider: String, model: String, failure: GeminiFailure) {
    val durationMs =
      when (failure.kind) {
        GeminiFailure.Kind.QUOTA -> COOLDOWN_QUOTA_MS
        GeminiFailure.Kind.TIMEOUT,
        GeminiFailure.Kind.BUSY -> COOLDOWN_TIMEOUT_OR_BUSY_MS
        GeminiFailure.Kind.OTHER ->
          if (failure.statusCode == 404 || failure.statusCode == 410) COOLDOWN_NOT_FOUND_MS else 0L
        else -> 0L
      }
    if (durationMs <= 0L) return
    cooldownUntilMs["$provider:$model"] = SystemClock.elapsedRealtime() + durationMs
  }

  /** Whether a Gemini/OpenRouter failure warrants trying the next model in the same provider. */
  @JvmStatic
  fun shouldTryNextModel(failure: GeminiFailure): Boolean =
    when (failure.kind) {
      GeminiFailure.Kind.QUOTA,
      GeminiFailure.Kind.BUSY,
      GeminiFailure.Kind.TIMEOUT -> true
      GeminiFailure.Kind.OTHER -> failure.statusCode == 404 || failure.statusCode == 410
      GeminiFailure.Kind.API_KEY,
      GeminiFailure.Kind.NO_CONNECTION,
      GeminiFailure.Kind.ON_DEVICE -> false
    }

  internal fun rankGeminiModels(models: List<String>, preferLite: Boolean): List<String> {
    val eligible =
      models
        .map { it.removePrefix("models/").trim() }
        .filter { name ->
          val lower = name.lowercase()
          val isGemini = lower.startsWith("gemini-")
          val isGemma = preferLite && lower.startsWith("gemma-")
          val legacyGemini =
            lower.startsWith("gemini-1.0") ||
              lower.startsWith("gemini-1.5") ||
              lower.startsWith("gemini-2.0")
          (isGemini || isGemma) &&
            !legacyGemini &&
            excludedGeminiKeywords.none { bad -> lower.contains(bad) }
        }
        .distinct()
    return eligible.sortedWith(
      Comparator { a, b ->
        val scoreA = geminiScore(a, preferLite)
        val scoreB = geminiScore(b, preferLite)
        scoreB.compareTo(scoreA)
      }
    )
  }

  private fun geminiScore(name: String, preferLite: Boolean): Long {
    val lower = name.lowercase()
    val isLite = lower.contains("flash-lite") || lower.contains("lite")
    val isFlash = lower.contains("flash") && !isLite
    val isPro = lower.contains("pro")
    val tierScore =
      when {
        preferLite && isLite -> 400L
        preferLite && isFlash -> 300L
        !preferLite && isFlash -> 400L
        !preferLite && isLite -> 300L
        isPro -> 200L
        else -> 100L
      }
    val version = parseVersionScore(lower)
    val stabilityBonus =
      when {
        lower.contains("exp") -> -5L
        lower.contains("preview") -> -2L
        else -> 0L
      }
    return tierScore * 100_000L + version * 100L + stabilityBonus
  }

  private fun parseVersionScore(name: String): Long {
    val match = Regex("""gemini-(\d+)(?:\.(\d+))?""").find(name) ?: return 0L
    val major = match.groupValues[1].toLongOrNull() ?: 0L
    val minor = match.groupValues.getOrNull(2)?.toLongOrNull() ?: 0L
    return major * 100L + minor
  }

  private fun orderByCooldown(provider: String, candidates: List<String>): List<String> {
    if (candidates.isEmpty()) return emptyList()
    val now = SystemClock.elapsedRealtime()
    val ready = candidates.filter { (cooldownUntilMs["$provider:$it"] ?: 0L) <= now }
    if (ready.isNotEmpty()) return ready
    // All candidates are in cooldown: try the one whose cooldown expires soonest.
    return candidates.sortedBy { cooldownUntilMs["$provider:$it"] ?: 0L }
  }

  internal data class OpenRouterFreeCatalog(
    val visionModels: List<String>,
    val textModels: List<String>,
  )

  internal fun parseOpenRouterFreeModels(response: JSONObject): OpenRouterFreeCatalog {
    val data = response.optJSONArray("data") ?: JSONArray()
    val vision = mutableListOf<Pair<String, Int>>()
    val text = mutableListOf<Pair<String, Int>>()
    for (i in 0 until data.length()) {
      val item = data.optJSONObject(i) ?: continue
      val id = item.optString("id").trim()
      if (id.isEmpty() || id == OpenRouterTranslationModel.AUTO_MODEL_ID) continue
      val pricing = item.optJSONObject("pricing")
      val promptFree = isZeroPrice(pricing?.optString("prompt"))
      val completionFree = isZeroPrice(pricing?.optString("completion"))
      if (!id.endsWith(":free") && !(promptFree && completionFree)) continue

      val arch = item.optJSONObject("architecture")
      val modality = arch?.optString("modality")?.lowercase().orEmpty()
      val inputModalities = arch?.optJSONArray("input_modalities")
      val hasImageInput =
        modality.contains("image") ||
          (inputModalities != null &&
            (0 until inputModalities.length()).any {
              inputModalities.optString(it).equals("image", ignoreCase = true)
            })
      val score = openRouterScore(id)
      text.add(id to score)
      if (hasImageInput) {
        vision.add(id to score)
      }
    }
    return OpenRouterFreeCatalog(
      visionModels = vision.sortedByDescending { it.second }.map { it.first }.take(6),
      textModels = text.sortedByDescending { it.second }.map { it.first }.take(6),
    )
  }

  private fun isZeroPrice(value: String?): Boolean {
    if (value.isNullOrBlank()) return false
    val num = value.trim().toDoubleOrNull() ?: return false
    return num == 0.0
  }

  private fun openRouterScore(id: String): Int {
    val lower = id.lowercase()
    var score = 0
    if (lower.startsWith("google/gemma-4")) score += 50
    else if (lower.startsWith("google/gemma-3")) score += 45
    else if (lower.startsWith("qwen/")) score += 40
    else if (lower.startsWith("meta-llama/")) score += 35
    else if (lower.startsWith("nvidia/")) score += 30
    else if (lower.startsWith("mistralai/")) score += 25
    if (lower.contains("27b") || lower.contains("31b") || lower.contains("26b")) score += 10
    if (lower.contains("70b") || lower.contains("32b")) score += 8
    return score
  }
}
