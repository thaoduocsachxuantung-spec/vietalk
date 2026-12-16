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

import android.graphics.Bitmap
import android.graphics.Rect
import android.text.Spanned
import android.text.style.ClickableSpan
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.TalkBackService
import com.google.android.accessibility.talkback.virtualscreen.VirtualScreenManager
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import com.google.android.accessibility.utils.screencapture.ScreenshotCapture
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.text.Normalizer
import java.util.Locale

/**
 * Expands truncated "Xem thêm" / "See more" messages (such as long Zalo chat bubbles where the
 * expand trigger is custom-drawn inside a single ViewGroup) by trying ClickableSpan first and
 * falling back to cropped on-device ML Kit OCR + coordinate tap.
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
  private val DIACRITICS = Regex("\\p{InCombiningDiacriticalMarks}+")

  /** Fast check (no screenshot/OCR) to decide whether the menu should offer "Nhấn vào Xem thêm". */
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
    val text = AccessibilityNodeInfoUtils.getText(node)?.toString().orEmpty()
    val desc = node.contentDescription?.toString().orEmpty()
    val combined = normalize("$text $desc")
    return combined.isNotEmpty() && TARGET_PHRASES.any { combined.contains(it) }
  }

  @JvmStatic
  fun expand(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    node: AccessibilityNodeInfoCompat?,
  ) {
    if (node == null) {
      speak(service, pipeline, R.string.macro_unavailable)
      return
    }

    if (tryClickMatchingSpan(service, node)) {
      return
    }

    val bounds = Rect()
    node.getBoundsInScreen(bounds)
    if (bounds.isEmpty) {
      speak(service, pipeline, R.string.macro_unavailable)
      return
    }

    ScreenshotCapture.takeScreenshot(service) { bitmap, _ ->
      if (bitmap == null) {
        speak(service, pipeline, R.string.macro_unavailable)
        return@takeScreenshot
      }
      val left = bounds.left.coerceIn(0, (bitmap.width - 1).coerceAtLeast(0))
      val top = bounds.top.coerceIn(0, (bitmap.height - 1).coerceAtLeast(0))
      val right = bounds.right.coerceIn(left + 1, bitmap.width)
      val bottom = bounds.bottom.coerceIn(top + 1, bitmap.height)
      val width = right - left
      val height = bottom - top
      if (width <= 1 || height <= 1) {
        speak(service, pipeline, R.string.macro_unavailable)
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
            VirtualScreenManager.clickAt(service, target)
          } else {
            speak(service, pipeline, R.string.macro_unavailable)
          }
        }
        .addOnFailureListener {
          cropped.recycle()
          speak(service, pipeline, R.string.macro_unavailable)
        }
    }
  }

  private fun tryClickMatchingSpan(
    service: TalkBackService,
    node: AccessibilityNodeInfoCompat,
  ): Boolean {
    val text = AccessibilityNodeInfoUtils.getText(node)
    if (text is Spanned) {
      val spans = text.getSpans(0, text.length, ClickableSpan::class.java)
      for (span in spans) {
        val start = text.getSpanStart(span)
        val end = text.getSpanEnd(span)
        if (start >= 0 && end > start) {
          val spanText = normalize(text.subSequence(start, end).toString())
          if (TARGET_PHRASES.any { spanText.contains(it) }) {
            return runCatching {
                span.onClick(android.view.View(service))
                true
              }
              .getOrDefault(false)
          }
        }
      }
    }
    return false
  }

  private fun findTargetBox(result: Text): Rect? {
    var bestBox: Rect? = null
    for (block in result.textBlocks) {
      for (line in block.lines) {
        val normLine = normalize(line.text)
        if (TARGET_PHRASES.any { normLine.contains(it) }) {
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
        if (TARGET_PHRASES.any { phrase == it || phrase.contains(it) }) {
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
