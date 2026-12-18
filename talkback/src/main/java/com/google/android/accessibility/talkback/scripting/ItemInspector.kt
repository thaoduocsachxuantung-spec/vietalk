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

package com.google.android.accessibility.talkback.scripting

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.text.style.ClickableSpan
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils
import com.google.android.accessibility.utils.SpannableUtils.SpannableWithOffset
import com.google.android.accessibility.utils.traversal.SpannableTraversalUtils
import java.util.concurrent.Executors
import java.util.function.Consumer
import org.json.JSONArray
import org.json.JSONObject

object ItemInspector {
  @JvmStatic
  fun inspect(context: Context, node: AccessibilityNodeInfoCompat?): String {
    node ?: return context.getString(R.string.script_inspect_no_item)
    val bounds = Rect().also { node.getBoundsInScreen(it) }
    val boundsSummary =
      if (!bounds.isEmpty) {
        "[${bounds.left}, ${bounds.top}, ${bounds.right}, ${bounds.bottom}] " +
          "(${bounds.width()}x${bounds.height()}, center=${bounds.centerX()},${bounds.centerY()})"
      } else {
        null
      }
    val flags = FLAGS.filter { (_, test) -> test(node) }.map { it.first }
    val actions = node.actionList.map { formatAction(it) }.distinct()
    val spans = collectClickableSpanLabels(node)
    val scrollableParent = findScrollableParentSummary(node)
    val childrenSummary = summarizeChildren(node)
    val guide = buildInteractionGuide(node, scrollableParent != null, spans.isNotEmpty())

    val details =
      listOf(
          "guide" to guide,
          "id" to node.viewIdResourceName,
          "className" to node.className,
          "role" to ScriptRoles.role(node),
          "appRole" to ScriptRoles.appRole(node).takeIf { it != ScriptRoles.role(node) },
          "app" to node.packageName,
          "activity" to Scripts.currentActivity(),
          "window" to Scripts.currentWindowTitle(),
          "text" to AccessibilityNodeInfoUtils.getText(node),
          "contentDescription" to node.contentDescription,
          "hint" to AccessibilityNodeInfoUtils.getHintText(node),
          "stateDescription" to node.stateDescription,
          "tooltip" to node.tooltipText,
          "error" to node.error,
          "paneTitle" to node.paneTitle,
          "bounds" to boundsSummary,
          "visibleToUser" to node.isVisibleToUser.toString(),
          "range" to node.rangeInfo?.let { "${it.current}/${it.max} (min=${it.min})" },
          "collectionItem" to
            node.collectionItemInfo?.let { "row=${it.rowIndex}, col=${it.columnIndex}" },
          "flags" to flags.takeIf { it.isNotEmpty() }?.joinToString(", "),
          "actions" to actions.takeIf { it.isNotEmpty() }?.joinToString(", "),
          "clickableSpans" to spans.takeIf { it.isNotEmpty() }?.joinToString("; "),
          "scrollableParent" to scrollableParent,
          "children" to childrenSummary,
          "rules" to Scripts.rule(node)?.sources?.joinToString("; "),
        )
        .filterNot { it.second.isNullOrEmpty() }
        .joinToString("\n") { (name, value) -> "$name: $value" }
    context.copyToClipboard(context.getString(R.string.script_inspect_clip_label), details)
    val message = node.viewIdResourceName?.let { R.string.script_inspect_copied }
    return context.getString(message ?: R.string.script_inspect_no_id, details)
  }

  private fun buildInteractionGuide(
    node: AccessibilityNodeInfoCompat,
    hasScrollableParent: Boolean,
    hasClickableSpans: Boolean,
  ): String {
    val hints = mutableListOf<String>()
    if (!node.isEnabled) {
      hints.add("Đang bị vô hiệu hóa (disabled)")
    }
    val supportsClick =
      node.isClickable ||
        AccessibilityNodeInfoUtils.supportsAction(node, AccessibilityNodeInfoCompat.ACTION_CLICK)
    if (supportsClick) {
      hints.add("Nhấn đúp để kích hoạt")
    } else {
      hints.add("Không có ACTION_CLICK chuẩn (nếu cần bấm hãy dùng Nhấn trực tiếp hoặc Màn hình ảo)")
    }
    if (
      node.isLongClickable ||
        AccessibilityNodeInfoUtils.supportsAction(node, AccessibilityNodeInfoCompat.ACTION_LONG_CLICK)
    ) {
      hints.add("Có thể nhấn giữ")
    }
    if (node.isEditable) {
      hints.add("Ô nhập liệu (hỗ trợ nhập văn bản)")
    }
    if (node.isCheckable) {
      hints.add(if (node.isChecked) "Có công tắc/ô chọn (đang bật)" else "Có công tắc/ô chọn (đang tắt)")
    }
    if (node.isScrollable) {
      hints.add("Vùng cuộn được")
    } else if (hasScrollableParent) {
      hints.add("Nằm trong vùng cuộn")
    }
    if (node.rangeInfo != null) {
      hints.add("Thanh trượt (vuốt lên/xuống hoặc dùng phím âm lượng)")
    }
    if (hasClickableSpans) {
      hints.add("Có liên kết/ClickableSpan ẩn trong văn bản")
    }
    return hints.joinToString("; ")
  }

