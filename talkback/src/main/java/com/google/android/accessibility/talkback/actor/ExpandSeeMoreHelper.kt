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

package com.google.android.accessibility.talkback.actor

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.text.style.ClickableSpan
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.TalkBackService
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import com.google.android.accessibility.utils.SharedPreferencesUtils
import com.google.android.accessibility.utils.SpannableUtils.SpannableWithOffset
import com.google.android.accessibility.utils.screencapture.ScreenshotCapture
import com.google.android.accessibility.utils.traversal.SpannableTraversalUtils
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.text.Normalizer
import java.util.Locale

/**
 * Expands truncated "Xem thêm" / "See more" messages (such as long Zalo chat bubbles where the
 * expand trigger is custom-drawn inside a single ViewGroup) by trying accessibility actions and
 * ClickableSpans first, scrolling the bottom into view if obscured, running cropped ML Kit OCR,
 * and falling back to direction-aware bottom-left probing with per-app calibration persistence.
 */
object ExpandSeeMoreHelper {
  private val TARGET_PHRASES =
    listOf(
      "xem them",
      "doc them",
      "hien thi them",
      "hien them",
      "xem day du",
      "xem tiep",
      "see more",
      "read more",
      "show more",
      "view more",
      "load more",
      "expand",
    )
  private val FUZZY_XEM_THEM = Regex("""xem\s*th[eê][mnr]{1,3}""")
  private val DIACRITICS = Regex("\\p{InCombiningDiacriticalMarks}+")
  private val mainHandler = Handler(Looper.getMainLooper())

  private const val PREF_PREFIX = "pref_expand_see_more_"
  private const val BOTTOM_SAFE_MARGIN_DP = 108f
  private const val SCROLL_SETTLE_DELAY_MS = 280L
  private const val TAP_VERIFY_DELAY_MS = 300L
  private const val MAX_PROBES = 8

  /** Returns true only when [node] belongs to Zalo. */
  @JvmStatic
  fun isZaloNode(node: AccessibilityNodeInfoCompat?): Boolean {
    return node?.packageName?.toString() == "com.zing.zalo"
  }

  /** Fast check (no screenshot/OCR) to decide whether the menu should offer "Nhấn để xem thêm". */
  @JvmStatic
  fun hasExpandPhrase(node: AccessibilityNodeInfoCompat?): Boolean {
    if (node == null) return false
    if (nodeTextMatches(node)) return true
    val childCount = node.childCount.coerceAtMost(8)
    for (i in 0 until childCount) {
      val child = node.getChild(i) ?: continue
      if (nodeTextMatches(child)) return true
    }
    return false
  }

  private fun nodeTextMatches(node: AccessibilityNodeInfoCompat): Boolean {
    val combined = combinedNormalizedText(node)
    return combined.isNotEmpty() && matchesExpandPhrase(combined)
  }

  private fun combinedNormalizedText(node: AccessibilityNodeInfoCompat): String {
    val text = AccessibilityNodeInfoUtils.getText(node)?.toString().orEmpty()
    val desc = node.contentDescription?.toString().orEmpty()
    return normalize("$text $desc")
  }

  private fun matchesExpandPhrase(normalized: String): Boolean {
    return TARGET_PHRASES.any { normalized.contains(it) } || FUZZY_XEM_THEM.containsMatchIn(normalized)
  }

  @JvmStatic
  fun expand(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    node: AccessibilityNodeInfoCompat?,
  ) {
    if (node == null || !isZaloNode(node) || !hasExpandPhrase(node)) {
      DiagnosticLogger.logEvent(
        service,
        "expand_see_more",
        "unavailable pkg=${node?.packageName} hasPhrase=${hasExpandPhrase(node)}",
      )
      speak(service, pipeline, R.string.macro_unavailable)
      return
    }

    if (tryClickNodeOrSpan(service, node)) {
      DiagnosticLogger.logEvent(service, "expand_see_more", "hit_accessibility")
      return
    }

    val initialBounds = Rect()
    node.getBoundsInScreen(initialBounds)
    if (initialBounds.isEmpty) {
      DiagnosticLogger.logEvent(service, "expand_see_more", "empty_bounds")
      speak(service, pipeline, R.string.macro_unavailable)
      return
    }

    ensureBottomVisibleThen(service, node) { visibleBounds ->
      if (visibleBounds.isEmpty) {
        DiagnosticLogger.logEvent(service, "expand_see_more", "empty_bounds_after_scroll")
        speak(service, pipeline, R.string.macro_unavailable)
        return@ensureBottomVisibleThen
      }

      val pkg = node.packageName?.toString().orEmpty().ifEmpty { "default" }
      val direction = detectDirection(service, node, visibleBounds)
      val initialTextLen = AccessibilityNodeInfoUtils.getText(node)?.length ?: 0

      runOcrThenFallback(
        service = service,
        pipeline = pipeline,
        node = node,
        bounds = visibleBounds,
        pkg = pkg,
        direction = direction,
        initialTextLen = initialTextLen,
      )
    }
  }

