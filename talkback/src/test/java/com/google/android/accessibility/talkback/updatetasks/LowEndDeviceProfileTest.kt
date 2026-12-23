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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Unit tests for [LowEndDeviceProfile]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LowEndDeviceProfileTest {
  private lateinit var context: Context
  private lateinit var prefs: SharedPreferences
  private lateinit var activityManager: ActivityManager

  @Before
  fun setUp() {
    context = RuntimeEnvironment.getApplication()
    prefs = SharedPreferencesUtils.getSharedPreferences(context)
    prefs.edit().clear().commit()
    activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
  }

  @Test
  fun isLowEndDevice_returnsTrueWhenLowRamFlagSet() {
    shadowOf(activityManager).setIsLowRamDevice(true)

    assertTrue(LowEndDeviceProfile.isLowEndDevice(context))
    assertFalse(LowEndDeviceProfile.canAutoDownloadLocalIconModel(context))
  }

  @Test
  fun isLowEndDevice_returnsTrueWhenTotalRamBelow4Point5GiB() {
    shadowOf(activityManager).setIsLowRamDevice(false)
    val memInfo = ActivityManager.MemoryInfo().apply { totalMem = 3L * 1024L * 1024L * 1024L }
    shadowOf(activityManager).setMemoryInfo(memInfo)

    assertTrue(LowEndDeviceProfile.isLowEndDevice(context))
  }

  @Test
  fun applyDefaultsIfNeeded_appliesOnceOnFreshLowEndInstall() {
    shadowOf(activityManager).setIsLowRamDevice(true)

    LowEndDeviceProfile.applyDefaultsIfNeeded(context)

    assertTrue(prefs.getBoolean("pref_low_end_defaults_applied", false))
    assertFalse(prefs.getBoolean(FailoverTextToSpeech.PREF_LOW_LATENCY_AUDIO_KEY, true))
    assertFalse(prefs.getBoolean(context.getString(R.string.pref_swipe_before_lift_key), true))
    assertFalse(prefs.getBoolean(context.getString(R.string.pref_speak_items_before_scroll_key), true))
    assertFalse(prefs.getBoolean(context.getString(R.string.pref_fast_web_touch_focus_key), true))
    assertEquals(
      ControlSoundsSettings.VALUE_3D_NEVER,
      prefs.getString(ControlSoundsSettings.PREF_3D, null),
    )
    assertFalse(prefs.getBoolean(context.getString(R.string.pref_detailed_image_description_key), true))
    assertEquals(
      OnDeviceAiSettings.PROVIDER_CLOUD,
      prefs.getString(OnDeviceAiSettings.PREF_PROVIDER, null),
    )
    assertFalse(prefs.getBoolean(OnDeviceAiSettings.PREF_GPU, true))

    // User manually re-enables low latency audio; calling applyDefaultsIfNeeded again must not
    // overwrite it.
    prefs.edit().putBoolean(FailoverTextToSpeech.PREF_LOW_LATENCY_AUDIO_KEY, true).commit()
    LowEndDeviceProfile.applyDefaultsIfNeeded(context)
    assertTrue(prefs.getBoolean(FailoverTextToSpeech.PREF_LOW_LATENCY_AUDIO_KEY, false))
  }

  @Test
  fun applyDefaultsIfNeeded_skipsExistingInstallations() {
    shadowOf(activityManager).setIsLowRamDevice(true)
    prefs.edit().putInt(TalkBackUpdateHelper.PREF_APP_VERSION, 12345).commit()

    LowEndDeviceProfile.applyDefaultsIfNeeded(context)

    assertTrue(prefs.getBoolean("pref_low_end_defaults_applied", false))
    assertFalse(prefs.contains(FailoverTextToSpeech.PREF_LOW_LATENCY_AUDIO_KEY))
    assertFalse(prefs.contains(ControlSoundsSettings.PREF_3D))
  }
}