  private fun collectClickableSpanLabels(node: AccessibilityNodeInfoCompat): List<String> {
    val spannables = mutableListOf<SpannableWithOffset>()
    SpannableTraversalUtils.getSpannableStringsWithTargetClickableSpanInNodeTree(
      node,
      ClickableSpan::class.java,
      spannables,
    )
    val labels = mutableListOf<String>()
    for (entry in spannables) {
      val sp = entry.spannableString ?: continue
      val spans = sp.getSpans(0, sp.length, ClickableSpan::class.java) ?: continue
      for (span in spans) {
        val start = sp.getSpanStart(span)
        val end = sp.getSpanEnd(span)
        if (start >= 0 && end > start) {
          val text = sp.subSequence(start, end).toString().trim()
          if (text.isNotEmpty()) labels.add(text)
        }
      }
    }
    return labels.distinct()
  }

  private fun findScrollableParentSummary(node: AccessibilityNodeInfoCompat): String? {
    var cur = node.parent
    var depth = 0
    while (cur != null && depth < 12) {
      if (cur.isScrollable) {
        val cls = cur.className?.toString()?.substringAfterLast('.').orEmpty()
        val id = cur.viewIdResourceName?.let { " id=$it" }.orEmpty()
        val fwd =
          AccessibilityNodeInfoUtils.supportsAction(
            cur,
            AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD,
          )
        val bwd =
          AccessibilityNodeInfoUtils.supportsAction(
            cur,
            AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD,
          )
        return "$cls$id (fwd=$fwd, bwd=$bwd)"
      }
      cur = cur.parent
      depth++
    }
    return null
  }

  private fun summarizeChildren(node: AccessibilityNodeInfoCompat): String? {
    val total = node.childCount
    if (total <= 0) return null
    val preview = mutableListOf<String>()
    val limit = total.coerceAtMost(5)
    for (i in 0 until limit) {
      val child = node.getChild(i) ?: continue
      val role = ScriptRoles.role(child).takeIf { it != "none" }
      val cls = child.className?.toString()?.substringAfterLast('.').orEmpty()
      val label =
        child.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
          ?: AccessibilityNodeInfoUtils.getText(child)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
          ?: child.viewIdResourceName?.substringAfterLast('/')
          ?: ""
      val tag = role ?: cls
      preview.add("[$i] $tag${if (label.isNotEmpty()) "=\"${label.take(40)}\"" else ""}")
    }
    return "count=$total (${preview.joinToString(", ")})"
  }

  private fun formatAction(action: AccessibilityActionCompat): String {
    val name =
      when (action.id) {
        AccessibilityNodeInfoCompat.ACTION_CLICK -> "CLICK"
        AccessibilityNodeInfoCompat.ACTION_LONG_CLICK -> "LONG_CLICK"
        AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD -> "SCROLL_FORWARD"
        AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD -> "SCROLL_BACKWARD"
        AccessibilityNodeInfoCompat.ACTION_SET_TEXT -> "SET_TEXT"
        AccessibilityNodeInfoCompat.ACTION_EXPAND -> "EXPAND"
        AccessibilityNodeInfoCompat.ACTION_COLLAPSE -> "COLLAPSE"
        AccessibilityNodeInfoCompat.ACTION_DISMISS -> "DISMISS"
        AccessibilityNodeInfoCompat.ACTION_COPY -> "COPY"
        AccessibilityNodeInfoCompat.ACTION_PASTE -> "PASTE"
        AccessibilityNodeInfoCompat.ACTION_SELECT -> "SELECT"
        AccessibilityNodeInfoCompat.ACTION_ACCESSIBILITY_FOCUS -> "A11Y_FOCUS"
        AccessibilityNodeInfoCompat.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> "CLEAR_A11Y_FOCUS"
        AccessibilityActionCompat.ACTION_SHOW_ON_SCREEN.id -> "SHOW_ON_SCREEN"
        AccessibilityActionCompat.ACTION_SCROLL_UP.id -> "SCROLL_UP"
        AccessibilityActionCompat.ACTION_SCROLL_DOWN.id -> "SCROLL_DOWN"
        AccessibilityActionCompat.ACTION_SCROLL_LEFT.id -> "SCROLL_LEFT"
        AccessibilityActionCompat.ACTION_SCROLL_RIGHT.id -> "SCROLL_RIGHT"
        else -> "ID_${action.id}"
      }
    val label = action.label?.toString()?.trim().orEmpty()
    return if (label.isNotEmpty()) "$name(\"$label\")" else name
  }

