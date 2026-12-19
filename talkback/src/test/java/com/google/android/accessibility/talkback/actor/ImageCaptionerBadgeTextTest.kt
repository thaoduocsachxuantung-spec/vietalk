/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License.
 */

package com.google.android.accessibility.talkback.actor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests which OCR text counts as a changing badge rather than the name of a control. */
class ImageCaptionerBadgeTextTest {

  @Test
  fun countsAreSupplementaryText() {
    assertTrue(ImageCaptioner.isSupplementaryText("3"))
    assertTrue(ImageCaptioner.isSupplementaryText(" 12 "))
    assertTrue(ImageCaptioner.isSupplementaryText("99+"))
    assertTrue(ImageCaptioner.isSupplementaryText("1k"))
  }

  @Test
  fun lettersAndShortTagsAreSupplementaryText() {
    assertTrue(ImageCaptioner.isSupplementaryText("N"))
    assertTrue(ImageCaptioner.isSupplementaryText("Mới"))
    assertTrue(ImageCaptioner.isSupplementaryText("new"))
    assertTrue(ImageCaptioner.isSupplementaryText("HOT"))
  }

  @Test
  fun namesAndLongTextAreNotSupplementaryText() {
    assertFalse(ImageCaptioner.isSupplementaryText(null))
    assertFalse(ImageCaptioner.isSupplementaryText(""))
    assertFalse(ImageCaptioner.isSupplementaryText("Lưu"))
    assertFalse(ImageCaptioner.isSupplementaryText("OK"))
    assertFalse(ImageCaptioner.isSupplementaryText("Giỏ hàng 3"))
    assertFalse(ImageCaptioner.isSupplementaryText("12345"))
  }
}