  private fun tryClickNodeOrSpan(
    service: TalkBackService,
    rootNode: AccessibilityNodeInfoCompat,
  ): Boolean {
    val queue = ArrayDeque<AccessibilityNodeInfoCompat>()
    queue.add(rootNode)
    var visited = 0
    while (queue.isNotEmpty() && visited < 24) {
      val cur = queue.removeFirst()
      visited++
      val norm = combinedNormalizedText(cur)
      val isDedicatedExpandNode =
        cur != rootNode &&
          norm.length <= 32 &&
          matchesExpandPhrase(norm) &&
          AccessibilityNodeInfoUtils.supportsAction(cur, AccessibilityNodeInfoCompat.ACTION_CLICK)
      if (isDedicatedExpandNode && cur.performAction(AccessibilityNodeInfoCompat.ACTION_CLICK)) {
        return true
      }
      for (i in 0 until cur.childCount.coerceAtMost(8)) {
        cur.getChild(i)?.let(queue::addLast)
      }
    }

    val spannableStrings = mutableListOf<SpannableWithOffset>()
    SpannableTraversalUtils.getSpannableStringsWithTargetClickableSpanInNodeTree(
      rootNode,
      ClickableSpan::class.java,
      spannableStrings,
    )
    for (entry in spannableStrings) {
      val spannable = entry.spannableString ?: continue
      val spans = spannable.getSpans(0, spannable.length, ClickableSpan::class.java) ?: continue
      for (span in spans) {
        val start = spannable.getSpanStart(span)
        val end = spannable.getSpanEnd(span)
        if (start >= 0 && end > start) {
          val label = spannable.subSequence(start, end).toString()
          if (matchesExpandPhrase(normalize(label))) {
            val clicked =
              runCatching {
                  span.onClick(android.view.View(service))
                  true
                }
                .getOrDefault(false)
            if (clicked) return true
          }
        }
      }
    }
    return false
  }

