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

package com.google.android.accessibility.talkback.imagecaption

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger
import com.google.android.accessibility.utils.SharedPreferencesUtils
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages background download and 7-day periodic updates for the lightweight on-device icon
 * recognition TFLite model.
 */
object IconModelDownloadManager {
  const val PREF_ICON_RECOGNITION_MODE = "pref_icon_recognition_mode"
  const val MODE_AUTO_LIGHTWEIGHT_FIRST = "auto_lightweight_first"
  const val MODE_LIGHTWEIGHT_ONLY = "lightweight_only"
  const val MODE_AI_ONLY = "ai_only"

  private const val PREF_LAST_CHECK_MS = "pref_lightweight_icon_model_last_check_ms"
  private const val PREF_MODEL_ETAG = "pref_lightweight_icon_model_etag"
  const val PREF_LIGHTWEIGHT_ICON_ENABLED = "pref_lightweight_icon_model_enabled"
  private const val UPDATE_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000
  private const val CONNECT_TIMEOUT_MS = 10_000
  private const val READ_TIMEOUT_MS = 30_000

  private const val MODEL_DIR = "icon_models"
  private const val MODEL_FILE_NAME = "icons-50.tflite"

  // Primary and fallback mirrors for the lightweight UI icon classifier (~13 MB).
  private val MODEL_URLS =
    listOf(
      "https://github.com/thaoduocsachxuantung-spec/vietalk-web/releases/download/dev/icons-50.tflite",
      "https://raw.githubusercontent.com/margaretmz/icon-classifier/master/android-code/app/src/main/ml/icons-50.tflite",
    )

  private val executor = Executors.newSingleThreadExecutor()
  private val inFlight = AtomicBoolean(false)

  @JvmStatic
  fun getMode(context: Context): String {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    return prefs.getString(PREF_ICON_RECOGNITION_MODE, MODE_AUTO_LIGHTWEIGHT_FIRST)
      ?: MODE_AUTO_LIGHTWEIGHT_FIRST
  }

  @JvmStatic
  fun isLightweightEnabled(context: Context): Boolean {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    if (!prefs.getBoolean(PREF_LIGHTWEIGHT_ICON_ENABLED, true)) {
      return false
    }
    val mode = getMode(context)
    return mode == MODE_AUTO_LIGHTWEIGHT_FIRST || mode == MODE_LIGHTWEIGHT_ONLY
  }

  @JvmStatic
  fun isModelToggleEnabled(context: Context): Boolean {
    return SharedPreferencesUtils.getSharedPreferences(context)
      .getBoolean(PREF_LIGHTWEIGHT_ICON_ENABLED, true)
  }

  @JvmStatic
  fun setModelToggleEnabled(context: Context, enabled: Boolean) {
    SharedPreferencesUtils.getSharedPreferences(context)
      .edit()
      .putBoolean(PREF_LIGHTWEIGHT_ICON_ENABLED, enabled)
      .apply()
  }

  @JvmStatic
  fun deleteModel(context: Context) {
    val file = getModelFile(context)
    if (file.exists()) {
      file.delete()
    }
    SharedPreferencesUtils.getSharedPreferences(context)
      .edit()
      .remove(PREF_LAST_CHECK_MS)
      .remove(PREF_MODEL_ETAG)
      .apply()
  }

  @JvmStatic
  fun isAiFallbackAllowed(context: Context): Boolean {
    val mode = getMode(context)
    return mode == MODE_AUTO_LIGHTWEIGHT_FIRST || mode == MODE_AI_ONLY
  }

  @JvmStatic
  fun getModelFile(context: Context): File {
    val dir = File(context.filesDir, MODEL_DIR)
    return File(dir, MODEL_FILE_NAME)
  }

  @JvmStatic
  fun isModelReady(context: Context): Boolean {
    val file = getModelFile(context)
    return file.exists() && file.length() > 100_000L
  }

  @JvmStatic
  fun isDownloading(): Boolean = inFlight.get()

