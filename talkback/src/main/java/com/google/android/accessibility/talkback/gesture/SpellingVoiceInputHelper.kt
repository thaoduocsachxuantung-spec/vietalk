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

package com.google.android.accessibility.talkback.gesture;

import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import com.google.android.accessibility.talkback.R;
import com.google.android.accessibility.talkback.TalkBackService;
import java.util.Locale;

/**
 * Offline spelling-mode voice input helper.
 *
 * <p>Uses a standard English letter-name lookup table, preserves punctuation/special characters
 * (and converts common spoken punctuation words), removes unwanted spaces between spelled letters,
 * and inserts a space wherever the user says "cách", "dấu cách", or "space".
 */
object SpellingVoiceInputHelper {
  private const val COMMIT_SETTLE_DELAY_MS = 280L
  private const val SPACE_SENTINEL = "\u0000SPACE\u0000"

  private val mainHandler = Handler(Looper.getMainLooper())
  private var isSpellingActive = false
  private var prefixSnapshot = ""
  private var pendingCommitRunnable: Runnable? = null

  private val MULTI_WORD_PHRASES: List<Pair<String, String>> =
    listOf(
      "dấu cách" to SPACE_SENTINEL,
      "khoảng trắng" to SPACE_SENTINEL,
      "double you" to "w",
      "double u" to "w",
      "double-u" to "w",
      "exclamation point" to "!",
      "exclamation mark" to "!",
      "question mark" to "?",
      "chấm than" to "!",
      "chấm hỏi" to "?",
      "chấm phẩy" to ";",
      "semi colon" to ";",
      "hai chấm" to ":",
      "gạch dưới" to "_",
      "gạch ngang" to "-",
      "gạch chéo" to "/",
      "dấu chấm" to ".",
      "dấu phẩy" to ",",
      "dấu thăng" to "#",
      "dấu sao" to "*",
      "dấu cộng" to "+",
      "dấu bằng" to "=",
      "mở ngoặc" to "(",
      "đóng ngoặc" to ")",
      "open paren" to "(",
      "close paren" to ")",
      "a còng" to "@",
      "at sign" to "@",
    )

  private val SINGLE_WORD_MAP: Map<String, String> =
    mapOf(
      // Word separators.
      "cách" to SPACE_SENTINEL,
      "space" to SPACE_SENTINEL,
      // Standard English letter names (A-Z).
      "ay" to "a",
      "ey" to "a",
      "bee" to "b",
      "be" to "b",
      "see" to "c",
      "cee" to "c",
      "sea" to "c",
      "dee" to "d",
      "ee" to "e",
      "ef" to "f",
      "eff" to "f",
      "gee" to "g",
      "aitch" to "h",
      "etch" to "h",
      "eye" to "i",
      "jay" to "j",
      "kay" to "k",
      "el" to "l",
      "ell" to "l",
      "em" to "m",
      "en" to "n",
      "oh" to "o",
      "pee" to "p",
      "pea" to "p",
      "cue" to "q",
      "queue" to "q",
      "ar" to "r",
      "are" to "r",
      "ess" to "s",
      "tee" to "t",
      "tea" to "t",
      "you" to "u",
      "vee" to "v",
      "doubleu" to "w",
      "ex" to "x",
      "why" to "y",
      "zee" to "z",
      "zed" to "z",
      // Common spoken punctuation and special symbols.
      "chấm" to ".",
      "dot" to ".",
      "period" to ".",
      "phẩy" to ",",
      "comma" to ",",
      "semicolon" to ";",
      "colon" to ":",
      "underscore" to "_",
      "hyphen" to "-",
      "dash" to "-",
      "slash" to "/",
      "at" to "@",
      "hashtag" to "#",
      "hash" to "#",
      "asterisk" to "*",
      "star" to "*",
      "plus" to "+",
      "equals" to "=",
    )

  @JvmStatic fun isActive(): Boolean = isSpellingActive

  @JvmStatic
  fun cancelSession() {
    pendingCommitRunnable?.let(mainHandler::removeCallbacks)
    pendingCommitRunnable = null
    prefixSnapshot = ""
    isSpellingActive = false
  }

  @JvmStatic
  fun startSession(editor: AccessibilityNodeInfoCompat?) {
    pendingCommitRunnable?.let(mainHandler::removeCallbacks)
    pendingCommitRunnable = null
    prefixSnapshot = readEditorText(editor)
    isSpellingActive = true
  }

