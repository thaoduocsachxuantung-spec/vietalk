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

package com.google.android.accessibility.talkback.aiassistant

import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.TalkBackService
import com.google.android.accessibility.talkback.focusmanagement.AccessibilityFocusMonitor
import com.google.android.accessibility.talkback.macro.Macro
import com.google.android.accessibility.talkback.macro.MacroFailureAction
import com.google.android.accessibility.talkback.macro.MacroRunner
import com.google.android.accessibility.talkback.macro.MacroStep
import com.google.android.accessibility.talkback.macro.MacroStepType
import com.google.android.accessibility.talkback.macro.MacroSuccessAction
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import com.google.android.accessibility.utils.material.A11yAlertDialogWrapper

/**
 * Executes AI-planned steps on the device, pausing with a screen-reader-friendly confirmation
 * dialog whenever a step is sensitive or missing required text.
 */
object AiAssistantExecutor {
  private val handler = Handler(Looper.getMainLooper())

  private val SENSITIVE_KEYWORDS =
    listOf(
      "chuyển khoản",
      "chuyển tiền",
      "thanh toán",
      "mua hàng",
      "nạp tiền",
      "xác nhận giao dịch",
      "pay",
      "transfer",
      "checkout",
      "xóa",
      "gỡ cài đặt",
      "đăng xuất",
      "đặt lại",
      "delete",
      "uninstall",
      "logout",
      "reset",
      "mật khẩu",
      "password",
      "pin",
      "otp",
      "cấp quyền",
      "gửi",
      "send",
      "đăng bài",
      "post",
      "gọi",
      "call",
    )

  fun isSensitiveStep(step: AiActionStep): Boolean {
    if (step.sensitive) return true
    val combined = (step.target + " " + step.text).lowercase()
    return SENSITIVE_KEYWORDS.any { combined.contains(it) }
  }

  fun execute(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    focusMonitor: AccessibilityFocusMonitor?,
    steps: List<AiActionStep>,
  ) {
    if (steps.isEmpty()) {
      pipeline.returnFeedback(
        EVENT_ID_UNTRACKED,
        Feedback.requestedSpeech(service.getString(R.string.ai_assistant_no_steps)),
      )
      return
    }
    runFromIndex(service, pipeline, focusMonitor, steps, 0)
  }

  private fun runFromIndex(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    focusMonitor: AccessibilityFocusMonitor?,
    steps: List<AiActionStep>,
    index: Int,
  ) {
    if (index >= steps.size) return
    val step = steps[index]

    val needsText = step.action == "set_text" && step.text.isBlank()
    if (isSensitiveStep(step) || needsText) {
      showSensitiveConfirmDialog(service, pipeline, focusMonitor, steps, index, needsText)
      return
    }

    // Group consecutive safe steps into a temporary Macro and run them; if a sensitive step
    // follows later, split before it so we always pause right before the sensitive step.
    val safeEnd = findNextSensitiveIndex(steps, index)
    val safeSlice = steps.subList(index, safeEnd)
    val macroSteps = safeSlice.mapNotNull(::toMacroStep)
    if (macroSteps.isEmpty()) {
      runFromIndex(service, pipeline, focusMonitor, steps, safeEnd)
      return
    }

    val tempMacro = Macro(name = "AI", steps = macroSteps)
    MacroRunner.run(service, pipeline, focusMonitor, tempMacro)

    if (safeEnd < steps.size) {
      val estimatedDelay = macroSteps.sumOf { it.delayAfterMs } + 500L
      handler.postDelayed(
        { runFromIndex(service, pipeline, focusMonitor, steps, safeEnd) },
        estimatedDelay,
      )
    }
  }

  private fun findNextSensitiveIndex(steps: List<AiActionStep>, start: Int): Int {
    for (i in start until steps.size) {
      val s = steps[i]
      if (isSensitiveStep(s) || (s.action == "set_text" && s.text.isBlank())) {
        return i
      }
    }
    return steps.size
  }

  private fun showSensitiveConfirmDialog(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    focusMonitor: AccessibilityFocusMonitor?,
    steps: List<AiActionStep>,
    index: Int,
    needsText: Boolean,
  ) {
    val step = steps[index]
    val desc =
      buildString {
        append(step.action)
        if (step.target.isNotEmpty()) append(": \"${step.target}\"")
        if (step.text.isNotEmpty()) append(" (${step.text})")
      }
    val message =
      if (needsText) {
        service.getString(R.string.ai_assistant_missing_info_message, desc)
      } else {
        service.getString(R.string.ai_assistant_sensitive_message, desc)
      }

    val input =
      if (needsText) {
        EditText(service).apply { hint = service.getString(R.string.macro_step_input_text_hint) }
      } else {
        null
      }

    val builder =
      A11yAlertDialogWrapper.materialDialogBuilder(service)
        .setTitle(R.string.ai_assistant_sensitive_title)
        .setMessage(message)

    if (input != null) {
      val pad = (20 * service.resources.displayMetrics.density).toInt()
      val container =
        LinearLayout(service).apply {
          orientation = LinearLayout.VERTICAL
          setPadding(pad, 0, pad, 0)
          addView(input)
        }
      builder.setView(container)
    }

    builder
      .setPositiveButton(R.string.ai_assistant_confirm_continue) { _, _ ->
        val updatedStep =
          if (input != null) {
            step.copy(text = input.text.toString(), sensitive = false)
          } else {
            step.copy(sensitive = false)
          }
        val macroStep = toMacroStep(updatedStep)
        if (macroStep != null) {
          MacroRunner.run(service, pipeline, focusMonitor, Macro(name = "AI", steps = listOf(macroStep)))
        }
        if (index + 1 < steps.size) {
          handler.postDelayed(
            { runFromIndex(service, pipeline, focusMonitor, steps, index + 1) },
            550L,
          )
        }
      }
      .setNegativeButton(android.R.string.cancel) { _, _ ->
        pipeline.returnFeedback(
          EVENT_ID_UNTRACKED,
          Feedback.requestedSpeech(service.getString(R.string.ai_assistant_cancelled)),
        )
      }

    val dialog = builder.create()
    dialog.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
    dialog.show()
  }

  private fun toMacroStep(step: AiActionStep): MacroStep? {
    val type =
      when (step.action.lowercase()) {
        "click" -> if (step.target.isBlank()) MacroStepType.CLICK_FOCUSED else MacroStepType.CLICK_LABEL
        "long_click" ->
          if (step.target.isBlank()) MacroStepType.LONG_CLICK_FOCUSED
          else MacroStepType.LONG_CLICK_LABEL_OR_FOCUSED
        "set_text" -> MacroStepType.SET_TEXT
        "scroll_forward" -> MacroStepType.SCROLL_FORWARD
        "scroll_backward" -> MacroStepType.SCROLL_BACKWARD
        "back" -> MacroStepType.SYSTEM_BACK
        "home" -> MacroStepType.SYSTEM_HOME
        "speak" -> MacroStepType.SPEAK
        else -> return null
      }
    return MacroStep(
      type = type,
      targetLabels = step.target,
      inputText = step.text,
      delayAfterMs = MacroStep.DEFAULT_DELAY_MS,
      onSuccess = MacroSuccessAction.NEXT,
      onFailure = MacroFailureAction.STOP_UNAVAILABLE,
    )
  }
}
