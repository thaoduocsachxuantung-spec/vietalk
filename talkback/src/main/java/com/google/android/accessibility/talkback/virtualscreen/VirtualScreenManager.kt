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

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.TalkBackService
import com.google.android.accessibility.talkback.translate.FocusTranslator
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils
import com.google.android.accessibility.utils.Filter
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import com.google.android.accessibility.utils.ocr.OcrController
import com.google.android.accessibility.utils.ocr.OcrInfo
import com.google.android.accessibility.utils.screencapture.ScreenshotCapture

/**
 * Builds and manages the Virtual Screen overlay using local ML Kit OCR + perceptual Icon Hash
 * Cache, and simulates taps at recognized coordinates via [AccessibilityService.dispatchGesture].
 */
object VirtualScreenManager {
  private const val RESCAN_DELAY_MS = 650L
  private const val CLICK_DELAY_MS = 120L

  private val mainHandler = Handler(Looper.getMainLooper())
  private var overlay: VirtualScreenOverlay? = null
  private var activePackage: String = ""
  private var lastItems: List<VirtualScreenItem> = emptyList()

  @JvmStatic
  fun isActive(): Boolean = overlay?.isShowing == true

  @JvmStatic
  fun open(service: TalkBackService, pipeline: Pipeline.FeedbackReturner) {
    val root = service.rootInActiveWindow?.let(AccessibilityNodeInfoCompat::wrap)
    if (root == null) {
      pipeline.returnFeedback(
        EVENT_ID_UNTRACKED,
        Feedback.requestedSpeech(service.getString(R.string.virtual_screen_failed)),
      )
      return
    }
    val pkg = root.packageName?.toString().orEmpty()
    activePackage = pkg

    scanCurrentScreen(service, root, pkg) { items ->
      lastItems = items
      showOverlay(service, pipeline, items)
      pipeline.returnFeedback(
        EVENT_ID_UNTRACKED,
        Feedback.requestedSpeech(service.getString(R.string.virtual_screen_created)),
      )
    }
  }

  /**
   * Scans the current screen with 0 AI tokens (Accessibility nodes + local ML Kit OCR +
   * perceptual Icon Hash Cache). Used by both Virtual Screen and Tier-2 AI Assistant fallback.
   */
  @JvmStatic
  fun scanCurrentScreen(
    service: TalkBackService,
    rootNode: AccessibilityNodeInfoCompat,
    packageName: String,
    onDone: (List<VirtualScreenItem>) -> Unit,
  ) {
    ScreenshotCapture.takeScreenshot(service) { bitmap, _ ->
      if (bitmap == null) {
        mainHandler.post { onDone(emptyList()) }
        return@takeScreenshot
      }
      val ocrInfo = OcrInfo(rootNode)
      val controller =
        OcrController(
          object : OcrController.OcrListener {
            override fun onOcrStarted() {}

            override fun onOcrFinished(ocrResults: MutableList<OcrInfo>) {
              val items = buildItems(service, rootNode, packageName, bitmap, ocrResults)
              mainHandler.post { onDone(items) }
            }
          },
          /* needCropScreenshot= */ false,
        )
      val fullBounds = Rect(0, 0, bitmap.width, bitmap.height)
      val acceptAllFilter =
        object : Filter<AccessibilityNodeInfoCompat>() {
          override fun accept(obj: AccessibilityNodeInfoCompat?): Boolean = true
        }
      controller.recognizeTextForNodes(
        bitmap,
        mutableListOf(ocrInfo),
        fullBounds,
        acceptAllFilter,
      )
    }
  }

  private fun buildItems(
    service: TalkBackService,
    rootNode: AccessibilityNodeInfoCompat,
    packageName: String,
    bitmap: Bitmap,
    ocrResults: List<OcrInfo>,
  ): List<VirtualScreenItem> {
    val items = ArrayList<VirtualScreenItem>()
    val seenTexts = HashSet<String>()

    // 1. Collect OCR text lines with exact bounding boxes (0 tokens)
    for (info in ocrResults) {
      val blocks = info.textBlocks ?: continue
      for (block in blocks) {
        for (line in block.lines) {
          val text = line.text.trim()
          val box = line.boundingBox ?: continue
          if (text.isNotEmpty() && seenTexts.add("$text@${box.centerX()},${box.centerY()}")) {
            items.add(VirtualScreenItem(text, Rect(box), VirtualItemSource.OCR))
          }
        }
      }
    }

    // 2. Check interactive (clickable/longClickable) unlabeled nodes against IconLabelCache
    if (VirtualScreenSettings.isAutoLabelEnabled(service)) {
      val clickableNodes = ArrayList<AccessibilityNodeInfoCompat>()
      collectInteractiveNodes(rootNode, clickableNodes)
      for (node in clickableNodes) {
        val existing = AccessibilityNodeInfoUtils.getNodeText(node)?.toString()?.trim().orEmpty()
        if (existing.isNotEmpty()) continue
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.width() <= 4 || bounds.height() <= 4) continue
        val cropped = safeCrop(bitmap, bounds) ?: continue
        val cached = IconLabelCache.lookup(service, packageName, cropped)
        cropped.recycle()
        if (!cached.isNullOrBlank()) {
          items.add(VirtualScreenItem(cached, bounds, VirtualItemSource.ICON_CACHE))
        }
      }
    }

