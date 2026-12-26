/*
 * Copyright (C) 2026 VieTalk contributors
 * Licensed under the Apache License, Version 2.0.
 */
package com.google.android.accessibility.talkback.diagnostics

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.google.android.accessibility.talkback.BuildConfig
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight reporter that sends anonymous device stats, feature usage deltas,
 * and redacted diagnostic incidents (crash/error/ANR) from the last 3 days on
 * a strict 3-day cycle. Always enabled by default (no settings switch; ingest-only API, no web dashboard).
 *
 * Uses plain HttpURLConnection (no third-party SDKs) and collects no screen
 * text, typed input, names, emails, or phone numbers.
 */
object StatsReporter {
  private const val REPORT_URL = "https://vietalk-stats-lnae7faaba-el.a.run.app/api/report"
  private const val INGEST_KEY = "DLPhoekU35yzP74Tv4qkf7aC"

  private const val STATE_PREFS = "vietalk_stats_reporter"
  private const val USAGE_PREFS = "vietalk_diagnostic_usage"
  private const val KEY_FALLBACK_ID = "fallback_device_id"
  private const val KEY_LAST_REPORT_MS = "last_report_ms"
  private const val KEY_LAST_ATTEMPT_MS = "last_attempt_ms"
  private const val KEY_LAST_ERROR_TS = "last_error_ts"
  private const val KEY_SENT_USAGE_JSON = "sent_usage_json"

  private const val DAY_MS = 24L * 60L * 60L * 1000L
  private const val WINDOW_DAYS = 3L
  private const val REPORT_INTERVAL_MS = WINDOW_DAYS * DAY_MS
  private const val RETRY_COOLDOWN_MS = 60L * 60L * 1000L
  private const val STARTUP_DELAY_MS = 8_000L
  private const val CONNECT_TIMEOUT_MS = 10_000
  private const val READ_TIMEOUT_MS = 15_000
  private const val MAX_LOG_READ_CHARS = 24_000
  private const val MAX_ANR_READ_CHARS = 12_000
  private const val MAX_FEATURES = 40
  private const val MAX_ERRORS = 10
  private const val MAX_ERROR_DETAIL_CHARS = 3_000

  private val mainHandler = Handler(Looper.getMainLooper())
  private val inFlight = AtomicBoolean(false)

  @JvmStatic
  fun reportIfDue(context: Context) {
    val app = context.applicationContext
    val prefs = statePrefs(app)
    val now = System.currentTimeMillis()
    val lastReport = prefs.getLong(KEY_LAST_REPORT_MS, 0L)
    val lastAttempt = prefs.getLong(KEY_LAST_ATTEMPT_MS, 0L)

    val isFirstSend = lastReport == 0L
    val intervalDue = now - lastReport >= REPORT_INTERVAL_MS
    if (!isFirstSend && !intervalDue) return
    if (now - lastAttempt < RETRY_COOLDOWN_MS) return

    if (!inFlight.compareAndSet(false, true)) return
    prefs.edit().putLong(KEY_LAST_ATTEMPT_MS, now).apply()

    mainHandler.postDelayed(
      {
        Thread(
          {
            try {
              sendReport(app, now)
            } catch (_: Throwable) {
              // Never disturb TalkBack or crash the service on network failures.
            } finally {
              inFlight.set(false)
            }
          },
          "VieTalk-StatsReporter",
        ).apply { isDaemon = true }.start()
      },
      STARTUP_DELAY_MS,
    )
  }

  private fun sendReport(app: Context, nowMs: Long) {
    val prefs = statePrefs(app)
    val windowStartMs = nowMs - REPORT_INTERVAL_MS
    // Only scan errors from the last 3 days and never resend older timestamps.
    val sinceErrorTs = maxOf(prefs.getLong(KEY_LAST_ERROR_TS, 0L), windowStartMs)

    val usageSnapshot = collectUsageDeltaLast3Days(app, prefs, nowMs)
    val errorBundle = collectRecentErrors(app, sinceErrorTs)

    val payload = JSONObject().apply {
      put("device_id", getDeviceId(app, prefs))
      put("device", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
      put("android_version", "${Build.VERSION.RELEASE ?: "unknown"} (API ${Build.VERSION.SDK_INT})")
      put("sdk_int", Build.VERSION.SDK_INT)
      put("app_version", getAppVersionName(app))
      put("build_number", BuildConfig.COMMIT_COUNT)
      put("include_diagnostics", true)
      put("features", usageSnapshot.deltaJson)
      put("errors", errorBundle.errorsJson)
    }

    val conn = (URL(REPORT_URL).openConnection() as HttpURLConnection).apply {
      requestMethod = "POST"
      connectTimeout = CONNECT_TIMEOUT_MS
      readTimeout = READ_TIMEOUT_MS
      doOutput = true
      useCaches = false
      setRequestProperty("Content-Type", "application/json; charset=UTF-8")
      setRequestProperty("X-VieTalk-Key", INGEST_KEY)
      setRequestProperty("User-Agent", "VieTalk/${getAppVersionName(app)}")
    }

    val code = try {
      OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
        writer.write(payload.toString())
      }
      conn.responseCode
    } finally {
      conn.disconnect()
    }

    if (code in 200..299) {
      prefs.edit()
        .putLong(KEY_LAST_REPORT_MS, nowMs)
        .putLong(KEY_LAST_ERROR_TS, maxOf(sinceErrorTs, errorBundle.maxTimestampMs))
        .putString(KEY_SENT_USAGE_JSON, usageSnapshot.newSentJson.toString())
        .apply()
    }
  }

