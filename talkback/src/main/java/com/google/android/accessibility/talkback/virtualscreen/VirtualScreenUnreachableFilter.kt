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
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Filtering and grouping helpers so Virtual Screen skips redundant OCR/AI work on controls TalkBack
 * can already focus, catches suspected unreachable controls and giant merged image menus, and
 * deduplicates overlapping overlay hitboxes on the unified screen plane.
 */
object VirtualScreenUnreachableFilter {
  const val MIN_UNREACHABLE_NODE_PX = 16
  const val MAX_AI_ICON_SIDE_PX = 420
  const val MAX_AI_ICON_AREA_PX = 140_000
  private const val MAX_WIDE_BAR_HEIGHT_PX = 180
  private const val GIANT_CONTAINER_AREA_RATIO = 0.45f
  private const val MULTI_OCR_CONTAINER_AREA_RATIO = 0.08f
  private const val MULTI_OCR_CONTAINER_WIDTH_RATIO = 0.65f
  private const val DUPLICATE_OVERLAP_RATIO = 0.6f
  private const val FOCUS_COVER_OVERLAP_RATIO = 0.5f
  private const val CENTER_CONTAIN_TOLERANCE_PX = 4
  private const val SAME_CENTER_TOLERANCE_PX = 10

  data class OcrSegment(val text: String, val bounds: Rect)

  data class FocusableBox(
    val bounds: Rect,
    val className: String = "",
    val isGiantMerged: Boolean = false,
  )

  private val explicitInteractiveClassKeywords =
    listOf(
      "imagebutton",
      "checkbox",
      "radiobutton",
      "switch",
      "togglebutton",
      "compoundbutton",
      "edittext",
      "button",
      "chip",
      "floatingactionbutton",
      "seekbar",
      "spinner",
      "tabview",
      "tabwidget",
    )

  private val suspectedClassKeywords =
    explicitInteractiveClassKeywords + listOf("imageview", "icon")

  private val dynamicTextRegex =
    Regex(
      """^([+(]?\d[\d.,:/\s]*[%kKmMbBđ₫$€£¥+)]*|\d{1,2}:\d{2}(\s?[apAP][mM])?|\d{1,2}/\d{1,2}(/\d{2,4})?)$"""
    )

  /** Splits an OCR line into distinct clickable segments when elements have wide horizontal gaps. */
  @JvmStatic
  fun splitOcrLineByGaps(
    lineText: String,
    lineBounds: Rect,
    elements: List<OcrSegment>,
  ): List<OcrSegment> {
    val valid = elements.filter { it.text.isNotBlank() && !it.bounds.isEmpty }
    if (valid.size < 2) {
      val trimmed = lineText.trim()
      return if (trimmed.isNotEmpty() && !lineBounds.isEmpty) {
        listOf(OcrSegment(trimmed, Rect(lineBounds)))
      } else {
        emptyList()
      }
    }

    val sorted = valid.sortedBy { it.bounds.left }
    val totalChars = sorted.sumOf { it.text.length }.coerceAtLeast(1)
    val totalWidth = sorted.sumOf { it.bounds.width().coerceAtLeast(1) }
    val avgCharWidth = (totalWidth.toFloat() / totalChars).coerceAtLeast(6f)
    val lineHeight = lineBounds.height().coerceAtLeast(12).toFloat()
    val gapThreshold = max(lineHeight * 1.1f, avgCharWidth * 2.5f)

    val groups = ArrayList<OcrSegment>()
    var groupText = StringBuilder(sorted[0].text.trim())
    var groupBounds = Rect(sorted[0].bounds)
    var prevRight = sorted[0].bounds.right

    for (i in 1 until sorted.size) {
      val next = sorted[i]
      val gap = next.bounds.left - prevRight
      if (gap > gapThreshold) {
        val text = groupText.toString().trim()
        if (text.isNotEmpty()) {
          groups.add(OcrSegment(text, Rect(groupBounds)))
        }
        groupText = StringBuilder(next.text.trim())
        groupBounds = Rect(next.bounds)
      } else {
        if (groupText.isNotEmpty()) groupText.append(' ')
        groupText.append(next.text.trim())
        groupBounds.union(next.bounds)
      }
      prevRight = max(prevRight, next.bounds.right)
    }

    val lastText = groupText.toString().trim()
    if (lastText.isNotEmpty()) {
      groups.add(OcrSegment(lastText, Rect(groupBounds)))
    }
    return groups
  }

