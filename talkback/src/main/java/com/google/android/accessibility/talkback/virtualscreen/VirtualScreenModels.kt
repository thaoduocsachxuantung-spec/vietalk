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

package com.google.android.accessibility.talkback.virtualscreen

import android.content.Context
import android.graphics.Rect
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.utils.SharedPreferencesUtils

enum class VirtualItemSource {
  OCR,
  ACCESSIBILITY_NODE,
  ICON_CACHE,
  ICON_AI,
  VIRTUAL_SCREEN_CACHE,
}

data class VirtualScreenItem(
  val text: String,
  val bounds: Rect,
  val source: VirtualItemSource,
  /** Optional underlying node so double-tap tries ACTION_CLICK before falling back to gesture tap. */
  val targetNode: AccessibilityNodeInfoCompat? = null,
  /** Optional AI-detected role class name (used when [targetNode] is null in global vision mode). */
  val roleOverride: String? = null,
)

object VirtualScreenSettings {
  private const val PREF_ALWAYS_APPS = "pref_virtual_screen_always_apps"
  private const val PREF_AUTO_LABEL = "pref_virtual_screen_auto_label"
  private const val PREF_ENHANCED_RECOGNITION = "pref_enhanced_icon_ocr_recognition"
  private const val PREF_AUTO_REFRESH_RECOGNITION = "pref_auto_refresh_recognition"
  private const val PREF_AUTO_REFRESH_INTERVAL_HOURS = "pref_auto_refresh_recognition_interval_hours"
  private const val PREF_HIDDEN_BUTTONS_LIST_MODE = "pref_hidden_buttons_list_mode"

  const val DEFAULT_AUTO_REFRESH_INTERVAL_HOURS = 72
  const val DEFAULT_VIRTUAL_SCREEN_MEMORY_HOURS = 72L
  private const val MAX_AUTO_REFRESH_INTERVAL_HOURS = 8760

  @JvmStatic
  fun isAlwaysUseForApp(context: Context, packageName: CharSequence?): Boolean {
    val pkg = packageName?.toString()?.trim().orEmpty()
    if (pkg.isEmpty()) return false
    val set =
      SharedPreferencesUtils.getSharedPreferences(context)
        .getStringSet(PREF_ALWAYS_APPS, emptySet())
        .orEmpty()
    return pkg in set
  }

  @JvmStatic
  fun toggleAlwaysUseForApp(context: Context, packageName: CharSequence?): Boolean {
    val pkg = packageName?.toString()?.trim().orEmpty()
    if (pkg.isEmpty()) return false
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val next = prefs.getStringSet(PREF_ALWAYS_APPS, emptySet()).orEmpty().toMutableSet()
    val enabled =
      if (pkg in next) {
        next.remove(pkg)
        false
      } else {
        next.add(pkg)
        true
      }
    prefs.edit().putStringSet(PREF_ALWAYS_APPS, next).apply()
    return enabled
  }

  /** Whether cached labels may be refreshed automatically. A zero-hour interval disables refresh. */
  @JvmStatic
  fun isAutoRefreshRecognitionEnabled(context: Context): Boolean {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    if (!prefs.getBoolean(PREF_AUTO_REFRESH_RECOGNITION, true)) return false
    return getAutoRefreshIntervalHours(context) > 0L
  }

  /** Refresh interval shared by icon labels and OCR-derived cached labels. Zero disables it. */
  @JvmStatic
  fun getAutoRefreshIntervalMs(context: Context): Long =
    getAutoRefreshIntervalHours(context) * 60L * 60L * 1000L

  /** Permanent Virtual Screen memory (0L disables auto-expiry until the user chooses Rescan). */
  @JvmStatic
  fun getVirtualScreenMemoryTtlMs(context: Context): Long = 0L

  @JvmStatic
  fun getAutoRefreshIntervalHours(context: Context): Long =
    SharedPreferencesUtils.getSharedPreferences(context)
      .getString(PREF_AUTO_REFRESH_INTERVAL_HOURS, DEFAULT_AUTO_REFRESH_INTERVAL_HOURS.toString())
      ?.trim()
      ?.toLongOrNull()
      ?.coerceIn(0L, MAX_AUTO_REFRESH_INTERVAL_HOURS.toLong())
      ?: DEFAULT_AUTO_REFRESH_INTERVAL_HOURS.toLong()

  /** Whether the optional AI icon recognition layer is enabled (enabled by default). */
  @JvmStatic
  fun isEnhancedRecognitionEnabled(context: Context): Boolean =
    SharedPreferencesUtils.getSharedPreferences(context)
      .getBoolean(PREF_ENHANCED_RECOGNITION, true)

  @JvmStatic
  fun isAutoLabelEnabled(context: Context): Boolean =
    SharedPreferencesUtils.getSharedPreferences(context).getBoolean(PREF_AUTO_LABEL, true)

  @JvmStatic
  fun toggleAutoLabel(context: Context): Boolean {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val next = !isAutoLabelEnabled(context)
    prefs.edit().putBoolean(PREF_AUTO_LABEL, next).apply()
    return next
  }

  /** Whether Hidden Buttons should be displayed as a scrollable list instead of a 1:1 overlay. */
  @JvmStatic
  fun isHiddenButtonsListMode(context: Context): Boolean =
    SharedPreferencesUtils.getSharedPreferences(context)
      .getBoolean(PREF_HIDDEN_BUTTONS_LIST_MODE, false)

  @JvmStatic
  fun toggleHiddenButtonsListMode(context: Context): Boolean {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val next = !isHiddenButtonsListMode(context)
    prefs.edit().putBoolean(PREF_HIDDEN_BUTTONS_LIST_MODE, next).apply()
    return next
  }
}