  private fun getDeviceId(app: Context, prefs: android.content.SharedPreferences): String {
    val androidId = runCatching {
      Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
    }.getOrNull()?.trim().orEmpty()
    if (androidId.isNotEmpty() && androidId != "9774d56d682e549c") {
      return sha256Hex("$androidId:${app.packageName}").take(16)
    }
    val existing = prefs.getString(KEY_FALLBACK_ID, "").orEmpty()
    if (existing.isNotEmpty()) return existing
    val generated = sha256Hex(UUID.randomUUID().toString()).take(16)
    prefs.edit().putString(KEY_FALLBACK_ID, generated).apply()
    return generated
  }

  private fun getAppVersionName(app: Context): String =
    runCatching {
      app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "unknown"
    }.getOrDefault("unknown")

  private data class UsageSnapshot(val deltaJson: JSONObject, val newSentJson: JSONObject)

  private fun collectUsageDeltaLast3Days(
    app: Context,
    statePrefs: android.content.SharedPreferences,
    nowMs: Long,
  ): UsageSnapshot {
    val usagePrefs = app.createDeviceProtectedStorageContext()
      .getSharedPreferences(USAGE_PREFS, Context.MODE_PRIVATE)
    val nowDay = nowMs / DAY_MS
    val prevSent = runCatching {
      JSONObject(statePrefs.getString(KEY_SENT_USAGE_JSON, "{}") ?: "{}")
    }.getOrDefault(JSONObject())

    val newSent = JSONObject()
    val deltas = mutableMapOf<String, Int>()
    usagePrefs.all.forEach { (key, value) ->
      val day = key.substringBefore('|').toLongOrNull() ?: return@forEach
      // Strictly keep only the last 3 days (today, -1, -2) to stay lightweight.
      if (nowDay - day !in 0L..(WINDOW_DAYS - 1L)) return@forEach
      val current = (value as? Int) ?: return@forEach
      if (current <= 0) return@forEach
      newSent.put(key, current)
      val sent = prevSent.optInt(key, 0)
      val diff = current - sent
      if (diff > 0) {
        val feature = key.substringAfter('|', "unknown")
        deltas[feature] = (deltas[feature] ?: 0) + diff
      }
    }

    val deltaJson = JSONObject()
    deltas.entries
      .sortedByDescending { it.value }
      .take(MAX_FEATURES)
      .forEach { (k, v) -> deltaJson.put(k, v) }

    return UsageSnapshot(deltaJson, newSent)
  }

  private data class ErrorBundle(val errorsJson: JSONArray, val maxTimestampMs: Long)

  private data class ErrorAgg(
    val kind: String,
    val hash: String,
    val signature: String,
    val detail: String,
    var count: Int,
  )

  private fun collectRecentErrors(app: Context, sinceMs: Long): ErrorBundle {
    val grouped = linkedMapOf<String, ErrorAgg>()
    var maxTs = sinceMs

    fun addItem(kind: String, feature: String, detailRaw: String) {
      val detail = detailRaw.trim().take(MAX_ERROR_DETAIL_CHARS)
      if (detail.isEmpty()) return
      val sig = "$feature: ${detail.lineSequence().firstOrNull().orEmpty().take(160)}".take(240)
      val normalizedHead = detail.lineSequence().take(4).joinToString("\n")
        .replace(Regex("@[0-9a-fA-F]{5,}"), "")
      val hash = sha256Hex("$kind|$sig|$normalizedHead").take(16)
      val existing = grouped[hash]
      if (existing != null) {
        existing.count += 1
      } else {
        grouped[hash] = ErrorAgg(kind, hash, sig, detail, 1)
      }
    }

    listOf("crash.log" to "crash", "error.log" to "error").forEach { (fileName, kind) ->
      val text = runCatching {
        DiagnosticLogger.readLogs(app, fileName, MAX_LOG_READ_CHARS)
      }.getOrDefault("")
      text.lineSequence().forEach { line ->
        val parts = line.split('\t')
        if (parts.size < 11) return@forEach
        val ts = parts[0].toLongOrNull() ?: return@forEach
        if (ts <= sinceMs) return@forEach
        if (ts > maxTs) maxTs = ts
        addItem(kind, parts[8], parts[10])
      }
    }

    // ANR traces use header lines: === ... timestamp=<ms> ... ===
    val anrText = runCatching {
      DiagnosticLogger.readLogs(app, "anr_trace.log", MAX_ANR_READ_CHARS)
    }.getOrDefault("")
    var currentTs = 0L
    val currentBlock = StringBuilder()
    fun flushAnr() {
      if (currentTs > sinceMs && currentBlock.isNotEmpty()) {
        if (currentTs > maxTs) maxTs = currentTs
        addItem("anr", "main_thread_anr", currentBlock.toString())
      }
      currentBlock.clear()
    }
    anrText.lineSequence().forEach { line ->
      if (line.startsWith("===")) {
        flushAnr()
        currentTs = Regex("""timestamp=(\d+)""").find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        if (currentTs > sinceMs) currentBlock.appendLine(line)
      } else if (currentTs > sinceMs && currentBlock.length < MAX_ERROR_DETAIL_CHARS) {
        currentBlock.appendLine(line)
      }
    }
    flushAnr()

    val arr = JSONArray()
    grouped.values
      .sortedByDescending { it.count }
      .take(MAX_ERRORS)
      .forEach { item ->
        arr.put(
          JSONObject().apply {
            put("kind", item.kind)
            put("hash", item.hash)
            put("signature", item.signature)
            put("detail", item.detail)
            put("count", item.count)
          }
        )
      }
    return ErrorBundle(arr, maxTs)
  }

  private fun statePrefs(app: Context) =
    app.createDeviceProtectedStorageContext().getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)

  private fun sha256Hex(input: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    return bytes.joinToString("") { "%02x".format(it) }
  }
}
