/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License.
 */

package com.google.android.accessibility.talkback.imagecaption

import com.google.android.accessibility.talkback.imagecaption.ImageCaptionUtils.CaptionType.ICON_LABEL
import com.google.android.accessibility.talkback.imagecaption.ImageCaptionUtils.CaptionType.OCR
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Tests the plain text read for automatic labels and the cutting of long text. */
@RunWith(RobolectricTestRunner::class)
class ImageCaptionUtilsAutoTextTest {

  private val context = RuntimeEnvironment.getApplication()

  @Test
  fun autoTextIsJustTheNamesWithoutDetectedWording() {
    val text =
      ImageCaptionUtils.constructCaptionTextForAuto(
        context,
        null,
        Result.create(ICON_LABEL, "Giỏ hàng"),
        Result.create(OCR, "3"),
      )
    assertEquals("Giỏ hàng, 3", text)
  }

  @Test
  fun autoTextWithOnlyOcrIsTheOcrText() {
    val text =
      ImageCaptionUtils.constructCaptionTextForAuto(context, null, null, Result.create(OCR, "Khuyến mãi"))
    assertEquals("Khuyến mãi", text)
  }

  @Test
  fun autoTextWithNothingIsEmpty() {
    assertEquals("", ImageCaptionUtils.constructCaptionTextForAuto(context, null, null, null))
  }

  @Test
  fun shortTextIsKeptAndLongTextIsCutAtAWord() {
    assertEquals("Mua ngay", ImageCaptionUtils.truncateAtWord("  Mua ngay ", 120))
    val cut = ImageCaptionUtils.truncateAtWord("một hai ba bốn năm sáu bảy tám chín mười", 20)
    assertEquals("một hai ba bốn năm…", cut)
  }

  @Test
  fun imageRuleUsesTheAgreedSizes() {
    assertEquals(150, ImageCaptionUtils.LARGE_IMAGE_LONG_SIDE_DP)
    assertEquals(48, ImageCaptionUtils.LARGE_IMAGE_SHORT_SIDE_DP)
  }
}
