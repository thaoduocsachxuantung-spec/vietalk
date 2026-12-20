/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License.
 */

package com.google.android.accessibility.talkback.imagecaption

import android.graphics.Rect
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat

/**
 * Remembers, in memory only, the label that was last read aloud for an element, so that features
 * working on the focused element (such as translating it) can use that label when the element has
 * no text of its own.
 */
object CaptionLabelMemory {
  private const val MAX_ENTRIES = 200

  private val labels =
    object : LinkedHashMap<String, String>(16, 0.75f, true) {
      override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
        size > MAX_ENTRIES
    }

  /** Identifies an element by its app, class, view id and place on the screen. */
  private fun keyOf(node: AccessibilityNodeInfoCompat?): String? {
    if (node == null) return null
    val bounds = Rect()
    node.getBoundsInScreen(bounds)
    if (bounds.isEmpty) return null
    return "${node.packageName}|${node.className}|${node.viewIdResourceName}|" +
      "${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}"
  }

  @JvmStatic
  @Synchronized
  fun remember(node: AccessibilityNodeInfoCompat?, text: CharSequence?) {
    val key = keyOf(node) ?: return
    val value = text?.toString()?.trim().orEmpty()
    if (value.isEmpty()) return
    labels[key] = value
  }

  /** The label last read for this element, or null. */
  @JvmStatic
  @Synchronized
  fun recall(node: AccessibilityNodeInfoCompat?): String? {
    val key = keyOf(node) ?: return null
    return labels[key]
  }

  /** Forgets everything (used by tests). */
  @JvmStatic
  @Synchronized
  fun clear() {
    labels.clear()
  }
}
