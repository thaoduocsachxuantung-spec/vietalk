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

package com.google.android.accessibility.talkback.macro

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.TalkBackService
import com.google.android.accessibility.talkback.preference.TalkBackPreferencesActivity
import com.google.android.accessibility.talkback.utils.BackgroundActivityLauncher
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import com.google.android.accessibility.utils.Role
import com.google.android.accessibility.utils.preference.PreferencesActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records meaningful user interactions (clicks, long clicks, text edits, system navigation) into a
 * concise, trimmed [Macro], stripping out intermediate focus swipes and VieTalk menu/settings noise.
 */
object MacroRecorder {
  private const val MIN_DELAY_MS = 300L
  private const val MAX_DELAY_MS = 2000L
  private const val DEFAULT_DELAY_MS = 500L
  private const val DUPLICATE_CLICK_WINDOW_MS = 650L

  private data class RawAction(
    val timestampMs: Long,
    val packageName: String,
    val type: MacroStepType,
    val targetLabels: String = "",
    val inputText: String = "",
    val exactMatchOnly: Boolean = false,
    val targetKey: String = "",
  )

  private val lock = Any()
  @Volatile private var recording = false
  private val rawActions = mutableListOf<RawAction>()
  private var lastFocusedLabel: String = ""
  private var lastFocusedPkg: String = ""
  private var lastFocusedTimeMs: Long = 0L

  @JvmStatic
  fun isRecording(): Boolean = recording

  @JvmStatic
  fun start(context: Context, pipeline: Pipeline.FeedbackReturner? = null) {
    synchronized(lock) {
      rawActions.clear()
      lastFocusedLabel = ""
      lastFocusedPkg = ""
      lastFocusedTimeMs = 0L
      recording = true
    }
    pipeline?.returnFeedback(
      EVENT_ID_UNTRACKED,
      Feedback.requestedSpeech(context.getString(R.string.macro_recording_started)),
    )
  }

