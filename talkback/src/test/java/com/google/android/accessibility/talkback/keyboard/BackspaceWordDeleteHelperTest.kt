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

package com.google.android.accessibility.talkback.keyboard

import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Unit tests for [BackspaceWordDeleteHelper]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackspaceWordDeleteHelperTest {

  @After
  fun tearDown() {
    BackspaceWordDeleteHelper.detach()
  }

  @Test
  fun isDeleteKey_matchesKnownIdsAndLabelsInKeyboard() {
    val byId =
      AccessibilityNodeInfoCompat.obtain().apply {
        isTextEntryKey = true
        viewIdResourceName = "com.google.android.inputmethod.latin:id/key_pos_del"
      }
    assertTrue(BackspaceWordDeleteHelper.isDeleteKey(byId))

    val byViLabel =
      AccessibilityNodeInfoCompat.obtain().apply {
        isTextEntryKey = true
        contentDescription = "Xóa"
      }
    assertTrue(BackspaceWordDeleteHelper.isDeleteKey(byViLabel))

    val byEnLabel =
      AccessibilityNodeInfoCompat.obtain().apply {
        isTextEntryKey = true
        text = "Backspace"
      }
    assertTrue(BackspaceWordDeleteHelper.isDeleteKey(byEnLabel))
  }

  @Test
  fun isDeleteKey_rejectsDeleteAllAndNonKeyboardNodes() {
    assertFalse(BackspaceWordDeleteHelper.isDeleteKey(null))

    val nonKeyboard =
      AccessibilityNodeInfoCompat.obtain().apply {
        isTextEntryKey = false
        contentDescription = "Delete"
      }
    assertFalse(BackspaceWordDeleteHelper.isDeleteKey(nonKeyboard))

    val deleteAllId =
      AccessibilityNodeInfoCompat.obtain().apply {
        isTextEntryKey = true
        viewIdResourceName = "com.example:id/delete_all_button"
        contentDescription = "Delete"
      }
    assertFalse(BackspaceWordDeleteHelper.isDeleteKey(deleteAllId))

    val deleteAllLabel =
      AccessibilityNodeInfoCompat.obtain().apply {
        isTextEntryKey = true
        contentDescription = "Xóa tất cả"
      }
    assertFalse(BackspaceWordDeleteHelper.isDeleteKey(deleteAllLabel))
  }

  @Test
  fun cancelAndWasTriggered_returnsFalseWhenIdle() {
    assertFalse(BackspaceWordDeleteHelper.cancelAndWasTriggered())
  }

  @Test
  fun computeWordDeletion_collapsesDoubleSpaceAfterDeletingMiddleWord() {
    // Cursor right after "chào" in "Xin chào bạn" -> deleting "chào" leaves "Xin bạn" (1 space).
    val text = "Xin chào bạn"
    val cursor = "Xin chào".length
    val plan = BackspaceWordDeleteHelper.computeWordDeletion(text, cursor, cursor, isRepeatTick = false)
    assertTrue(plan is BackspaceWordDeleteHelper.DeletionPlan.Delete)
    val del = plan as BackspaceWordDeleteHelper.DeletionPlan.Delete
    assertEquals("Xin bạn", del.updatedText)
    assertEquals("Xin ".length, del.newCursor)
  }

  @Test
  fun computeWordDeletion_stopsAtPunctuationOnRepeatTickAndDeletesOnFreshHold() {
    val text = "Xin chào, "
    val cursor = text.length

    // During continuous hold (isRepeatTick=true), stops at ',' without deleting it.
    val stopPlan =
      BackspaceWordDeleteHelper.computeWordDeletion(text, cursor, cursor, isRepeatTick = true)
    assertEquals(BackspaceWordDeleteHelper.DeletionPlan.StoppedAtPunctuation(','), stopPlan)

    // After lifting finger and holding again (isRepeatTick=false), deletes ','.
    val deletePlan =
      BackspaceWordDeleteHelper.computeWordDeletion(text, cursor, cursor, isRepeatTick = false)
    assertTrue(deletePlan is BackspaceWordDeleteHelper.DeletionPlan.Delete)
    val del = deletePlan as BackspaceWordDeleteHelper.DeletionPlan.Delete
    assertEquals("Xin chào", del.updatedText)
  }

  @Test
  fun computeWordDeletion_stopsAtNewlineOnRepeatTickAndDeletesOnFreshHold() {
    val text = "Dòng một\n"
    val cursor = text.length

    val stopPlan =
      BackspaceWordDeleteHelper.computeWordDeletion(text, cursor, cursor, isRepeatTick = true)
    assertEquals(BackspaceWordDeleteHelper.DeletionPlan.StoppedAtNewline, stopPlan)

    val deletePlan =
      BackspaceWordDeleteHelper.computeWordDeletion(text, cursor, cursor, isRepeatTick = false)
    assertTrue(deletePlan is BackspaceWordDeleteHelper.DeletionPlan.Delete)
    val del = deletePlan as BackspaceWordDeleteHelper.DeletionPlan.Delete
    assertEquals("Dòng một", del.updatedText)
  }
}
