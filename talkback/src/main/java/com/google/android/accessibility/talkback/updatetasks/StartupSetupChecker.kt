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

package com.google.android.accessibility.talkback.updatetasks

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.style.LocaleSpan
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import com.google.android.accessibility.utils.SharedPreferencesUtils
import com.google.android.accessibility.utils.material.A11yAlertDialogWrapper
import java.util.Locale

/**
 * Checks on service startup:
 * 1. Warns in Vietnamese voice + dialog if another spoken screen reader is enabled at the same
 *    time (to prevent conflicts).
 * 2. On first run (or if battery optimization is still restricting Vietalk), shows a Vietnamese
 *    setup checklist dialog with direct buttons to disable battery optimization and open
 *    Accessibility settings.
 */
object StartupSetupChecker {
  private const val PREF_SETUP_SHOWN = "pref_vietalk_startup_setup_shown"
  private const val STARTUP_DELAY_MS = 1500L
  private val handler = Handler(Looper.getMainLooper())

  @JvmStatic
  fun checkOnStartup(context: Context, pipeline: Pipeline.FeedbackReturner?) {
    handler.postDelayed(
      {
        if (warnIfOtherScreenReaderActive(context, pipeline)) {
          return@postDelayed
        }
        showFirstRunSetupIfNeeded(context, pipeline)
      },
      STARTUP_DELAY_MS,
    )
  }

  private fun warnIfOtherScreenReaderActive(
    context: Context,
    pipeline: Pipeline.FeedbackReturner?,
  ): Boolean {
    val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
      ?: return false
    val active = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN)
    val others =
      active.filter { info ->
        val pkg = info.resolveInfo?.serviceInfo?.packageName
        pkg != null && pkg != context.packageName
      }
    if (others.isEmpty()) return false

    val otherNames =
      others.mapNotNull { it.resolveInfo?.loadLabel(context.packageManager)?.toString() }
        .distinct()
        .joinToString(", ")
        .ifEmpty { context.getString(R.string.startup_other_screen_reader_fallback) }

    val warning = context.getString(R.string.startup_conflict_warning, otherNames)
    if (pipeline != null) {
      val spoken =
        SpannableString(warning).apply {
          setSpan(LocaleSpan(Locale.forLanguageTag("vi")), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
      pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.requestedSpeech(spoken))
    }

    val dialog =
      A11yAlertDialogWrapper.materialDialogBuilder(context)
        .setTitle(R.string.startup_conflict_title)
        .setMessage(warning)
        .setPositiveButton(R.string.startup_open_accessibility) { _, _ ->
          openAccessibilitySettings(context)
        }
        .setNegativeButton(android.R.string.ok, null)
        .create()
    dialog.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
    dialog.show()
    return true
  }

  private fun showFirstRunSetupIfNeeded(
    context: Context,
    pipeline: Pipeline.FeedbackReturner?,
  ) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    val ignoringBattery = pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
    if (ignoringBattery && prefs.getBoolean(PREF_SETUP_SHOWN, false)) {
      return
    }
    if (prefs.getBoolean(PREF_SETUP_SHOWN, false)) {
      return
    }
    prefs.edit().putBoolean(PREF_SETUP_SHOWN, true).apply()

    val setupMessage = context.getString(R.string.startup_setup_message)
    if (pipeline != null) {
      val spoken =
        SpannableString(setupMessage).apply {
          setSpan(LocaleSpan(Locale.forLanguageTag("vi")), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
      pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.requestedSpeech(spoken))
    }

    val dialog =
      A11yAlertDialogWrapper.materialDialogBuilder(context)
        .setTitle(R.string.startup_setup_title)
        .setMessage(setupMessage)
        .setPositiveButton(R.string.startup_disable_battery_opt) { _, _ ->
          openBatteryOptimization(context)
        }
        .setNeutralButton(R.string.startup_open_accessibility) { _, _ ->
          openAccessibilitySettings(context)
        }
        .setNegativeButton(R.string.startup_setup_done, null)
        .create()
    dialog.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
    dialog.show()
  }

  private fun openBatteryOptimization(context: Context) {
    val direct =
      Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
        data = Uri.parse("package:" + context.packageName)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    runCatching { context.startActivity(direct) }
      .onFailure {
        val fallback =
          Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          }
        runCatching { context.startActivity(fallback) }
      }
  }

  private fun openAccessibilitySettings(context: Context) {
    val intent =
      Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    runCatching { context.startActivity(intent) }
  }
}
