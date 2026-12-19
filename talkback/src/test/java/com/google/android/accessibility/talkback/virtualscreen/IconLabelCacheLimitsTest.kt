/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License.
 */

package com.google.android.accessibility.talkback.virtualscreen

import com.google.android.accessibility.talkback.actor.gemini.IconAiLabeler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Tests the label limits shared by recognition and the virtual screen. */
@RunWith(RobolectricTestRunner::class)
class IconLabelCacheLimitsTest {

  @Test
  fun storeAcceptsTheSameLongestLabelAsRecognition() {
    assertEquals(IconAiLabeler.MAX_LABEL_CHARS, IconLabelCache.MAX_LABEL_LENGTH)
    val longest = "a".repeat(IconLabelCache.MAX_LABEL_LENGTH)
    assertEquals(longest, IconLabelCache.normalizeLabel(longest))
    assertNull(IconLabelCache.normalizeLabel(longest + "a"))
  }

  @Test
  fun normalizeLabelKeepsVietnameseAndCollapsesSpaces() {
    assertEquals("Thêm vào giỏ hàng", IconLabelCache.normalizeLabel("  Thêm   vào giỏ hàng "))
    assertNull(IconLabelCache.normalizeLabel("a"))
    assertNull(IconLabelCache.normalizeLabel("..."))
  }

  @Test
  fun limitsMatchTheAgreedDesign() {
    assertEquals(500, IconLabelCache.MAX_ENTRIES_PER_APP)
    assertEquals(5000, IconLabelCache.MAX_ENTRIES)
  }
}
