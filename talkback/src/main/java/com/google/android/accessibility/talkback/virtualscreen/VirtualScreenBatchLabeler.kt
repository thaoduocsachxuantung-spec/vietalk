/*
 * Copyright 2026 VietTalk contributors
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
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.talkback.actor.gemini.IconAiLabeler
import com.google.android.accessibility.talkback.imagecaption.IconProviderEntry
import com.google.android.accessibility.talkback.translate.LabelTranslator
import com.google.android.libraries.accessibility.utils.log.LogUtils
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import org.json.JSONObject

/**
 * Single-shot Set-of-Mark batch labeler for Virtual Screen.
 *
 * Marks already-labeled elements subtly, draws numbered bounding boxes (`1`, `2`, ...) around all
 * remaining unlabeled controls on a single copy of the screenshot, and queries the AI provider
 * ordered by [VirtualScreenPriorityManager] in one round-trip.
 */
object VirtualScreenBatchLabeler {
  private const val TAG = "VirtualScreenBatchLabeler"
  private const val MAX_ANNOTATED_SIDE_PX = 1280

  data class UnlabeledCandidate(
    val index: Int,
    val bounds: Rect,
    val hash: String,
    val signature: String,
    val croppedIcon: Bitmap,
    val nodes: List<Pair<Rect, AccessibilityNodeInfoCompat>>,
  )

  /**
   * Annotates [screenshot] with subtle markers on [labeledBounds] and high-contrast numbered boxes
   * (`1..N`) on [candidates]. Caller owns and must recycle the returned [Bitmap].
   */
  @JvmStatic
  fun annotateScreenshot(
    screenshot: Bitmap,
    labeledBounds: List<Rect>,
    candidates: List<UnlabeledCandidate>,
  ): Bitmap {
    val srcW = max(1, screenshot.width)
    val srcH = max(1, screenshot.height)
    val scale = min(1f, MAX_ANNOTATED_SIDE_PX.toFloat() / max(srcW, srcH).toFloat())
    val dstW = max(1, (srcW * scale).toInt())
    val dstH = max(1, (srcH * scale).toInt())

    val annotated = Bitmap.createScaledBitmap(screenshot, dstW, dstH, true).copy(Bitmap.Config.ARGB_8888, true)
    val canvas = Canvas(annotated)

    // Subtle green-gray outline for elements that already have labels/OCR text.
    val labeledPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = max(1.5f, 2f * scale)
        color = Color.argb(110, 76, 175, 80)
      }
    for (r in labeledBounds) {
      if (r.isEmpty) continue
      canvas.drawRect(r.left * scale, r.top * scale, r.right * scale, r.bottom * scale, labeledPaint)
    }