  /** Triggers background download if missing, or checks for updates every 7 days. */
  @JvmStatic
  @JvmOverloads
  fun ensureModelOrCheckUpdate(
    context: Context,
    forceCheck: Boolean = false,
    onStateChanged: (() -> Unit)? = null,
  ) {
    if (!isLightweightEnabled(context) && !forceCheck) return
    val appContext = context.applicationContext
    val prefs = SharedPreferencesUtils.getSharedPreferences(appContext)
    val now = System.currentTimeMillis()
    val hasModel = isModelReady(appContext)
    val lastCheck = prefs.getLong(PREF_LAST_CHECK_MS, 0L)

    if (!forceCheck && hasModel && now - lastCheck < UPDATE_INTERVAL_MS) {
      return
    }
    if (!isNetworkAvailable(appContext)) {
      return
    }
    if (!inFlight.compareAndSet(false, true)) {
      return
    }

    onStateChanged?.invoke()
    executor.execute {
      try {
        downloadOrUpdateLocked(appContext, forceCheck, hasModel)
      } finally {
        inFlight.set(false)
        onStateChanged?.invoke()
      }
    }
  }

  private fun downloadOrUpdateLocked(context: Context, forceCheck: Boolean, hasModel: Boolean) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val savedEtag = prefs.getString(PREF_MODEL_ETAG, null)
    val targetFile = getModelFile(context)
    targetFile.parentFile?.mkdirs()

    for (urlStr in MODEL_URLS) {
      var conn: HttpURLConnection? = null
      try {
        if (hasModel) {
          val headConn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "HEAD"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
          }
          val code = headConn.responseCode
          val remoteEtag = headConn.getHeaderField("ETag") ?: headConn.getHeaderField("Last-Modified")
          val remoteLen = headConn.contentLengthLong
          headConn.disconnect()
          if (code in 200..299) {
            prefs.edit().putLong(PREF_LAST_CHECK_MS, System.currentTimeMillis()).apply()
            val unchanged =
              !forceCheck &&
                ((remoteEtag != null && remoteEtag == savedEtag) ||
                  (remoteLen > 0 && remoteLen == targetFile.length()))
            if (unchanged) {
              return
            }
          } else {
            continue
          }
        }

        conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
          requestMethod = "GET"
          connectTimeout = CONNECT_TIMEOUT_MS
          readTimeout = READ_TIMEOUT_MS
        }
        if (conn.responseCode !in 200..299) {
          continue
        }
        val remoteEtag = conn.getHeaderField("ETag") ?: conn.getHeaderField("Last-Modified")
        val tmpFile = File(targetFile.parentFile, "$MODEL_FILE_NAME.tmp")
        conn.inputStream.use { input ->
          FileOutputStream(tmpFile).use { output ->
            val buf = ByteArray(16 * 1024)
            while (true) {
              val read = input.read(buf)
              if (read <= 0) break
              output.write(buf, 0, read)
            }
          }
        }
        if (tmpFile.length() > 100_000L) {
          if (targetFile.exists()) targetFile.delete()
          if (tmpFile.renameTo(targetFile)) {
            prefs
              .edit()
              .putLong(PREF_LAST_CHECK_MS, System.currentTimeMillis())
              .putString(PREF_MODEL_ETAG, remoteEtag ?: targetFile.length().toString())
              .apply()
            DiagnosticLogger.logEvent(
              context,
              "icon_model",
              "downloaded bytes=${targetFile.length()} url=$urlStr",
            )
            return
          }
        }
        tmpFile.delete()
      } catch (e: Exception) {
        DiagnosticLogger.logWarning(
          context,
          "icon_model",
          "download_failed url=$urlStr msg=${e.message}",
        )
      } finally {
        conn?.disconnect()
      }
    }
  }

  private fun isNetworkAvailable(context: Context): Boolean {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
    val network = cm.activeNetwork ?: return false
    val caps = cm.getNetworkCapabilities(network) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
  }
}
