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
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.text.SpannableString
import android.text.Spanned
import android.text.style.LocaleSpan
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.utils.BackgroundActivityLauncher
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import com.google.android.accessibility.utils.SharedPreferencesUtils
import com.google.android.accessibility.utils.material.A11yAlertDialogWrapper
import java.util.Locale

/**
 * Checks on service startup and first launch:
 * 1. Warns in Vietnamese voice + dialog if another spoken screen reader is enabled at the same
 *    time (to prevent conflicts).
 * 2. On first run, shows a single streamlined Vietnamese setup dialog introducing VoicebackVN,
 *    allowing voice/TTS selection, speech rate selection (default 270%), and quick access to
 *    enable the service + accessibility shortcuts (Volume keys / Accessibility button).
 */
object StartupSetupChecker {
  private const val PREF_SETUP_SHOWN = "pref_vietalk_startup_setup_shown"
  private const val DEFAULT_RATE_PERCENT = 270
  private const val MIN_RATE_PERCENT = 50
  private const val STARTUP_DELAY_MS = 1500L
  private val handler = Handler(Looper.getMainLooper())
  @Volatile private var shownInProcess = false

  @JvmStatic
  fun checkOnStartup(context: Context, pipeline: Pipeline.FeedbackReturner?) {
    handler.postDelayed(
      {
        if (warnIfOtherScreenReaderActive(context, pipeline)) {
          return@postDelayed
        }
        showFirstRunSetupIfNeeded(context, pipeline, asOverlay = true)
      },
      STARTUP_DELAY_MS,
    )
  }

  @JvmStatic
  fun showFirstRunSetupFromActivity(activity: Activity) {
    if (activity.isFinishing || activity.isDestroyed) return
    showFirstRunSetupIfNeeded(activity, pipeline = null, asOverlay = false)
  }

  private fun warnIfOtherScreenReaderActive(
    context: Context,
    pipeline: Pipeline.FeedbackReturner?,
  ): Boolean {
    val others = ConflictReaderFinder.findOtherScreenReaders(context)
    if (others.isEmpty()) return false

    val warning = ConflictReaderFinder.buildGuidanceMessage(context, others)
    if (pipeline != null) {
      val spoken =
        SpannableString(warning).apply {
          setSpan(
            LocaleSpan(Locale.forLanguageTag("vi")),
            0,
            length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
          )
        }
      pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.requestedSpeech(spoken))
    }

