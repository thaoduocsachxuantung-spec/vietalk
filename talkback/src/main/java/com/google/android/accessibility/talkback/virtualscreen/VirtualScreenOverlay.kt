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

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat

/**
 * Full-screen coordinate-aligned accessible overlay: places each recognized item at its exact
 * screen bounds with zero extra header/control bars so touch exploration matches the underlying
 * app 1:1.
 */
class VirtualScreenOverlay(
  private val context: Context,
  private val onItemClick: (VirtualScreenItem) -> Unit,
  private val onScroll: (forward: Boolean) -> Unit,
) {
  private data class OverlayEntry(
    val bounds: android.graphics.Rect,
    val button: Button,
    var source: VirtualItemSource,
  )

  private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
  private var rootView: View? = null
  private val overlayEntries = ArrayList<OverlayEntry>()

  val isShowing: Boolean
    get() = rootView != null

  fun show(items: List<VirtualScreenItem>, maxHeightPx: Int = -1) {
    dismiss()

    overlayEntries.clear()
    val root =
      FrameLayout(context).apply {
        setBackgroundColor(Color.parseColor("#1A000000"))
      }

    ViewCompat.setAccessibilityDelegate(
      root,
      object : AccessibilityDelegateCompat() {
        override fun onInitializeAccessibilityNodeInfo(
          host: View,
          info: AccessibilityNodeInfoCompat,
        ) {
          super.onInitializeAccessibilityNodeInfo(host, info)
          info.addAction(AccessibilityActionCompat.ACTION_SCROLL_FORWARD)
          info.addAction(AccessibilityActionCompat.ACTION_SCROLL_BACKWARD)
        }

        override fun performAccessibilityAction(
          host: View,
          action: Int,
          args: Bundle?,
        ): Boolean {
          return when (action) {
            AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD -> {
              onScroll(true)
              true
            }
            AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD -> {
              onScroll(false)
              true
            }
            else -> super.performAccessibilityAction(host, action, args)
          }
        }
      },
    )

    addItemViews(root, items)

    val heightParam =
      if (maxHeightPx > 0) maxHeightPx else WindowManager.LayoutParams.MATCH_PARENT
    val params =
      WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        heightParam,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
          WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
      ).apply {
        if (maxHeightPx > 0) {
          gravity = Gravity.TOP or Gravity.START
        }
      }
    rootView = root
    val added = runCatching { windowManager.addView(root, params) }.isSuccess
    if (!added) {
      rootView = null
    }
  }

  /**
   * Refreshes recognized labels without removing the accessibility overlay window.
   * This lets OCR/cache results stay usable while optional AI labels arrive later.
   */
  fun update(items: List<VirtualScreenItem>) {
    val root = rootView as? FrameLayout ?: return
    // Add new items or update a matching entry in place, preserving accessibility focus.
    addItemViews(root, items)
  }

  private fun addItemViews(root: FrameLayout, items: List<VirtualScreenItem>) {
    for (item in items) {
      val existing =
        overlayEntries.firstOrNull { entry ->
          VirtualScreenUnreachableFilter.isDuplicateOverlayBounds(item.bounds, entry.bounds)
        }
      if (existing != null) {
        if (sourcePriority(item.source) >= sourcePriority(existing.source)) {
          existing.button.contentDescription = item.text
          existing.button.setOnClickListener { onItemClick(item) }
          existing.source = item.source
        }
        continue
      }
      val w = item.bounds.width().coerceAtLeast(1)
      val h = item.bounds.height().coerceAtLeast(1)
      val hitView =
        Button(context).apply {
          text = ""
          contentDescription = item.text
          setBackgroundColor(Color.TRANSPARENT)
          minWidth = 0
          minHeight = 0
          minimumWidth = 0
          minimumHeight = 0
          setPadding(0, 0, 0, 0)
          setOnClickListener { onItemClick(item) }
        }
      val lp =
        FrameLayout.LayoutParams(w, h).apply {
          leftMargin = item.bounds.left.coerceAtLeast(0)
          topMargin = item.bounds.top.coerceAtLeast(0)
        }
      root.addView(hitView, lp)
      overlayEntries.add(OverlayEntry(android.graphics.Rect(item.bounds), hitView, item.source))
    }
  }

  private fun sourcePriority(source: VirtualItemSource?): Int =
    when (source) {
      VirtualItemSource.ICON_CACHE -> 5
      VirtualItemSource.VIRTUAL_SCREEN_CACHE -> 4
      VirtualItemSource.ICON_AI -> 3
      VirtualItemSource.ACCESSIBILITY_NODE -> 2
      VirtualItemSource.OCR -> 1
      null -> 0
    }

  fun dismiss() {
    val view = rootView
    rootView = null
    overlayEntries.clear()
    if (view != null) {
      runCatching { windowManager.removeViewImmediate(view) }
    }
  }
}
