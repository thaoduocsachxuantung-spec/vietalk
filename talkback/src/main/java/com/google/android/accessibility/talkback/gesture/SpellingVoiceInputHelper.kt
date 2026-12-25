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

import android.app.AlertDialog
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.TalkBackService
import com.google.android.accessibility.utils.SharedPreferencesUtils
import java.util.Locale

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
  private const val UPPER_PREFIX_SENTINEL = "\u0000UPPER_NEXT\u0000"
  private const val UPPER_SUFFIX_SENTINEL = "\u0000UPPER_PREV\u0000"
  private const val Y_LONG_SENTINEL = "\u0000Y_LONG\u0000"
  private const val PREF_GUIDE_DISMISSED = "pref_voice_spelling_guide_dismissed"

  private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
  private var isSpellingActive = false
  private var prefixSnapshot = ""
  private var pendingCommitRunnable: Runnable? = null
  private var activeGuideDialog: AlertDialog? = null

  private val MULTI_WORD_PHRASES: List<Pair<String, String>> =
    listOf(
      "dấu cách" to SPACE_SENTINEL,
      "khoảng trắng" to SPACE_SENTINEL,
      "chữ hoa" to UPPER_SUFFIX_SENTINEL,
      "viết hoa" to UPPER_SUFFIX_SENTINEL,
      "upper case" to UPPER_PREFIX_SENTINEL,
      "y dài" to Y_LONG_SENTINEL,
      "i dài" to Y_LONG_SENTINEL,
      "y ngắn" to "i",
      "i ngắn" to "i",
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
      // Uppercase markers.
      "hoa" to UPPER_SUFFIX_SENTINEL,
      "capital" to UPPER_PREFIX_SENTINEL,
      "uppercase" to UPPER_PREFIX_SENTINEL,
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
      "y" to "i",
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

  /**
   * Vietnamese phonetic letter names used ONLY when the user explicitly marks them as uppercase
   * (e.g. "giờ hoa" -> "G", "tờ hoa" -> "T", "bờ hoa" -> "B"), avoiding conflict with English
   * letter names during normal lowercase spelling.
   */
  private val VIETNAMESE_LETTER_FOR_UPPERCASE: Map<String, String> =
    mapOf(
      "bờ" to "b",
      "bê" to "b",
      "cờ" to "c",
      "xê" to "c",
      "đờ" to "d",
      "đê" to "d",
      "dờ" to "d",
      "phờ" to "f",
      "giờ" to "g",
      "gờ" to "g",
      "hờ" to "h",
      "ca" to "k",
      "lờ" to "l",
      "mờ" to "m",
      "nờ" to "n",
      "pờ" to "p",
      "rờ" to "r",
      "sờ" to "s",
      "tờ" to "t",
      "tê" to "t",
      "vờ" to "v",
      "vê" to "v",
      "gi" to "g",
      "dét" to "z",
    )

  /**
   * Shows the first-time usage guide dialog with a "Don't show again" checkbox.
   * Returns {@code true} if the dialog was shown (and [onContinue] will run after dismissal),
   * or {@code false} if the user previously dismissed it.
   */
  @JvmStatic
  fun maybeShowFirstTimeGuide(service: TalkBackService, onContinue: () -> Unit): Boolean {
    val prefs = SharedPreferencesUtils.getSharedPreferences(service)
    if (prefs.getBoolean(PREF_GUIDE_DISMISSED, false)) {
      return false
    }
    activeGuideDialog?.dismiss()
    mainHandler.post {
      val pad = (service.resources.displayMetrics.density * 20).toInt()
      val messageView =
        TextView(service).apply {
          text = service.getString(R.string.voice_spelling_guide_message)
          textSize = 16f
        }
      val checkBox =
        CheckBox(service).apply {
          text = service.getString(R.string.voice_spelling_guide_dont_show)
          setPadding(0, pad / 2, 0, 0)
        }
      val content =
        LinearLayout(service).apply {
          orientation = LinearLayout.VERTICAL
          setPadding(pad, pad / 2, pad, 0)
          addView(messageView)
          addView(checkBox)
        }
      val scroll = ScrollView(service).apply { addView(content) }
      val dialog =
        AlertDialog.Builder(service)
          .setTitle(R.string.voice_spelling_guide_title)
          .setView(scroll)
          .setPositiveButton(R.string.voice_spelling_guide_ok) { d, _ ->
            if (checkBox.isChecked) {
              prefs.edit().putBoolean(PREF_GUIDE_DISMISSED, true).apply()
            }
            d.dismiss()
            activeGuideDialog = null
            onContinue()
          }
          .setOnCancelListener {
            if (checkBox.isChecked) {
              prefs.edit().putBoolean(PREF_GUIDE_DISMISSED, true).apply()
            }
            activeGuideDialog = null
          }
          .create()
      dialog.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
      activeGuideDialog = dialog
      dialog.show()
    }
    return true
  }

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
      val isStartOfSentence =
        prefix.isBlank() ||
          prefix.trimEnd().let { it.endsWith('.') || it.endsWith('!') || it.endsWith('?') } ||
          prefix.endsWith('\n')
      val formatted = format(added, preserveLeadingCapital = isStartOfSentence)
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
  @JvmOverloads
  fun format(raw: String, preserveLeadingCapital: Boolean = false): String {
    if (raw.isBlank()) return ""
    val firstInputLetterUpper =
      preserveLeadingCapital &&
        raw.firstOrNull { it.isLetter() }?.isUpperCase() == true
    var normalized = raw.trim().replace(Regex("\\s+"), " ")
    for ((phrase, replacement) in MULTI_WORD_PHRASES) {
      val regex = Regex("(?i)(?<!\\p{L})${Regex.escape(phrase)}(?!\\p{L})")
      normalized = regex.replace(normalized, " $replacement ")
    }

    val tokens = normalized.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    val pieces = ArrayList<String>(tokens.size)
    var upperNext = false

    for (rawToken in tokens) {
      val lowerRaw = rawToken.lowercase(Locale.ROOT)
      if (rawToken == SPACE_SENTINEL || SINGLE_WORD_MAP[lowerRaw] == SPACE_SENTINEL) {
        upperNext = false
        if (pieces.isNotEmpty() && pieces.last() != " ") {
          pieces.add(" ")
        }
        continue
      }
      if (rawToken == UPPER_PREFIX_SENTINEL || SINGLE_WORD_MAP[lowerRaw] == UPPER_PREFIX_SENTINEL) {
        upperNext = true
        continue
      }
      if (rawToken == UPPER_SUFFIX_SENTINEL || SINGLE_WORD_MAP[lowerRaw] == UPPER_SUFFIX_SENTINEL) {
        val lastIdx = pieces.indexOfLast { it != " " }
        if (lastIdx >= 0) {
          pieces[lastIdx] = uppercasePreviousPiece(pieces[lastIdx])
        }
        continue
      }
      if (rawToken == Y_LONG_SENTINEL) {
        pieces.add(if (upperNext) "Y" else "y")
        upperNext = false
        continue
      }
      val converted = convertToken(rawToken, upperNext)
      upperNext = false
      if (converted.isEmpty()) continue
      pieces.add(converted)
    }

    val out = StringBuilder()
    for (p in pieces) {
      out.append(p)
    }
    if (firstInputLetterUpper && out.isNotEmpty()) {
      val firstLetterIdx = out.indexOfFirst { it.isLetter() }
      if (firstLetterIdx >= 0 && out[firstLetterIdx].isLowerCase()) {
        out.setCharAt(firstLetterIdx, out[firstLetterIdx].uppercaseChar())
      }
    }
    return out.toString().trim()
  }

  private fun uppercasePreviousPiece(piece: String): String {
    val start = piece.indexOfFirst { it.isLetterOrDigit() }
    if (start < 0) return piece
    val end = piece.indexOfLast { it.isLetterOrDigit() }
    val leadingPunct = piece.substring(0, start)
    val core = piece.substring(start, end + 1)
    val trailingPunct = piece.substring(end + 1)
    val lowerCore = core.lowercase(Locale.ROOT)
    val mapped = VIETNAMESE_LETTER_FOR_UPPERCASE[lowerCore] ?: core
    return leadingPunct + mapped.uppercase(Locale.ROOT) + trailingPunct
  }

  private fun convertToken(token: String, uppercase: Boolean): String {
    val start = token.indexOfFirst { it.isLetterOrDigit() }
    if (start < 0) {
      // Pure punctuation / special symbols (e.g. "@", "!", ".", ","): preserve as-is.
      return token
    }
    val end = token.indexOfLast { it.isLetterOrDigit() }
    val leadingPunct = token.substring(0, start)
    val core = token.substring(start, end + 1)
    val trailingPunct = token.substring(end + 1)
    val lowerCore = core.lowercase(Locale.ROOT)
    val mappedCore =
      if (uppercase) {
        (SINGLE_WORD_MAP[lowerCore] ?: VIETNAMESE_LETTER_FOR_UPPERCASE[lowerCore] ?: lowerCore)
          .uppercase(Locale.ROOT)
      } else {
        SINGLE_WORD_MAP[lowerCore] ?: lowerCore
      }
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
