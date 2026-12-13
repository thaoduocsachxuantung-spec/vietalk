/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License.
 */

package com.google.android.accessibility.utils.ocr;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;

public class OcrControllerTest {

  @Test
  public void emptyTextRequiresFallback() {
    assertTrue(OcrController.isLowQualityResult("", Collections.emptyList()));
    assertTrue(OcrController.isLowQualityResult("   ", null));
    assertTrue(OcrController.isLowQualityResult(null, null));
  }

  @Test
  public void replacementCharacterRequiresFallback() {
    assertTrue(OcrController.isLowQualityResult("T�t", Arrays.asList(0.9f)));
  }

  @Test
  public void punctuationOnlyResultRequiresFallback() {
    assertTrue(OcrController.isLowQualityResult("•••", null));
  }

  @Test
  public void missingConfidenceDoesNotRejectReadableText() {
    assertFalse(OcrController.isLowQualityResult("Cài đặt tài khoản", null));
    assertFalse(OcrController.isLowQualityResult("Cài đặt tài khoản", Collections.emptyList()));
  }

  @Test
  public void lowAverageConfidenceRequiresFallback() {
    assertTrue(OcrController.isLowQualityResult("Cài đặt tài khoản", Arrays.asList(0.3f, 0.4f)));
  }

  @Test
  public void mostlyLowConfidenceLinesRequireFallback() {
    assertTrue(
        OcrController.isLowQualityResult(
            "Trang chủ\nCài đặt\nThông báo", Arrays.asList(0.2f, 0.3f, 0.9f)));
  }

  @Test
  public void goodConfidenceDoesNotRequireFallback() {
    assertFalse(
        OcrController.isLowQualityResult(
            "Trang chủ\nCài đặt", Arrays.asList(0.8f, 0.9f)));
  }

  @Test
  public void unavailableConfidenceValuesAreIgnored() {
    assertFalse(
        OcrController.isLowQualityResult(
            "Nội dung rõ ràng", Arrays.asList(-1f, Float.NaN, Float.POSITIVE_INFINITY)));
  }
}