  @JvmStatic
  fun stopAndOpenEditor(context: Context, pipeline: Pipeline.FeedbackReturner? = null) {
    val snapshot: List<RawAction>
    synchronized(lock) {
      if (!recording) return
      recording = false
      snapshot = rawActions.toList()
      rawActions.clear()
    }

    val (packages, steps) = buildTrimmedMacro(context, snapshot)
    val timeLabel = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
    val macro =
      Macro(
        id = "macro_${System.currentTimeMillis()}",
        name = context.getString(R.string.macro_recorded_default_name, timeLabel),
        appPackages = packages,
        steps = steps,
        showInMainMenu = false,
      )
    MacroStore.save(context, macro)
    pipeline?.returnFeedback(
      EVENT_ID_UNTRACKED,
      Feedback.requestedSpeech(context.getString(R.string.macro_recording_stopped, steps.size)),
    )

    val intent =
      Intent(context, TalkBackPreferencesActivity::class.java).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        putExtra(PreferencesActivity.FRAGMENT_NAME, MacroEditorFragment::class.java.name)
        putExtra(
          PreferencesActivity.FRAGMENT_ARGS,
          android.os.Bundle().apply { putString(MacroEditorFragment.ARG_MACRO_ID, macro.id) },
        )
      }
    runCatching { BackgroundActivityLauncher.startActivity(context, intent) }
  }

  @JvmOverloads
  @JvmStatic
  fun onGestureAction(
    service: TalkBackService,
    action: String,
    focusedNode: AccessibilityNodeInfoCompat? = null,
  ) {
    if (!recording) return
    val targetNode =
      focusedNode
        ?: service.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)?.let(AccessibilityNodeInfoCompat::wrap)
    val pkg =
      targetNode?.packageName?.toString()?.takeIf { it.isNotEmpty() }
        ?: service.rootInActiveWindow?.packageName?.toString().orEmpty()
    if (isIgnoredPackage(service, pkg)) return

    val now = SystemClock.uptimeMillis()
    when (action) {
      service.getString(R.string.shortcut_value_back) -> {
        synchronized(lock) {
          if (!recording) return
          rawActions.add(RawAction(timestampMs = now, packageName = pkg, type = MacroStepType.SYSTEM_BACK))
        }
      }
      service.getString(R.string.shortcut_value_home) -> {
        synchronized(lock) {
          if (!recording) return
          rawActions.add(RawAction(timestampMs = now, packageName = pkg, type = MacroStepType.SYSTEM_HOME))
        }
      }
      service.getString(R.string.shortcut_value_action_setting_activate_current_action),
      service.getString(R.string.shortcut_value_perform_click_action) -> {
        if (targetNode == null) return
        val label = extractNodeLabel(targetNode)
        val isSwitch = isGenericSwitch(targetNode, label)
        synchronized(lock) {
          if (!recording) return
          recordClickOrSwitchLocked(pkg, now, label, isSwitch)
        }
      }
      service.getString(R.string.shortcut_value_perform_long_click_action) -> {
        val label = targetNode?.let(::extractNodeLabel).orEmpty()
        synchronized(lock) {
          if (!recording) return
          recordLongClickLocked(pkg, now, label)
        }
      }
    }
  }

  private fun recordLongClickLocked(pkg: String, now: Long, label: String) {
    if (label.isNotEmpty()) {
      rawActions.add(
        RawAction(
          timestampMs = now,
          packageName = pkg,
          type = MacroStepType.LONG_CLICK_LABEL_OR_FOCUSED,
          targetLabels = label,
          targetKey = "long_click:$pkg:$label",
        )
      )
    } else {
      rawActions.add(
        RawAction(
          timestampMs = now,
          packageName = pkg,
          type = MacroStepType.LONG_CLICK_FOCUSED,
          targetKey = "long_click_focused:$pkg",
        )
      )
    }
  }

  private fun recordClickOrSwitchLocked(
    pkg: String,
    now: Long,
    label: String,
    isSwitch: Boolean,
  ) {
    if (
      isSwitch &&
        lastFocusedLabel.isNotEmpty() &&
        lastFocusedPkg == pkg &&
        now - lastFocusedTimeMs < 5000L
    ) {
      rawActions.add(
        RawAction(
          timestampMs = now,
          packageName = pkg,
          type = MacroStepType.FOCUS_LABEL,
          targetLabels = lastFocusedLabel,
          targetKey = "focus:$pkg:$lastFocusedLabel",
        )
      )
      rawActions.add(
        RawAction(
          timestampMs = now + 50L,
          packageName = pkg,
          type = MacroStepType.SWIPE_RIGHT_TO_SWITCH,
          targetKey = "swipe_switch:$pkg",
        )
      )
      rawActions.add(
        RawAction(
          timestampMs = now + 100L,
          packageName = pkg,
          type = MacroStepType.CLICK_FOCUSED,
          targetKey = "click_focused:$pkg",
        )
      )
    } else if (label.isNotEmpty()) {
      rawActions.add(
        RawAction(
          timestampMs = now,
          packageName = pkg,
          type = MacroStepType.CLICK_LABEL,
          targetLabels = label,
          targetKey = "click:$pkg:$label",
        )
      )
    }
  }

  @JvmStatic
  fun onAccessibilityEvent(service: TalkBackService, event: AccessibilityEvent) {
    if (!recording) return
    val pkg = event.packageName?.toString().orEmpty()
    if (pkg.isEmpty() || isIgnoredPackage(service, pkg)) return

    val now = SystemClock.uptimeMillis()
    when (event.eventType) {
      AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED -> {
        val source = event.source ?: return
        val label = extractTargetLabel(AccessibilityNodeInfoCompat.wrap(source), event)
        if (label.isNotEmpty() && !isGenericSwitch(AccessibilityNodeInfoCompat.wrap(source), label)) {
          synchronized(lock) {
            lastFocusedLabel = label
            lastFocusedPkg = pkg
            lastFocusedTimeMs = now
          }
        }
      }
      AccessibilityEvent.TYPE_VIEW_CLICKED -> {
        val source = event.source
        val compat = source?.let(AccessibilityNodeInfoCompat::wrap)
        val label = extractTargetLabel(compat, event)
        val isSwitch = compat != null && isGenericSwitch(compat, label)
        synchronized(lock) {
          if (!recording) return
          recordClickOrSwitchLocked(pkg, now, label, isSwitch)
        }
      }
      AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> {
        val compat = event.source?.let(AccessibilityNodeInfoCompat::wrap)
        val label = extractTargetLabel(compat, event)
        synchronized(lock) {
          if (!recording) return
          recordLongClickLocked(pkg, now, label)
        }
      }
      AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
        val compat = event.source?.let(AccessibilityNodeInfoCompat::wrap) ?: return
        if (!compat.isEditable) return
        val newText = compat.text?.toString().orEmpty()
        val id = compat.viewIdResourceName?.let { "id:$it" }.orEmpty()
        val hint = compat.hintText?.toString().orEmpty()
        val target = id.ifEmpty { hint }
        synchronized(lock) {
          if (!recording) return
          rawActions.add(
            RawAction(
              timestampMs = now,
              packageName = pkg,
              type = MacroStepType.SET_TEXT,
              targetLabels = target,
              inputText = newText,
              targetKey = "text:$pkg:${target.ifEmpty { compat.hashCode().toString() }}",
            )
          )
        }
      }
      AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
        if (event.fromIndex < 0 && event.scrollY <= 0) return
        synchronized(lock) {
          if (!recording) return
          rawActions.add(
            RawAction(
              timestampMs = now,
              packageName = pkg,
              type = MacroStepType.SCROLL_FORWARD,
              targetKey = "scroll:$pkg",
            )
          )
        }
      }
    }
  }

  private fun buildTrimmedMacro(
    context: Context,
    raw: List<RawAction>,
  ): Pair<List<String>, List<MacroStep>> {
    // 1. Drop leading/trailing VieTalk or SystemUI actions.
    val trimmedEdges =
      raw
        .dropWhile { isIgnoredPackage(context, it.packageName) }
        .dropLastWhile { isIgnoredPackage(context, it.packageName) }

    // 2. Coalesce consecutive SET_TEXT on the same field and duplicate rapid clicks.
    val coalesced = mutableListOf<RawAction>()
    for (action in trimmedEdges) {
      val prev = coalesced.lastOrNull()
      if (prev != null && action.type == MacroStepType.SET_TEXT && prev.type == MacroStepType.SET_TEXT && prev.targetKey == action.targetKey) {
        coalesced[coalesced.lastIndex] = action
        continue
      }
      if (
        prev != null &&
          (action.type == MacroStepType.CLICK_LABEL ||
            action.type == MacroStepType.LONG_CLICK_LABEL_OR_FOCUSED ||
            action.type == MacroStepType.LONG_CLICK_FOCUSED) &&
          action.timestampMs - prev.timestampMs < DUPLICATE_CLICK_WINDOW_MS
      ) {
        if (prev.type == action.type && prev.targetKey == action.targetKey) {
          continue
        }
        if (
          prev.packageName == action.packageName &&
            prev.type == MacroStepType.LONG_CLICK_FOCUSED &&
            action.type == MacroStepType.LONG_CLICK_LABEL_OR_FOCUSED
        ) {
          coalesced[coalesced.lastIndex] = action
          continue
        }
        if (
          prev.packageName == action.packageName &&
            prev.type == MacroStepType.LONG_CLICK_LABEL_OR_FOCUSED &&
            action.type == MacroStepType.LONG_CLICK_FOCUSED
        ) {
          continue
        }
      }
      if (prev != null && action.type == MacroStepType.SCROLL_FORWARD && prev.type == MacroStepType.SCROLL_FORWARD) {
        continue
      }
      coalesced.add(action)
    }

    // 3. Drop intermediate SCROLL_FORWARD right before CLICK_LABEL / LONG_CLICK / FOCUS_LABEL and enable autoScroll instead.
    val compact = mutableListOf<Pair<RawAction, Boolean>>()
    var i = 0
    while (i < coalesced.size) {
      val cur = coalesced[i]
      val next = coalesced.getOrNull(i + 1)
      if (
        cur.type == MacroStepType.SCROLL_FORWARD &&
          next != null &&
          (next.type == MacroStepType.CLICK_LABEL ||
            next.type == MacroStepType.LONG_CLICK_LABEL_OR_FOCUSED ||
            next.type == MacroStepType.FOCUS_LABEL)
      ) {
        compact.add(next to true)
        i += 2
        continue
      }
      compact.add(cur to false)
      i++
    }

    // Drop trailing scroll with nothing after it.
    while (compact.isNotEmpty() && compact.last().first.type == MacroStepType.SCROLL_FORWARD) {
      compact.removeAt(compact.lastIndex)
    }

    val packages =
      compact
        .map { it.first.packageName }
        .filter { !isIgnoredPackage(context, it) && it != "com.android.systemui" }
        .distinct()

    val steps =
      compact.mapIndexed { idx, (action, autoScroll) ->
        val next = compact.getOrNull(idx + 1)?.first
        val delay =
          if (next != null) {
            (next.timestampMs - action.timestampMs).coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)
          } else {
            DEFAULT_DELAY_MS
          }
        MacroStep(
          type = action.type,
          targetLabels = action.targetLabels,
          inputText = action.inputText,
          exactMatchOnly = action.exactMatchOnly,
          autoScroll = autoScroll,
          delayAfterMs = delay,
          onSuccess = if (idx == compact.lastIndex) MacroSuccessAction.STOP else MacroSuccessAction.NEXT,
          onFailure = MacroFailureAction.STOP_UNAVAILABLE,
        )
      }

    return packages to steps
  }

  private fun extractNodeLabel(node: AccessibilityNodeInfoCompat): String {
    val desc = node.contentDescription?.toString()?.trim().orEmpty()
    if (desc.isNotEmpty()) return desc
    val text = node.text?.toString()?.trim().orEmpty()
    if (text.isNotEmpty()) return text
    val viewId = node.viewIdResourceName?.trim().orEmpty()
    if (viewId.isNotEmpty()) return "id:$viewId"
    return ""
  }

  private fun extractTargetLabel(
    node: AccessibilityNodeInfoCompat?,
    event: AccessibilityEvent,
  ): String {
    val desc = node?.contentDescription?.toString()?.trim().orEmpty()
    if (desc.isNotEmpty()) return desc
    val text = node?.text?.toString()?.trim().orEmpty()
    if (text.isNotEmpty()) return text
    val eventText = event.text?.joinToString(" ")?.trim().orEmpty()
    if (eventText.isNotEmpty()) return eventText
    val viewId = node?.viewIdResourceName?.trim().orEmpty()
    if (viewId.isNotEmpty()) return "id:$viewId"
    return ""
  }

  private fun isGenericSwitch(node: AccessibilityNodeInfoCompat, label: String): Boolean {
    val role = Role.getRole(node)
    if (role != Role.ROLE_SWITCH && !node.isCheckable) return false
    val lower = label.lowercase(Locale.ROOT)
    return lower.isEmpty() ||
      lower.startsWith("id:") ||
      lower == "bật" ||
      lower == "tắt" ||
      lower == "on" ||
      lower == "off"
  }

  private fun isIgnoredPackage(context: Context, pkg: String): Boolean {
    if (pkg.isEmpty()) return true
    if (pkg == context.packageName) return true
    if (pkg.contains("inputmethod") || pkg.contains("keyboard") || pkg == "com.android.systemui") {
      return true
    }
    return false
  }
}
