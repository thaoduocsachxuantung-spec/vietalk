/*
 * Copyright 2026 VietTalk contributors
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

package com.google.android.accessibility.talkback.keyboard;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import com.google.android.accessibility.talkback.Feedback;
import com.google.android.accessibility.talkback.Pipeline;
import com.google.android.accessibility.talkback.R;
import com.google.android.accessibility.talkback.menurules.DeleteModeHelper;
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils;
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED;
import com.google.android.accessibility.utils.SharedPreferencesUtils;
import com.google.android.accessibility.utils.output.FeedbackItem;
import com.google.android.accessibility.utils.output.SpeechCleanupUtils;
import com.google.android.accessibility.utils.output.SpeechController;
import com.google.android.accessibility.utils.output.SpeechController.SpeakOptions;
import java.lang.ref.WeakReference;
import java.util.Locale;

/**
 * Deletes text word-by-word when the user holds the Delete/Backspace key on any on-screen keyboard.
 *
 * Timing is intentionally slow and safe to avoid accidental deletions:
 * - Hold for [INITIAL_HOLD_DELAY_MS] (1.0 s) before erasing the first word.
 * - While continuing to hold, erase one more word every [REPEAT_INTERVAL_MS] (0.75 s).
 * - Quick taps still delete a single character normally via the keyboard.
 */
object BackspaceWordDeleteHelper {
  const val INITIAL_HOLD_DELAY_MS = 2000L
  const val REPEAT_INTERVAL_MS = 1000L

  private const val MAX_DELETE_LABEL_LENGTH = 28

  private val DELETE_ID_SUFFIXES =
    setOf(
      "key_pos_del",
      "key_pos_delete",
      "key_pos_backspace",
      "delete_key",
      "backspace_key",
      "btn_delete",
      "btn_backspace",
      "key_delete",
      "key_backspace",
      "sym_keyboard_delete",
      "del_key",
      "erase_key",
    )

  private val REJECTED_LABEL_PHRASES =
    listOf(
      "delete all",
      "clear all",
      "xóa tất cả",
      "xoá tất cả",
      "xóa hết",
      "xoá hết",
      "đã xóa",
      "đã xoá",
      "deleted",
    )

  private val EXACT_DELETE_LABELS =
    setOf(
      "delete",
      "backspace",
      "del",
      "erase",
      "xóa",
      "xoá",
      "xóa lùi",
      "xoá lùi",
      "phím xóa",
      "phím xoá",
      "nút xóa",
      "nút xoá",
      "xoá ký tự",
      "xóa ký tự",
      "lùi lại",
      "xóa chữ",
      "xoá chữ",
    )

  private val DELETE_LABEL_WORDS =
    setOf(
      "delete",
      "backspace",
      "erase",
      "xóa",
      "xoá",
    )

  private val mainHandler = Handler(Looper.getMainLooper())
  private var serviceRef: WeakReference<AccessibilityService>? = null
  private var pipelineRef: WeakReference<Pipeline.FeedbackReturner>? = null
  private var activeRunnable: Runnable? = null
  private var hasTriggered = false

  @JvmStatic
  fun attach(service: AccessibilityService, pipeline: Pipeline.FeedbackReturner) {
    serviceRef = WeakReference(service)
    pipelineRef = WeakReference(pipeline)
  }

  @JvmStatic
  fun detach() {
    cancel()
    serviceRef = null
    pipelineRef = null
  }

  @JvmStatic
  fun isEnabled(context: Context?): Boolean {
    if (context == null) return false
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    return SharedPreferencesUtils.getBooleanPref(
      prefs,
      context.resources,
      R.string.pref_backspace_hold_delete_word_key,
      R.bool.pref_backspace_hold_delete_word_default,
    )
  }

  @JvmStatic
  fun isDeleteKey(node: AccessibilityNodeInfoCompat?): Boolean {
    if (node == null) return false
    val inKeyboard =
      AccessibilityNodeInfoUtils.isKeyboard(node) ||
        node.window?.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
        node.isTextEntryKey
    if (!inKeyboard) return false

    val viewId = node.viewIdResourceName?.lowercase(Locale.ROOT)
    if (!viewId.isNullOrEmpty()) {
      val idName = viewId.substringAfterLast('/')
      if (idName.contains("delete_all") || idName.contains("clear_all")) {
        return false
      }
      if (idName in DELETE_ID_SUFFIXES) {
        return true
      }
    }

    return matchesDeleteLabel(node.contentDescription) || matchesDeleteLabel(node.text)
  }

