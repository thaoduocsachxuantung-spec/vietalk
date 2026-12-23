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

package com.google.android.accessibility.talkback.updatetasks

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.actor.gemini.local.OnDeviceAiSettings
import com.google.android.accessibility.talkback.controlsounds.ControlSoundsSettings
import com.google.android.accessibility.utils.SharedPreferencesUtils
import com.google.android.accessibility.utils.output.FailoverTextToSpeech
import com.google.android.libraries.accessibility.utils.log.LogUtils

/**
 * Detects low-end Android devices and applies lighter one-time defaults on fresh installs.
 *
 * Strong devices keep every existing default unchanged. Automatic label caching
 * ([com.google.android.accessibility.talkback.virtualscreen.IconLabelCache],
 * [com.google.android.accessibility.talkback.imagecaption.CaptionLabelMemory]) and translation
 * settings are never disabled here. Users can manually re-enable any option at any time.
 */
object LowEndDeviceProfile {
  private const val TAG = "LowEndDeviceProfile"
  private const val PREF_LOW_END_DEFAULTS_APPLIED = "pref_low_end_defaults_applied"
  private const val PREF_AUTO_REFRESH_RECOGNITION = "pref_auto_refresh_recognition"

  // Android reports slightly less RAM than advertised (4 GB devices report ~3.5-3.9 GiB,
  // while 6 GB devices report ~5.3-5.7 GiB). Below 4.5 GiB treats <= 4 GB RAM devices as low-end
  // and leaves 6 GB+ devices unchanged.
  private const val MIN_STRONG_RAM_BYTES = (4.5 * 1024 * 1024 * 1024).toLong()
  private const val MAX_LOW_END_CPU_CORES = 4

  /**
   * Returns `true` when the device meets any low-end criterion:
   * - Android reports `isLowRamDevice == true`
   * - Total reported RAM is below 4.5 GiB (covers 2 GB, 3 GB, and 4 GB RAM devices)
   * - CPU core count is 4 or fewer
   */
  @JvmStatic
  fun isLowEndDevice(context: Context): Boolean =
    runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (am?.isLowRamDevice == true) {
          return@runCatching true
        }
        val memInfo = ActivityManager.MemoryInfo()
        if (am != null) {
          am.getMemoryInfo(memInfo)
          if (memInfo.totalMem > 0L && memInfo.totalMem < MIN_STRONG_RAM_BYTES) {
            return@runCatching true
          }
        }
        val cores = Runtime.getRuntime().availableProcessors()
        cores in 1..MAX_LOW_END_CPU_CORES
      }
      .getOrDefault(false)

  /**
   * Returns whether automatic background download of the local icon recognizer (`smolvlm2-500m`)
   * should run on this device. Low-end devices skip automatic download to preserve RAM, CPU, and
   * storage, while users may still download a model manually from On-Device AI settings.
   */
  @JvmStatic
  fun canAutoDownloadLocalIconModel(context: Context): Boolean = !isLowEndDevice(context)

  /**
   * Applies lighter defaults once on a fresh install on low-end devices. Must be called after
   * [DefaultSettingsSeeder.seedIfFirstInstall] and before services/preferences are loaded.
   *
   * Strong devices and existing installations (where [TalkBackUpdateHelper.PREF_APP_VERSION] is
   * already recorded) are left untouched.
   */
  @JvmStatic
  fun applyDefaultsIfNeeded(context: Context) {
    runCatching {
        val prefs = SharedPreferencesUtils.getSharedPreferences(context)
        if (prefs.getBoolean(PREF_LOW_END_DEFAULTS_APPLIED, false)) {
          return
        }
        val isFreshInstall =
          prefs.getInt(TalkBackUpdateHelper.PREF_APP_VERSION, TalkBackUpdateHelper.VERSION_CODE_UNKNOWN) ==
            TalkBackUpdateHelper.VERSION_CODE_UNKNOWN
        val lowEnd = isLowEndDevice(context)
        val editor = prefs.edit().putBoolean(PREF_LOW_END_DEFAULTS_APPLIED, true)

        if (isFreshInstall && lowEnd) {
          applyLowEndDefaults(context, prefs, editor)
          LogUtils.i(TAG, "Applied low-end device defaults on fresh install.")
        } else {
          LogUtils.i(
            TAG,
            "Skipped low-end defaults (freshInstall=%s, lowEnd=%s).",
            isFreshInstall,
            lowEnd,
          )
        }
        editor.apply()
      }
      .onFailure { e -> LogUtils.w(TAG, "Failed to apply low-end defaults: %s", e.message) }
  }

  private fun applyLowEndDefaults(
    context: Context,
    prefs: SharedPreferences,
    editor: SharedPreferences.Editor,
  ) {
    // Audio & touch features that add CPU load, extra RAM cache, or slow-device focus churn.
    editor.putBoolean(FailoverTextToSpeech.PREF_LOW_LATENCY_AUDIO_KEY, false)
    editor.putBoolean(context.getString(R.string.pref_swipe_before_lift_key), false)
    editor.putBoolean(context.getString(R.string.pref_speak_items_before_scroll_key), false)
    editor.putBoolean(context.getString(R.string.pref_fast_web_touch_focus_key), false)
    editor.putString(ControlSoundsSettings.PREF_3D, ControlSoundsSettings.VALUE_3D_NEVER)

    // Heavy recognition options: disable detailed descriptions and periodic background refreshes.
    // Saved auto-labels (IconLabelCache / CaptionLabelMemory) and translation stay untouched.
    editor.putBoolean(context.getString(R.string.pref_detailed_image_description_key), false)
    editor.putBoolean(PREF_AUTO_REFRESH_RECOGNITION, false)

    // Keep on-device AI off by default unless the user explicitly configures it later.
    if (!prefs.contains(OnDeviceAiSettings.PREF_PROVIDER)) {
      editor.putString(OnDeviceAiSettings.PREF_PROVIDER, OnDeviceAiSettings.PROVIDER_CLOUD)
    }
    editor.putBoolean(OnDeviceAiSettings.PREF_GPU, false)
  }
}