    val pad = (16 * context.resources.displayMetrics.density).toInt()
    val container =
      LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad / 2, pad, pad / 2)
      }
    container.addView(
      TextView(context).apply {
        text = warning
        textSize = 15f
        setPadding(0, 0, 0, pad)
      }
    )

    val dialog =
      A11yAlertDialogWrapper.materialDialogBuilder(context)
        .setTitle(R.string.startup_conflict_title)
        .setView(ScrollView(context).apply { addView(container) })
        .create()

    fun addActionButton(label: String, action: () -> Unit) {
      container.addView(
        Button(context).apply {
          text = label
          isAllCaps = false
          setOnClickListener {
            dialog.dismiss()
            action()
          }
        },
        LinearLayout.LayoutParams(
          LinearLayout.LayoutParams.MATCH_PARENT,
          LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = pad / 3 },
      )
    }

    addActionButton(context.getString(R.string.conflict_action_disable_vietalk)) {
      ScreenReaderConflictHelper.turnOffVieTalk(context)
    }
    addActionButton(ConflictReaderFinder.formatDisableOtherButton(context, others)) {
      ScreenReaderConflictHelper.turnOffOtherReaders(context, others, pipeline)
    }
    addActionButton(context.getString(R.string.conflict_action_open_settings)) {
      openAccessibilitySettings(context, newTask = true)
    }
    addActionButton(context.getString(android.R.string.ok)) {}
    dialog.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
    runCatching { dialog.show() }
    return true
  }

  private fun showFirstRunSetupIfNeeded(
    context: Context,
    pipeline: Pipeline.FeedbackReturner?,
    asOverlay: Boolean,
  ) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    // Keep the first-run marker separate from the main settings file. This prevents unrelated
    // settings migrations or resets from making the welcome dialog appear again.
    val setupPrefs = SharedPreferencesUtils.getSharedPreferences(context, "vietalk_startup_state")
    val alreadyShown =
      setupPrefs.getBoolean(PREF_SETUP_SHOWN, false) || prefs.getBoolean(PREF_SETUP_SHOWN, false)
    if (shownInProcess || alreadyShown) {
      if (alreadyShown && !setupPrefs.getBoolean(PREF_SETUP_SHOWN, false)) {
        setupPrefs.edit().putBoolean(PREF_SETUP_SHOWN, true).commit()
      }
      return
    }
    shownInProcess = true
    val pad = (16 * context.resources.displayMetrics.density).toInt()
    val container =
      LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad / 2, pad, pad / 2)
      }

    val introText = context.getString(R.string.startup_setup_message)
    container.addView(
      TextView(context).apply {
        text = introText
        textSize = 15f
      }
    )

    // Speech rate selector (default 270%)
    val initialPercent =
      prefs.getInt(context.getString(R.string.pref_speech_rate_seekbar_key_int), DEFAULT_RATE_PERCENT)
        .coerceIn(MIN_RATE_PERCENT, 400)
    var selectedPercent = initialPercent

    val rateLabel =
      TextView(context).apply {
        text = context.getString(R.string.startup_speech_rate_label, selectedPercent)
        setPadding(0, pad, 0, pad / 4)
        textSize = 15f
      }
    container.addView(rateLabel)

    val rateSeekBar =
      SeekBar(context).apply {
        max = 400 - MIN_RATE_PERCENT
        progress = selectedPercent - MIN_RATE_PERCENT
      }
    container.addView(rateSeekBar)

    // Voice / TTS engine selector
    container.addView(
      TextView(context).apply {
        text = context.getString(R.string.startup_voice_label)
        setPadding(0, pad, 0, pad / 4)
        textSize = 15f
      }
    )

    val voiceSpinner = Spinner(context)
    container.addView(voiceSpinner)
    val voiceChoices = mutableListOf<Voice>()
    var tts: TextToSpeech? = null
    var ttsReady = false

    val speakSample: (String) -> Unit = { sampleText ->
      // Use this dialog's TTS instance for previews so the selected voice is actually heard.
      // The service pipeline does not accept a temporary voice override from this selector.
      if (ttsReady) {
        tts?.setSpeechRate(selectedPercent / 100f)
        tts?.speak(sampleText, TextToSpeech.QUEUE_FLUSH, null, "startup_sample")
      } else if (pipeline != null) {
        val spoken =
          SpannableString(sampleText).apply {
            setSpan(
              LocaleSpan(Locale.forLanguageTag("vi")),
              0,
              length,
              Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
          }
        pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.requestedSpeech(spoken))
      }
    }

    tts =
      TextToSpeech(context.applicationContext) { status ->
        if (status == TextToSpeech.SUCCESS) {
          ttsReady = true
          val viLocale = Locale.forLanguageTag("vi-VN")
          tts?.language = viLocale
          tts?.setSpeechRate(selectedPercent / 100f)

          val availableVoices =
            runCatching {
                tts?.voices
                  ?.filter { v ->
                    !v.isNetworkConnectionRequired &&
                      (v.locale.language.equals("vi", ignoreCase = true) ||
                        v.locale == Locale.getDefault())
                  }
                  ?.sortedBy { it.name }
                  .orEmpty()
              }
              .getOrDefault(emptyList())

          handler.post {
            voiceChoices.clear()
            voiceChoices.addAll(availableVoices)
            val labels =
              if (voiceChoices.isNotEmpty()) {
                voiceChoices.mapIndexed { idx, v ->
                  val lang = v.locale.displayName
                  "${idx + 1}. ${v.name} ($lang)"
                }
              } else {
                listOf(context.getString(R.string.startup_voice_default))
              }
            voiceSpinner.adapter =
              ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, labels)
            if (pipeline == null) {
              speakSample(introText)
            }
          }
        }
      }

    voiceSpinner.onItemSelectedListener =
      object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(
          parent: AdapterView<*>?,
          view: View?,
          position: Int,
          id: Long,
        ) {
          val voice = voiceChoices.getOrNull(position) ?: return
          tts?.voice = voice
        }

        override fun onNothingSelected(parent: AdapterView<*>?) {}
      }

    rateSeekBar.setOnSeekBarChangeListener(
      object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
          selectedPercent = MIN_RATE_PERCENT + progress
          rateLabel.text = context.getString(R.string.startup_speech_rate_label, selectedPercent)
          saveSpeechRate(context, selectedPercent)
        }

        override fun onStartTrackingTouch(seekBar: SeekBar?) {}

        override fun onStopTrackingTouch(seekBar: SeekBar?) {
          speakSample(context.getString(R.string.startup_speech_rate_sample, selectedPercent))
        }
      }
    )

    val buttonRow =
      LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, pad / 2, 0, 0)
      }
    buttonRow.addView(
      Button(context).apply {
        text = context.getString(R.string.startup_test_voice)
        setOnClickListener {
          speakSample(context.getString(R.string.startup_speech_rate_sample, selectedPercent))
        }
      }
    )
    buttonRow.addView(
      Button(context).apply {
        text = context.getString(R.string.startup_open_tts_settings)
        setOnClickListener { openTtsSettings(context, newTask = asOverlay) }
      }
    )
    container.addView(buttonRow)

    // Shortcut & battery guidance
    container.addView(
      TextView(context).apply {
        text = context.getString(R.string.startup_shortcut_hint)
        setPadding(0, pad, 0, pad / 4)
        textSize = 14f
      }
    )

    if (BackgroundActivityLauncher.isXiaomiDevice()) {
      container.addView(
        TextView(context).apply {
          text = context.getString(R.string.startup_xiaomi_popup_hint)
          setPadding(0, pad / 2, 0, pad / 4)
          textSize = 14f
        }
      )
      container.addView(
        Button(context).apply {
          text = context.getString(R.string.startup_open_xiaomi_other_perms)
          setOnClickListener {
            BackgroundActivityLauncher.openXiaomiOtherPermissions(context, newTask = asOverlay)
          }
        }
      )
    }

    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    val ignoringBattery = pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true

    val scrollView = ScrollView(context).apply { addView(container) }

    if (pipeline != null) {
      speakSample(introText)
    }

    val builder =
      A11yAlertDialogWrapper.materialDialogBuilder(context)
        .setTitle(R.string.startup_setup_title)
        .setView(scrollView)
        .setPositiveButton(R.string.startup_setup_done) { _, _ ->
          saveSpeechRate(context, selectedPercent)
        }
        .setNeutralButton(R.string.startup_open_accessibility) { _, _ ->
          saveSpeechRate(context, selectedPercent)
          openAccessibilitySettings(context, newTask = asOverlay)
        }

    if (!ignoringBattery) {
      builder.setNegativeButton(R.string.startup_disable_battery_opt) { _, _ ->
        saveSpeechRate(context, selectedPercent)
        openBatteryOptimization(context, newTask = asOverlay)
      }
    }

    val dialog = builder.create()
    dialog.setOnDismissListener {
      tts?.stop()
      tts?.shutdown()
    }
    if (asOverlay) {
      dialog.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
    }
    val shown = runCatching {
      dialog.show()
      dialog.isShowing
    }.getOrDefault(false)

    if (shown) {
      // Mark the setup as completed only after Android confirms that the dialog is visible.
      // This avoids permanently suppressing setup if an overlay/activity window cannot be shown.
      val savedInDedicatedStore =
        setupPrefs.edit().putBoolean(PREF_SETUP_SHOWN, true).commit()
      // Retain the legacy marker for compatibility with existing installs.
      val savedInLegacyStore =
        prefs.edit().putBoolean(PREF_SETUP_SHOWN, true).commit()
      if (!savedInDedicatedStore && !savedInLegacyStore) {
        shownInProcess = false
      }
    } else {
      shownInProcess = false
    }
  }

  private fun saveSpeechRate(context: Context, percent: Int) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val floatStr = String.format(Locale.US, "%.2f", percent / 100f)
    prefs
      .edit()
      .putInt(context.getString(R.string.pref_speech_rate_seekbar_key_int), percent)
      .putString(context.getString(R.string.pref_speech_rate_key), floatStr)
      .commit()
  }

  private fun openTtsSettings(context: Context, newTask: Boolean) {
    val intent =
      Intent("com.android.settings.TTS_SETTINGS").apply {
        if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    runCatching { context.startActivity(intent) }
  }

  private fun openBatteryOptimization(context: Context, newTask: Boolean) {
    val direct =
      Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
        data = Uri.parse("package:" + context.packageName)
        if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    runCatching { context.startActivity(direct) }
      .onFailure {
        val fallback =
          Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          }
        runCatching { context.startActivity(fallback) }
      }
  }

  private fun openAccessibilitySettings(context: Context, newTask: Boolean) {
    val intent =
      Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
        if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    runCatching { context.startActivity(intent) }
  }
}