  @JvmStatic
  fun startHold(context: Context, onWordDeleted: Runnable?) {
    cancel()
    if (!isEnabled(context)) return

    val appContext = context.applicationContext
    val runnable =
      object : Runnable {
        override fun run() {
          if (activeRunnable !== this) return
          if (!isEnabled(appContext)) {
            cancel()
            return
          }
          val deleted = deletePreviousWord(appContext)
          if (!deleted) {
            // Stop repeating when there is nothing left to delete or field is unsupported.
            activeRunnable = null
            return
          }
          hasTriggered = true
          onWordDeleted?.run()
          mainHandler.postDelayed(this, REPEAT_INTERVAL_MS)
        }
      }
    activeRunnable = runnable
    mainHandler.postDelayed(runnable, INITIAL_HOLD_DELAY_MS)
  }

  @JvmStatic
  fun cancel() {
    activeRunnable?.let { mainHandler.removeCallbacks(it) }
    activeRunnable = null
    hasTriggered = false
  }

  /**
   * Cancels any active hold loop and returns whether at least one word was deleted during it.
   * Callers use this on finger lift to suppress an extra single-character delete click.
   */
  @JvmStatic
  fun cancelAndWasTriggered(): Boolean {
    val triggered = hasTriggered
    cancel()
    return triggered
  }

  private fun matchesDeleteLabel(raw: CharSequence?): Boolean {
    val normalized = raw?.toString()?.trim()?.lowercase(Locale.ROOT) ?: return false
    if (normalized.isEmpty() || normalized.length > MAX_DELETE_LABEL_LENGTH) return false
    if (REJECTED_LABEL_PHRASES.any { normalized.contains(it) }) return false
    if (normalized in EXACT_DELETE_LABELS) return true
    val tokens = normalized.split(' ', '\t', ',', '.', '-', '_', '/')
    return tokens.any { it in DELETE_LABEL_WORDS }
  }

  private fun deletePreviousWord(context: Context): Boolean {
    val service = serviceRef?.get() ?: return false
    val rawFocused = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
    val node = AccessibilityNodeInfoCompat.wrap(rawFocused)

    if (!node.isEditable || node.isPassword || node.isShowingHintText) {
      return false
    }
    if (!supportsSetText(node)) {
      return false
    }

    val text = node.text?.toString() ?: return false
    if (text.isEmpty()) return false

    val plan = computeWordDeletion(text, node.textSelectionStart, node.textSelectionEnd, hasTriggered)
    when (plan) {
      is DeletionPlan.NothingToDelete -> return false
      is DeletionPlan.StoppedAtPunctuation -> {
        announcePunctuation(context, plan.punctuation)
        return false
      }
      is DeletionPlan.StoppedAtNewline -> {
        announceText(context, context.getString(R.string.backspace_stopped_at_newline))
        return false
      }
      is DeletionPlan.Delete -> {
        DeleteModeHelper.markSuppressNextTextEvent()
        val args =
          Bundle().apply {
            putCharSequence(
              AccessibilityNodeInfoCompat.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
              plan.updatedText,
            )
          }
        if (!node.performAction(AccessibilityNodeInfoCompat.ACTION_SET_TEXT, args)) {
          DeleteModeHelper.clearSuppressNextTextEvent()
          return false
        }

        val selArgs =
          Bundle().apply {
            putInt(AccessibilityNodeInfoCompat.ACTION_ARGUMENT_SELECTION_START_INT, plan.newCursor)
            putInt(AccessibilityNodeInfoCompat.ACTION_ARGUMENT_SELECTION_END_INT, plan.newCursor)
          }
        node.performAction(AccessibilityNodeInfoCompat.ACTION_SET_SELECTION, selArgs)

        announceDeleted(context, plan.deletedPiece)
        return true
      }
    }
  }

  internal sealed class DeletionPlan {
    object NothingToDelete : DeletionPlan()
    object StoppedAtNewline : DeletionPlan()
    data class StoppedAtPunctuation(val punctuation: Char) : DeletionPlan()
    data class Delete(val updatedText: String, val newCursor: Int, val deletedPiece: String) :
      DeletionPlan()
  }

