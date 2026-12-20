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

package com.google.android.accessibility.talkback.keyboard

import android.content.Context
import android.text.SpannableString
import android.text.Spanned
import android.text.style.LocaleSpan
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils
import com.google.android.accessibility.utils.SharedPreferencesUtils
import com.google.android.accessibility.utils.SpannableUtils.SourceTextSpan
import com.google.android.accessibility.utils.output.CapitalLetterSpan
import java.util.LinkedHashMap
import java.util.Locale
import org.json.JSONObject

/**
 * Replaces spoken pronunciation of configured single-character keyboard keys (e.g. "b"/"B" -> "bờ",
 * "c"/"C" -> "cờ") across all on-screen keyboards without affecting normal text reading.
 */
object KeyboardKeyAliasHelper {
  @Volatile private var cachedMap: Map<String, String>? = null

  private fun defaultMap(): LinkedHashMap<String, String> =
    linkedMapOf(
      "b" to "bờ",
      "c" to "cờ",
    )

  @JvmStatic
  fun isEnabled(context: Context): Boolean {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    return SharedPreferencesUtils.getBooleanPref(
      prefs,
      context.resources,
      R.string.pref_keyboard_custom_pronunciation_key,
      R.bool.pref_keyboard_custom_pronunciation_default,
    )
  }

  @JvmStatic
  fun getAliasMap(context: Context): Map<String, String> {
    cachedMap?.let { return it }
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val raw = prefs.getString(context.getString(R.string.pref_keyboard_custom_pronunciation_map_key), null)
    val loaded =
      if (raw.isNullOrBlank()) {
        defaultMap()
      } else {
        parseJson(raw)
      }
    cachedMap = loaded
    return loaded
  }

  @JvmStatic
  fun putAlias(context: Context, keyChar: String, pronunciation: String) {
    val normalizedKey = keyChar.trim().lowercase(Locale.ROOT)
    val normalizedValue = pronunciation.trim()
    if (normalizedKey.length != 1 || normalizedValue.isEmpty()) return
    val updated = LinkedHashMap(getAliasMap(context))
    updated[normalizedKey] = normalizedValue
    saveMap(context, updated)
  }

  @JvmStatic
  fun removeAlias(context: Context, keyChar: String) {
    val normalizedKey = keyChar.trim().lowercase(Locale.ROOT)
    val updated = LinkedHashMap(getAliasMap(context))
    if (updated.remove(normalizedKey) != null) {
      saveMap(context, updated)
    }
  }

  @JvmStatic
  fun resetDefaults(context: Context) {
    saveMap(context, defaultMap())
  }

  @JvmStatic
  fun maybeAliasKeyboardKey(
    context: Context,
    node: AccessibilityNodeInfoCompat?,
    rawText: CharSequence?,
  ): CharSequence? {
    if (rawText == null || node == null || !isEnabled(context)) {
      return rawText
    }
    val inKeyboard =
      AccessibilityNodeInfoUtils.isKeyboard(node) ||
        node.window?.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
        node.isTextEntryKey
    if (!inKeyboard) {
      return rawText
    }
    val trimmed = rawText.toString().trim()
    val aliasMap = getAliasMap(context)
    if (trimmed.length == 1) {
      val replacement = aliasMap[trimmed.lowercase(Locale.ROOT)] ?: return rawText
      return copySpansToReplacement(rawText, replacement)
    }
    // Handle uppercase keys already formatted with template_capital_letter (e.g. "chữ hoa B").
    val sentinel = "\u0000"
    val capitalTemplate = context.getString(R.string.template_capital_letter, sentinel)
    val sentinelIndex = capitalTemplate.indexOf(sentinel)
    if (sentinelIndex >= 0) {
      val prefix = capitalTemplate.substring(0, sentinelIndex)
      val suffix = capitalTemplate.substring(sentinelIndex + sentinel.length)
      if (
        trimmed.length >= prefix.length + suffix.length &&
          trimmed.startsWith(prefix) &&
          trimmed.endsWith(suffix)
      ) {
        val inner = trimmed.substring(prefix.length, trimmed.length - suffix.length).trim()
        if (inner.length == 1) {
          val replacement = aliasMap[inner.lowercase(Locale.ROOT)] ?: return rawText
          val formatted = context.getString(R.string.template_capital_letter, replacement)
          return copySpansToReplacement(rawText, formatted)
        }
      }
    }
    return rawText
  }

  private fun copySpansToReplacement(original: CharSequence, replacement: String): CharSequence {
    if (original !is Spanned) {
      return replacement
    }
    val spans = original.getSpans(0, original.length, Any::class.java)
    if (spans.isNullOrEmpty()) {
      return replacement
    }
    val result = SpannableString(replacement)
    for (span in spans) {
      if (span is CapitalLetterSpan || span is LocaleSpan || span is SourceTextSpan) {
        result.setSpan(span, 0, result.length, original.getSpanFlags(span))
      }
    }
    return result
  }

  private fun saveMap(context: Context, map: Map<String, String>) {
    val json = JSONObject()
    for ((k, v) in map) {
      json.put(k, v)
    }
    SharedPreferencesUtils.getSharedPreferences(context)
      .edit()
      .putString(context.getString(R.string.pref_keyboard_custom_pronunciation_map_key), json.toString())
      .apply()
    cachedMap = LinkedHashMap(map)
  }

  private fun parseJson(raw: String): LinkedHashMap<String, String> {
    val result = LinkedHashMap<String, String>()
    runCatching {
      val json = JSONObject(raw)
      val keys = json.keys()
      while (keys.hasNext()) {
        val k = keys.next().trim().lowercase(Locale.ROOT)
        val v = json.optString(k, "").trim()
        if (k.length == 1 && v.isNotEmpty()) {
          result[k] = v
        }
      }
    }
    return if (result.isEmpty()) defaultMap() else result
  }
}
