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

package com.google.android.accessibility.talkback.updatetasks

import android.content.Context
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.utils.SharedPreferencesUtils
import com.google.android.libraries.accessibility.utils.log.LogUtils
import org.json.JSONObject

/**
 * Seeds default preferences from [R.raw.default_initial_settings] on a fresh install only.
 * Existing users updating from an earlier version are never overwritten.
 */
object DefaultSettingsSeeder {
  private const val TAG = "DefaultSettingsSeeder"
  private const val PREF_SEEDED = "pref_initial_default_settings_seeded_v1"

  @JvmStatic
  fun seedIfFirstInstall(context: Context) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    if (prefs.getBoolean(PREF_SEEDED, false)) {
      return
    }

    // Existing installation check: if the user already has saved app state/settings, mark seeded
    // without touching any of their preferences.
    if (
      prefs.contains("app_version") ||
        prefs.contains("faster_defaults_done") ||
        prefs.all.size > 15
    ) {
      prefs.edit().putBoolean(PREF_SEEDED, true).apply()
      return
    }

    runCatching {
        val raw =
          context.resources
            .openRawResource(R.raw.default_initial_settings)
            .bufferedReader()
            .use { it.readText() }
        val json = JSONObject(raw)
        val editor = prefs.edit()
        val keys = json.keys()
        while (keys.hasNext()) {
          val key = keys.next()
          if (prefs.contains(key)) continue
          val entry = json.optJSONObject(key) ?: continue
          when (entry.optString("t")) {
            "bool" -> editor.putBoolean(key, entry.optBoolean("v"))
            "int" -> editor.putInt(key, entry.optInt("v"))
            "long" -> editor.putLong(key, entry.optLong("v"))
            "float" -> editor.putFloat(key, entry.optDouble("v").toFloat())
            "string" -> editor.putString(key, entry.optString("v"))
            "set" -> {
              val arr = entry.optJSONArray("v")
              if (arr != null) {
                val set = HashSet<String>()
                for (i in 0 until arr.length()) {
                  set.add(arr.optString(i))
                }
                editor.putStringSet(key, set)
              }
            }
          }
        }
        editor.putBoolean(PREF_SEEDED, true).apply()
        LogUtils.i(TAG, "Seeded initial default settings for fresh install.")
      }
      .onFailure { e -> LogUtils.w(TAG, "Failed to seed initial defaults: %s", e.message) }
  }
}
