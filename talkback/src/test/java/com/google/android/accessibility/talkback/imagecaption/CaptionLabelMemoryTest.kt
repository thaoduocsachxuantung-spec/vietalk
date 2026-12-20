/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License.
 */

package com.google.android.accessibility.talkback.imagecaption

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Tests the memory of the label last read for an element. */
@RunWith(RobolectricTestRunner::class)
class CaptionLabelMemoryTest {

  @Before
  fun setUp() {
    CaptionLabelMemory.clear()
  }

  private fun node(left: Int, top: Int, right: Int, bottom: Int): AccessibilityNodeInfoCompat {
    val info = AccessibilityNodeInfo.obtain()
    info.setBoundsInScreen(Rect(left, top, right, bottom))
    info.packageName = "com.example.app"
    info.className = "android.widget.FrameLayout"
    info.viewIdResourceName = "com.example.app:id/tab_contact"
    return AccessibilityNodeInfoCompat.wrap(info)
  }

  @Test
  fun rememberedLabelIsFoundForTheSameElement() {
    CaptionLabelMemory.remember(node(0, 100, 200, 240), "Danh bạ")
    assertEquals("Danh bạ", CaptionLabelMemory.recall(node(0, 100, 200, 240)))
  }

  @Test
  fun anotherPlaceOnTheScreenHasNoLabel() {
    CaptionLabelMemory.remember(node(0, 100, 200, 240), "Danh bạ")
    assertNull(CaptionLabelMemory.recall(node(300, 100, 500, 240)))
  }

  @Test
  fun blankTextAndMissingNodesAreIgnored() {
    CaptionLabelMemory.remember(node(0, 100, 200, 240), "   ")
    assertNull(CaptionLabelMemory.recall(node(0, 100, 200, 240)))
    CaptionLabelMemory.remember(null, "Danh bạ")
    assertNull(CaptionLabelMemory.recall(null))
  }
}
