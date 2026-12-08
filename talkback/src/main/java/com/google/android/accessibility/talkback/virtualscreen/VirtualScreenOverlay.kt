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
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.accessibility.talkback.R

/** Accessible overlay displaying all recognized virtual screen items and action buttons. */
class VirtualScreenOverlay(
  private val context: Context,
  private val onItemClick: (VirtualScreenItem) -> Unit,
  private val onRescan: () -> Unit,
  private val onScrollAndRescan: () -> Unit,
  private val onTranslateAll: () -> Unit,
  private val onClose: () -> Unit,
) {
  private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
  private var rootView: View? = null

  val isShowing: Boolean
    get() = rootView != null

  fun show(items: List<VirtualScreenItem>) {
    dismiss()

    val pad = (12 * context.resources.displayMetrics.density).toInt()
    val container =
      LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.parseColor("#EE111827"))
        setPadding(pad, pad * 2, pad, pad)
      }

    val header =
      TextView(context).apply {
        text = context.getString(R.string.virtual_screen_header, items.size)
        setTextColor(Color.WHITE)
        textSize = 18f
        setPadding(0, 0, 0, pad)
      }
    container.addView(header)

    val controlsRow =
      LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(
          Button(context).apply {
            text = context.getString(R.string.virtual_screen_rescan)
            setOnClickListener { onRescan() }
          }
        )
        addView(
          Button(context).apply {
            text = context.getString(R.string.virtual_screen_scroll_rescan)
            setOnClickListener { onScrollAndRescan() }
          }
        )
        addView(
          Button(context).apply {
            text = context.getString(R.string.virtual_screen_translate)
            setOnClickListener { onTranslateAll() }
          }
        )
        addView(
          Button(context).apply {
            text = context.getString(R.string.close_string)
            setOnClickListener { onClose() }
          }
        )
      }
    container.addView(controlsRow)

    val listLayout =
      LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
      }
    if (items.isEmpty()) {
      listLayout.addView(
        TextView(context).apply {
          text = context.getString(R.string.virtual_screen_empty)
          setTextColor(Color.LTGRAY)
          setPadding(0, pad, 0, pad)
        }
      )
    } else {
      for (item in items) {
        val btn =
          Button(context).apply {
            text = item.text
            isAllCaps = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setOnClickListener { onItemClick(item) }
          }
        listLayout.addView(btn)
      }
    }

    val scroll =
      ScrollView(context).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        addView(listLayout)
      }
    container.addView(scroll)

    val params =
      WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
      )
    rootView = container
    windowManager.addView(container, params)
  }

  fun dismiss() {
    val view = rootView ?: return
    rootView = null
    runCatching { windowManager.removeViewImmediate(view) }
  }
}
