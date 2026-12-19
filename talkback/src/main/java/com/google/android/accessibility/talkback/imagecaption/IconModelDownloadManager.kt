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

package com.google.android.accessibility.talkback.imagecaption

import android.content.Context
import com.google.android.accessibility.utils.SharedPreferencesUtils
import java.io.File

/**
 * Icon recognition mode. The 50-class "icons-50" classifier was removed because its classes are
 * emoji, not interface icons; only the mode setting and a one-time cleanup of its file remain.
 */
object IconModelDownloadManager {
  const val PREF_ICON_RECOGNITION_MODE = "pref_icon_recognition_mode"
  const val MODE_AUTO_LIGHTWEIGHT_FIRST = "auto_lightweight_first"
  const val MODE_LIGHTWEIGHT_ONLY = "lightweight_only"
  const val MODE_AI_ONLY = "ai_only"

  private const val MODEL_DIR = "icon_models"
  private const val MODEL_FILE_NAME = "icons-50.tflite"

  @JvmStatic
  fun getMode(context: Context): String {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    return prefs.getString(PREF_ICON_RECOGNITION_MODE, MODE_AUTO_LIGHTWEIGHT_FIRST)
      ?: MODE_AUTO_LIGHTWEIGHT_FIRST
  }

  /**
   * Whether AI providers may label icons. The removed classifier-only mode still keeps AI off, so
   * nobody who chose it starts uploading icon images without choosing that.
   */
  @JvmStatic
  fun isAiFallbackAllowed(context: Context): Boolean {
    val mode = getMode(context)
    return mode == MODE_AUTO_LIGHTWEIGHT_FIRST || mode == MODE_AI_ONLY
  }

  /** Deletes the file of the removed classifier if an earlier version downloaded it. */
  @JvmStatic
  fun deleteObsoleteModel(context: Context) {
    val file = File(File(context.filesDir, MODEL_DIR), MODEL_FILE_NAME)
    if (file.exists()) {
      file.delete()
    }
  }
}
