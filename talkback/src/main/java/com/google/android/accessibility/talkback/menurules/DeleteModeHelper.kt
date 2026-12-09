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

package com.google.android.accessibility.talkback.menurules

import android.content.Context
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED

enum class EditDeleteMode {
  OFF,
  WORD,
  SENTENCE,
}

/**
 * Manages mutually exclusive "Delete by word" and "Delete by sentence" modes for the currently
 * focused EditText. Always resets to OFF when accessibility focus moves to another element.
 */
object DeleteModeHelper {
  private var mode: EditDeleteMode = EditDeleteMode.OFF
  private var targetNode: AccessibilityNodeInfoCompat? = null
  private var suppressNextTextEvent = false

  @JvmStatic
  fun isWordModeActive(node: AccessibilityNodeInfoCompat?): Boolean =
    mode == EditDeleteMode.WORD && isSameNode(node)

  @JvmStatic
  fun isSentenceModeActive(node: AccessibilityNodeInfoCompat?): Boolean =
    mode == EditDeleteMode.SENTENCE && isSameNode(node)

  @JvmStatic
  fun toggleWordMode(
    context: Context,
    pipeline: Pipeline.FeedbackReturner,
    node: AccessibilityNodeInfoCompat?,
  ) {
    val next = if (isWordModeActive(node)) EditDeleteMode.OFF else EditDeleteMode.WORD
    mode = next
    targetNode = if (next == EditDeleteMode.OFF) null else node
    val msgRes =
      if (next == EditDeleteMode.WORD) R.string.edittext_delete_word_turned_on
      else R.string.edittext_delete_word_turned_off
    pipeline.returnFeedback(
      EVENT_ID_UNTRACKED,
      Feedback.requestedSpeech(context.getString(msgRes)),
    )
  }

  @JvmStatic
  fun deleteFromCursorToStart(
    context: Context,
    pipeline: Pipeline.FeedbackReturner,
    node: AccessibilityNodeInfoCompat?,
  ): Boolean {
    if (node == null) return false
    val text = node.text?.toString() ?: return false
    val rawStart = node.textSelectionStart
    val cursor = (if (rawStart >= 0) rawStart else 0).coerceIn(0, text.length)
    if (cursor == 0) return false
    val deleted = text.substring(0, cursor)
    val remaining = text.substring(cursor)
    return applyTextEdit(context, pipeline, node, remaining, 0, deleted)
  }

  @JvmStatic
  fun deleteFromCursorToEnd(
    context: Context,
    pipeline: Pipeline.FeedbackReturner,
    node: AccessibilityNodeInfoCompat?,
  ): Boolean {
    if (node == null) return false
    val text = node.text?.toString() ?: return false
    val rawEnd = if (node.textSelectionEnd >= 0) node.textSelectionEnd else node.textSelectionStart
    val cursor = (if (rawEnd >= 0) rawEnd else text.length).coerceIn(0, text.length)
    if (cursor >= text.length) return false
    val deleted = text.substring(cursor)
    val remaining = text.substring(0, cursor)
    return applyTextEdit(context, pipeline, node, remaining, cursor, deleted)
  }

  private fun applyTextEdit(
    context: Context,
    pipeline: Pipeline.FeedbackReturner,
    node: AccessibilityNodeInfoCompat,
    updatedText: String,
    newCursor: Int,
    deletedPiece: String,
  ): Boolean {
    suppressNextTextEvent = true
    val args =
      Bundle().apply {
        putCharSequence(
          AccessibilityNodeInfoCompat.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
          updatedText,
        )
      }
    if (node.performAction(AccessibilityNodeInfoCompat.ACTION_SET_TEXT, args)) {
      val selArgs =
        Bundle().apply {
          putInt(AccessibilityNodeInfoCompat.ACTION_ARGUMENT_SELECTION_START_INT, newCursor)
          putInt(AccessibilityNodeInfoCompat.ACTION_ARGUMENT_SELECTION_END_INT, newCursor)
        }
      node.performAction(AccessibilityNodeInfoCompat.ACTION_SET_SELECTION, selArgs)
      if (deletedPiece.isNotBlank()) {
        pipeline.returnFeedback(
          EVENT_ID_UNTRACKED,
          Feedback.requestedSpeech(
            context.getString(R.string.edittext_deleted_announcement, deletedPiece.trim())
          ),
        )
      }
      return true
    }
    suppressNextTextEvent = false
    return false
  }

  @JvmStatic
  fun toggleSentenceMode(
    context: Context,
    pipeline: Pipeline.FeedbackReturner,
    node: AccessibilityNodeInfoCompat?,
  ) {
    val next = if (isSentenceModeActive(node)) EditDeleteMode.OFF else EditDeleteMode.SENTENCE
    mode = next
    targetNode = if (next == EditDeleteMode.OFF) null else node
    val msgRes =
      if (next == EditDeleteMode.SENTENCE) R.string.edittext_delete_sentence_turned_on
      else R.string.edittext_delete_sentence_turned_off
    pipeline.returnFeedback(
      EVENT_ID_UNTRACKED,
      Feedback.requestedSpeech(context.getString(msgRes)),
    )
  }

  @JvmStatic
  fun deleteFromCursorToStart(
    context: Context,
    pipeline: Pipeline.FeedbackReturner,
    node: AccessibilityNodeInfoCompat?,
  ): Boolean {
    if (node == null) return false
    val text = node.text?.toString() ?: return false
    val rawStart = node.textSelectionStart
    val cursor = (if (rawStart >= 0) rawStart else 0).coerceIn(0, text.length)
    if (cursor == 0) return false
    val deleted = text.substring(0, cursor)
    val remaining = text.substring(cursor)
    return applyTextEdit(context, pipeline, node, remaining, 0, deleted)
  }