  /**
   * Copies every item on screen as JSON, then gives [done] what to say. Reading the screen asks the
   * app about each item in turn, so it happens off the main thread.
   */
  @JvmStatic
  fun copyScreenTree(context: Context, node: AccessibilityNodeInfoCompat?, done: Consumer<String>) {
    val main = Handler(Looper.getMainLooper())
    treeReader.execute {
      val message =
        try {
          readScreenTree(context, node)
        } catch (e: RuntimeException) {
          context.getString(R.string.script_tree_none)
        }
      main.post { done.accept(message) }
    }
  }

  private fun readScreenTree(context: Context, node: AccessibilityNodeInfoCompat?): String {
    val activeRoot = (context as? AccessibilityService)?.rootInActiveWindow
    val root =
      node?.let(AccessibilityNodeInfoUtils::getRoot)
        ?: activeRoot?.let(AccessibilityNodeInfoCompat::wrap)
        ?: return context.getString(R.string.script_tree_none)
    var count = 0
    fun describe(item: AccessibilityNodeInfoCompat, depth: Int): JSONObject =
      JSONObject().apply {
        count++
        putOpt("id", item.viewIdResourceName)
        putOpt("class", item.className?.toString()?.substringAfterLast('.'))
        putOpt("role", ScriptRoles.role(item).takeIf { it != "none" })
        putOpt("text", AccessibilityNodeInfoUtils.getText(item)?.toString())
        putOpt("description", item.contentDescription?.toString())
        putOpt("hint", item.hintText?.toString())
        putOpt("state", item.stateDescription?.toString())
        putList("flags", FLAGS.filter { (_, test) -> test(item) }.map { it.first })
        putList("actions", item.actionList.mapNotNull { it.label?.toString() })
        putList("rules", Scripts.rule(item)?.sources.orEmpty())
        if (depth < MAX_DEPTH) {
          val children = item.children().asSequence().takeWhile { count < MAX_ITEMS }
          putList("children", children.map { describe(it, depth + 1) }.toList())
        }
      }
    val tree =
      JSONObject()
        .putOpt("app", root.packageName?.toString())
        .putOpt("activity", Scripts.currentActivity())
        .putOpt("window", Scripts.currentWindowTitle())
        .put("root", describe(root, 0))
    context.copyToClipboard(context.getString(R.string.script_tree_clip_label), tree.toString(1))
    return context.getString(R.string.script_tree_copied, count)
  }

  private fun JSONObject.putList(key: String, values: List<Any>) {
    if (values.isNotEmpty()) put(key, JSONArray(values))
  }

  private val treeReader by lazy { Executors.newSingleThreadExecutor() }
  private const val MAX_DEPTH = 60
  private const val MAX_ITEMS = 2000

  private val FLAGS: List<Pair<String, (AccessibilityNodeInfoCompat) -> Boolean>> =
    listOf(
      "clickable" to { it.isClickable },
      "longClickable" to { it.isLongClickable },
      "focusable" to { it.isFocusable },
      "checkable" to { it.isCheckable },
      "checked" to { it.isChecked },
      "selected" to { it.isSelected },
      "editable" to { it.isEditable },
      "scrollable" to { it.isScrollable },
      "heading" to AccessibilityNodeInfoUtils::isHeading,
      "password" to { it.isPassword },
      "focused" to { it.isAccessibilityFocused },
      "offscreen" to { !it.isVisibleToUser },
      "disabled" to { !it.isEnabled },
    )
}

fun Context.copyToClipboard(label: CharSequence, text: CharSequence): Boolean =
  getSystemService(ClipboardManager::class.java)
    ?.setPrimaryClip(ClipData.newPlainText(label, text)) != null
