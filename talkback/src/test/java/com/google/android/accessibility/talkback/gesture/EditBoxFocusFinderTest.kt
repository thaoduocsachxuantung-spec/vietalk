/*
 * Copyright 2026 VieTalk contributors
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

package com.google.android.accessibility.talkback.gesture

import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for [EditBoxFocusFinder]. */
class EditBoxFocusFinderTest {

  @Test
  fun scoreCandidate_prefersChatOrCommentBoxOverSearchBox() {
    val searchScore = EditBoxFocusFinder.scoreCandidate("Tìm kiếm", 200, 2400, isPassword = false)
    val chatScore = EditBoxFocusFinder.scoreCandidate("Nhập tin nhắn", 2200, 2400, isPassword = false)
    val commentTopScore =
      EditBoxFocusFinder.scoreCandidate("Viết bình luận", 300, 2400, isPassword = false)

    assertTrue(chatScore > searchScore)
    assertTrue(commentTopScore > searchScore)
    assertTrue(chatScore > commentTopScore)
  }

  @Test
  fun scoreCandidate_prefersLowerBoxWhenNoChatKeyword() {
    val topBox = EditBoxFocusFinder.scoreCandidate("Ghi chú", 300, 2400, isPassword = false)
    val bottomBox = EditBoxFocusFinder.scoreCandidate("Ghi chú", 2100, 2400, isPassword = false)
    assertTrue(bottomBox > topBox)
  }

  @Test
  fun scoreCandidate_deprioritizesPasswordField() {
    val normal = EditBoxFocusFinder.scoreCandidate("", 1000, 2400, isPassword = false)
    val password = EditBoxFocusFinder.scoreCandidate("", 1000, 2400, isPassword = true)
    assertTrue(normal > password)
  }
}
