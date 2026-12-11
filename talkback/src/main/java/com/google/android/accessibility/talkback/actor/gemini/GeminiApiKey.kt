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

package com.google.android.accessibility.talkback.actor.gemini

import android.content.SharedPreferences

/**
 * Stores the user's Gemini API key pool.
 *
 * Keys can be entered one per line or comma-separated. [effectiveKey] selects a key through
 * [ApiKeyRotator]; callers that need automatic retry after key-specific failures must implement
 * that retry around their request because selecting a key alone does not retry a failed request.
 */
object GeminiApiKey {
  const val PREF_KEY = "pref_gemini_api_key"

  /** Where to get a key. */
  const val GET_KEY_URL = "https://aistudio.google.com/apikey"

  /** Raw multi-line/comma-separated keys string entered by the user. */
  fun rawUserKeys(prefs: SharedPreferences): String =
    ApiKeyRotator.parseKeys(prefs.getString(PREF_KEY, null)).joinToString("\n")

  /** The first/active key the user entered, or an empty string. */
  fun userKey(prefs: SharedPreferences): String =
    ApiKeyRotator.parseKeys(prefs.getString(PREF_KEY, null)).firstOrNull().orEmpty()

  /** Saves one or more [key]s (newline/comma separated), or removes when blank. */
  fun setUserKey(prefs: SharedPreferences, key: String) {
    val keys = ApiKeyRotator.parseKeys(key)
    if (keys.isEmpty()) {
      prefs.edit().remove(PREF_KEY).apply()
    } else {
      prefs.edit().putString(PREF_KEY, keys.joinToString("\n")).apply()
    }
  }

  /**
   * An API key without the spaces, line breaks and invisible characters a paste can bring along. Keys
   * of all these services are printable ASCII, and a request header with anything else fails with
   * IllegalArgumentException before it is sent.
   */
  @JvmStatic
  fun clean(key: String?): String = key.orEmpty().filter { it in '!'..'~' }

  /** Checks configuration without recording a request or consuming RPM capacity. */
  @JvmStatic
  fun hasKey(prefs: SharedPreferences, builtInKey: String): Boolean =
    ApiKeyRotator.parseKeys(prefs.getString(PREF_KEY, null)).isNotEmpty() ||
      clean(builtInKey).isNotEmpty()

  /** Picks the next available key via [ApiKeyRotator], or falls back to [builtInKey]. */
  @JvmStatic
  fun effectiveKey(prefs: SharedPreferences, builtInKey: String): String {
    val raw = prefs.getString(PREF_KEY, null)
    val rotated = ApiKeyRotator.pickKey(raw, ApiKeyRotator.getRpmLimit(prefs))
    return rotated.ifEmpty { clean(builtInKey) }
  }
}
