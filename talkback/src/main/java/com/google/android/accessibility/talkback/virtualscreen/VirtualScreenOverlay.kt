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
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import com.google.android.accessibility.talkback.R
import java.util.Locale

/**
 * Displays recognized items either as a full-screen 1:1 coordinate-aligned overlay ([DisplayMode.OVERLAY])
 * or as a scrollable accessible list ([DisplayMode.LIST]) for Hidden Buttons fallback when exact
 * screen coordinates are hard to hit.
 */
class VirtualScreenOverlay(
  private val context: Context,
  private val onItemClick: (VirtualScreenItem) -> Unit,
  private val onScroll: (forward: Boolean) -> Unit,
  private val onSwitchToOverlay: (() -> Unit)? = null,
  private val onClose: (() -> Unit)? = null,
) {
  enum class DisplayMode {
    OVERLAY,
    LIST,
  }

  private data class OverlayEntry(
    val bounds: android.graphics.Rect,
    val button: Button,
    var source: VirtualItemSource,
  )

  private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
  private var rootView: View? = null
  private var listContainer: LinearLayout? = null
  private var listHeaderTitle: TextView? = null
  private var currentMode: DisplayMode = DisplayMode.OVERLAY
  private val overlayEntries = ArrayList<OverlayEntry>()

  val isShowing: Boolean
    get() = rootView != null

  fun show(
    items: List<VirtualScreenItem>,
    maxHeightPx: Int = -1,
    mode: DisplayMode = DisplayMode.OVERLAY,
  ) {
    dismiss()
    currentMode = mode
    overlayEntries.clear()
    listContainer = null
    listHeaderTitle = null

    val root =
      if (mode == DisplayMode.LIST) {
        buildListRoot(items)
      } else {
        buildOverlayRoot(items)
      }

    val heightParam =
      if (maxHeightPx > 0) maxHeightPx else WindowManager.LayoutParams.MATCH_PARENT
    val layoutFlags =
      if (maxHeightPx > 0) {
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
      } else {
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
          WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
      }
    val params =
      WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        heightParam,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        layoutFlags,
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
      listContainer = null
      listHeaderTitle = null
    }
  }

  private fun buildOverlayRoot(items: List<VirtualScreenItem>): FrameLayout {
    val root =
      object : FrameLayout(context) {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
          if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            onClose?.invoke()
            return true
          }
          return super.dispatchKeyEvent(event)
        }
      }.apply {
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
    return root
  }

  private fun buildListRoot(items: List<VirtualScreenItem>): FrameLayout {
    val pad = dp(12)
    val outer =
      object : FrameLayout(context) {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
          if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            onClose?.invoke()
            return true
          }
          return super.dispatchKeyEvent(event)
        }
      }.apply {
        setBackgroundColor(Color.parseColor("#E6121212"))
      }
    val column =
      LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, dp(40), pad, dp(24))
      }

    val header =
      LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, 0, 0, dp(8))
      }
    val title =
      TextView(context).apply {
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        text = context.getString(R.string.hidden_buttons_list_header, items.size)
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
      }
    listHeaderTitle = title
    header.addView(title)

    if (onSwitchToOverlay != null) {
      val switchBtn =
        Button(context).apply {
          text = context.getString(R.string.hidden_buttons_switch_overlay)
          setOnClickListener { onSwitchToOverlay.invoke() }
        }
      header.addView(switchBtn)
    }
    if (onClose != null) {
      val closeBtn =
        Button(context).apply {
          text = context.getString(R.string.hidden_buttons_close_btn)
          setOnClickListener { onClose.invoke() }
        }
      header.addView(closeBtn)
    }
    column.addView(header)

    val container =
      LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
      }
    listContainer = container
    val scrollView =
      ScrollView(context).apply {
        addView(container)
      }
    column.addView(
      scrollView,
      LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        0,
        1f,
      ),
    )
    outer.addView(
      column,
      FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.MATCH_PARENT,
      ),
    )
    populateListItems(container, items)
    return outer
  }

  /**
   * Refreshes recognized labels without removing the accessibility overlay window.
   * This lets OCR/cache results stay usable while optional AI labels arrive later.
   */
  fun update(items: List<VirtualScreenItem>) {
    if (currentMode == DisplayMode.LIST) {
      val container = listContainer ?: return
      populateListItems(container, items)
      listHeaderTitle?.text =
        context.getString(R.string.hidden_buttons_list_header, overlayEntries.size)
      return
    }
    val root = rootView as? FrameLayout ?: return
    // Add new items or update a matching entry in place, preserving accessibility focus.
    addItemViews(root, items)
  }

  private fun populateListItems(container: LinearLayout, items: List<VirtualScreenItem>) {
    val metrics = context.resources.displayMetrics
    val screenW = metrics.widthPixels.coerceAtLeast(1)
    val screenH = metrics.heightPixels.coerceAtLeast(1)
    for (item in items) {
      val existing =
        overlayEntries.firstOrNull { entry ->
          VirtualScreenUnreachableFilter.isDuplicateOverlayBounds(item.bounds, entry.bounds)
        }
      val displayLabel = formatListLabel(item, screenW, screenH)
      if (existing != null) {
        if (sourcePriority(item.source) >= sourcePriority(existing.source)) {
          existing.button.text = displayLabel
          existing.button.contentDescription = displayLabel
          applyItemAccessibility(existing.button, item)
          existing.button.setOnClickListener { onItemClick(item) }
          existing.source = item.source
        }
        continue
      }
      val row =
        Button(context).apply {
          text = displayLabel
          contentDescription = displayLabel
          gravity = Gravity.START or Gravity.CENTER_VERTICAL
          isAllCaps = false
          minHeight = dp(48)
          setTextColor(Color.WHITE)
          setBackgroundColor(Color.parseColor("#33FFFFFF"))
          setPadding(dp(12), dp(10), dp(12), dp(10))
          setOnClickListener { onItemClick(item) }
        }
      applyItemAccessibility(row, item)
      val lp =
        LinearLayout.LayoutParams(
          LinearLayout.LayoutParams.MATCH_PARENT,
          LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
          bottomMargin = dp(6)
        }
      container.addView(row, lp)
      overlayEntries.add(OverlayEntry(android.graphics.Rect(item.bounds), row, item.source))
    }
    listHeaderTitle?.text =
      context.getString(R.string.hidden_buttons_list_header, overlayEntries.size)
  }

  private fun formatListLabel(item: VirtualScreenItem, screenW: Int, screenH: Int): String {
    val posY = item.bounds.centerY().toFloat() / screenH
    val posX = item.bounds.centerX().toFloat() / screenW
    val v =
      when {
        posY < 0.33f -> "trên"
        posY > 0.67f -> "dưới"
        else -> "giữa"
      }
    val h =
      when {
        posX < 0.33f -> "trái"
        posX > 0.67f -> "phải"
        else -> "giữa"
      }
    val unlabeled = context.getString(R.string.value_unlabelled)
    return if (item.text.isBlank() || item.text == unlabeled) {
      "$unlabeled ($v - $h)"
    } else {
      "${item.text} ($v - $h)"
    }
  }

  private fun dp(value: Int): Int =
    TypedValue.applyDimension(
      TypedValue.COMPLEX_UNIT_DIP,
      value.toFloat(),
      context.resources.displayMetrics,
    ).toInt()

  private fun addItemViews(root: FrameLayout, items: List<VirtualScreenItem>) {
    val unlabeled = context.getString(R.string.value_unlabelled)
    for (item in items) {
      val spokenLabel = item.text.trim().ifEmpty { unlabeled }
      val existing =
        overlayEntries.firstOrNull { entry ->
          VirtualScreenUnreachableFilter.isDuplicateOverlayBounds(item.bounds, entry.bounds)
        }
      if (existing != null) {
        if (sourcePriority(item.source) >= sourcePriority(existing.source)) {
          existing.button.contentDescription = spokenLabel
          applyItemAccessibility(existing.button, item)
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
          contentDescription = spokenLabel
          setBackgroundColor(Color.TRANSPARENT)
          minWidth = 0
          minHeight = 0
          minimumWidth = 0
          minimumHeight = 0
          setPadding(0, 0, 0, 0)
          setOnClickListener { onItemClick(item) }
        }
      applyItemAccessibility(hitView, item)
      val lp =
        FrameLayout.LayoutParams(w, h).apply {
          leftMargin = item.bounds.left.coerceAtLeast(0)
          topMargin = item.bounds.top.coerceAtLeast(0)
        }
      root.addView(hitView, lp)
      overlayEntries.add(OverlayEntry(android.graphics.Rect(item.bounds), hitView, item.source))
    }
  }

  /**
   * Ensures TalkBack announces the real control type (e.g. checkbox, dropdown, switch, edit box)
   * for both labeled and unlabeled items, while omitting the repetitive "Button" role.
   */
  private fun applyItemAccessibility(view: View, item: VirtualScreenItem) {
    val target = item.targetNode
    val className = item.roleOverride?.takeIf { it.isNotBlank() } ?: target?.className
    val isCheckable = target?.isCheckable == true
    val isChecked = target?.isChecked == true
    val roleRes = resolveSpokenRoleRes(className, isCheckable)
    val roleLabel = roleRes?.let { context.getString(it) }
    ViewCompat.setAccessibilityDelegate(
      view,
      object : AccessibilityDelegateCompat() {
        override fun onInitializeAccessibilityNodeInfo(
          host: View,
          info: AccessibilityNodeInfoCompat,
        ) {
          super.onInitializeAccessibilityNodeInfo(host, info)
          // Use View className so TalkBack does not automatically append "Button" to every item.
          info.className = View::class.java.name
          info.roleDescription = roleLabel
          if (isCheckable) {
            info.isCheckable = true
            info.isChecked = isChecked
          }
        }
      },
    )
  }

  companion object {
    internal fun resolveSpokenRoleRes(className: CharSequence?, isCheckable: Boolean): Int? {
      val raw = className?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
      return when {
        raw.contains("checkbox") -> R.string.hidden_buttons_role_checkbox
        raw.contains("radiobutton") -> R.string.hidden_buttons_role_radio_button
        raw.contains("switch") || raw.contains("togglebutton") || raw.contains("compoundbutton") ->
          R.string.hidden_buttons_role_switch
        raw.contains("spinner") -> R.string.hidden_buttons_role_dropdown
        raw.contains("edittext") -> R.string.hidden_buttons_role_edit_text
        raw.contains("seekbar") -> R.string.hidden_buttons_role_slider
        raw.contains("tabview") || raw.contains("tabwidget") -> R.string.hidden_buttons_role_tab
        isCheckable -> R.string.hidden_buttons_role_checkbox
        else -> null
      }
    }
  }

  private fun sourcePriority(source: VirtualItemSource?): Int =
    when (source) {
      VirtualItemSource.ICON_AI -> 6
      VirtualItemSource.ICON_CACHE -> 5
      VirtualItemSource.VIRTUAL_SCREEN_CACHE -> 4
      VirtualItemSource.ACCESSIBILITY_NODE -> 2
      VirtualItemSource.OCR -> 1
      null -> 0
    }

  fun dismiss() {
    val view = rootView
    rootView = null
    listContainer = null
    listHeaderTitle = null
    overlayEntries.clear()
    if (view != null) {
      runCatching { windowManager.removeViewImmediate(view) }
    }
  }
}
