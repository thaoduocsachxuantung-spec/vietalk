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

package com.google.android.accessibility.talkback.focusmanagement

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.focusmanagement.record.FocusActionInfo
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import com.google.android.accessibility.utils.Role
import com.google.android.accessibility.utils.SharedPreferencesUtils

/**
 * Automatically moves accessibility focus to the first focusable element inside a newly opened
 * menu, dialog, or web dropdown shortly after a user tap — while explicitly ignoring the soft
 * keyboard ([AccessibilityWindowInfo.TYPE_INPUT_METHOD]).
 */
object PopupFocusHelper {
  private const val CLICK_WINDOW_MS = 850L
  private const val FOCUS_DEBOUNCE_MS = 100L
  private val handler = Handler(Looper.getMainLooper())
  private var lastClickUptimeMs = 0L

  @JvmStatic
  fun isEnabled(context: Context): Boolean {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    return SharedPreferencesUtils.getBooleanPref(
      prefs,
      context.resources,
      R.string.pref_focus_new_popup_or_dialog_key,
      R.bool.pref_focus_new_popup_or_dialog_default,
    )
  }

  @JvmStatic
  fun onAccessibilityEvent(
    context: Context,
    pipeline: Pipeline.FeedbackReturner?,
    event: AccessibilityEvent,
  ) {
    if (!isEnabled(context) || pipeline == null) return

    val eventType = event.eventType
    if (eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
      lastClickUptimeMs = SystemClock.uptimeMillis()
      return
    }

    if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
      eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
    ) {
      return
    }

    val now = SystemClock.uptimeMillis()
    if (now - lastClickUptimeMs > CLICK_WINDOW_MS) return

    val rawSource = event.source ?: return
    val source = AccessibilityNodeInfoCompat.wrap(rawSource)
    val winType = source.window?.type ?: AccessibilityWindowInfo.TYPE_APPLICATION
    if (winType == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
      winType == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
    ) {
      return
    }

    val popupContainer = findPopupContainer(source, eventType) ?: return
    handler.removeCallbacksAndMessages(null)
    handler.postDelayed(
      {
        runCatching {
          if (!popupContainer.refresh()) return@postDelayed
          if (hasAnyAccessibilityFocus(popupContainer)) return@postDelayed
          val first = findFirstFocusable(popupContainer) ?: return@postDelayed
          val focusActionInfo =
            FocusActionInfo.builder()
              .setSourceAction(FocusActionInfo.SCREEN_STATE_CHANGE)
              .setInitialFocusType(FocusActionInfo.FIRST_FOCUSABLE_NODE)
              .build()
          pipeline.returnFeedback(
            EVENT_ID_UNTRACKED,
            Feedback.focus(first, focusActionInfo),
          )
        }
      },
      FOCUS_DEBOUNCE_MS,
    )
  }

  private fun findPopupContainer(
    node: AccessibilityNodeInfoCompat,
    eventType: Int,
  ): AccessibilityNodeInfoCompat? {
    var cur: AccessibilityNodeInfoCompat? = node
    var depth = 0
    while (cur != null && depth < 3) {
      val role = Role.getRole(cur)
      val hasPaneTitle = !cur.paneTitle.isNullOrBlank()
      val isPopupRole =
        role == Role.ROLE_ALERT_DIALOG ||
          role == Role.ROLE_DROP_DOWN_LIST ||
          (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && hasPaneTitle) ||
          (cur.collectionInfo != null && hasPaneTitle)
      if (isPopupRole) {
        return cur
      }
      cur = cur.parent
      depth++
    }
    return null
  }

  private fun hasAnyAccessibilityFocus(root: AccessibilityNodeInfoCompat): Boolean {
    if (root.isAccessibilityFocused) return true
    var checked = 0
    val queue = ArrayDeque<AccessibilityNodeInfoCompat>()
    queue.add(root)
    while (queue.isNotEmpty() && checked < 100) {
      val cur = queue.removeFirst()
      checked++
      if (cur.isAccessibilityFocused) return true
      for (i in 0 until cur.childCount) {
        cur.getChild(i)?.let(queue::addLast)
      }
    }
    return false
  }

  private fun findFirstFocusable(root: AccessibilityNodeInfoCompat): AccessibilityNodeInfoCompat? {
    var checked = 0
    val queue = ArrayDeque<AccessibilityNodeInfoCompat>()
    queue.add(root)
    while (queue.isNotEmpty() && checked < 150) {
      val cur = queue.removeFirst()
      checked++
      if (!cur.isVisibleToUser) continue
      if (AccessibilityNodeInfoUtils.shouldFocusNode(cur)) {
        return cur
      }
      for (i in 0 until cur.childCount) {
        cur.getChild(i)?.let(queue::addLast)
      }
    }
    return null
  }
}
