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
import android.os.Build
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

    // Concise, step-by-step permissions checklist (ordered so switching off default TalkBack is
    // ALWAYS the last step; restricted settings can be done together with App info / overlay).
    data class ChecklistStep(
      val isDone: () -> Boolean,
      val label: () -> String,
      val open: () -> Unit,
      val button: Button? = null,
    )

    val doneStr = context.getString(R.string.startup_perm_status_done)
    val missingStr = context.getString(R.string.startup_perm_status_missing)
    val manualStr = context.getString(R.string.startup_perm_status_manual)

    val checklistHeader =
      TextView(context).apply {
        textSize = 16f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
      }
    container.addView(checklistHeader)

    val checklistHint =
      TextView(context).apply {
        text = context.getString(R.string.startup_perm_checklist_hint)
        setPadding(0, pad / 6, 0, pad / 2)
        textSize = 14f
      }
    container.addView(checklistHint)

    val steps = mutableListOf<ChecklistStep>()
    val stepButtons = mutableListOf<Pair<Button, ChecklistStep>>()

    fun addStep(isDone: () -> Boolean, label: () -> String, hint: String, open: () -> Unit) {
      val step = ChecklistStep(isDone, label, open)
      steps.add(step)
      val btn =
        Button(context).apply {
          isAllCaps = false
          text = label()
          setOnClickListener { open() }
        }
      container.addView(
        btn,
        LinearLayout.LayoutParams(
          LinearLayout.LayoutParams.MATCH_PARENT,
          LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = pad / 3 },
      )
      container.addView(
        TextView(context).apply {
          text = hint
          textSize = 13f
          setPadding(pad / 3, 2, pad / 3, pad / 6)
        }
      )
      stepButtons.add(btn to step)
    }

    // 1. Overlay
    addStep(
      isDone = { canDrawOverlays(context) },
      label = {
        context.getString(
          R.string.startup_perm_overlay,
          if (canDrawOverlays(context)) doneStr else missingStr,
        )
      },
      hint = context.getString(R.string.startup_perm_overlay_hint),
      open = { openOverlaySettings(context, newTask = asOverlay) },
    )
    // 2. Restricted settings (Android 13+; cleared once Accessibility can be enabled)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      addStep(
        isDone = { isVieTalkAccessibilityEnabled(context) },
        label = {
          context.getString(
            R.string.startup_perm_restricted,
            if (isVieTalkAccessibilityEnabled(context)) doneStr else manualStr,
          )
        },
        hint = context.getString(R.string.startup_perm_restricted_hint),
        open = { openAppInfoSettings(context, newTask = asOverlay) },
      )
    }
    // 3. Unrestricted battery
    addStep(
      isDone = { isIgnoringBatteryOptimizations(context) },
      label = {
        context.getString(
          R.string.startup_perm_battery,
          if (isIgnoringBatteryOptimizations(context)) doneStr else missingStr,
        )
      },
      hint = context.getString(R.string.startup_perm_battery_hint),
      open = { openBatteryOptimization(context, newTask = asOverlay) },
    )
    // 4. Install unknown apps (for self-updates)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      addStep(
        isDone = { canRequestPackageInstalls(context) },
        label = {
          context.getString(
            R.string.startup_perm_install_unknown,
            if (canRequestPackageInstalls(context)) doneStr else missingStr,
          )
        },
        hint = context.getString(R.string.startup_perm_install_unknown_hint),
        open = { openUnknownSourcesSettings(context, newTask = asOverlay) },
      )
    }
    // Optional Xiaomi background popup shortcut
    if (BackgroundActivityLauncher.isXiaomiDevice()) {
      container.addView(
        Button(context).apply {
          text = context.getString(R.string.startup_open_xiaomi_other_perms)
          isAllCaps = false
          setOnClickListener {
            BackgroundActivityLauncher.openXiaomiOtherPermissions(context, newTask = asOverlay)
          }
        },
        LinearLayout.LayoutParams(
          LinearLayout.LayoutParams.MATCH_PARENT,
          LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = pad / 3 },
      )
      container.addView(
        TextView(context).apply {
          text = context.getString(R.string.startup_xiaomi_popup_hint)
          textSize = 13f
          setPadding(pad / 3, 2, pad / 3, pad / 6)
        }
      )
    }
    // Last step: enable VieTalk, configure volume shortcut & turn off default TalkBack
    addStep(
      isDone = { isVieTalkAccessibilityEnabled(context) },
      label = {
        context.getString(
          R.string.startup_perm_accessibility,
          if (isVieTalkAccessibilityEnabled(context)) doneStr else missingStr,
        )
      },
      hint = context.getString(R.string.startup_perm_accessibility_hint),
      open = { openAccessibilitySettings(context, newTask = asOverlay) },
    )

    val allDoneLabel =
      TextView(context).apply {
        text = context.getString(R.string.startup_perm_all_done)
        setPadding(0, pad / 3, 0, pad / 6)
        textSize = 14f
        visibility = View.GONE
      }
    container.addView(allDoneLabel)

    val nextStepBtn =
      Button(context).apply {
        text = context.getString(R.string.startup_perm_next_step)
        isAllCaps = false
        setOnClickListener {
          steps.firstOrNull { !it.isDone() }?.open?.invoke()
        }
      }
    container.addView(
      nextStepBtn,
      LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
      ).apply { topMargin = pad / 3 },
    )

    val utilityRow =
      LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, pad / 4, 0, 0)
      }
    utilityRow.addView(
      Button(context).apply {
        text = context.getString(R.string.startup_open_app_info)
        isAllCaps = false
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        setOnClickListener { openAppInfoSettings(context, newTask = asOverlay) }
      }
    )
    val refreshBtn =
      Button(context).apply {
        text = context.getString(R.string.startup_perm_refresh)
        isAllCaps = false
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
      }
    utilityRow.addView(refreshBtn)
    container.addView(utilityRow)

    // Collapsible Intro & Voice section (keeps initial screen short and uncluttered)
    val introSection =
      LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        setPadding(0, pad / 2, 0, 0)
      }
    val introText = context.getString(R.string.startup_setup_message)
    introSection.addView(
      TextView(context).apply {
        text = introText
        textSize = 14f
      }
    )

    val initialPercent =
      prefs.getInt(context.getString(R.string.pref_speech_rate_seekbar_key_int), DEFAULT_RATE_PERCENT)
        .coerceIn(MIN_RATE_PERCENT, 400)
    var selectedPercent = initialPercent

    val rateLabel =
      TextView(context).apply {
        text = context.getString(R.string.startup_speech_rate_label, selectedPercent)
        setPadding(0, pad / 2, 0, pad / 4)
        textSize = 14f
      }
    introSection.addView(rateLabel)

    val rateSeekBar =
      SeekBar(context).apply {
        max = 400 - MIN_RATE_PERCENT
        progress = selectedPercent - MIN_RATE_PERCENT
      }
    introSection.addView(rateSeekBar)

    introSection.addView(
      TextView(context).apply {
        text = context.getString(R.string.startup_voice_label)
        setPadding(0, pad / 2, 0, pad / 4)
        textSize = 14f
      }
    )
    val voiceSpinner = Spinner(context)
    introSection.addView(voiceSpinner)

    val voiceChoices = mutableListOf<Voice>()
    var tts: TextToSpeech? = null
    var ttsReady = false

    val speakSample: (String) -> Unit = { sampleText ->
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
          tts?.language = Locale.forLanguageTag("vi-VN")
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
                voiceChoices.mapIndexed { idx, v -> "${idx + 1}. ${v.name} (${v.locale.displayName})" }
              } else {
                listOf(context.getString(R.string.startup_voice_default))
              }
            voiceSpinner.adapter =
              ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, labels)
          }
        }
      }

    voiceSpinner.onItemSelectedListener =
      object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
          voiceChoices.getOrNull(position)?.let { tts?.voice = it }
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

    val ttsRow =
      LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, pad / 3, 0, 0)
      }
    ttsRow.addView(
      Button(context).apply {
        text = context.getString(R.string.startup_test_voice)
        isAllCaps = false
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        setOnClickListener {
          speakSample(context.getString(R.string.startup_speech_rate_sample, selectedPercent))
        }
      }
    )
    ttsRow.addView(
      Button(context).apply {
        text = context.getString(R.string.startup_open_tts_settings)
        isAllCaps = false
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        setOnClickListener { openTtsSettings(context, newTask = asOverlay) }
      }
    )
    introSection.addView(ttsRow)

    container.addView(
      Button(context).apply {
        text = context.getString(R.string.startup_show_intro_voice)
        isAllCaps = false
        setOnClickListener {
          introSection.visibility =
            if (introSection.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
      },
      LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
      ).apply { topMargin = pad / 3 },
    )
    container.addView(introSection)

    fun refreshChecklist() {
      var doneCount = 0
      for ((btn, step) in stepButtons) {
        btn.text = step.label()
        if (step.isDone()) doneCount++
      }
      checklistHeader.text =
        context.getString(R.string.startup_perm_checklist_title, doneCount, steps.size)
      val allDone = areAllCorePermissionsGranted(context)
      if (allDone) {
        setupPrefs.edit().putBoolean(PREF_SETUP_SHOWN, true).commit()
        prefs.edit().putBoolean(PREF_SETUP_SHOWN, true).commit()
        allDoneLabel.visibility = View.VISIBLE
        nextStepBtn.visibility = View.GONE
      } else {
        allDoneLabel.visibility = View.GONE
        nextStepBtn.visibility = View.VISIBLE
      }
    }
    refreshBtn.setOnClickListener { refreshChecklist() }
    refreshChecklist()

    // Automatically refresh status whenever the dialog regains focus after returning from Settings.
    container.viewTreeObserver.addOnWindowFocusChangeListener { hasFocus ->
      if (hasFocus) {
        refreshChecklist()
      }
    }

    val scrollView = ScrollView(context).apply { addView(container) }
    val allGrantedInitially = areAllCorePermissionsGranted(context)

    val dialog =
      A11yAlertDialogWrapper.materialDialogBuilder(context)
        .setTitle(R.string.startup_setup_title)
        .setView(scrollView)
        .setPositiveButton(
          if (allGrantedInitially) R.string.startup_setup_done else R.string.startup_setup_later
        ) { _, _ ->
          saveSpeechRate(context, selectedPercent)
        }
        .create()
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
      // Only suppress future welcome dialogs automatically once all core permissions are granted.
      // Existing users already have PREF_SETUP_SHOWN = true so they are never bothered again.
      if (areAllCorePermissionsGranted(context)) {
        val savedInDedicatedStore =
          setupPrefs.edit().putBoolean(PREF_SETUP_SHOWN, true).commit()
        val savedInLegacyStore =
          prefs.edit().putBoolean(PREF_SETUP_SHOWN, true).commit()
        if (!savedInDedicatedStore && !savedInLegacyStore) {
          shownInProcess = false
        }
      }
    } else {
      shownInProcess = false
    }
  }

  private fun isVieTalkAccessibilityEnabled(context: Context): Boolean {
    val enabled =
      runCatching {
          Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
          )
        }
        .getOrNull()
        .orEmpty()
    return enabled.split(':').any { it.startsWith("${context.packageName}/") }
  }

  private fun canRequestPackageInstalls(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
    return runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
  }

  private fun canDrawOverlays(context: Context): Boolean =
    runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)

  private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
    return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(true)
  }

  private fun areAllCorePermissionsGranted(context: Context): Boolean =
    isVieTalkAccessibilityEnabled(context) &&
      canRequestPackageInstalls(context) &&
      canDrawOverlays(context) &&
      isIgnoringBatteryOptimizations(context)

  private fun openAppInfoSettings(context: Context, newTask: Boolean) {
    val intent =
      Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.parse("package:" + context.packageName)
        if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    runCatching { context.startActivity(intent) }
  }

  private fun openUnknownSourcesSettings(context: Context, newTask: Boolean) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
          data = Uri.parse("package:" + context.packageName)
          if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
      runCatching { context.startActivity(intent) }
        .onFailure { openAppInfoSettings(context, newTask) }
    } else {
      openAppInfoSettings(context, newTask)
    }
  }

  private fun openOverlaySettings(context: Context, newTask: Boolean) {
    val intent =
      Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
        data = Uri.parse("package:" + context.packageName)
        if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    runCatching { context.startActivity(intent) }
      .onFailure { openAppInfoSettings(context, newTask) }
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
