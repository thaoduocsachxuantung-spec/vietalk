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
import com.google.android.accessibility.talkback.actor.gemini.AiRequestController
import com.google.android.accessibility.talkback.actor.gemini.GeminiFailure
import com.google.android.accessibility.talkback.actor.gemini.IconAiLabeler
import com.google.android.accessibility.talkback.imagecaption.IconProviderEntry
import com.google.android.accessibility.talkback.translate.LabelTranslator
import com.google.android.libraries.accessibility.utils.log.LogUtils
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import org.json.JSONArray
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

  data class GlobalVisionDetection(
    val label: String,
    val bounds: Rect,
    val role: String? = null,
  )

  /**
   * Creates a resized copy of [screenshot] with non-giant focusable regions softly dimmed (~57%
   * opacity) so a global vision model concentrates on unfocusable/hidden controls while still
   * seeing nested controls inside focusable containers. Caller owns and must recycle the result.
   */
  @JvmStatic
  fun maskFocusableRegions(
    screenshot: Bitmap,
    focusableBounds: List<Rect>,
  ): Bitmap {
    val srcW = max(1, screenshot.width)
    val srcH = max(1, screenshot.height)
    val scale = min(1f, MAX_ANNOTATED_SIDE_PX.toFloat() / max(srcW, srcH).toFloat())
    val dstW = max(1, (srcW * scale).toInt())
    val dstH = max(1, (srcH * scale).toInt())

    val masked =
      Bitmap.createScaledBitmap(screenshot, dstW, dstH, true).copy(Bitmap.Config.ARGB_8888, true)
    val canvas = Canvas(masked)
    val dimPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(145, 20, 20, 20)
      }
    for (r in focusableBounds) {
      if (r.isEmpty) continue
      canvas.drawRect(r.left * scale, r.top * scale, r.right * scale, r.bottom * scale, dimPaint)
    }
    return masked
  }

  /**
   * Builds a single-shot prompt asking a global vision model to determine exact bounding boxes,
   * short Vietnamese labels, and optional control roles for all unfocusable/hidden interactive UI.
   */
  @JvmStatic
  fun buildGlobalVisionPrompt(packageName: String): String =
    buildString {
      append("This is a screenshot of an Android app (").append(packageName).append("). ")
      append("Areas that are already focusable by the screen reader have been softly dimmed. ")
      append(
        "Find all interactive UI controls, buttons, icons, checkboxes, switches, radio buttons, " +
          "dropdown lists, edit boxes, sliders, or tabs that are NOT dimmed or are hidden/unlabeled " +
          "inside images or banners. "
      )
      append("Decide the tight bounding box of each control yourself. ")
      append("Return ONLY a valid JSON array where each element has: ")
      append("{\"label\":\"short Vietnamese label (1-4 words, no punctuation)\",")
      append("\"box\":[ymin,xmin,ymax,xmax],")
      append("\"role\":\"checkbox|radio|switch|dropdown|edittext|slider|tab|\"}. ")
      append("Coordinates in box must be integers normalized from 0 to 1000. ")
      append("Leave role as \"\" for plain buttons or icons. ")
      append("If no hidden controls exist, return [].")
    }

  /** Parses a global vision JSON array of `{label, box: [ymin,xmin,ymax,xmax], role}` items. */
  @JvmStatic
  fun parseGlobalVisionResponse(
    rawText: String?,
    screenWidth: Int,
    screenHeight: Int,
  ): List<GlobalVisionDetection> {
    if (rawText.isNullOrBlank() || screenWidth <= 0 || screenHeight <= 0) return emptyList()
    val start = rawText.indexOf('[')
    val end = rawText.lastIndexOf(']')
    if (start < 0 || end <= start) return emptyList()

    val array =
      runCatching { JSONArray(rawText.substring(start, end + 1)) }.getOrNull() ?: return emptyList()
    val results = ArrayList<GlobalVisionDetection>(array.length())
    for (i in 0 until array.length()) {
      val obj = array.optJSONObject(i) ?: continue
      val label = IconLabelCache.normalizeLabel(obj.optString("label", "")) ?: continue
      val box = obj.optJSONArray("box") ?: continue
      if (box.length() < 4) continue
      val ymin = box.optDouble(0, Double.NaN)
      val xmin = box.optDouble(1, Double.NaN)
      val ymax = box.optDouble(2, Double.NaN)
      val xmax = box.optDouble(3, Double.NaN)
      if (ymin.isNaN() || xmin.isNaN() || ymax.isNaN() || xmax.isNaN()) continue

      val left = ((xmin / 1000.0) * screenWidth).toInt().coerceIn(0, screenWidth - 1)
      val top = ((ymin / 1000.0) * screenHeight).toInt().coerceIn(0, screenHeight - 1)
      val right = ((xmax / 1000.0) * screenWidth).toInt().coerceIn(left + 1, screenWidth)
      val bottom = ((ymax / 1000.0) * screenHeight).toInt().coerceIn(top + 1, screenHeight)
      if (right - left < 12 || bottom - top < 12) continue

      val roleClass = normalizeRoleToClassName(obj.optString("role", ""))
      results.add(GlobalVisionDetection(label = label, bounds = Rect(left, top, right, bottom), role = roleClass))
    }
    return results
  }

  private fun normalizeRoleToClassName(rawRole: String?): String? {
    val clean = rawRole?.trim()?.lowercase().orEmpty()
    return when (clean) {
      "checkbox", "check_box", "hộp kiểm" -> "android.widget.CheckBox"
      "radio", "radiobutton", "radio_button", "nút chọn" -> "android.widget.RadioButton"
      "switch", "toggle", "togglebutton", "công tắc" -> "android.widget.Switch"
      "dropdown", "spinner", "select", "danh sách thả xuống" -> "android.widget.Spinner"
      "edittext", "edit_text", "input", "ô nhập liệu" -> "android.widget.EditText"
      "slider", "seekbar", "thanh trượt" -> "android.widget.SeekBar"
      "tab", "tabview", "thẻ" -> "android.widget.TabWidget"
      else -> null
    }
  }

  /**
   * Runs single-shot global vision detection using remote API providers in priority order.
   * The model itself determines button boundaries and Vietnamese labels from the softly dimmed
   * full-screen screenshot.
   */
  @JvmOverloads
  fun detectGlobalHiddenControls(
    context: Context,
    packageName: String,
    screenshot: Bitmap,
    focusableBounds: List<Rect>,
    onResult: (List<GlobalVisionDetection>) -> Unit,
    onFailure: ((GeminiFailure?) -> Unit)? = null,
  ) {
    val providers = VirtualScreenPriorityManager.getAvailableOrderedEntries(context).filter { it.isRemoteApi }
    if (providers.isEmpty()) {
      onFailure?.invoke(GeminiFailure(GeminiFailure.Kind.API_KEY))
      onResult(emptyList())
      return
    }
    val screenW = screenshot.width
    val screenH = screenshot.height
    val masked =
      runCatching { maskFocusableRegions(screenshot, focusableBounds) }
        .onFailure { e -> LogUtils.w(TAG, "Failed to mask screenshot: %s", e.message) }
        .getOrNull()
    if (masked == null) {
      onFailure?.invoke(GeminiFailure(GeminiFailure.Kind.OTHER))
      onResult(emptyList())
      return
    }
    val prompt = buildGlobalVisionPrompt(packageName)
    val timeoutMs = AiRequestController.policy(AiRequestController.Task.GLOBAL_VISION).timeoutMs
    var lastFailure: GeminiFailure? = null

    fun tryProvider(providerIdx: Int) {
      if (providerIdx >= providers.size) {
        if (!masked.isRecycled) masked.recycle()
        onFailure?.invoke(lastFailure)
        onResult(emptyList())
        return
      }
      val entry = providers[providerIdx]
      IconAiLabeler.requestRawWithProviderDetailed(
        context,
        masked,
        entry.id,
        prompt,
        timeoutMs,
      ) { raw, failure ->
        if (failure != null) {
          lastFailure = failure
        }
        val detections = parseGlobalVisionResponse(raw, screenW, screenH)
        if (detections.isNotEmpty()) {
          if (!masked.isRecycled) masked.recycle()
          translateDetectionsToVietnamese(context, detections, onResult)
        } else {
          tryProvider(providerIdx + 1)
        }
      }
    }

    tryProvider(0)
  }

  private fun translateDetectionsToVietnamese(
    context: Context,
    detections: List<GlobalVisionDetection>,
    onDone: (List<GlobalVisionDetection>) -> Unit,
  ) {
    if (detections.isEmpty()) {
      onDone(emptyList())
      return
    }
    val translated = ArrayList<GlobalVisionDetection?>(List(detections.size) { null })
    val remaining = AtomicInteger(detections.size)
    for (i in detections.indices) {
      val det = detections[i]
      LabelTranslator.translateToVietnameseIfNeeded(context, det.label, true) { result ->
        val finalLabel = IconLabelCache.normalizeLabel(result) ?: det.label
        synchronized(translated) { translated[i] = det.copy(label = finalLabel) }
        if (remaining.decrementAndGet() == 0) {
          onDone(translated.filterNotNull())
        }
      }
    }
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
