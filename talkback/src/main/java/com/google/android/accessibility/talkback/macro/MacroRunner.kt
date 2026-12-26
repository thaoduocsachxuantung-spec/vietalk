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

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.TalkBackService
import com.google.android.accessibility.talkback.TouchInteractionMonitor
import com.google.android.accessibility.talkback.actor.PassThroughModeActor
import com.google.android.accessibility.talkback.actor.SystemActionPerformer
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger
import com.google.android.accessibility.talkback.focusmanagement.AccessibilityFocusMonitor
import com.google.android.accessibility.talkback.labeling.TalkBackLabelManager
import com.google.android.accessibility.talkback.translate.FocusTranslator
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import com.google.android.accessibility.utils.Role
import com.google.android.accessibility.utils.monitor.InputModeTracker
import com.google.android.accessibility.utils.traversal.TraversalStrategy
import com.google.android.libraries.accessibility.utils.log.LogUtils

/** Executes a [Macro] step-by-step against the active accessibility tree. */
object MacroRunner {
  private const val TAG = "MacroRunner"
  private const val POLL_INTERVAL_MS = 150L
  private const val WAIT_TIMEOUT_MS = 2500L
  private const val SCROLL_SETTLE_MS = 450L
  private const val MAX_AUTO_SCROLLS = 8
  private const val MAX_TREE_NODES = 1500

  private val handler = Handler(Looper.getMainLooper())
  private var activeRunId = 0
  private var activeTapActor: PassThroughModeActor? = null
  private var lastFailureReason: String? = null

  private fun closeActiveTapRegion() {
    val actor = activeTapActor ?: return
    activeTapActor = null
    try {
      actor.closeTapRegion()
    } catch (e: Exception) {
      LogUtils.w(TAG, "Failed to close pass-through tap region: %s", e.message)
    }
  }

  private fun logMacroAbort(
    service: TalkBackService,
    macro: Macro,
    pkg: CharSequence?,
    reason: String,
  ) {
    val pkgName = pkg?.toString()?.takeIf { it.isNotBlank() } ?: "none"
    DiagnosticLogger.logEvent(
      service,
      "macro",
      "id=${macro.id} pkg=$pkgName step=0/${macro.steps.size} ok=false reason=$reason",
    )
  }

  @JvmStatic
  fun run(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    focusMonitor: AccessibilityFocusMonitor?,
    macro: Macro,
  ) {
    activeRunId++
    val runId = activeRunId
    closeActiveTapRegion()
    lastFailureReason = null
    handler.removeCallbacksAndMessages(null)

    if (macro.steps.isEmpty()) {
      logMacroAbort(service, macro, service.rootInActiveWindow?.packageName, "empty_steps")
      speak(pipeline, service.getString(R.string.macro_unavailable))
      return
    }
    val currentPkg = service.rootInActiveWindow?.packageName
    if (!macro.matchesPackage(currentPkg)) {
      val reason = if (currentPkg == null) "root_null" else "wrong_app"
      logMacroAbort(service, macro, currentPkg, reason)
      speak(pipeline, service.getString(R.string.macro_wrong_app))
      return
    }

    if (!TouchInteractionMonitor.isFingerDown()) {
      runStep(service, pipeline, focusMonitor, macro, index = 0, runId = runId)
      return
    }

    val waitStartMs = System.currentTimeMillis()
    fun waitForFingerLift() {
      if (runId != activeRunId) return
      if (
        TouchInteractionMonitor.isFingerDown() &&
          System.currentTimeMillis() - waitStartMs < 2500L
      ) {
        handler.postDelayed({ waitForFingerLift() }, 50L)
        return
      }
      handler.postDelayed(
        {
          if (runId == activeRunId) {
            runStep(service, pipeline, focusMonitor, macro, index = 0, runId = runId)
          }
        },
        80L,
      )
    }
    waitForFingerLift()
  }