  /** Marks focusable containers/images that wrap multiple sub-items or most of the screen. */
  @JvmStatic
  fun annotateFocusableBoxes(
    rawFocusables: List<Pair<Rect, String>>,
    ocrSegments: List<OcrSegment>,
    screenWidth: Int,
    screenHeight: Int,
  ): List<FocusableBox> {
    val screenArea = screenWidth.toLong() * screenHeight.toLong()
    return rawFocusables.map { (bounds, className) ->
      val inside =
        ocrSegments.filter { seg ->
          containsWithTolerance(bounds, seg.bounds.centerX(), seg.bounds.centerY())
        }
      val giant =
        isGiantMergedNode(
          nodeBounds = bounds,
          className = className,
          screenWidth = screenWidth,
          screenArea = screenArea,
          ocrInside = inside,
        )
      FocusableBox(Rect(bounds), className, giant)
    }
  }

  /**
   * True when a focusable node acts as a single giant image/container wrapping distinct items
   * that TalkBack cannot focus separately (e.g. an image-based menu).
   */
  @JvmStatic
  fun isGiantMergedNode(
    nodeBounds: Rect,
    className: String,
    screenWidth: Int,
    screenArea: Long,
    ocrInside: List<OcrSegment>,
  ): Boolean {
    if (nodeBounds.isEmpty || ocrInside.isEmpty()) return false
    val area = rectArea(nodeBounds)
    if (screenArea > 0L && area >= screenArea * GIANT_CONTAINER_AREA_RATIO) {
      return true
    }
    if (ocrInside.size < 2) return false
    val lower = className.lowercase(Locale.ROOT)
    val isImageOrContainer =
      lower.contains("imageview") ||
        lower.contains("viewgroup") ||
        lower.endsWith(".view") ||
        lower == "view"
    if (isImageOrContainer) return true
    if (screenArea > 0L && area >= screenArea * MULTI_OCR_CONTAINER_AREA_RATIO) return true
    if (screenWidth > 0 && nodeBounds.width() >= screenWidth * MULTI_OCR_CONTAINER_WIDTH_RATIO) {
      return true
    }
    return hasWideHorizontalSpread(ocrInside)
  }

  private fun hasWideHorizontalSpread(segments: List<OcrSegment>): Boolean {
    for (i in segments.indices) {
      val a = segments[i].bounds
      for (j in i + 1 until segments.size) {
        val b = segments[j].bounds
        val sameRow = abs(a.centerY() - b.centerY()) <= max(a.height(), b.height())
        if (!sameRow) continue
        val horizontalGap = max(b.left - a.right, a.left - b.right)
        if (horizontalGap >= min(a.height(), b.height()).coerceAtLeast(12)) {
          return true
        }
      }
    }
    return false
  }

  @JvmStatic
  fun isCoveredBySingleFocusableNode(
    itemBounds: Rect,
    focusables: List<FocusableBox>,
  ): Boolean {
    if (itemBounds.isEmpty) return false
    val cx = itemBounds.centerX()
    val cy = itemBounds.centerY()
    for (box in focusables) {
      if (box.isGiantMerged) continue
      if (containsWithTolerance(box.bounds, cx, cy)) return true
      if (overlapRatio(itemBounds, box.bounds) >= FOCUS_COVER_OVERLAP_RATIO) return true
    }
    return false
  }

  @JvmStatic
  fun isExplicitInteractiveClass(className: CharSequence?): Boolean {
    val raw = className?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (raw.isEmpty()) return false
    return explicitInteractiveClassKeywords.any { raw.contains(it) }
  }

