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

package com.google.android.accessibility.talkback.update

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.LocaleSpan
import android.view.WindowManager
import com.android.volley.DefaultRetryPolicy
import com.android.volley.Request
import com.android.volley.toolbox.StringRequest
import com.android.volley.toolbox.Volley
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.utils.NotificationUtils
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import com.google.android.accessibility.utils.SharedPreferencesUtils
import com.google.android.accessibility.utils.material.A11yAlertDialogWrapper
import java.util.Locale
import org.json.JSONObject

/**
 * Periodically checks the public `notice.json` file on `vietalk-web` for developer announcements
 * without requiring Firebase or Google Play Services.
 */
object NoticeChecker {
  private const val NOTICE_URL = "https://thaoduocsachxuantung-spec.github.io/vietalk-web/notice.json"
  private const val PREF_LAST_CHECK_MS = "pref_vietalk_notice_last_check_ms"
  private const val PREF_LAST_SEEN_ID = "pref_vietalk_notice_last_seen_id"
  private const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
  private const val INITIAL_DELAY_MS = 4000L
  private const val NOTICE_NOTIFICATION_ID = 9901

  private val mainHandler = Handler(Looper.getMainLooper())

  @JvmStatic
  fun checkIfDue(context: Context, pipeline: Pipeline.FeedbackReturner?) {
    val appContext = context.applicationContext
    val prefs = SharedPreferencesUtils.getSharedPreferences(appContext)
    val now = System.currentTimeMillis()
    val lastCheck = prefs.getLong(PREF_LAST_CHECK_MS, 0L)
    if (now - lastCheck < CHECK_INTERVAL_MS) {
      return
    }
    prefs.edit().putLong(PREF_LAST_CHECK_MS, now).apply()

    mainHandler.postDelayed(
      { fetchNotice(context, appContext, pipeline) },
      INITIAL_DELAY_MS,
    )
  }

  private fun fetchNotice(
    uiContext: Context,
    appContext: Context,
    pipeline: Pipeline.FeedbackReturner?,
  ) {
    val queue = Volley.newRequestQueue(appContext)
    val request =
      StringRequest(
        Request.Method.GET,
        NOTICE_URL,
        { raw ->
          runCatching {
            val json = JSONObject(raw)
            val active = json.optBoolean("active", false)
            val id = json.optString("id", "").trim()
            val title = json.optString("title", "").trim()
            val message = json.optString("message", "").trim()
            val url = json.optString("url", "").trim()
            val action = json.optString("action", "").trim().lowercase(Locale.US)
            if (!active || id.isEmpty() || (title.isEmpty() && message.isEmpty())) {
              return@runCatching
            }
            val prefs = SharedPreferencesUtils.getSharedPreferences(appContext)
            val seenId = prefs.getString(PREF_LAST_SEEN_ID, "").orEmpty()
            if (id == seenId) {
              return@runCatching
            }
            prefs.edit().putString(PREF_LAST_SEEN_ID, id).commit()
            showNotice(uiContext, appContext, pipeline, title, message, url, action)
          }
        },
        { /* Ignore network errors silently */ },
      )
    request.setShouldCache(false)
    request.retryPolicy = DefaultRetryPolicy(10_000, 0, DefaultRetryPolicy.DEFAULT_BACKOFF_MULT)
    queue.add(request)
  }

  private fun showNotice(
    uiContext: Context,
    appContext: Context,
    pipeline: Pipeline.FeedbackReturner?,
    title: String,
    message: String,
    url: String,
    action: String,
  ) {
    val displayTitle = title.ifEmpty { appContext.getString(R.string.notice_default_title) }
    val hasHttpUrl = url.startsWith("http://") || url.startsWith("https://")
    val isCheckUpdate = action == "check_update"
    val isInstallAction = action == "install" && hasHttpUrl

    // 1. Post status bar notification
    runCatching {
      val intent =
        when {
          isInstallAction ->
            Intent(appContext, UpdateReceiver::class.java)
              .setAction(UpdateReceiver.ACTION_INSTALL)
              .putExtra(UpdateReceiver.EXTRA_DOWNLOAD_URL, url)
          hasHttpUrl ->
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          else ->
            Intent(Intent.ACTION_MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
      val pending =
        if (isInstallAction) {
          PendingIntent.getBroadcast(
            appContext,
            NOTICE_NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
          )
        } else {
          PendingIntent.getActivity(
            appContext,
            NOTICE_NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
          )
        }
      val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
      nm?.notify(
        NOTICE_NOTIFICATION_ID,
        NotificationUtils.createNotification(
          appContext,
          displayTitle,
          displayTitle,
          message,
          pending,
          /* autoCancel= */ true,
        ),
      )
    }

    // 2. Speak aloud in Vietnamese + show accessible overlay dialog
    mainHandler.post {
      if (pipeline != null) {
        val spokenText = "$displayTitle. $message"
        val spoken =
          SpannableString(spokenText).apply {
            setSpan(
              LocaleSpan(Locale.forLanguageTag("vi")),
              0,
              length,
              Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
          }
        pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.requestedSpeech(spoken))
      }

      runCatching {
        val builder =
          A11yAlertDialogWrapper.materialDialogBuilder(uiContext)
            .setTitle(displayTitle)
            .setMessage(message)
            .setPositiveButton(R.string.notice_dismiss, null)

        when {
          isInstallAction ->
            builder.setNeutralButton(R.string.notice_update_now) { _, _ ->
              Updater.install(appContext, url)
            }
          isCheckUpdate ->
            builder.setNeutralButton(R.string.notice_check_update) { _, _ ->
              Updater.checkFromNotice(appContext)
            }
          hasHttpUrl ->
            builder.setNeutralButton(R.string.notice_open_link) { _, _ ->
              runCatching {
                uiContext.startActivity(
                  Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
              }
            }
        }
        val dialog = builder.create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        dialog.show()
      }
    }
  }
}
