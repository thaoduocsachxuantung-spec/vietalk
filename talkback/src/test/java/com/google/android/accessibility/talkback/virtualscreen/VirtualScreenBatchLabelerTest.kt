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

package com.google.android.accessibility.talkback.virtualscreen

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.android.accessibility.talkback.actor.gemini.AiRequestController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Unit tests for [VirtualScreenBatchLabeler]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VirtualScreenBatchLabelerTest {

  @Test
  fun parseBatchResponse_handlesJsonMarkdownFenceAndFiltersInvalid() {
    val raw =
      """
      ```json
      {
        "1": "Giỏ hàng",
        "2": "Nhắn tin",
        "3": "",
        "99": "Ngoài phạm vi"
      }
      ```
      """.trimIndent()

    val parsed = VirtualScreenBatchLabeler.parseBatchResponse(raw, maxIndex = 3)
    assertEquals(mapOf(1 to "Giỏ hàng", 2 to "Nhắn tin"), parsed)
  }

  @Test
  fun parseBatchResponse_fallsBackToLinePairs() {
    val raw =
      """
      1: Tìm kiếm
      2 - ShopeePay
      """.trimIndent()

    val parsed = VirtualScreenBatchLabeler.parseBatchResponse(raw, maxIndex = 2)
    assertEquals(mapOf(1 to "Tìm kiếm", 2 to "ShopeePay"), parsed)
  }

  @Test
  fun annotateScreenshotAndBuildBatchPrompt_produceValidOutput() {
    val screenshot = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
    val crop1 = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
    val crop2 = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
    val candidates =
      listOf(
        VirtualScreenBatchLabeler.UnlabeledCandidate(
          index = 1,
          bounds = Rect(900, 100, 980, 180),
          hash = "h1",
          signature = "s1",
          croppedIcon = crop1,
          nodes = emptyList(),
        ),
        VirtualScreenBatchLabeler.UnlabeledCandidate(
          index = 2,
          bounds = Rect(990, 100, 1070, 180),
          hash = "h2",
          signature = "s2",
          croppedIcon = crop2,
          nodes = emptyList(),
        ),
      )

    val annotated =
      VirtualScreenBatchLabeler.annotateScreenshot(
        screenshot,
        listOf(Rect(20, 100, 400, 180)),
        candidates,
      )
    assertFalse(annotated.isRecycled)
    assertTrue(annotated.width <= 1280 && annotated.height <= 1280)

    val prompt = VirtualScreenBatchLabeler.buildBatchPrompt("com.shopee.vn", candidates)
    assertTrue(prompt.contains("com.shopee.vn"))
    assertTrue(prompt.contains("1, 2"))

    annotated.recycle()
    screenshot.recycle()
    crop1.recycle()
    crop2.recycle()
  }

  @Test
  fun parseGlobalVisionResponse_mapsNormalizedBoxesAndRoles() {
    val raw =
      """
      ```json
      [
        {"label": "Giỏ hàng", "box": [100, 800, 200, 950], "role": ""},
        {"label": "Đồng ý", "box": [500, 100, 560, 160], "role": "checkbox"},
        {"label": "Lọc", "box": [300, 500, 350, 700], "role": "dropdown"},
        {"label": "", "box": [100, 100, 200, 200], "role": ""}
      ]
      ```
      """.trimIndent()

    val parsed = VirtualScreenBatchLabeler.parseGlobalVisionResponse(raw, 1000, 2000)
    assertEquals(3, parsed.size)
    assertEquals("Giỏ hàng", parsed[0].label)
    assertEquals(Rect(800, 200, 950, 400), parsed[0].bounds)
    assertEquals(null, parsed[0].role)
    assertEquals("android.widget.CheckBox", parsed[1].role)
    assertEquals("android.widget.Spinner", parsed[2].role)
  }

  @Test
  fun maskFocusableRegions_producesResizedBitmap() {
    val screenshot = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
    val masked =
      VirtualScreenBatchLabeler.maskFocusableRegions(
        screenshot,
        listOf(Rect(20, 100, 400, 200)),
      )
    assertFalse(masked.isRecycled)
    assertTrue(masked.width <= 1280 && masked.height <= 1280)
    val prompt = VirtualScreenBatchLabeler.buildGlobalVisionPrompt("com.shopee.vn")
    assertTrue(prompt.contains("com.shopee.vn"))
    assertTrue(prompt.contains("[ymin,xmin,ymax,xmax]"))
    masked.recycle()
    screenshot.recycle()
  }

  @Test
  fun globalVisionPolicy_usesLongerTimeoutThanIconRecognition() {
    val iconPolicy = AiRequestController.policy(AiRequestController.Task.ICON_RECOGNITION)
    val globalPolicy = AiRequestController.policy(AiRequestController.Task.GLOBAL_VISION)
    assertEquals(10_000, iconPolicy.timeoutMs)
    assertEquals(30_000, globalPolicy.timeoutMs)
    assertTrue(globalPolicy.timeoutMs > iconPolicy.timeoutMs)
  }
}
