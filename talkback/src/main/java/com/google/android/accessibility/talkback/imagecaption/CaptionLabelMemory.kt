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
  private const val MAX_STABLE_IDS = 500
  private const val MAX_COLLECTION_ANCESTOR_DEPTH = 4

  private val labels =
    object : LinkedHashMap<String, String>(16, 0.75f, true) {
      override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
        size > MAX_ENTRIES
    }

  private val stableIds =
    object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {
      override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
        size > MAX_STABLE_IDS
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

  /**
   * Identifies a fixed control outside lists/collections by app, class and non-empty view id,
   * so scrolling does not bring back the "Unlabelled" announcement for an already-labeled control.
   */
  private fun stableKeyOf(node: AccessibilityNodeInfoCompat?): String? {
    if (node == null) return null
    val viewId = node.viewIdResourceName
    if (viewId.isNullOrEmpty() || isInCollection(node)) return null
    return "${node.packageName}|${node.className}|$viewId"
  }

  private fun isInCollection(node: AccessibilityNodeInfoCompat): Boolean {
    var current: AccessibilityNodeInfoCompat? = node
    var depth = 0
    while (current != null && depth < MAX_COLLECTION_ANCESTOR_DEPTH) {
      if (current.collectionItemInfo != null) return true
      current = current.parent
      depth++
    }
    return false
  }

  @JvmStatic
  @Synchronized
  fun remember(node: AccessibilityNodeInfoCompat?, text: CharSequence?) {
    val value = text?.toString()?.trim().orEmpty()
    if (value.isEmpty()) return
    keyOf(node)?.let { labels[it] = value }
    stableKeyOf(node)?.let { stableIds[it] = true }
  }

  /** Whether this element already has a remembered automatic or cached label. */
  @JvmStatic
  @Synchronized
  fun hasLabel(node: AccessibilityNodeInfoCompat?): Boolean {
    val key = keyOf(node)
    if (key != null && labels.containsKey(key)) return true
    val stableKey = stableKeyOf(node)
    return stableKey != null && stableIds.containsKey(stableKey)
  }

  /** The label last read for this element, or null. */
  @JvmStatic
  @Synchronized
  fun recall(node: AccessibilityNodeInfoCompat?): String? {
    val key = keyOf(node) ?: return null
    return labels[key]
  }

  /** Forgets everything (used by tests and when saved auto-labels are deleted). */
  @JvmStatic
  @Synchronized
  fun clear() {
    labels.clear()
    stableIds.clear()
  }
}