    return items.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
  }

  private fun collectInteractiveNodes(
    node: AccessibilityNodeInfoCompat,
    out: MutableList<AccessibilityNodeInfoCompat>,
  ) {
    if (out.size >= 200) return
    if (!node.isVisibleToUser) return
    if (node.isClickable || node.isLongClickable) {
      out.add(node)
    }
    for (i in 0 until node.childCount) {
      val child = node.getChild(i) ?: continue
      collectInteractiveNodes(child, out)
    }
  }

  private fun safeCrop(bitmap: Bitmap, bounds: Rect): Bitmap? {
    val left = bounds.left.coerceIn(0, bitmap.width - 1)
    val top = bounds.top.coerceIn(0, bitmap.height - 1)
    val right = bounds.right.coerceIn(left + 1, bitmap.width)
    val bottom = bounds.bottom.coerceIn(top + 1, bitmap.height)
    val w = right - left
    val h = bottom - top
    if (w <= 2 || h <= 2) return null
    return runCatching { Bitmap.createBitmap(bitmap, left, top, w, h) }.getOrNull()
  }

  private fun showOverlay(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    items: List<VirtualScreenItem>,
  ) {
    overlay?.dismiss()
    val created =
      VirtualScreenOverlay(
        context = service,
        onItemClick = { item ->
          dismiss()
          mainHandler.postDelayed({ clickAt(service, item.bounds) }, CLICK_DELAY_MS)
        },
        onRescan = {
          dismiss()
          mainHandler.postDelayed({ open(service, pipeline) }, RESCAN_DELAY_MS)
        },
        onScrollAndRescan = {
          dismiss()
          mainHandler.postDelayed(
            {
              scrollForward(service)
              mainHandler.postDelayed({ open(service, pipeline) }, RESCAN_DELAY_MS)
            },
            CLICK_DELAY_MS,
          )
        },
        onTranslateAll = { translateVirtualScreen(service, pipeline, items) },
        onClose = { dismiss() },
      )
    overlay = created
    created.show(items)
  }

  private fun translateVirtualScreen(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    items: List<VirtualScreenItem>,
  ) {
    val joined = items.joinToString("\n") { it.text }.trim()
    if (joined.isEmpty()) {
      pipeline.returnFeedback(
        EVENT_ID_UNTRACKED,
        Feedback.requestedSpeech(service.getString(R.string.virtual_screen_empty)),
      )
      return
    }
    FocusTranslator.get(service).translateText(joined) { translated ->
      pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.requestedSpeech(translated))
    }
  }

  @JvmStatic
  fun clickAt(service: AccessibilityService, bounds: Rect): Boolean {
    val cx = bounds.centerX().toFloat().coerceAtLeast(1f)
    val cy = bounds.centerY().toFloat().coerceAtLeast(1f)
    val path = Path().apply { moveTo(cx, cy) }
    val gesture =
      GestureDescription.Builder()
        .addStroke(GestureDescription.StrokeDescription(path, 0L, 50L))
        .build()
    return service.dispatchGesture(gesture, null, null)
  }

  private fun scrollForward(service: TalkBackService) {
    val root = service.rootInActiveWindow?.let(AccessibilityNodeInfoCompat::wrap) ?: return
    val queue = ArrayDeque<AccessibilityNodeInfoCompat>()
    queue.add(root)
    while (queue.isNotEmpty()) {
      val cur = queue.removeFirst()
      if (cur.isVisibleToUser &&
        cur.isScrollable &&
        AccessibilityNodeInfoUtils.supportsAction(
          cur,
          AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD,
        )
      ) {
        cur.performAction(AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD)
        return
      }
      for (i in 0 until cur.childCount) {
        cur.getChild(i)?.let(queue::addLast)
      }
    }
  }

  @JvmStatic
  fun onWindowPackageChanged(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    newPackage: CharSequence?,
  ) {
    val pkg = newPackage?.toString().orEmpty()
    if (pkg.isEmpty() || pkg == service.packageName) return
    if (isActive() && pkg != activePackage) {
      dismiss()
    }
    if (pkg != activePackage && VirtualScreenSettings.isAlwaysUseForApp(service, pkg)) {
      activePackage = pkg
      mainHandler.postDelayed({ open(service, pipeline) }, RESCAN_DELAY_MS)
    }
  }

  @JvmStatic
  fun dismiss() {
    overlay?.dismiss()
    overlay = null
  }
}
