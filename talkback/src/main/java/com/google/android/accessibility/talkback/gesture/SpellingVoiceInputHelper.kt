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
 * <p>Maps each spoken token strictly to a single character: checks common Vietnamese and English
 * phonetic letter names first (e.g. "gi"/"gy"/"jay" -> "j", "giờ"/"gờ" -> "g", "bê"/"bờ" -> "b"),
 * then falls back to the first character of any unrecognized alphabetic token so every word returns
 * exactly one letter. Removes unwanted spaces between tokens, inserts a single space only on
 * "cách" / "dấu cách" / "khoảng trắng" / "space", preserves digits and punctuation/symbols (plus
 * spoken punctuation), supports uppercase markers, and maps bare "y" to "i" while "y dài" produces
 * "y".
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
      "vê kép" to "w",
      "vê đúp" to "w",
      "vê đôi" to "w",
      "đúp bê" to "w",
      "double u" to "w",
      "ích xì" to "x",
      "ếch xì" to "x",
      "ét xì" to "s",
      "em mờ" to "m",
      "en nờ" to "n",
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
      // Keep "y" as short "i"; "y dài" is handled via Y_LONG_SENTINEL above.
      "y" to "i",
      // Common spoken Vietnamese punctuation and special symbols.
      "chấm" to ".",
      "phẩy" to ",",
    )

  /**
   * Vietnamese and English phonetic letter names mapped to a single letter for BOTH lowercase and
   * uppercase spelling. Note: "gi"/"gy" map to "j", while "giờ"/"gờ" map to "g".
   */
  private val LETTER_MAP: Map<String, String> =
    mapOf(
      "ây" to "a",
      "ay" to "a",
      "bờ" to "b",
      "bê" to "b",
      "bee" to "b",
      "cờ" to "c",
      "xê" to "c",
      "see" to "c",
      "sea" to "c",
      "đờ" to "d",
      "đê" to "d",
      "dờ" to "d",
      "dee" to "d",
      "phờ" to "f",
      "ép" to "f",
      "ep" to "f",
      "ef" to "f",
      "eff" to "f",
      "giờ" to "g",
      "gờ" to "g",
      "gê" to "g",
      "gee" to "g",
      "hờ" to "h",
      "hát" to "h",
      "hat" to "h",
      "aitch" to "h",
      "gi" to "j",
      "gy" to "j",
      "jê" to "j",
      "dây" to "j",
      "giây" to "j",
      "jay" to "j",
      "dj" to "j",
      "ca" to "k",
      "kờ" to "k",
      "kê" to "k",
      "kay" to "k",
      "lờ" to "l",
      "el" to "l",
      "ell" to "l",
      "mờ" to "m",
      "em" to "m",
      "nờ" to "n",
      "en" to "n",
      "âu" to "o",
      "oh" to "o",
      "pờ" to "p",
      "pê" to "p",
      "pee" to "p",
      "cu" to "q",
      "quy" to "q",
      "quờ" to "q",
      "cue" to "q",
      "queue" to "q",
      "rờ" to "r",
      "are" to "r",
      "ar" to "r",
      "sờ" to "s",
      "ét" to "s",
      "et" to "s",
      "ess" to "s",
      "tờ" to "t",
      "tê" to "t",
      "tee" to "t",
      "du" to "u",
      "you" to "u",
      "vờ" to "v",
      "vê" to "v",
      "vee" to "v",
      "đúp" to "w",
      "xờ" to "x",
      "ích" to "x",
      "ếch" to "x",
      "ex" to "x",
      "dét" to "z",
      "giét" to "z",
      "zét" to "z",
      "zed" to "z",
      "zee" to "z",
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
      speak(formatted)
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
   * - Strictly maps each spoken letter token to 1 character via [LETTER_MAP], falling back to its
   *   first character for unrecognized alphabetic words (digits are preserved as-is).
   * - Preserves all punctuation and special symbols (and converts spoken Vietnamese punctuation).
   * - Removes unwanted spaces between tokens.
   * - Inserts a single space only for "cách", "dấu cách", "khoảng trắng", or "space".
   * - Maps bare "y" to "i" (i ngắn), "y dài" to "y" (y dài), and "gi"/"gy" to "j".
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
    val mapped = LETTER_MAP[lowerCore] ?: core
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
    val singleCharOrDigit =
      when {
        SINGLE_WORD_MAP.containsKey(lowerCore) -> SINGLE_WORD_MAP.getValue(lowerCore)
        LETTER_MAP.containsKey(lowerCore) -> LETTER_MAP.getValue(lowerCore)
        lowerCore.all { it.isDigit() } -> lowerCore
        else -> lowerCore.substring(0, 1)
      }
    val mappedCore =
      if (uppercase) {
        singleCharOrDigit.uppercase(Locale.ROOT)
      } else {
        singleCharOrDigit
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
