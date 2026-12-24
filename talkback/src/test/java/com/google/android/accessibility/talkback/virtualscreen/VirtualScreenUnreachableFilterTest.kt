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

import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Unit tests for unreachable-element filtering in Virtual Screen. */
@RunWith(RobolectricTestRunner::class)
class VirtualScreenUnreachableFilterTest {
  @Test
  fun skipsOcrCoveredByNormalFocusableButton() {
    val button = Rect(40, 200, 340, 300)
    val ocrText = VirtualScreenUnreachableFilter.OcrSegment("Đăng nhập", Rect(90, 225, 290, 275))
    val focusables =
      VirtualScreenUnreachableFilter.annotateFocusableBoxes(
        listOf(button to "android.widget.Button"),
        listOf(ocrText),
        screenWidth = 1080,
        screenHeight = 2400,
      )
    assertFalse(focusables.single().isGiantMerged)
    assertTrue(
      VirtualScreenUnreachableFilter.isCoveredBySingleFocusableNode(ocrText.bounds, focusables)
    )
  }

  @Test
  fun keepsSubItemsInsideGiantMergedImageMenu() {
    val giantImage = Rect(0, 1200, 1080, 1900)
    val item1 = VirtualScreenUnreachableFilter.OcrSegment("Chuyển tiền", Rect(80, 1300, 360, 1380))
    val item2 = VirtualScreenUnreachableFilter.OcrSegment("Nạp điện thoại", Rect(560, 1300, 920, 1380))
    val focusables =
      VirtualScreenUnreachableFilter.annotateFocusableBoxes(
        listOf(giantImage to "android.widget.ImageView"),
        listOf(item1, item2),
        screenWidth = 1080,
        screenHeight = 2400,
      )
    assertTrue(focusables.single().isGiantMerged)
    assertFalse(
      VirtualScreenUnreachableFilter.isCoveredBySingleFocusableNode(item1.bounds, focusables)
    )
    assertFalse(
      VirtualScreenUnreachableFilter.isCoveredBySingleFocusableNode(item2.bounds, focusables)
    )
  }

  @Test
  fun splitsHorizontalOcrMenuItemsByGap() {
    val elements =
      listOf(
        VirtualScreenUnreachableFilter.OcrSegment("Trang", Rect(40, 100, 140, 140)),
        VirtualScreenUnreachableFilter.OcrSegment("chủ", Rect(150, 100, 220, 140)),
        VirtualScreenUnreachableFilter.OcrSegment("Danh", Rect(420, 100, 520, 140)),
        VirtualScreenUnreachableFilter.OcrSegment("bạ", Rect(530, 100, 580, 140)),
      )
    val split =
      VirtualScreenUnreachableFilter.splitOcrLineByGaps(
        "Trang chủ Danh bạ",
        Rect(40, 100, 580, 140),
        elements,
      )
    assertEquals(listOf("Trang chủ", "Danh bạ"), split.map { it.text })
  }

  @Test
  fun acceptsUnfocusableSearchBarOrCheckboxAndRejectsReachableOne() {
    val searchBar = Rect(40, 120, 1000, 220)
    assertTrue(
      VirtualScreenUnreachableFilter.isSuspectedUnreachableCandidate(
        isVisibleToUser = true,
        isFocusableByTalkBack = false,
        isActionable = true,
        className = "android.widget.EditText",
        bounds = searchBar,
        focusables = emptyList(),
        screenWidth = 1080,
      )
    )
    val checkbox = Rect(50, 400, 120, 470)
    assertTrue(
      VirtualScreenUnreachableFilter.isSuspectedUnreachableCandidate(
        isVisibleToUser = true,
        isFocusableByTalkBack = false,
        isActionable = false,
        className = "android.widget.CheckBox",
        bounds = checkbox,
        focusables = emptyList(),
        screenWidth = 1080,
      )
    )
    val covered =
      listOf(VirtualScreenUnreachableFilter.FocusableBox(Rect(40, 390, 200, 480)))
    assertTrue(
      VirtualScreenUnreachableFilter.isSuspectedUnreachableCandidate(
        isVisibleToUser = true,
        isFocusableByTalkBack = false,
        isActionable = false,
        className = "android.widget.CheckBox",
        bounds = checkbox,
        focusables = covered,
        screenWidth = 1080,
      )
    )
    assertTrue(
      VirtualScreenUnreachableFilter.isSuspectedUnreachableCandidate(
        isVisibleToUser = true,
        isFocusableByTalkBack = false,
        isActionable = true,
        className = "android.widget.ImageView",
        bounds = checkbox,
        focusables = covered,
        screenWidth = 1080,
      )
    )
    assertFalse(
      VirtualScreenUnreachableFilter.isSuspectedUnreachableCandidate(
        isVisibleToUser = true,
        isFocusableByTalkBack = false,
        isActionable = false,
        className = "android.widget.ImageView",
        bounds = checkbox,
        focusables = covered,
        screenWidth = 1080,
      )
    )
  }

  @Test
  fun detectsDynamicOcrTextAndOverlappingOverlayBounds() {
    assertTrue(VirtualScreenUnreachableFilter.isLikelyDynamicOcrText("99+"))
    assertTrue(VirtualScreenUnreachableFilter.isLikelyDynamicOcrText("12:30"))
    assertTrue(VirtualScreenUnreachableFilter.isLikelyDynamicOcrText("150.000đ"))
    assertFalse(VirtualScreenUnreachableFilter.isLikelyDynamicOcrText("Tìm kiếm"))
    assertTrue(
      VirtualScreenUnreachableFilter.isDuplicateOverlayBounds(
        Rect(100, 100, 200, 160),
        Rect(104, 102, 204, 162),
      )
    )
    assertFalse(
      VirtualScreenUnreachableFilter.isDuplicateOverlayBounds(
        Rect(100, 100, 200, 160),
        Rect(400, 100, 500, 160),
      )
    )
  }

  @Test
  fun scrollRescanDelayIsWithinOneToTwoSeconds() {
    assertTrue(VirtualScreenManager.RESCAN_DELAY_MS in 1000L..2000L)
  }

  @Test
  fun resolvesNonButtonRolesAndOmitsPlainButtonRole() {
    assertEquals(
      com.google.android.accessibility.talkback.R.string.hidden_buttons_role_checkbox,
      VirtualScreenOverlay.resolveSpokenRoleRes("android.widget.CheckBox", false),
    )
    assertEquals(
      com.google.android.accessibility.talkback.R.string.hidden_buttons_role_dropdown,
      VirtualScreenOverlay.resolveSpokenRoleRes("android.widget.Spinner", false),
    )
    assertEquals(
      com.google.android.accessibility.talkback.R.string.hidden_buttons_role_switch,
      VirtualScreenOverlay.resolveSpokenRoleRes("android.widget.Switch", false),
    )
    assertEquals(
      com.google.android.accessibility.talkback.R.string.hidden_buttons_role_edit_text,
      VirtualScreenOverlay.resolveSpokenRoleRes("android.widget.EditText", false),
    )
    assertEquals(
      com.google.android.accessibility.talkback.R.string.hidden_buttons_role_checkbox,
      VirtualScreenOverlay.resolveSpokenRoleRes("android.view.View", true),
    )
    assertEquals(
      null,
      VirtualScreenOverlay.resolveSpokenRoleRes("android.widget.Button", false),
    )
    assertEquals(
      null,
      VirtualScreenOverlay.resolveSpokenRoleRes("android.widget.ImageButton", false),
    )
  }
}
