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
  private val TARGET_PHRASES = listOf("xem them", "see more", "doc them", "read more")
  private val DIACRITICS = Regex("\\p{InCombiningDiacriticalMarks}+")

  @JvmStatic
  fun expand(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    node: AccessibilityNodeInfoCompat?,
  ) {
    if (node == null) {
      speak(service, pipeline, R.string.expand_see_more_no_focus)
      return
    }

    if (tryClickMatchingSpan(node)) {
      return
    }

    val bounds = Rect()
    node.getBoundsInScreen(bounds)
    if (bounds.isEmpty) {
      speak(service, pipeline, R.string.expand_see_more_not_found)
      return
    }

    ScreenshotCapture.takeScreenshot(service) { bitmap, _ ->
      if (bitmap == null) {
        speak(service, pipeline, R.string.expand_see_more_not_found)
        return@takeScreenshot
      }
      val left = bounds.left.coerceIn(0, (bitmap.width - 1).coerceAtLeast(0))
      val top = bounds.top.coerceIn(0, (bitmap.height - 1).coerceAtLeast(0))
      val right = bounds.right.coerceIn(left + 1, bitmap.width)
      val bottom = bounds.bottom.coerceIn(top + 1, bitmap.height)
      val width = right - left
      val height = bottom - top
      if (width <= 1 || height <= 1) {
        speak(service, pipeline, R.string.expand_see_more_not_found)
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
            speak(service, pipeline, R.string.expand_see_more_not_found)
          }
        }
        .addOnFailureListener {
          cropped.recycle()
          speak(service, pipeline, R.string.expand_see_more_not_found)
        }
    }
  }

  private fun tryClickMatchingSpan(node: AccessibilityNodeInfoCompat): Boolean {
    val text = AccessibilityNodeInfoUtils.getText(node)
    if (text is Spanned) {
      val spans = text.getSpans(0, text.length, ClickableSpan::class.java)
      for (span in spans) {
        val start = text.getSpanStart(span)
        val end = text.getSpanEnd(span)
        if (start >= 0 && end > start) {
          val spanText = normalize(text.subSequence(start, end).toString())
          if (TARGET_PHRASES.any { spanText.contains(it) }) {
            span.onClick(null)
            return true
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
      if (i + 1 < elements.size) {
        val pair = normalize("${elements[i].text} ${elements[i + 1].text}")
        if (TARGET_PHRASES.any { pair == it || pair.contains(it) }) {
          val r1 = elements[i].boundingBox
          val r2 = elements[i + 1].boundingBox
          if (r1 != null && r2 != null) {
            return Rect(r1).apply { union(r2) }
          }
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
