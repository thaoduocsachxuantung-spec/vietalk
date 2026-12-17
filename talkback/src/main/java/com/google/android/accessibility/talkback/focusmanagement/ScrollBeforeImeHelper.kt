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

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.focusmanagement.record.FocusActionInfo
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils
import com.google.android.accessibility.utils.BuildVersionUtils
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import com.google.android.accessibility.utils.SharedPreferencesUtils

/**
 * Prevents forward swipes inside a scrollable container (such as a chat/message list) from
 * jumping out into the soft keyboard ([AccessibilityWindowInfo.TYPE_INPUT_METHOD]) while the
 * container can still scroll forward.
 */
object ScrollBeforeImeHelper {
  private const val SCROLL_SETTLE_MS = 220L
  private val handler = Handler(Looper.getMainLooper())

  @JvmStatic
  fun isEnabled(context: Context): Boolean {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    return SharedPreferencesUtils.getBooleanPref(
      prefs,
      context.resources,
      R.string.pref_stay_in_scroll_before_ime_key,
      R.bool.pref_stay_in_scroll_before_ime_default,
    )
  }

  /**
   * If [targetWindow] is the soft keyboard and [currentFocus] sits inside a container that can
   * still scroll forward, scrolls that container forward and anchors focus on the next item.
   * Returns `true` if handled (caller should NOT jump to [targetWindow]).
   */
  @JvmStatic
  fun tryScrollContainerInsteadOfEnteringIme(
    context: Context,
    pipeline: Pipeline.FeedbackReturner?,
    targetWindow: AccessibilityWindowInfo?,
    currentFocus: AccessibilityNodeInfoCompat?,
  ): Boolean {
    if (!isEnabled(context)) return false
    if (pipeline == null || targetWindow == null || currentFocus == null) return false
    if (targetWindow.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) return false

    return runCatching {
      val scrollable = findScrollableAncestor(currentFocus) ?: return false
      if (!scrollable.performAction(AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD)) {
        return false
      }

      handler.postDelayed(
        {
          runCatching {
            if (BuildVersionUtils.isAtLeastU()) {
              scrollable.unwrap()?.let { raw ->
                (context as? AccessibilityService)?.clearCachedSubtree(raw)
              }
            }
            if (!scrollable.refresh()) return@postDelayed
            val nextNode = findNextFocusableAfter(scrollable, currentFocus)
            if (nextNode != null) {
              val focusActionInfo =
                FocusActionInfo.builder()
                  .setSourceAction(FocusActionInfo.LOGICAL_NAVIGATION)
                  .build()
              pipeline.returnFeedback(
                EVENT_ID_UNTRACKED,
                Feedback.focus(nextNode, focusActionInfo),
              )
            }
          }
        },
        SCROLL_SETTLE_MS,
      )
      true
    }.getOrDefault(false)
  }

  private fun findScrollableAncestor(
    node: AccessibilityNodeInfoCompat,
  ): AccessibilityNodeInfoCompat? {
    var cur = node.parent
    var depth = 0
    while (cur != null && depth < 12) {
      if (cur.isScrollable &&
        AccessibilityNodeInfoUtils.supportsAction(
          cur,
          AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD,
        )
      ) {
        return cur
      }
      cur = cur.parent
      depth++
    }
    return null
  }

  private fun findNextFocusableAfter(
    container: AccessibilityNodeInfoCompat,
    anchor: AccessibilityNodeInfoCompat,
  ): AccessibilityNodeInfoCompat? {
    val focusables = ArrayList<AccessibilityNodeInfoCompat>()
    collectFocusables(container, focusables)
    if (focusables.isEmpty()) return null
    val idx = focusables.indexOfFirst { it == anchor }
    return if (idx >= 0 && idx + 1 < focusables.size) {
      focusables[idx + 1]
    } else if (idx == -1) {
      focusables.firstOrNull()
    } else {
      null
    }
  }

  private fun collectFocusables(
    node: AccessibilityNodeInfoCompat,
    out: MutableList<AccessibilityNodeInfoCompat>,
  ) {
    if (out.size >= 200) return
    if (!node.isVisibleToUser) return
    if (AccessibilityNodeInfoUtils.shouldFocusNode(node)) {
      out.add(node)
      return
    }
    for (i in 0 until node.childCount) {
      val child = node.getChild(i) ?: continue
      collectFocusables(child, out)
    }
  }
}