  @JvmStatic
  fun finishSession(
    service: TalkBackService,
    editorSupplier: () -> AccessibilityNodeInfoCompat?,
    speak: (String) -> Unit,
  ) {
    if (!isSpellingActive) {
      speak(service.getString(R.string.voice_spelling_cancelled))
      return
    }
    val prefix = prefixSnapshot
    isSpellingActive = false
    prefixSnapshot = ""
    pendingCommitRunnable?.let(mainHandler::removeCallbacks)

    val task = Runnable {
      pendingCommitRunnable = null
      val editor = editorSupplier()
      if (editor == null) {
        speak(service.getString(R.string.voice_spelling_cancelled))
        return@Runnable
      }
      runCatching { editor.refresh() }
      val currentText = readEditorText(editor)
      val added = extractAddedSuffix(prefix, currentText)
      if (added.isEmpty()) {
        speak(service.getString(R.string.voice_spelling_cancelled))
        return@Runnable
      }
      val formatted = format(added)
      if (formatted.isEmpty()) {
        speak(service.getString(R.string.voice_spelling_cancelled))
        return@Runnable
      }
      val finalText =
        if (prefix.isNotEmpty() && currentText.startsWith(prefix)) {
          prefix + formatted
        } else {
          formatted
        }
      setTextAndMoveCursorToEnd(editor, finalText)
      speak(service.getString(R.string.voice_spelling_finished, formatted))
    }
    pendingCommitRunnable = task
    mainHandler.postDelayed(task, COMMIT_SETTLE_DELAY_MS)
  }

  @JvmStatic
  fun extractAddedSuffix(before: String, after: String): String {
    if (before.isEmpty()) return after
    if (after.startsWith(before)) return after.substring(before.length)
    return ""
  }

  /**
   * Formats dictated spelling text:
   * - Converts standard English letter names and spoken punctuation to characters.
   * - Preserves all punctuation and special symbols.
   * - Removes unwanted spaces between letters/characters.
   * - Inserts a single space for "cách", "dấu cách", "khoảng trắng", or "space".
   */
  @JvmStatic
  fun format(raw: String): String {
    if (raw.isBlank()) return ""
    var normalized = raw.trim().replace(Regex("\\s+"), " ")
    for ((phrase, replacement) in MULTI_WORD_PHRASES) {
      val regex = Regex("(?i)(?<!\\p{L})${Regex.escape(phrase)}(?!\\p{L})")
      normalized = regex.replace(normalized, " $replacement ")
    }

    val tokens = normalized.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    val out = StringBuilder()
    var pendingSpace = false

    for (rawToken in tokens) {
      if (rawToken == SPACE_SENTINEL) {
        if (out.isNotEmpty()) {
          pendingSpace = true
        }
        continue
      }
      val converted = convertToken(rawToken)
      if (converted.isEmpty()) continue
      if (pendingSpace && out.isNotEmpty()) {
        out.append(' ')
        pendingSpace = false
      }
      out.append(converted)
    }
    return out.toString().trim()
  }

  private fun convertToken(token: String): String {
    val start = token.indexOfFirst { it.isLetterOrDigit() }
    if (start < 0) {
      // Pure punctuation / special symbols (e.g. "@", "!", ".", ","): preserve as-is.
      return token
    }
    val end = token.indexOfLast { it.isLetterOrDigit() }
    val leadingPunct = token.substring(0, start)
    val core = token.substring(start, end + 1)
    val trailingPunct = token.substring(end + 1)
    val mappedCore = SINGLE_WORD_MAP[core.lowercase(Locale.ROOT)] ?: core
    return leadingPunct + mappedCore + trailingPunct
  }

  private fun readEditorText(editor: AccessibilityNodeInfoCompat?): String {
    if (editor == null) return ""
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && editor.isShowingHintText) {
      return ""
    }
    return editor.text?.toString().orEmpty()
  }

  private fun setTextAndMoveCursorToEnd(editor: AccessibilityNodeInfoCompat, text: String) {
    val setArgs =
      Bundle().apply {
        putCharSequence(AccessibilityNodeInfoCompat.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
      }
    editor.performAction(AccessibilityNodeInfoCompat.ACTION_SET_TEXT, setArgs)

    val selArgs =
      Bundle().apply {
        putInt(AccessibilityNodeInfoCompat.ACTION_ARGUMENT_SELECTION_START_INT, text.length)
        putInt(AccessibilityNodeInfoCompat.ACTION_ARGUMENT_SELECTION_END_INT, text.length)
      }
    editor.performAction(AccessibilityNodeInfoCompat.ACTION_SET_SELECTION, selArgs)
  }
}