    // High-contrast red-orange box + numbered badge for each unlabeled target.
    val boxPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = max(2.5f, 3.5f * scale)
        color = Color.rgb(255, 61, 0)
      }
    val badgeBgPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.rgb(213, 0, 0)
      }
    val textSize = max(18f, 26f * scale)
    val textPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        this.textSize = textSize
        typeface = Typeface.DEFAULT_BOLD
      }

    for (c in candidates) {
      val left = (c.bounds.left * scale).coerceIn(0f, dstW - 2f)
      val top = (c.bounds.top * scale).coerceIn(0f, dstH - 2f)
      val right = (c.bounds.right * scale).coerceIn(left + 2f, dstW.toFloat())
      val bottom = (c.bounds.bottom * scale).coerceIn(top + 2f, dstH.toFloat())
      canvas.drawRect(left, top, right, bottom, boxPaint)

      val numText = c.index.toString()
      val textWidth = textPaint.measureText(numText)
      val padX = max(5f, 7f * scale)
      val badgeW = textWidth + padX * 2f
      val badgeH = textSize + padX
      val badgeLeft = left.coerceIn(0f, max(0f, dstW - badgeW))
      val badgeTop = (top - badgeH).coerceAtLeast(0f)
      val badgeRect = RectF(badgeLeft, badgeTop, badgeLeft + badgeW, badgeTop + badgeH)
      canvas.drawRoundRect(badgeRect, 4f, 4f, badgeBgPaint)
      canvas.drawText(numText, badgeLeft + padX, badgeTop + textSize, textPaint)
    }

    return annotated
  }

  /** Builds a concise single-shot prompt asking for Vietnamese labels for boxes `1..N`. */
  @JvmStatic
  fun buildBatchPrompt(packageName: String, candidates: List<UnlabeledCandidate>): String {
    val indices = candidates.joinToString(", ") { it.index.toString() }
    return buildString {
      append("This is a screenshot of an Android app (").append(packageName).append("). ")
      append("Elements with thin green borders already have labels. ")
      append("Red boxes numbered ").append(indices).append(" are unlabeled buttons or icons. ")
      append(
        "Identify the UI action or meaning of each numbered red box using the full screen context. "
      )
      append("Return ONLY a valid JSON object mapping each number string to a short Vietnamese ")
      append("label (1 to 4 words, no punctuation, e.g. {\"1\":\"Giỏ hàng\",\"2\":\"Nhắn tin\"}). ")
      append("If a box is purely decorative or unclear, set its value to \"\".")
    }
  }

  /** Parses JSON or line-based `"1": "..."` mappings from [rawText] into `1..maxIndex`. */
  @JvmStatic
  fun parseBatchResponse(rawText: String?, maxIndex: Int): Map<Int, String> {
    if (rawText.isNullOrBlank() || maxIndex <= 0) return emptyMap()
    val result = LinkedHashMap<Int, String>()

    // 1. Try extracting JSON object (including inside ```json ... ``` fences).
    val jsonStart = rawText.indexOf('{')
    val jsonEnd = rawText.lastIndexOf('}')
    if (jsonStart >= 0 && jsonEnd > jsonStart) {
      runCatching {
        val obj = JSONObject(rawText.substring(jsonStart, jsonEnd + 1))
        val keys = obj.keys()
        while (keys.hasNext()) {
          val k = keys.next()
          val idx = k.trim().toIntOrNull() ?: continue
          if (idx !in 1..maxIndex) continue
          val normalized = IconLabelCache.normalizeLabel(obj.optString(k, "")) ?: continue
          result[idx] = normalized
        }
      }
    }
    if (result.isNotEmpty()) return result

    // 2. Fallback: parse `"1": "Label"` or `1: Label` lines.
    val lineRegex = Regex("""^\s*["']?(\d{1,2})["']?\s*[:=-]\s*["']?([^"'\n\r,}]+)["']?""")
    for (line in rawText.lineSequence()) {
      val match = lineRegex.find(line) ?: continue
      val idx = match.groupValues[1].toIntOrNull() ?: continue
      if (idx !in 1..maxIndex) continue
      val normalized = IconLabelCache.normalizeLabel(match.groupValues[2]) ?: continue
      result[idx] = normalized
    }
    return result
  }

  /**
   * Queries providers in [VirtualScreenPriorityManager] order. Remote APIs receive the single
   * annotated screenshot in one request; local models fall back to per-crop recognition.
   */
  fun labelBatch(
    context: Context,
    packageName: String,
    screenshot: Bitmap,
    labeledBounds: List<Rect>,
    candidates: List<UnlabeledCandidate>,
    onResult: (Map<Int, String>) -> Unit,
  ) {
    if (candidates.isEmpty()) {
      onResult(emptyMap())
      return
    }
    val providers = VirtualScreenPriorityManager.getAvailableOrderedEntries(context)
    if (providers.isEmpty()) {
      onResult(emptyMap())
      return
    }

    val annotated =
      runCatching { annotateScreenshot(screenshot, labeledBounds, candidates) }
        .onFailure { e -> LogUtils.w(TAG, "Failed to annotate screenshot: %s", e.message) }
        .getOrNull()
    val prompt = buildBatchPrompt(packageName, candidates)
    val maxIndex = candidates.maxOf { it.index }

    fun tryProvider(providerIdx: Int) {
      if (providerIdx >= providers.size) {
        if (annotated != null && !annotated.isRecycled) annotated.recycle()
        onResult(emptyMap())
        return
      }
      val entry: IconProviderEntry = providers[providerIdx]
      if (entry.isRemoteApi && annotated != null && !annotated.isRecycled) {
        IconAiLabeler.requestRawWithProvider(context, annotated, entry.id, prompt) { raw ->
          val parsed = parseBatchResponse(raw, maxIndex)
          if (parsed.isNotEmpty()) {
            if (!annotated.isRecycled) annotated.recycle()
            translateMapToVietnamese(context, parsed, onResult)
          } else {
            tryProvider(providerIdx + 1)
          }
        }
      } else {
        // Local model fallback: label each cropped icon via the selected local provider.
        labelIndividuallyWithProvider(context, entry.id, candidates) { localResults ->
          if (localResults.isNotEmpty()) {
            if (annotated != null && !annotated.isRecycled) annotated.recycle()
            onResult(localResults)
          } else {
            tryProvider(providerIdx + 1)
          }
        }
      }
    }

    tryProvider(0)
  }

  private fun labelIndividuallyWithProvider(
    context: Context,
    providerId: String,
    candidates: List<UnlabeledCandidate>,
    onDone: (Map<Int, String>) -> Unit,
  ) {
    val results = LinkedHashMap<Int, String>()
    val remaining = AtomicInteger(candidates.size)
    for (c in candidates) {
      if (c.croppedIcon.isRecycled) {
        if (remaining.decrementAndGet() == 0) onDone(results)
        continue
      }
      IconAiLabeler.labelWithProvider(context, c.croppedIcon, providerId) { rawLabel ->
        val normalized = rawLabel?.let(IconLabelCache::normalizeLabel)
        if (normalized != null) {
          LabelTranslator.translateToVietnameseIfNeeded(context, normalized, true) { translated ->
            val finalLabel = IconLabelCache.normalizeLabel(translated) ?: normalized
            synchronized(results) { results[c.index] = finalLabel }
            if (remaining.decrementAndGet() == 0) {
              onDone(results)
            }
          }
        } else {
          if (remaining.decrementAndGet() == 0) {
            onDone(results)
          }
        }
      }
    }
  }

  private fun translateMapToVietnamese(
    context: Context,
    rawMap: Map<Int, String>,
    onDone: (Map<Int, String>) -> Unit,
  ) {
    if (rawMap.isEmpty()) {
      onDone(emptyMap())
      return
    }
    val translated = LinkedHashMap<Int, String>(rawMap.size)
    val remaining = AtomicInteger(rawMap.size)
    for ((idx, label) in rawMap) {
      LabelTranslator.translateToVietnameseIfNeeded(context, label, true) { result ->
        val finalLabel = IconLabelCache.normalizeLabel(result) ?: label
        synchronized(translated) { translated[idx] = finalLabel }
        if (remaining.decrementAndGet() == 0) {
          onDone(translated)
        }
      }
    }
  }
}
