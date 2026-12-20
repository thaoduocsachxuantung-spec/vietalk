/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License.
 */

package com.google.android.accessibility.talkback.imagecaption

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Tests the short-text rule and the list of common control words. */
@RunWith(RobolectricTestRunner::class)
class ImageCaptionUtilsShortTextTest {

  @Test
  fun controlWordsMatchWithoutCaseOrVietnameseMarks() {
    assertTrue(ImageCaptionUtils.isControlWord("OK"))
    assertTrue(ImageCaptionUtils.isControlWord("Hủy"))
    assertTrue(ImageCaptionUtils.isControlWord("HUY"))
    assertTrue(ImageCaptionUtils.isControlWord(" Lưu "))
    assertTrue(ImageCaptionUtils.isControlWord("Đi"))
    assertTrue(ImageCaptionUtils.isControlWord("Cancel"))
    assertTrue(ImageCaptionUtils.isControlWord("取消"))
    assertTrue(ImageCaptionUtils.isControlWord("是"))
  }

  @Test
  fun otherWordsAreNotControlWords() {
    assertFalse(ImageCaptionUtils.isControlWord("Tải"))
    assertFalse(ImageCaptionUtils.isControlWord("OK nhé"))
    assertFalse(ImageCaptionUtils.isControlWord(""))
    assertFalse(ImageCaptionUtils.isControlWord(null))
  }

  @Test
  fun fewerThanFourLettersIsShort() {
    assertTrue(ImageCaptionUtils.isShortText("3"))
    assertTrue(ImageCaptionUtils.isShortText("OK"))
    assertTrue(ImageCaptionUtils.isShortText("Tải"))
    assertFalse(ImageCaptionUtils.isShortText("Mua ngay"))
    assertFalse(ImageCaptionUtils.isShortText("1234"))
    assertFalse(ImageCaptionUtils.isShortText(""))
  }

  @Test
  fun oneChineseCharacterIsShortButTwoAreAWord() {
    assertTrue(ImageCaptionUtils.isShortText("我"))
    assertFalse(ImageCaptionUtils.isShortText("取消"))
  }

  @Test
  fun shortUnknownTextAndBadgesNeedTheIconToo() {
    assertTrue(ImageCaptionUtils.needsIconWithText("3"))
    assertTrue(ImageCaptionUtils.needsIconWithText("N"))
    assertTrue(ImageCaptionUtils.needsIconWithText("Mới"))
    assertTrue(ImageCaptionUtils.needsIconWithText("Tải"))
  }

  @Test
  fun controlWordsAndLongTextAreReadAsText() {
    assertFalse(ImageCaptionUtils.needsIconWithText("OK"))
    assertFalse(ImageCaptionUtils.needsIconWithText("Lưu"))
    assertFalse(ImageCaptionUtils.needsIconWithText("取消"))
    assertFalse(ImageCaptionUtils.needsIconWithText("Khuyến mãi"))
    assertFalse(ImageCaptionUtils.needsIconWithText("12345"))
  }
}
