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
 * ClickableSpans first, then finding the phrase with cropped ML Kit OCR and touching it.
 *
 * A gesture dispatched by the service goes through touch exploration like a finger does, so every
 * gesture meant for the app opens a pass-through region around its starting point first.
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

  private const val BOTTOM_SAFE_MARGIN_DP = 108f
  private const val SCROLL_SETTLE_DELAY_MS = 280L
  private const val TAP_VERIFY_DELAY_MS = 600L
  private const val REGION_APPLY_DELAY_MS = 150L
  private const val REGION_CLEAR_DELAY_MS = 80L
  private const val REGION_HALF_SIZE_DP = 24f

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

      val initialTextLen = AccessibilityNodeInfoUtils.getText(node)?.length ?: 0

      runOcrThenTap(service, pipeline, node, visibleBounds, initialTextLen)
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
        swipeUp(service) {
          mainHandler.postDelayed(
            {
              node.refresh()
              val afterSwipe = Rect()
              node.getBoundsInScreen(afterSwipe)
              onReady(afterSwipe)
            },
            SCROLL_SETTLE_DELAY_MS,
          )
        }
      },
      SCROLL_SETTLE_DELAY_MS,
    )
  }

  private fun swipeUp(service: TalkBackService, onFinished: (Boolean) -> Unit) {
    val metrics = service.resources.displayMetrics
    val x = (metrics.widthPixels / 2f).coerceAtLeast(1f)
    val startY = (metrics.heightPixels * 0.65f).coerceAtLeast(1f)
    val endY = (metrics.heightPixels * 0.45f).coerceAtLeast(1f)
    val path =
      Path().apply {
        moveTo(x, startY)
        lineTo(x, endY)
      }
    dispatchToApp(service, x, startY, path, 180L, onFinished)
  }

  private fun runOcrThenTap(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    node: AccessibilityNodeInfoCompat,
    bounds: Rect,
    initialTextLen: Int,
  ) {
    fun fail(reason: String) {
      DiagnosticLogger.logEvent(service, "expand_see_more", reason)
      speak(service, pipeline, R.string.expand_see_more_not_found)
    }

    ScreenshotCapture.takeScreenshot(service) { bitmap, _ ->
      if (bitmap == null) {
        fail("screenshot_null")
        return@takeScreenshot
      }
      val left = bounds.left.coerceIn(0, (bitmap.width - 1).coerceAtLeast(0))
      val top = bounds.top.coerceIn(0, (bitmap.height - 1).coerceAtLeast(0))
      val right = bounds.right.coerceIn(left + 1, bitmap.width)
      val bottom = bounds.bottom.coerceIn(top + 1, bitmap.height)
      val width = right - left
      val height = bottom - top
      if (width <= 1 || height <= 1) {
        fail("crop_too_small")
        return@takeScreenshot
      }

      val cropped = Bitmap.createBitmap(bitmap, left, top, width, height)
      val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
      recognizer
        .process(InputImage.fromBitmap(cropped, 0))
        .addOnSuccessListener { result ->
          val target = findTargetBox(result)
          cropped.recycle()
          if (target == null || target.isEmpty) {
            fail("ocr_miss")
            return@addOnSuccessListener
          }
          target.offset(left, top)
          val tapX = (target.left + target.width() * 0.65f).coerceIn(left.toFloat(), right.toFloat())
          val tapY = target.centerY().toFloat()
          DiagnosticLogger.logEvent(
            service,
            "expand_see_more",
            "ocr_hit target=${target.flattenToString()} tap=${tapX.toInt()},${tapY.toInt()}",
          )
          val path = Path().apply { moveTo(tapX.coerceAtLeast(1f), tapY.coerceAtLeast(1f)) }
          dispatchToApp(service, tapX, tapY, path, 100L) { completed ->
            DiagnosticLogger.logEvent(
              service,
              "expand_see_more",
              "ocr_tap_result completed=$completed",
            )
            mainHandler.postDelayed(
              {
                if (didExpandSucceed(node, bounds, initialTextLen)) {
                  DiagnosticLogger.logEvent(service, "expand_see_more", "ocr_verified")
                } else {
                  fail("ocr_no_effect")
                }
              },
              TAP_VERIFY_DELAY_MS,
            )
          }
        }
        .addOnFailureListener {
          cropped.recycle()
          fail("ocr_failed")
        }
    }
  }

  /** Dispatches a one-stroke gesture that reaches the app rather than touch exploration. */
  private fun dispatchToApp(
    service: TalkBackService,
    startX: Float,
    startY: Float,
    path: Path,
    durationMs: Long,
    onFinished: (Boolean) -> Unit,
  ) {
    val half = dp(service, REGION_HALF_SIZE_DP)
    val x = startX.toInt()
    val y = startY.toInt()
    val actor = service.passThroughModeActor
    if (actor == null || !actor.openTapRegion(Rect(x - half, y - half, x + half, y + half))) {
      DiagnosticLogger.logEvent(service, "expand_see_more", "passthrough_unavailable")
      onFinished(false)
      return
    }

    fun finish(completed: Boolean) {
      mainHandler.postDelayed(
        {
          actor.closeTapRegion()
          onFinished(completed)
        },
        REGION_CLEAR_DELAY_MS,
      )
    }

    // Give the system time to apply the region before the finger goes down.
    mainHandler.postDelayed(
      {
        val gesture =
          GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        val dispatched =
          service.dispatchGesture(
            gesture,
            object : AccessibilityService.GestureResultCallback() {
              override fun onCompleted(gestureDescription: GestureDescription?) = finish(true)

              override fun onCancelled(gestureDescription: GestureDescription?) = finish(false)
            },
            mainHandler,
          )
        if (!dispatched) {
          DiagnosticLogger.logEvent(service, "expand_see_more", "dispatch_gesture_rejected")
          finish(false)
        }
      },
      REGION_APPLY_DELAY_MS,
    )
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

  private fun dp(service: TalkBackService, value: Float): Int {
    return (value * service.resources.displayMetrics.density).toInt()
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
    // Shortest window first, so the box does not take in the words before the phrase.
    for (len in 1..3) {
      for (i in elements.indices) {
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
