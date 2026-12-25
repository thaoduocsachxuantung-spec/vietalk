/*
 * Copyright 2026 VieTalk contributors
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

package com.google.android.accessibility.talkback.gesture

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import java.util.Locale

/**
 * Finds the best editable text box on screen to move accessibility focus to when the soft keyboard
 * is not open. Prefers chat/message/comment composers and lower-positioned inputs.
 */
object EditBoxFocusFinder {
  private const val MAX_VISITED_NODES = 400
  private const val MAX_DEPTH = 30

  private val CHAT_KEYWORDS =
    listOf(
      "tin nhắn",
      "nhắn tin",
      "bình luận",
      "viết bình luận",
      "nhập tin",
      "gửi tin",
      "trả lời",
      "comment",
      "message",
      "chat",
      "reply",
      "composer",
      "msg",
    )

  /** Pure scoring helper (higher score = better target). */
  @JvmStatic
  fun scoreCandidate(
    metadata: String,
    boundsBottom: Int,
    screenHeight: Int,
    isPassword: Boolean,
  ): Int {
    val lower = metadata.lowercase(Locale.ROOT)
    var score = 0
    if (CHAT_KEYWORDS.any { lower.contains(it) }) {
      score += 1000
    }
    if (!isPassword) {
      score += 100
    }
    val safeHeight = screenHeight.coerceAtLeast(1)
    val verticalScore = ((boundsBottom.coerceIn(0, safeHeight) * 100L) / safeHeight).toInt()
    score += verticalScore
    return score
  }

  /**
   * Returns the best visible, enabled editable node in the active window, or {@code null} if none
   * exists. Does NOT click or request input focus.
   */
  @JvmStatic
  fun findBestEditBox(service: AccessibilityService): AccessibilityNodeInfoCompat? {
    val rootRaw: AccessibilityNodeInfo = service.rootInActiveWindow ?: return null
    val root = AccessibilityNodeInfoCompat.wrap(rootRaw)
    val screenHeight = service.resources.displayMetrics.heightPixels.coerceAtLeast(1)
    val rect = Rect()

    var bestNode: AccessibilityNodeInfoCompat? = null
    var bestScore = Int.MIN_VALUE
    var visited = 0

    fun dfs(node: AccessibilityNodeInfoCompat, depth: Int) {
      if (visited >= MAX_VISITED_NODES || depth > MAX_DEPTH) return
      visited++

      if (node.isEditable && node.isEnabled && node.isVisibleToUser) {
        node.getBoundsInScreen(rect)
        if (rect.width() > 0 && rect.height() > 0) {
          val metadata = buildString {
            node.hintText?.let { append(it).append(' ') }
            node.contentDescription?.let { append(it).append(' ') }
            node.text?.let { append(it).append(' ') }
            node.viewIdResourceName?.let { append(it) }
          }
          val score = scoreCandidate(metadata, rect.bottom, screenHeight, node.isPassword)
          if (score > bestScore) {
            bestScore = score
            bestNode = node
          }
        }
      }

      val childCount = node.childCount
      for (i in 0 until childCount) {
        val child = node.getChild(i) ?: continue
        dfs(child, depth + 1)
      }
    }

    dfs(root, 0)
    return bestNode
  }
}
