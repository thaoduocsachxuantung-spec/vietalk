/*
 * Copyright (C) 2026 VieTalk contributors
 * Licensed under the Apache License, Version 2.0.
 */

package com.google.android.accessibility.talkback.actor

import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExpandSeeMoreHelperTest {

  @Test
  fun findNodeByTextPrefix_matchesExpandedNodeByDiacriticInsensitivePrefix() {
    val root = node(null)
    node("Tin nhắn khác", root)
    val expanded = node("Xin chào, đây là tin nhắn rất dài đã được mở rộng đầy đủ", root)

    val found =
      ExpandSeeMoreHelper.findNodeByTextPrefix(root, "Xin chào, đây là tin nhắn rất dài")

    assertSame(expanded, found)
  }

  @Test
  fun findNodeByTextPrefix_returnsNullWhenPrefixEmptyOrAbsent() {
    val root = node(null)
    node("Nội dung nào đó", root)

    assertNull(ExpandSeeMoreHelper.findNodeByTextPrefix(root, ""))
    assertNull(ExpandSeeMoreHelper.findNodeByTextPrefix(root, "Không tồn tại"))
  }

  @Test
  fun findNodeByTextPrefix_canMatchRootItself() {
    val root = node("Thông điệp cần mở rộng thêm")

    assertEquals(
      "Thông điệp cần mở rộng thêm",
      ExpandSeeMoreHelper.findNodeByTextPrefix(root, "Thông điệp cần")?.text,
    )
  }

  private fun node(
    text: String?,
    parent: AccessibilityNodeInfoCompat? = null,
  ): AccessibilityNodeInfoCompat {
    val raw = AccessibilityNodeInfo.obtain()
    raw.text = text
    raw.className = "android.widget.TextView"
    raw.isVisibleToUser = true
    val node = AccessibilityNodeInfoCompat.wrap(raw)
    if (parent != null) {
      shadowOf(parent.unwrap()).addChild(raw)
    }
    return node
  }
}