  private fun ensureBottomVisibleThen(
    service: TalkBackService,
    node: AccessibilityNodeInfoCompat,
    onReady: (Rect) -> Unit,
  ) {
    val screenHeight = service.resources.displayMetrics.heightPixels
    val safeBottom = screenHeight - dp(service, BOTTOM_SAFE_MARGIN_DP)
    val bounds = Rect()
    node.getBoundsInScreen(bounds)

    if (bounds.bottom <= safeBottom) {
      onReady(bounds)
      return
    }

    DiagnosticLogger.logEvent(
      service,
      "expand_see_more",
      "scroll_up_needed bottom=${bounds.bottom} safeBottom=$safeBottom",
    )
    node.performAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_SHOW_ON_SCREEN.id)
    mainHandler.postDelayed(
      {
        node.refresh()
        val afterShow = Rect()
        node.getBoundsInScreen(afterShow)
        if (afterShow.bottom <= safeBottom) {
          onReady(afterShow)
          return@postDelayed
        }
        val screenWidth = service.resources.displayMetrics.widthPixels
        val swipeDispatched = dispatchShortSwipeUp(service, screenWidth, screenHeight)
        if (!swipeDispatched) {
          onReady(afterShow)
          return@postDelayed
        }
        mainHandler.postDelayed(
          {
            node.refresh()
            val afterSwipe = Rect()
            node.getBoundsInScreen(afterSwipe)
            onReady(afterSwipe)
          },
          SCROLL_SETTLE_DELAY_MS,
        )
      },
      SCROLL_SETTLE_DELAY_MS,
    )
  }

  private fun dispatchShortSwipeUp(
    service: AccessibilityService,
    screenWidth: Int,
    screenHeight: Int,
  ): Boolean {
    val x = (screenWidth / 2f).coerceAtLeast(1f)
    val startY = (screenHeight * 0.65f).coerceAtLeast(1f)
    val endY = (screenHeight * 0.45f).coerceAtLeast(1f)
    val path =
      Path().apply {
        moveTo(x, startY)
        lineTo(x, endY)
      }
    val gesture =
      GestureDescription.Builder()
        .addStroke(GestureDescription.StrokeDescription(path, 0L, 180L))
        .build()
    return service.dispatchGesture(gesture, null, null)
  }

  private fun runOcrThenFallback(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    node: AccessibilityNodeInfoCompat,
    bounds: Rect,
    pkg: String,
    direction: String,
    initialTextLen: Int,
  ) {
    ScreenshotCapture.takeScreenshot(service) { bitmap, _ ->
      if (bitmap == null) {
        DiagnosticLogger.logEvent(service, "expand_see_more", "screenshot_null dir=$direction")
        probeBottomLeft(service, pipeline, node, bounds, pkg, direction, initialTextLen)
        return@takeScreenshot
      }
      val left = bounds.left.coerceIn(0, (bitmap.width - 1).coerceAtLeast(0))
      val top = bounds.top.coerceIn(0, (bitmap.height - 1).coerceAtLeast(0))
      val right = bounds.right.coerceIn(left + 1, bitmap.width)
      val bottom = bounds.bottom.coerceIn(top + 1, bitmap.height)
      val width = right - left
      val height = bottom - top
      if (width <= 1 || height <= 1) {
        probeBottomLeft(service, pipeline, node, bounds, pkg, direction, initialTextLen)
        return@takeScreenshot
      }

      val cropped = Bitmap.createBitmap(bitmap, left, top, width, height)
      val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
      recognizer
        .process(InputImage.fromBitmap(cropped, 0))
        .addOnSuccessListener { result ->
          val target = findTargetBox(result)
          cropped.recycle()
          if (target != null && !target.isEmpty) {
            target.offset(left, top)
            val tapX = (target.left + target.width() * 0.65f).coerceIn(left.toFloat(), right.toFloat())
            val tapY = target.centerY().toFloat()
            DiagnosticLogger.logEvent(
              service,
              "expand_see_more",
              "ocr_hit dir=$direction target=${target.flattenToString()} tap=${tapX.toInt()},${tapY.toInt()}",
            )
            dispatchTap(service, tapX, tapY) { completed ->
              DiagnosticLogger.logEvent(
                service,
                "expand_see_more",
                "ocr_tap_result dir=$direction completed=$completed",
              )
              mainHandler.postDelayed(
                {
                  if (didExpandSucceed(node, bounds, initialTextLen)) {
                    val xDp = pxToDp(service, tapX.toInt() - bounds.left)
                    val yDp = pxToDp(service, bounds.bottom - tapY.toInt())
                    saveCalibratedOffset(service, pkg, direction, xDp, yDp)
                    DiagnosticLogger.logEvent(
                      service,
                      "expand_see_more",
                      "ocr_verified dir=$direction xDp=$xDp yDp=$yDp",
                    )
                  } else {
                    DiagnosticLogger.logEvent(
                      service,
                      "expand_see_more",
                      "ocr_no_effect_fallback dir=$direction",
                    )
                    probeBottomLeft(service, pipeline, node, bounds, pkg, direction, initialTextLen)
                  }
                },
                TAP_VERIFY_DELAY_MS,
              )
            }
          } else {
            DiagnosticLogger.logEvent(service, "expand_see_more", "ocr_miss dir=$direction")
            probeBottomLeft(service, pipeline, node, bounds, pkg, direction, initialTextLen)
          }
        }
        .addOnFailureListener {
          cropped.recycle()
          DiagnosticLogger.logEvent(service, "expand_see_more", "ocr_failed dir=$direction")
          probeBottomLeft(service, pipeline, node, bounds, pkg, direction, initialTextLen)
        }
    }
  }

  private fun probeBottomLeft(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    node: AccessibilityNodeInfoCompat,
    bounds: Rect,
    pkg: String,
    direction: String,
    initialTextLen: Int,
  ) {
    val candidates = buildProbeCandidates(service, pkg, direction)
    runProbeStep(
      service = service,
      pipeline = pipeline,
      node = node,
      bounds = bounds,
      pkg = pkg,
      direction = direction,
      initialTextLen = initialTextLen,
      candidates = candidates,
      index = 0,
    )
  }

  private fun runProbeStep(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    node: AccessibilityNodeInfoCompat,
    bounds: Rect,
    pkg: String,
    direction: String,
    initialTextLen: Int,
    candidates: List<Pair<Float, Float>>,
    index: Int,
  ) {
    if (index >= candidates.size) {
      DiagnosticLogger.logEvent(service, "expand_see_more", "probe_exhausted dir=$direction")
      speak(service, pipeline, R.string.macro_unavailable)
      return
    }

    val (xDp, yDp) = candidates[index]
    val screenHeight = service.resources.displayMetrics.heightPixels
    val tapX = (bounds.left + dp(service, xDp)).coerceIn(bounds.left + 4, bounds.right - 4)
    val tapY =
      (bounds.bottom - dp(service, yDp)).coerceIn(
        bounds.top + 4,
        (screenHeight - dp(service, 72f)).coerceAtLeast(bounds.top + 8),
      )
    dispatchTap(service, tapX.toFloat(), tapY.toFloat()) { completed ->
      if (!completed) {
        DiagnosticLogger.logEvent(
          service,
          "expand_see_more",
          "probe_tap_cancelled dir=$direction step=$index",
        )
      }
      mainHandler.postDelayed(
        {
          if (didExpandSucceed(node, bounds, initialTextLen)) {
            saveCalibratedOffset(service, pkg, direction, xDp, yDp)
            DiagnosticLogger.logEvent(
              service,
              "expand_see_more",
              "probe_hit dir=$direction step=$index xDp=$xDp yDp=$yDp",
            )
          } else {
            runProbeStep(
              service = service,
              pipeline = pipeline,
              node = node,
              bounds = bounds,
              pkg = pkg,
              direction = direction,
              initialTextLen = initialTextLen,
              candidates = candidates,
              index = index + 1,
            )
          }
        },
        TAP_VERIFY_DELAY_MS,
      )
    }
  }

  private fun dispatchTap(
    service: AccessibilityService,
    cx: Float,
    cy: Float,
    onFinished: (Boolean) -> Unit,
  ) {
    val path = Path().apply { moveTo(cx.coerceAtLeast(1f), cy.coerceAtLeast(1f)) }
    val gesture =
      GestureDescription.Builder()
        .addStroke(GestureDescription.StrokeDescription(path, 0L, 100L))
        .build()
    val dispatched =
      service.dispatchGesture(
        gesture,
        object : AccessibilityService.GestureResultCallback() {
          override fun onCompleted(gestureDescription: GestureDescription?) {
            onFinished(true)
          }

          override fun onCancelled(gestureDescription: GestureDescription?) {
            onFinished(false)
          }
        },
        mainHandler,
      )
    if (!dispatched) {
      DiagnosticLogger.logEvent(service, "expand_see_more", "dispatch_gesture_rejected")
      onFinished(false)
    }
  }

  private fun didExpandSucceed(
    node: AccessibilityNodeInfoCompat,
    initialBounds: Rect,
    initialTextLen: Int,
  ): Boolean {
    if (!node.refresh()) {
      return true
    }
    if (!hasExpandPhrase(node)) {
      return true
    }
    val newBounds = Rect()
    node.getBoundsInScreen(newBounds)
    if (newBounds.height() > initialBounds.height() + 24) {
      return true
    }
    val newTextLen = AccessibilityNodeInfoUtils.getText(node)?.length ?: 0
    return newTextLen > initialTextLen + 15
  }

  private fun detectDirection(
    service: TalkBackService,
    node: AccessibilityNodeInfoCompat,
    bounds: Rect,
  ): String {
    val screenWidth = service.resources.displayMetrics.widthPixels
    val tolerance = dp(service, 12f)
    val leftGap = bounds.left.coerceAtLeast(0)
    val rightGap = (screenWidth - bounds.right).coerceAtLeast(0)
    if (rightGap + tolerance < leftGap) return "out"
    if (leftGap + tolerance < rightGap) return "in"

    for (i in 0 until node.childCount.coerceAtMost(4)) {
      val child = node.getChild(i) ?: continue
      val cb = Rect()
      child.getBoundsInScreen(cb)
      if (!cb.isEmpty && cb.width() < bounds.width() - tolerance) {
        val cLeft = cb.left.coerceAtLeast(0)
        val cRight = (screenWidth - cb.right).coerceAtLeast(0)
        if (cRight + tolerance < cLeft) return "out"
        if (cLeft + tolerance < cRight) return "in"
      }
    }
    return "in"
  }

  private fun buildProbeCandidates(
    service: TalkBackService,
    pkg: String,
    direction: String,
  ): List<Pair<Float, Float>> {
    val list = mutableListOf<Pair<Float, Float>>()
    loadCalibratedOffset(service, pkg, direction)?.let { list.add(it) }

    val xOffsets =
      if (direction == "out") listOf(56f, 76f, 40f, 96f)
      else listOf(96f, 76f, 116f, 56f)
    val yOffsets = listOf(34f, 24f, 44f)
    for (y in yOffsets) {
      for (x in xOffsets) {
        val candidate = x to y
        if (!list.contains(candidate)) {
          list.add(candidate)
        }
        if (list.size >= MAX_PROBES) return list
      }
    }
    return list
  }

  private fun loadCalibratedOffset(
    service: TalkBackService,
    pkg: String,
    direction: String,
  ): Pair<Float, Float>? {
    val prefs = SharedPreferencesUtils.getSharedPreferences(service)
    val key = "${PREF_PREFIX}${pkg}_${direction}"
    val x = prefs.getFloat("${key}_x", -1f)
    val y = prefs.getFloat("${key}_y", -1f)
    return if (x > 0f && y > 0f) x to y else null
  }

  private fun saveCalibratedOffset(
    service: TalkBackService,
    pkg: String,
    direction: String,
    xDp: Float,
    yDp: Float,
  ) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(service)
    val key = "${PREF_PREFIX}${pkg}_${direction}"
    prefs.edit().putFloat("${key}_x", xDp).putFloat("${key}_y", yDp).apply()
  }

  private fun dp(service: TalkBackService, value: Float): Int {
    return (value * service.resources.displayMetrics.density).toInt()
  }

  private fun pxToDp(service: TalkBackService, px: Int): Float {
    val density = service.resources.displayMetrics.density.coerceAtLeast(1f)
    return px / density
  }

  private fun findTargetBox(result: Text): Rect? {
    var bestBox: Rect? = null
    for (block in result.textBlocks) {
      for (line in block.lines) {
        val normLine = normalize(line.text)
        if (matchesExpandPhrase(normLine)) {
          val elementsBox = findPhraseElementsBox(line)
          bestBox = elementsBox ?: line.boundingBox?.let { Rect(it) }
        }
      }
    }
    return bestBox
  }

  private fun findPhraseElementsBox(line: Text.Line): Rect? {
    val elements = line.elements
    for (i in elements.indices) {
      for (len in 1..3) {
        if (i + len > elements.size) break
        val phrase = normalize((i until i + len).joinToString(" ") { elements[it].text })
        if (matchesExpandPhrase(phrase)) {
          val box = Rect(elements[i].boundingBox ?: continue)
          for (j in i + 1 until i + len) {
            elements[j].boundingBox?.let { box.union(it) }
          }
          return box
        }
      }
    }
    return null
  }

  private fun normalize(input: String): String {
    val nfd = Normalizer.normalize(input, Normalizer.Form.NFD)
    return DIACRITICS.replace(nfd, "")
      .replace('đ', 'd')
      .replace('Đ', 'D')
      .lowercase(Locale.ROOT)
      .trim()
  }

  private fun speak(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    resId: Int,
  ) {
    pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.requestedSpeech(service.getString(resId)))
  }
}