  internal fun computeWordDeletion(
    text: String,
    rawStart: Int,
    rawEnd: Int,
    isRepeatTick: Boolean,
  ): DeletionPlan {
    if (text.isEmpty()) return DeletionPlan.NothingToDelete
    if (rawStart < 0 && rawEnd < 0) return DeletionPlan.NothingToDelete

    var cutStart: Int
    var cutEnd: Int
    if (rawStart >= 0 && rawEnd >= 0 && rawStart != rawEnd) {
      cutStart = minOf(rawStart, rawEnd).coerceIn(0, text.length)
      cutEnd = maxOf(rawStart, rawEnd).coerceIn(cutStart, text.length)
    } else {
      val cursor = (if (rawStart >= 0) rawStart else rawEnd).coerceIn(0, text.length)
      if (cursor <= 0) return DeletionPlan.NothingToDelete

      // During a continuous hold, stop before punctuation or newline and read it aloud instead of
      // erasing it. Lifting the finger and holding again starts with isRepeatTick=false so the user
      // can intentionally erase that punctuation mark or newline.
      if (isRepeatTick) {
        var check = cursor
        while (check > 0 && isHorizontalSpace(text[check - 1])) {
          check--
        }
        if (check > 0) {
          val ch = text[check - 1]
          if (ch == '\n' || ch == '\r') {
            return DeletionPlan.StoppedAtNewline
          }
          if (isPunctuation(ch)) {
            return DeletionPlan.StoppedAtPunctuation(ch)
          }
        }
      }

      cutEnd = cursor
      cutStart = findWordStart(text, cursor)
    }

    if (cutStart >= cutEnd) return DeletionPlan.NothingToDelete

    val deletedPiece = text.substring(cutStart, cutEnd)
    var prefix = text.substring(0, cutStart)
    var suffix = text.substring(cutEnd)

    // Ensure at most one space remains at the cursor between adjacent words after deletion.
    if (prefix.isNotEmpty() && suffix.isNotEmpty()) {
      val prefixTrailingSpaces = prefix.length - prefix.trimEnd(' ').length
      val suffixLeadingSpaces = suffix.length - suffix.trimStart(' ').length
      if (prefixTrailingSpaces > 0 && suffixLeadingSpaces > 0) {
        prefix = prefix.dropLast(prefixTrailingSpaces - 1)
        suffix = suffix.drop(suffixLeadingSpaces)
      } else if (prefixTrailingSpaces > 1) {
        prefix = prefix.dropLast(prefixTrailingSpaces - 1)
      } else if (suffixLeadingSpaces > 1) {
        suffix = suffix.drop(suffixLeadingSpaces - 1)
      }
    }

    val updatedText = prefix + suffix
    val newCursor = prefix.length
    return DeletionPlan.Delete(updatedText, newCursor, deletedPiece)
  }

  private fun supportsSetText(node: AccessibilityNodeInfoCompat): Boolean {
    return AccessibilityNodeInfoUtils.supportsAction(
      node,
      AccessibilityNodeInfoCompat.ACTION_SET_TEXT,
    )
  }

  private fun isHorizontalSpace(c: Char): Boolean = c == ' ' || c == '\t'

  private fun findWordStart(text: String, pos: Int): Int {
    var i = pos.coerceIn(0, text.length)
    while (i > 0 && isHorizontalSpace(text[i - 1])) {
      i--
    }
    if (i > 0 && (text[i - 1] == '\n' || text[i - 1] == '\r' || isPunctuation(text[i - 1]))) {
      return i - 1
    }
    while (i > 0 && !text[i - 1].isWhitespace() && !isPunctuation(text[i - 1])) {
      i--
    }
    return i
  }

  internal fun isPunctuation(c: Char): Boolean {
    val type = Character.getType(c)
    return type == Character.CONNECTOR_PUNCTUATION.toInt() ||
      type == Character.DASH_PUNCTUATION.toInt() ||
      type == Character.START_PUNCTUATION.toInt() ||
      type == Character.END_PUNCTUATION.toInt() ||
      type == Character.INITIAL_QUOTE_PUNCTUATION.toInt() ||
      type == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
      type == Character.OTHER_PUNCTUATION.toInt()
  }

  private fun announcePunctuation(context: Context, punctuation: Char) {
    val spoken = SpeechCleanupUtils.cleanUp(context, punctuation.toString()).toString()
    announceText(context, spoken)
  }

  private fun announceText(context: Context, spoken: String) {
    val pipeline = pipelineRef?.get() ?: return
    val options =
      SpeakOptions.create()
        .setQueueMode(SpeechController.QUEUE_MODE_INTERRUPT)
        .setFlags(FeedbackItem.FLAG_FORCE_FEEDBACK_ALL or FeedbackItem.FLAG_NO_HISTORY)
    pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.speech(spoken, options).sound(R.raw.tick))
  }

  private fun announceDeleted(context: Context, deletedPiece: String) {
    val pipeline = pipelineRef?.get() ?: return
    val trimmed = deletedPiece.trim()
    val feedbackPart =
      if (trimmed.isNotEmpty()) {
        val options =
          SpeakOptions.create()
            .setQueueMode(SpeechController.QUEUE_MODE_INTERRUPT)
            .setFlags(FeedbackItem.FLAG_FORCE_FEEDBACK_ALL or FeedbackItem.FLAG_NO_HISTORY)
        Feedback.speech(context.getString(R.string.edittext_deleted_announcement, trimmed), options)
          .sound(R.raw.tick)
      } else {
        Feedback.sound(R.raw.tick)
      }
    pipeline.returnFeedback(EVENT_ID_UNTRACKED, feedbackPart)
  }
}
