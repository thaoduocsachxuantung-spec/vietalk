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

package com.google.android.accessibility.talkback.imagecaption

import android.content.Context
import android.content.SharedPreferences
import com.google.android.accessibility.talkback.actor.gemini.AiService
import com.google.android.accessibility.talkback.actor.gemini.GeminiApiKey
import com.google.android.accessibility.utils.SharedPreferencesUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Unit tests for [ImagePriorityManager]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImagePriorityManagerTest {
  private lateinit var context: Context
  private lateinit var prefs: SharedPreferences

  @Before
  fun setUp() {
    context = RuntimeEnvironment.getApplication()
    prefs = SharedPreferencesUtils.getSharedPreferences(context)
    prefs.edit().clear().commit()
    ImagePriorityManager.resetOrder(context)
  }

  @Test
  fun emptyWhenNoModelsOrApisConfigured() {
    assertFalse(ImagePriorityManager.hasSavedOrder(context))
    assertTrue(ImagePriorityManager.getAvailableOrderedEntries(context).isEmpty())
    assertFalse(ImagePriorityManager.isFirstProviderRemoteApi(context))
    assertNull(ImagePriorityManager.preferredLocalModelId(context))
  }

  @Test
  fun ordersConfiguredApisAndRespectsSavedPriorityAndReset() {
    prefs
      .edit()
      .putString(GeminiApiKey.PREF_KEY, "AIzaSyTestKey12345")
      .putString(AiService.PREF_ADDRESS, "https://openrouter.ai/api/v1")
      .putString(AiService.PREF_API_KEY, "sk-or-test-12345")
      .commit()

    val defaultOrder = ImagePriorityManager.getAvailableOrderedEntries(context)
    assertEquals(
      listOf(ImagePriorityManager.ID_API_GEMINI, ImagePriorityManager.ID_API_OPENROUTER),
      defaultOrder.map { it.id },
    )
    assertTrue(ImagePriorityManager.isFirstProviderRemoteApi(context))

    // Reverse order and save.
    ImagePriorityManager.saveOrder(context, defaultOrder.reversed())
    assertTrue(ImagePriorityManager.hasSavedOrder(context))
    assertEquals(
      listOf(ImagePriorityManager.ID_API_OPENROUTER, ImagePriorityManager.ID_API_GEMINI),
      ImagePriorityManager.getAvailableOrderedEntries(context).map { it.id },
    )

    // Reset restores default order.
    ImagePriorityManager.resetOrder(context)
    assertFalse(ImagePriorityManager.hasSavedOrder(context))
    assertEquals(
      listOf(ImagePriorityManager.ID_API_GEMINI, ImagePriorityManager.ID_API_OPENROUTER),
      ImagePriorityManager.getAvailableOrderedEntries(context).map { it.id },
    )
  }
}