  @JvmStatic
  fun deleteFromCursorToEnd(
    context: Context,
    pipeline: Pipeline.FeedbackReturner,
    node: AccessibilityNodeInfoCompat?,
  ): Boolean {
    if (node == null) return false
    val text = node.text?.toString() ?: return false
    val rawEnd = if (node.textSelectionEnd >= 0) node.textSelectionEnd else node.textSelectionStart
    val cursor = (if (rawEnd >= 0) rawEnd else text.length).coerceIn(0, text.length)
    if (cursor >= text.length) return false
    val deleted = text.substring(cursor)
    val remaining = text.substring(0, cursor)
    return applyTextEdit(context, pipeline, node, remaining, cursor, deleted)
  }

  private fun applyTextEdit(
    context: Context,
    pipeline: Pipeline.FeedbackReturner,
    node: AccessibilityNodeInfoCompat,
    updatedText: String,
    newCursor: Int,
    deletedPiece: String,
  ): Boolean {
    suppressNextTextEvent = true
    val args =
      Bundle().apply {
        putCharSequence(
          AccessibilityNodeInfoCompat.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
          updatedText,
        )
      }
    if (node.performAction(AccessibilityNodeInfoCompat.ACTION_SET_TEXT, args)) {
      val selArgs =
        Bundle().apply {
          putInt(AccessibilityNodeInfoCompat.ACTION_ARGUMENT_SELECTION_START_INT, newCursor)
          putInt(AccessibilityNodeInfoCompat.ACTION_ARGUMENT_SELECTION_END_INT, newCursor)
        }
      node.performAction(AccessibilityNodeInfoCompat.ACTION_SET_SELECTION, selArgs)
      if (deletedPiece.isNotBlank()) {
        pipeline.returnFeedback(
          EVENT_ID_UNTRACKED,
          Feedback.requestedSpeech(
            context.getString(R.string.edittext_deleted_announcement, deletedPiece.trim())
          ),
        )
      }
      return true
    }
    suppressNextTextEvent = false
    return false
  }

  @JvmStatic
  fun reset() {
    mode = EditDeleteMode.OFF
    targetNode = null
  }

  @JvmStatic
  fun onAccessibilityEvent(
    context: Context,
    pipeline: Pipeline.FeedbackReturner?,
    event: AccessibilityEvent,
  ) {
    if (mode == EditDeleteMode.OFF) return

    when (event.eventType) {
      AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED -> {
        val raw = event.source ?: return
        val focused = AccessibilityNodeInfoCompat.wrap(raw)
        val winType = focused.window?.type ?: AccessibilityWindowInfo.TYPE_APPLICATION
        // Keep mode active while typing on the soft keyboard or staying on the same EditText.
        if (winType != AccessibilityWindowInfo.TYPE_INPUT_METHOD && !isSameNode(focused)) {
          reset()
        }
      }
      AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
        if (suppressNextTextEvent) {
          suppressNextTextEvent = false
          return
        }
        // Trigger when the user presses Backspace/Delete removing 1 character.
        if (event.removedCount != 1 || event.addedCount != 0) return
        val source = event.source?.let(AccessibilityNodeInfoCompat::wrap) ?: targetNode ?: return
        if (!isSameNode(source)) return

        val before = event.beforeText?.toString() ?: return
        val cursorAfterSingleDelete = event.fromIndex.coerceIn(0, before.length)
        val cutStart =
          if (mode == EditDeleteMode.WORD) {
            findWordStart(before, cursorAfterSingleDelete)
          } else {
            findSentenceStart(before, cursorAfterSingleDelete)
          }
        val origEnd = (event.fromIndex + 1).coerceIn(cutStart, before.length)
        val deletedPiece = before.substring(cutStart, origEnd)
        val updatedText = before.substring(0, cutStart) + before.substring(origEnd)

        suppressNextTextEvent = true
        val args =
          Bundle().apply {
            putCharSequence(
              AccessibilityNodeInfoCompat.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
              updatedText,
            )
          }
        if (source.performAction(AccessibilityNodeInfoCompat.ACTION_SET_TEXT, args)) {
          val selArgs =
            Bundle().apply {
              putInt(AccessibilityNodeInfoCompat.ACTION_ARGUMENT_SELECTION_START_INT, cutStart)
              putInt(AccessibilityNodeInfoCompat.ACTION_ARGUMENT_SELECTION_END_INT, cutStart)
            }
          source.performAction(AccessibilityNodeInfoCompat.ACTION_SET_SELECTION, selArgs)
          if (pipeline != null && deletedPiece.isNotBlank()) {
            pipeline.returnFeedback(
              EVENT_ID_UNTRACKED,
              Feedback.requestedSpeech(
                context.getString(R.string.edittext_deleted_announcement, deletedPiece.trim())
              ),
            )
          }
        } else {
          suppressNextTextEvent = false
        }
      }
    }
  }

  private fun isSameNode(node: AccessibilityNodeInfoCompat?): Boolean {
    val target = targetNode ?: return false
    if (node == null) return false
    return node == target
  }

  private fun findWordStart(text: String, pos: Int): Int {
    var i = pos.coerceIn(0, text.length)
    while (i > 0 && text[i - 1].isWhitespace()) {
      i--
    }
    while (i > 0 && !text[i - 1].isWhitespace()) {
      i--
    }
    return i
  }

  private fun findSentenceStart(text: String, pos: Int): Int {
    var i = pos.coerceIn(0, text.length)
    while (i > 0 && (text[i - 1].isWhitespace() || text[i - 1] in ".!?\n")) {
      i--
    }
    while (i > 0 && text[i - 1] !in ".!?\n") {
      i--
    }
    while (i < pos && text[i].isWhitespace()) {
      i++
    }
    return i
  }
}