  @JvmStatic
  fun isSuspectedInteractiveClass(className: CharSequence?): Boolean {
    val raw = className?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (raw.isEmpty()) return false
    return suspectedClassKeywords.any { raw.contains(it) }
  }

  @JvmStatic
  fun isSuspectedUnreachableCandidate(
    isVisibleToUser: Boolean,
    isFocusableByTalkBack: Boolean,
    isActionable: Boolean,
    className: CharSequence?,
    bounds: Rect,
    focusables: List<FocusableBox>,
    screenWidth: Int,
  ): Boolean {
    if (!isVisibleToUser || isFocusableByTalkBack || bounds.isEmpty) return false
    val isExplicitControl = isActionable || isExplicitInteractiveClass(className)
    if (!isExplicitControl && !isSuspectedInteractiveClass(className)) return false
    val w = bounds.width()
    val h = bounds.height()
    if (w < MIN_UNREACHABLE_NODE_PX || h < MIN_UNREACHABLE_NODE_PX) return false
    val fitsIconSize =
      w <= MAX_AI_ICON_SIDE_PX && h <= MAX_AI_ICON_SIDE_PX && w * h <= MAX_AI_ICON_AREA_PX
    val fitsWideBar =
      isExplicitControl &&
        screenWidth > 0 &&
        w <= screenWidth &&
        h in MIN_UNREACHABLE_NODE_PX..MAX_WIDE_BAR_HEIGHT_PX
    if (!fitsIconSize && !fitsWideBar) return false
    // Explicit interactive controls that cannot receive TalkBack focus are kept by node-level
    // difference even when nested inside a focusable container; only passive class guesses (e.g.
    // non-clickable ImageView) are filtered out when covered by a single focusable node.
    if (isExplicitControl) return true
    return !isCoveredBySingleFocusableNode(bounds, focusables)
  }

  @JvmStatic
  fun isLikelyDynamicOcrText(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return true
    return dynamicTextRegex.matches(trimmed)
  }

  @JvmStatic
  fun overlapRatio(a: Rect, b: Rect): Float {
    val left = max(a.left, b.left)
    val top = max(a.top, b.top)
    val right = min(a.right, b.right)
    val bottom = min(a.bottom, b.bottom)
    if (right <= left || bottom <= top) return 0f
    val inter = (right - left).toLong() * (bottom - top).toLong()
    val minArea = min(rectArea(a), rectArea(b))
    if (minArea <= 0L) return 0f
    return inter.toFloat() / minArea.toFloat()
  }

  @JvmStatic
  fun isDuplicateOverlayBounds(candidate: Rect, existing: Rect): Boolean {
    if (candidate == existing) return true
    if (overlapRatio(candidate, existing) >= DUPLICATE_OVERLAP_RATIO) return true
    val dx = abs(candidate.centerX() - existing.centerX())
    val dy = abs(candidate.centerY() - existing.centerY())
    if (dx <= SAME_CENTER_TOLERANCE_PX && dy <= SAME_CENTER_TOLERANCE_PX) {
      val a = rectArea(candidate)
      val b = rectArea(existing)
      if (a > 0L && b > 0L) {
        val ratio = min(a, b).toFloat() / max(a, b).toFloat()
        if (ratio >= 0.4f) return true
      }
    }
    return false
  }

  private fun containsWithTolerance(container: Rect, x: Int, y: Int): Boolean =
    x >= container.left - CENTER_CONTAIN_TOLERANCE_PX &&
      x <= container.right + CENTER_CONTAIN_TOLERANCE_PX &&
      y >= container.top - CENTER_CONTAIN_TOLERANCE_PX &&
      y <= container.bottom + CENTER_CONTAIN_TOLERANCE_PX

  private fun rectArea(rect: Rect): Long =
    if (rect.isEmpty) 0L else rect.width().toLong() * rect.height().toLong()
}
