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
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Unit tests for independent Virtual Screen memory storage and 72-hour expiration. */
@RunWith(RobolectricTestRunner::class)
class VirtualScreenCacheTest {
  private lateinit var context: Context

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    VirtualScreenCache.clearAll(context)
    IconLabelCache.clearMemoryCache()
  }

  @Test
  fun storesRecognizedItemsIndependentlyFromAutoIconLabels() {
    val items =
      listOf(
        VirtualScreenItem("Tìm kiếm", Rect(100, 200, 500, 300), VirtualItemSource.OCR),
        VirtualScreenItem("Giỏ hàng", Rect(800, 200, 960, 300), VirtualItemSource.ICON_AI),
        // Live accessibility nodes should not be persisted in Virtual Screen memory.
        VirtualScreenItem("Trang chủ", Rect(0, 1900, 200, 2000), VirtualItemSource.ACCESSIBILITY_NODE),
        // Dynamic counters should not pollute persistent memory.
        VirtualScreenItem("99+", Rect(900, 180, 960, 220), VirtualItemSource.OCR),
      )

    VirtualScreenCache.put(
      context, "com.shopee.vn", "screen-abc", 1080, 2400, items, nowMs = 1_000L)

    val loaded =
      VirtualScreenCache.lookup(
        context, "com.shopee.vn", "screen-abc", 1080, 2400, maxAgeMs = VirtualScreenCache.DEFAULT_TTL_MS, nowMs = 2_000L)
    assertNotNull(loaded)
    assertFalse(loaded!!.expired)
    assertEquals(listOf("Tìm kiếm", "Giỏ hàng"), loaded.items.map { it.text })
    assertEquals(VirtualItemSource.VIRTUAL_SCREEN_CACHE, loaded.items.first().source)

    // Deleting auto icon labels must NOT delete Virtual Screen memory.
    IconLabelCache.deleteAllAutoEntries(context)
    assertNotNull(
      VirtualScreenCache.lookup(
        context, "com.shopee.vn", "screen-abc", 1080, 2400, nowMs = 3_000L)
    )
  }

  @Test
  fun marksEntryExpiredAfter72HoursAndSupportsRemove() {
    val t0 = 1_000_000L
    VirtualScreenCache.put(
      context,
      "com.zing.zalo",
      "menu-1",
      1080,
      2400,
      listOf(VirtualScreenItem("Chuyển tiền", Rect(80, 1300, 360, 1380), VirtualItemSource.OCR)),
      nowMs = t0,
    )

    val fresh =
      VirtualScreenCache.lookup(
        context, "com.zing.zalo", "menu-1", 1080, 2400, nowMs = t0 + VirtualScreenCache.DEFAULT_TTL_MS - 1L)
    assertFalse(fresh!!.expired)

    val expired =
      VirtualScreenCache.lookup(
        context, "com.zing.zalo", "menu-1", 1080, 2400, nowMs = t0 + VirtualScreenCache.DEFAULT_TTL_MS)
    assertTrue(expired!!.expired)

    VirtualScreenCache.remove(context, "com.zing.zalo", "menu-1")
    assertNull(
      VirtualScreenCache.lookup(context, "com.zing.zalo", "menu-1", 1080, 2400, nowMs = t0)
    )
  }
}