  private fun runStep(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    focusMonitor: AccessibilityFocusMonitor?,
    macro: Macro,
    index: Int,
    runId: Int,
    anyActionableStepSucceeded: Boolean = false,
  ) {
    if (runId != activeRunId || index >= macro.steps.size) return
    val step = macro.steps[index]
    if (step.appPackages.isNotEmpty()) {
      val currentPkg = service.rootInActiveWindow?.packageName?.toString()
      if (currentPkg == null || step.appPackages.none { it.equals(currentPkg, ignoreCase = true) }) {
        if (index + 1 < macro.steps.size) {
          runStep(
            service,
            pipeline,
            focusMonitor,
            macro,
            index + 1,
            runId,
            anyActionableStepSucceeded,
          )
        } else if (!anyActionableStepSucceeded) {
          speak(pipeline, service.getString(R.string.macro_unavailable))
        }
        return
      }
    }
    LogUtils.d(TAG, "Macro '%s' step %d: %s", macro.name, index + 1, step.type)

    val onDone: (Boolean) -> Unit = { success ->
      if (runId == activeRunId) {
        val isActionableStep =
          step.type != MacroStepType.DELAY &&
            step.type != MacroStepType.SPEAK &&
            step.type != MacroStepType.LONG_CLICK_LABEL_OR_FOCUSED
        val nextAnySucceeded = anyActionableStepSucceeded || (success && isActionableStep)
        if (!success) {
          val pkg = service.rootInActiveWindow?.packageName?.toString()?.takeIf { it.isNotBlank() } ?: "none"
          val reasonSuffix =
            if (!lastFailureReason.isNullOrBlank()) " reason=$lastFailureReason" else ""
          DiagnosticLogger.logEvent(
            service,
            "macro",
            "id=${macro.id} pkg=$pkg step=${index + 1}/${macro.steps.size} type=${step.type} ok=false$reasonSuffix",
          )
        }
        lastFailureReason = null
        if (success) {
          val nextIndex =
            if (step.onSuccess == MacroSuccessAction.SKIP_NEXT) index + 2 else index + 1
          if (step.onSuccess == MacroSuccessAction.STOP || nextIndex >= macro.steps.size) {
            // Completed cleanly.
          } else {
            scheduleNext(
              service,
              pipeline,
              focusMonitor,
              macro,
              nextIndex,
              step.delayAfterMs,
              runId,
              nextAnySucceeded,
            )
          }
        } else {
          if (step.onFailure == MacroFailureAction.CONTINUE && index + 1 < macro.steps.size) {
            scheduleNext(
              service,
              pipeline,
              focusMonitor,
              macro,
              index + 1,
              step.delayAfterMs,
              runId,
              nextAnySucceeded,
            )
          } else if (!nextAnySucceeded) {
            speak(pipeline, service.getString(R.string.macro_unavailable))
          }
        }
      }
    }

    when (step.type) {
      MacroStepType.CLICK_LABEL ->
        findAndAct(
          service,
          step,
          action = AccessibilityNodeInfoCompat.ACTION_CLICK,
          actionArgs = null,
          fallbackToFocused = false,
          focusMonitor = focusMonitor,
          runId = runId,
          onDone = onDone,
        )
      MacroStepType.LONG_CLICK_LABEL_OR_FOCUSED ->
        findAndAct(
          service,
          step,
          action = AccessibilityNodeInfoCompat.ACTION_LONG_CLICK,
          actionArgs = null,
          fallbackToFocused = true,
          focusMonitor = focusMonitor,
          runId = runId,
          onDone = onDone,
        )
      MacroStepType.CLICK_FOCUSED -> {
        val focused = getFocusedNode(service, focusMonitor, useInputFocusIfEmpty = false)
        val ok = focused != null && performActionClimbing(focused, AccessibilityNodeInfoCompat.ACTION_CLICK, null)
        onDone(ok)
      }
      MacroStepType.LONG_CLICK_FOCUSED -> {
        val focused = getFocusedNode(service, focusMonitor, useInputFocusIfEmpty = false)
        if (focused == null) {
          lastFailureReason = "focused_null"
          onDone(false)
        } else if (performActionClimbing(focused, AccessibilityNodeInfoCompat.ACTION_LONG_CLICK, null)) {
          onDone(true)
        } else {
          val bounds = android.graphics.Rect()
          focused.getBoundsInScreen(bounds)
          if (!bounds.isEmpty) {
            dispatchLongPressAt(service, bounds.exactCenterX(), bounds.exactCenterY(), onDone)
          } else {
            lastFailureReason = "focused_bounds_empty"
            onDone(false)
          }
        }
      }
      MacroStepType.SET_TEXT -> {
        val args =
          Bundle().apply {
            putCharSequence(
              AccessibilityNodeInfoCompat.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
              step.inputText,
            )
          }
        if (step.targetLabels.isBlank()) {
          val focused = getFocusedNode(service, focusMonitor, useInputFocusIfEmpty = true)
          val ok =
            focused != null &&
              focused.performAction(AccessibilityNodeInfoCompat.ACTION_SET_TEXT, args)
          onDone(ok)
        } else {
          findAndAct(
            service,
            step,
            action = AccessibilityNodeInfoCompat.ACTION_SET_TEXT,
            actionArgs = args,
            fallbackToFocused = false,
            focusMonitor = focusMonitor,
            runId = runId,
            onDone = onDone,
          )
        }
      }
      MacroStepType.SCROLL_FORWARD -> {
        val ok = scrollScreen(service, AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD)
        onDone(ok)
      }
      MacroStepType.SCROLL_BACKWARD -> {
        val ok = scrollScreen(service, AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD)
        onDone(ok)
      }
      MacroStepType.SYSTEM_BACK -> {
        val ok = pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.systemAction(AccessibilityService.GLOBAL_ACTION_BACK))
        onDone(ok)
      }
      MacroStepType.SYSTEM_HOME -> {
        val ok = pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.systemAction(AccessibilityService.GLOBAL_ACTION_HOME))
        onDone(ok)
      }
      MacroStepType.SCREEN_SEARCH -> {
        val ok = pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.universalSearch(Feedback.UniversalSearch.Action.TOGGLE_SEARCH))
        onDone(ok)
      }
      MacroStepType.TRANSLATE_FOCUS -> {
        val lastSpoken = FocusTranslator.extractLastSpokenText(service)
        FocusTranslator.get(service).translateText(lastSpoken) { translated -> speak(pipeline, translated) }
        onDone(true)
      }
      MacroStepType.SPEAK -> {
        if (step.inputText.isNotBlank()) speak(pipeline, step.inputText)
        onDone(true)
      }
      MacroStepType.DELAY -> onDone(true)
      MacroStepType.LONG_PRESS_SCREEN_CENTER -> {
        dispatchLongPressCenter(service, onDone)
      }
      MacroStepType.FOCUS_LABEL ->
        findAndAct(
          service,
          step,
          action = AccessibilityNodeInfoCompat.ACTION_ACCESSIBILITY_FOCUS,
          actionArgs = null,
          fallbackToFocused = false,
          focusMonitor = focusMonitor,
          runId = runId,
          onDone = onDone,
        )
      MacroStepType.SWIPE_RIGHT_TO_SWITCH -> {
        val ok = focusNextSwitch(service, focusMonitor)
        onDone(ok)
      }
      MacroStepType.SWIPE_LEFT_FOCUS -> {
        val ok =
          pipeline.returnFeedback(
            EVENT_ID_UNTRACKED,
            Feedback.focusDirection(TraversalStrategy.SEARCH_FOCUS_BACKWARD)
              .setInputMode(InputModeTracker.INPUT_MODE_TOUCH)
              .setDefaultToInputFocus(true)
              .setScroll(false),
          )
        onDone(ok)
      }
      MacroStepType.ENABLE_SWITCH_LABEL -> {
        enableSwitchByLabel(
          service,
          pipeline,
          step,
          closeSheetIfAlreadyOn = index + 1 < macro.steps.size,
          runId = runId,
          onDone = onDone,
        )
      }
    }
  }

  private fun dispatchLongPressCenter(service: TalkBackService, onDone: (Boolean) -> Unit) {
    val metrics = service.resources.displayMetrics
    dispatchLongPressAt(service, metrics.widthPixels / 2f, metrics.heightPixels / 2f, onDone)
  }

  private fun dispatchLongPressAt(
    service: TalkBackService,
    cx: Float,
    cy: Float,
    onDone: (Boolean) -> Unit,
  ) {
    fun attempt(retryLeft: Int) {
      val half = (24f * service.resources.displayMetrics.density).toInt().coerceAtLeast(24)
      val x = cx.toInt()
      val y = cy.toInt()
      val actor = service.passThroughModeActor
      val opened =
        actor != null && actor.openTapRegion(Rect(x - half, y - half, x + half, y + half))
      if (opened) {
        activeTapActor = actor
      }

      fun finish(completed: Boolean) {
        if (opened) {
          handler.postDelayed(
            {
              if (activeTapActor === actor) {
                closeActiveTapRegion()
              } else {
                actor?.closeTapRegion()
              }
              onDone(completed)
            },
            80L,
          )
        } else {
          onDone(completed)
        }
      }

      val delayMs = if (opened) 150L else 0L
      handler.postDelayed(
        {
          val path = Path().apply { moveTo(cx.coerceAtLeast(1f), cy.coerceAtLeast(1f)) }
          val stroke = GestureDescription.StrokeDescription(path, 0L, 700L)
          val gesture = GestureDescription.Builder().addStroke(stroke).build()
          val dispatched =
            service.dispatchGesture(
              gesture,
              object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                  finish(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                  if (retryLeft > 0) {
                    if (opened) {
                      if (activeTapActor === actor) {
                        closeActiveTapRegion()
                      } else {
                        actor?.closeTapRegion()
                      }
                    }
                    handler.postDelayed({ attempt(retryLeft - 1) }, 200L)
                  } else {
                    lastFailureReason = "gesture_cancelled"
                    finish(false)
                  }
                }
              },
              handler,
            )
          if (!dispatched) {
            lastFailureReason = "gesture_not_dispatched"
            finish(false)
          }
        },
        delayMs,
      )
    }

    attempt(retryLeft = 1)
  }

  private fun focusNextSwitch(
    service: TalkBackService,
    focusMonitor: AccessibilityFocusMonitor?,
  ): Boolean {
    val current = getFocusedNode(service, focusMonitor, useInputFocusIfEmpty = false)
    val roots = collectRoots(service)
    val allNodes = ArrayList<AccessibilityNodeInfoCompat>()
    for (root in roots) {
      collectVisibleNodes(root, allNodes)
    }
    val startIndex =
      if (current != null) {
        val idx = allNodes.indexOfFirst { it == current }
        if (idx >= 0) idx + 1 else 0
      } else {
        0
      }
    for (i in startIndex until allNodes.size) {
      val candidate = allNodes[i]
      if (Role.getRole(candidate) == Role.ROLE_SWITCH || candidate.isCheckable) {
        return candidate.performAction(AccessibilityNodeInfoCompat.ACTION_ACCESSIBILITY_FOCUS)
      }
    }
    return false
  }

  private fun scheduleNext(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    focusMonitor: AccessibilityFocusMonitor?,
    macro: Macro,
    nextIndex: Int,
    delayMs: Long,
    runId: Int,
    anyActionableStepSucceeded: Boolean = false,
  ) {
    if (delayMs <= 0L) {
      runStep(service, pipeline, focusMonitor, macro, nextIndex, runId, anyActionableStepSucceeded)
    } else {
      handler.postDelayed(
        {
          runStep(
            service,
            pipeline,
            focusMonitor,
            macro,
            nextIndex,
            runId,
            anyActionableStepSucceeded,
          )
        },
        delayMs,
      )
    }
  }

  private fun enableSwitchByLabel(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    step: MacroStep,
    closeSheetIfAlreadyOn: Boolean,
    runId: Int,
    onDone: (Boolean) -> Unit,
  ) {
    val labels =
      step.targetLabels
        .split("|")
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    if (labels.isEmpty()) {
      lastFailureReason = "empty_labels"
      onDone(false)
      return
    }
    val startTime = System.currentTimeMillis()
    fun attempt(scrollsDone: Int) {
      if (runId != activeRunId) return
      val match = findNodeByLabels(service, labels, step.exactMatchOnly)
      if (match != null) {
        val switchNode = findSwitchForMatch(service, match)
        if (switchNode != null) {
          if (isSwitchOn(switchNode)) {
            if (closeSheetIfAlreadyOn) {
              pipeline.returnFeedback(
                EVENT_ID_UNTRACKED,
                Feedback.systemAction(AccessibilityService.GLOBAL_ACTION_BACK),
              )
            }
            onDone(true)
            return
          }
          val clicked =
            performActionClimbing(
              switchNode,
              AccessibilityNodeInfoCompat.ACTION_CLICK,
              null,
            )
          onDone(clicked)
          return
        }
      }
      val elapsed = System.currentTimeMillis() - startTime
      if (elapsed < WAIT_TIMEOUT_MS) {
        handler.postDelayed({ attempt(scrollsDone) }, POLL_INTERVAL_MS)
        return
      }
      if (step.autoScroll && scrollsDone < MAX_AUTO_SCROLLS) {
        if (scrollScreen(service, AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD)) {
          handler.postDelayed({ attempt(scrollsDone + 1) }, SCROLL_SETTLE_MS)
          return
        }
      }
      if (lastFailureReason == null) {
        val roots = collectRoots(service)
        lastFailureReason =
          if (roots.isEmpty()) {
            "roots_empty"
          } else {
            "switch_not_found roots=${roots.size}"
          }
      }
      onDone(false)
    }
    attempt(scrollsDone = 0)
  }

  private fun findSwitchForMatch(
    service: TalkBackService,
    match: AccessibilityNodeInfoCompat,
  ): AccessibilityNodeInfoCompat? {
    if (isSwitchOrCheckable(match)) return match
    findSwitchInSubtree(match, depth = 0)?.let { return it }
    // When label and switch are separate nodes (swipe right once from label reaches switch),
    // find the first switch/checkable node immediately following `match` in traversal order.
    val allNodes = ArrayList<AccessibilityNodeInfoCompat>()
    for (root in collectRoots(service)) {
      collectVisibleNodes(root, allNodes)
    }
    val matchIndex = allNodes.indexOfFirst { it == match }
    if (matchIndex >= 0) {
      for (i in (matchIndex + 1) until allNodes.size) {
        val candidate = allNodes[i]
        if (isSwitchOrCheckable(candidate)) {
          return candidate
        }
      }
    }
    return null
  }

  private fun findSwitchInSubtree(
    node: AccessibilityNodeInfoCompat,
    depth: Int,
  ): AccessibilityNodeInfoCompat? {
    if (depth > 4 || !node.isVisibleToUser) return null
    if (depth > 0 && isSwitchOrCheckable(node)) return node
    for (i in 0 until node.childCount) {
      val child = node.getChild(i) ?: continue
      findSwitchInSubtree(child, depth + 1)?.let { return it }
    }
    return null
  }

  private fun isSwitchOrCheckable(node: AccessibilityNodeInfoCompat): Boolean =
    node.isCheckable || Role.getRole(node) == Role.ROLE_SWITCH

  private fun isSwitchOn(node: AccessibilityNodeInfoCompat): Boolean {
    if (node.isChecked) return true
    val state = node.stateDescription?.toString()?.trim()?.lowercase() ?: return false
    if (state.contains("tắt") || state.contains("off")) return false
    return state.contains("bật") || state.contains("on")
  }

  private fun findAndAct(
    service: TalkBackService,
    step: MacroStep,
    action: Int,
    actionArgs: Bundle?,
    fallbackToFocused: Boolean,
    focusMonitor: AccessibilityFocusMonitor?,
    runId: Int,
    onDone: (Boolean) -> Unit,
  ) {
    val labels =
      step.targetLabels
        .split("|")
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    val startTime = System.currentTimeMillis()
    fun attempt(scrollsDone: Int) {
      if (runId != activeRunId) return

      val match =
        if (labels.isNotEmpty()) {
          findNodeByLabels(service, labels, step.exactMatchOnly, action = action)
        } else {
          null
        }
      if (match != null) {
        if (action == AccessibilityNodeInfoCompat.ACTION_LONG_CLICK) {
          val bounds = Rect()
          match.getBoundsInScreen(bounds)
          if (!bounds.isEmpty) {
            dispatchLongPressAt(service, bounds.exactCenterX(), bounds.exactCenterY(), onDone)
            return
          }
        }
        if (performActionClimbing(match, action, actionArgs)) {
          onDone(true)
          return
        }
        lastFailureReason = "action_rejected"
      }

      if (fallbackToFocused && !step.exactMatchOnly) {
        val focused = getFocusedNode(service, focusMonitor, useInputFocusIfEmpty = false)
        if (focused != null) {
          if (action == AccessibilityNodeInfoCompat.ACTION_LONG_CLICK) {
            val bounds = Rect()
            focused.getBoundsInScreen(bounds)
            if (!bounds.isEmpty) {
              dispatchLongPressAt(service, bounds.exactCenterX(), bounds.exactCenterY(), onDone)
              return
            }
          }
          if (performActionClimbing(focused, action, actionArgs)) {
            onDone(true)
            return
          }
        }
      }

      val elapsed = System.currentTimeMillis() - startTime
      if (elapsed < WAIT_TIMEOUT_MS && labels.isNotEmpty()) {
        handler.postDelayed({ attempt(scrollsDone) }, POLL_INTERVAL_MS)
        return
      }

      if (step.autoScroll && scrollsDone < MAX_AUTO_SCROLLS && labels.isNotEmpty()) {
        if (scrollScreen(service, AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD)) {
          handler.postDelayed({ attempt(scrollsDone + 1) }, SCROLL_SETTLE_MS)
          return
        }
      }

      if (lastFailureReason == null) {
        val roots = collectRoots(service)
        lastFailureReason =
          if (roots.isEmpty()) {
            "roots_empty elapsedMs=$elapsed"
          } else {
            val allNodes = ArrayList<AccessibilityNodeInfoCompat>()
            for (root in roots) {
              collectVisibleNodes(root, allNodes)
            }
            "not_found roots=${roots.size} nodes=${allNodes.size} elapsedMs=$elapsed"
          }
      }
      onDone(false)
    }

    attempt(scrollsDone = 0)
  }

  private fun findNodeByLabels(
    service: TalkBackService,
    labels: List<String>,
    exactMatchOnly: Boolean = false,
    action: Int = AccessibilityNodeInfoCompat.ACTION_CLICK,
  ): AccessibilityNodeInfoCompat? {
    val roots = collectRoots(service)
    if (roots.isEmpty()) return null

    val allNodes = ArrayList<AccessibilityNodeInfoCompat>()
    for (root in roots) {
      collectVisibleNodes(root, allNodes)
    }

    val labelManager = service.labelManager
    val requireActionable =
      action == AccessibilityNodeInfoCompat.ACTION_CLICK ||
        action == AccessibilityNodeInfoCompat.ACTION_LONG_CLICK

    // 1. Resource ID matches always take highest priority.
    for (label in labels) {
      if (label.startsWith("id:", ignoreCase = true) || label.contains(":id/")) {
        val targetId = label.substringAfter("id:", label).trim()
        val byId =
          allNodes.firstOrNull { node ->
            targetId.isNotEmpty() && targetId == node.viewIdResourceName
          }
        if (byId != null) return byId
      }
    }

    val textLabels = labels.filterNot { it.startsWith("id:", ignoreCase = true) || it.contains(":id/") }
    if (textLabels.isEmpty()) return null

    fun nodeMatches(node: AccessibilityNodeInfoCompat, query: String, exact: Boolean): Boolean {
      if (matchesText(node.text, query, exact) || matchesText(node.contentDescription, query, exact)) {
        return true
      }
      if (node.text.isNullOrBlank() && node.contentDescription.isNullOrBlank() && labelManager != null) {
        val resolved = TalkBackLabelManager.getNodeText(node, labelManager)
        if (matchesText(resolved, query, exact)) return true
      }
      return false
    }

    // 2. Exact match across ALL labels first: actionable (enabled + clickable ancestor) beats static text.
    if (requireActionable) {
      for (label in textLabels) {
        val exactActionable =
          allNodes.lastOrNull { node ->
            nodeMatches(node, label, exact = true) && isActionableClimbing(node, action)
          }
        if (exactActionable != null) return exactActionable
      }
    }
    for (label in textLabels) {
      val exact = allNodes.firstOrNull { node -> nodeMatches(node, label, exact = true) }
      if (exact != null) return exact
    }

    if (exactMatchOnly) return null

    // 3. Partial/contains match fallback across ALL labels: actionable beats static text.
    if (requireActionable) {
      for (label in textLabels) {
        val partialActionable =
          allNodes.lastOrNull { node ->
            nodeMatches(node, label, exact = false) && isActionableClimbing(node, action)
          }
        if (partialActionable != null) return partialActionable
      }
    }
    for (label in textLabels) {
      val partial = allNodes.firstOrNull { node -> nodeMatches(node, label, exact = false) }
      if (partial != null) return partial
    }
    return null
  }

  private fun isActionableClimbing(node: AccessibilityNodeInfoCompat, action: Int): Boolean {
    var current: AccessibilityNodeInfoCompat? = node
    var depth = 0
    while (current != null && depth < 5) {
      val supported =
        when (action) {
          AccessibilityNodeInfoCompat.ACTION_CLICK -> current.isClickable
          AccessibilityNodeInfoCompat.ACTION_LONG_CLICK -> current.isLongClickable
          else -> true
        }
      if (supported && current.isEnabled) return true
      current = current.parent
      depth++
    }
    return false
  }

  private fun collectRoots(service: TalkBackService): List<AccessibilityNodeInfoCompat> {
    val result = ArrayList<AccessibilityNodeInfoCompat>()
    val active = service.rootInActiveWindow?.let(AccessibilityNodeInfoCompat::wrap)
    if (active != null) result.add(active)
    for (window in service.windows) {
      val root = window.root?.let(AccessibilityNodeInfoCompat::wrap) ?: continue
      if (root != active) result.add(root)
    }
    return result
  }

  private fun collectVisibleNodes(
    node: AccessibilityNodeInfoCompat,
    out: MutableList<AccessibilityNodeInfoCompat>,
  ) {
    if (out.size >= MAX_TREE_NODES) return
    if (!node.isVisibleToUser) return
    out.add(node)
    for (i in 0 until node.childCount) {
      val child = node.getChild(i) ?: continue
      collectVisibleNodes(child, out)
    }
  }

  private fun matchesText(value: CharSequence?, query: String, exact: Boolean): Boolean {
    val text = value?.toString()?.trim() ?: return false
    if (text.isEmpty()) return false
    return if (exact) {
      text.equals(query, ignoreCase = true)
    } else {
      text.contains(query, ignoreCase = true)
    }
  }

  private fun performActionClimbing(
    node: AccessibilityNodeInfoCompat,
    action: Int,
    args: Bundle?,
  ): Boolean {
    var current: AccessibilityNodeInfoCompat? = node
    var depth = 0
    while (current != null && depth < 5) {
      val supported =
        when (action) {
          AccessibilityNodeInfoCompat.ACTION_CLICK -> current.isClickable
          AccessibilityNodeInfoCompat.ACTION_LONG_CLICK -> current.isLongClickable
          else -> true
        }
      if (supported && current.performAction(action, args)) {
        return true
      }
      current = current.parent
      depth++
    }
    return node.performAction(action, args)
  }

  private fun scrollScreen(service: TalkBackService, directionAction: Int): Boolean {
    val roots =
      service.windows
        .sortedByDescending { it.layer }
        .mapNotNull { it.root?.let(AccessibilityNodeInfoCompat::wrap) }
        .ifEmpty { collectRoots(service) }
    for (root in roots) {
      val nodes = ArrayList<AccessibilityNodeInfoCompat>()
      collectVisibleNodes(root, nodes)
      val scrollable =
        nodes.lastOrNull {
          it.isScrollable &&
            AccessibilityNodeInfoUtils.supportsAction(it, directionAction)
        }
      if (scrollable != null && scrollable.performAction(directionAction)) {
        return true
      }
    }
    return false
  }

  private fun getFocusedNode(
    service: TalkBackService,
    focusMonitor: AccessibilityFocusMonitor?,
    useInputFocusIfEmpty: Boolean,
  ): AccessibilityNodeInfoCompat? {
    if (focusMonitor != null) {
      return focusMonitor.getAccessibilityFocus(useInputFocusIfEmpty)
    }
    val a11y = service.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
    if (a11y != null) return AccessibilityNodeInfoCompat.wrap(a11y)
    if (useInputFocusIfEmpty) {
      val input = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
      if (input != null) return AccessibilityNodeInfoCompat.wrap(input)
    }
    return null
  }

  private fun speak(pipeline: Pipeline.FeedbackReturner, text: CharSequence) {
    pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.requestedSpeech(text))
  }
}
