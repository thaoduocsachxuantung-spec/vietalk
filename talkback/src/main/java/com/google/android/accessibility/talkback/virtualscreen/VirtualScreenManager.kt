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
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.TalkBackService
import com.google.android.accessibility.talkback.actor.gemini.IconAiLabeler
import com.google.android.accessibility.talkback.translate.FocusTranslator
import com.google.android.accessibility.talkback.translate.LabelTranslator
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils
import com.google.android.accessibility.utils.Filter
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import com.google.android.accessibility.utils.ocr.OcrController
import com.google.android.accessibility.utils.ocr.OcrInfo
import com.google.android.accessibility.utils.screencapture.ScreenshotCapture

/**
 * Builds and manages the coordinate-aligned Virtual Screen overlay using local ML Kit OCR +
 * perceptual Icon Hash Cache, and simulates taps at recognized coordinates via
 * [AccessibilityService.dispatchGesture].
 */
object VirtualScreenManager {
  const val RESCAN_DELAY_MS = 500L
  private const val CLICK_DELAY_MS = 120L
  private const val MAX_AI_ICON_REQUESTS_PER_SCREEN = 6

  private val mainHandler = Handler(Looper.getMainLooper())
  private var overlay: VirtualScreenOverlay? = null
  private var activePackage: String = ""
  private var lastItems: List<VirtualScreenItem> = emptyList()
  private var lastImeTop: Int = -1
  private var isScanning = false
  private val pendingScrollRescan = Runnable { /* replaced dynamically */ }
  private var scheduledRescan: Runnable? = null

  @JvmStatic
  fun isActive(): Boolean = overlay?.isShowing == true

  @JvmStatic
  fun toggle(service: TalkBackService, pipeline: Pipeline.FeedbackReturner) {
    if (isActive()) {
      dismiss()
      pipeline.returnFeedback(
        EVENT_ID_UNTRACKED,
        Feedback.requestedSpeech(service.getString(R.string.virtual_screen_closed)),
      )
    } else {
      open(service, pipeline)
    }
  }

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

    isScanning = true
    scanCurrentScreen(
      service,
      root,
      pkg,
      onDone = { items ->
        isScanning = false
        val imeTop = findImeTop(service)
        lastImeTop = imeTop
        val filtered =
          if (imeTop > 0) items.filter { it.bounds.centerY() < imeTop } else items
        lastItems = filtered
        showOverlay(service, pipeline, filtered, imeTop)
        pipeline.returnFeedback(
          EVENT_ID_UNTRACKED,
          Feedback.requestedSpeech(service.getString(R.string.virtual_screen_created)),
        )
      },
      onUpdate = { items ->
        // Ignore late AI replies after the user has closed the overlay or switched apps.
        if (isActive() && activePackage == pkg) {
          val filtered =
            if (lastImeTop > 0) items.filter { it.bounds.centerY() < lastImeTop } else items
          lastItems = filtered
          overlay?.update(filtered)
        }
      },
    )
  }

  /**
   * Scans the screen with local OCR and cache first, then asks the configured AI provider only
   * about clickable icons that remain unlabeled. Used by Virtual Screen and AI Assistant fallback.
   */
  @JvmStatic
  fun scanCurrentScreen(
    service: TalkBackService,
    rootNode: AccessibilityNodeInfoCompat,
    packageName: String,
    onDone: (List<VirtualScreenItem>) -> Unit,
    onUpdate: ((List<VirtualScreenItem>) -> Unit)? = null,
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
              addAiIconLabels(service, rootNode, packageName, bitmap, items, onDone, onUpdate)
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
    val ocrLabels = ArrayList<Pair<String, Rect>>()

    for (info in ocrResults) {
      val blocks = info.textBlocks ?: continue
      for (block in blocks) {
        for (line in block.lines) {
          val text = line.text.trim()
          val box = line.boundingBox ?: continue
          if (text.isNotEmpty() && seenTexts.add("$text@${box.centerX()},${box.centerY()}")) {
            val textBounds = Rect(box)
            items.add(VirtualScreenItem(text, textBounds, VirtualItemSource.OCR))
            ocrLabels.add(text to textBounds)
          }
        }
      }
    }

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
        val nodeSignature = IconLabelCache.computeNodeSignature(node, bitmap.width, bitmap.height)
        // Previously learned labels remain readable even when enhanced recognition is off.
        val cached =
          IconLabelCache.lookupEntry(
            service, packageName, cropped, checkRefresh = false, nodeSignature = nodeSignature)

        // Prefer live OCR text when available and refresh the cached OCR-derived label.
        // Only add a cached label when OCR did not find text inside this control.
        val ocrLabel = findShortOcrLabel(bounds, ocrLabels)
        if (ocrLabel != null) {
          IconLabelCache.put(service, packageName, cropped, ocrLabel, nodeSignature)
        } else if (cached != null && !cached.needsRefresh) {
          items.add(VirtualScreenItem(cached.label, bounds, VirtualItemSource.ICON_CACHE))
        }
        cropped.recycle()
      }
    }

    return items.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
  }

  /**
   * Requests a short AI label only for clickable controls that have neither OCR text nor a cache
   * hit. Identical icons are grouped so a screen does not send duplicate image requests.
   */
  private fun addAiIconLabels(
    service: TalkBackService,
    rootNode: AccessibilityNodeInfoCompat,
    packageName: String,
    screenshot: Bitmap,
    initialItems: List<VirtualScreenItem>,
    onDone: (List<VirtualScreenItem>) -> Unit,
    onUpdate: ((List<VirtualScreenItem>) -> Unit)?,
  ) {
    val output = initialItems.toMutableList()
    if (
      !VirtualScreenSettings.isAutoLabelEnabled(service) ||
        !VirtualScreenSettings.isEnhancedRecognitionEnabled(service)
    ) {
      screenshot.recycle()
      mainHandler.post { onDone(output) }
      return
    }
    // With no explicitly configured provider, keep the original local OCR/cache path and
    // avoid even cropping or hashing icon images for AI that cannot be called.
    if (!IconAiLabeler.isConfigured(service)) {
      screenshot.recycle()
      mainHandler.post {
        onDone(output.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left })))
      }
      return
    }

    val ocrLabels =
      initialItems
        .filter { it.source == VirtualItemSource.OCR }
        .map { it.text to it.bounds }
    val groupedBounds = LinkedHashMap<String, MutableList<Rect>>()
    val groupedSignatures = LinkedHashMap<String, String>()
    val iconImages = LinkedHashMap<String, Bitmap>()
    val nodes = ArrayList<AccessibilityNodeInfoCompat>()
    collectInteractiveNodes(rootNode, nodes)

    for (node in nodes) {
      if (node.packageName?.toString() != packageName) continue
      if (AccessibilityNodeInfoUtils.getNodeText(node)?.toString()?.trim().orEmpty().isNotEmpty()) {
        continue
      }
      val bounds = Rect()
      node.getBoundsInScreen(bounds)
      if (bounds.width() <= 4 || bounds.height() <= 4) continue
      if (
        bounds.width() > 256 ||
          bounds.height() > 256 ||
          bounds.width() * bounds.height() > 65_536
      ) continue
      if (hasOcrTextInBounds(bounds, ocrLabels)) continue

      val cropped = safeCrop(screenshot, bounds) ?: continue
      val nodeSignature = IconLabelCache.computeNodeSignature(node, screenshot.width, screenshot.height)
      val cached =
        IconLabelCache.lookupEntry(
          service, packageName, cropped, nodeSignature = nodeSignature)
      if (cached != null && !cached.needsRefresh) {
        cropped.recycle()
        continue
      }

      // Group duplicate requests only when both image and control metadata match.
      val hash = "${nodeSignature}:${IconLabelCache.computeAverageHash(cropped)}"
      val existingBounds = groupedBounds[hash]
      if (existingBounds != null) {
        existingBounds.add(Rect(bounds))
        cropped.recycle()
        continue
      }
      if (groupedBounds.size >= MAX_AI_ICON_REQUESTS_PER_SCREEN) {
        cropped.recycle()
        continue
      }
      groupedBounds[hash] = mutableListOf(Rect(bounds))
      groupedSignatures[hash] = nodeSignature
      iconImages[hash] = cropped
    }

    // Reserve after grouping so duplicate controls share one request and one cooldown.
    val eligibleKeys =
      iconImages.keys.filter { key ->
        IconLabelCache.shouldAttemptRecognition(
          service,
          packageName,
          iconImages[key] ?: return@filter false,
          groupedSignatures[key].orEmpty(),
        )
      }
    val iterator = iconImages.entries.iterator()
    while (iterator.hasNext()) {
      val entry = iterator.next()
      if (entry.key !in eligibleKeys) {
        if (!entry.value.isRecycled) entry.value.recycle()
        iterator.remove()
        groupedBounds.remove(entry.key)
        groupedSignatures.remove(entry.key)
      }
    }

    if (iconImages.isEmpty()) {
      screenshot.recycle()
      mainHandler.post {
        onDone(output.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left })))
      }
      return
    }

    // Show OCR/cache results immediately. AI is an optional enhancement and must never
    // delay the original screen-reading experience when a provider is slow or unavailable.
    mainHandler.post {
      onDone(output.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left })))
    }

    var remaining = iconImages.size
    for ((hash, iconImage) in iconImages) {
      runCatching {
        IconAiLabeler.label(service, iconImage) { rawLabel ->
          mainHandler.post {
            val label = rawLabel?.let(IconLabelCache::normalizeLabel)
            if (label != null) {
              LabelTranslator.translateToVietnameseIfNeeded(service, label, true) { translatedRaw ->
                val finalLabel = IconLabelCache.normalizeLabel(translatedRaw) ?: label
                IconLabelCache.put(
                  service, packageName, iconImage, finalLabel, groupedSignatures[hash].orEmpty())
                for (bounds in groupedBounds[hash].orEmpty()) {
                  output.add(VirtualScreenItem(finalLabel, Rect(bounds), VirtualItemSource.ICON_AI))
                }
                onUpdate?.invoke(
                  output.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
                )
                if (!iconImage.isRecycled) iconImage.recycle()
                remaining--
                if (remaining == 0 && !screenshot.isRecycled) screenshot.recycle()
              }
            } else {
              if (!iconImage.isRecycled) iconImage.recycle()
              remaining--
              if (remaining == 0 && !screenshot.isRecycled) screenshot.recycle()
            }
          }
        }
      }.onFailure {
        if (!iconImage.isRecycled) iconImage.recycle()
        mainHandler.post {
          remaining--
          if (remaining == 0 && !screenshot.isRecycled) screenshot.recycle()
        }
      }
    }
  }

  private fun hasOcrTextInBounds(
    nodeBounds: Rect,
    ocrLabels: List<Pair<String, Rect>>,
  ): Boolean =
    ocrLabels.any { (_, textBounds) ->
      nodeBounds.contains(textBounds.centerX(), textBounds.centerY())
    }

  private fun findShortOcrLabel(
    nodeBounds: Rect,
    ocrLabels: List<Pair<String, Rect>>,
  ): String? {
    val match =
      ocrLabels
        .asSequence()
        .filter { (_, textBounds) ->
          nodeBounds.contains(textBounds.centerX(), textBounds.centerY())
        }
        .mapNotNull { (text, _) -> IconLabelCache.normalizeLabel(text) }
        .firstOrNull()
    return match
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
    imeTop: Int = -1,
  ) {
    overlay?.dismiss()
    val created =
      VirtualScreenOverlay(
        context = service,
        onItemClick = { item ->
          dismiss()
          mainHandler.postDelayed({ clickAt(service, item.bounds) }, CLICK_DELAY_MS)
        },
        onScroll = { forward ->
          dismiss()
          mainHandler.postDelayed(
            {
              scrollUnderlying(service, forward)
              mainHandler.postDelayed({ open(service, pipeline) }, RESCAN_DELAY_MS)
            },
            CLICK_DELAY_MS,
          )
        },
      )
    overlay = created
    created.show(items, imeTop)
  }

  private fun findImeTop(service: TalkBackService): Int {
    val windows = runCatching { service.windows }.getOrNull() ?: return -1
    for (window in windows) {
      if (window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
        val bounds = Rect()
        window.getBoundsInScreen(bounds)
        if (!bounds.isEmpty && bounds.top > 0) {
          return bounds.top
        }
      }
    }
    return -1
  }

  @JvmStatic
  fun onWindowsChanged(service: TalkBackService, pipeline: Pipeline.FeedbackReturner) {
    if (!isActive() || isScanning) return
    val imeTop = findImeTop(service)
    if (imeTop != lastImeTop) {
      lastImeTop = imeTop
      dismiss()
      mainHandler.postDelayed({ open(service, pipeline) }, 250L)
    }
  }

  @JvmStatic
  fun translateCurrent(service: TalkBackService, pipeline: Pipeline.FeedbackReturner) {
    val joined = lastItems.joinToString("\n") { it.text }.trim()
    if (joined.isEmpty()) {
      pipeline.returnFeedback(
        EVENT_ID_UNTRACKED,
        Feedback.requestedSpeech(service.getString(R.string.virtual_screen_empty)),
      )
      return
    }
    FocusTranslator.get(service).translateTextAndSpeak(joined, pipeline)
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

  private fun scrollUnderlying(service: TalkBackService, forward: Boolean) {
    val action =
      if (forward) AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD
      else AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD
    val root = service.rootInActiveWindow?.let(AccessibilityNodeInfoCompat::wrap) ?: return
    val queue = ArrayDeque<AccessibilityNodeInfoCompat>()
    queue.add(root)
    while (queue.isNotEmpty()) {
      val cur = queue.removeFirst()
      if (cur.isVisibleToUser &&
        cur.isScrollable &&
        AccessibilityNodeInfoUtils.supportsAction(cur, action)
      ) {
        cur.performAction(action)
        return
      }
      for (i in 0 until cur.childCount) {
        cur.getChild(i)?.let(queue::addLast)
      }
    }
  }

  @JvmStatic
  fun onScrolled(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    eventPackage: CharSequence?,
  ) {
    if (!isActive() || isScanning) return
    val pkg = eventPackage?.toString().orEmpty()
    if (pkg.isEmpty() || pkg == service.packageName) return
    scheduledRescan?.let(mainHandler::removeCallbacks)
    val task = Runnable {
      if (isActive() && !isScanning) {
        dismiss()
        open(service, pipeline)
      }
    }
    scheduledRescan = task
    mainHandler.postDelayed(task, RESCAN_DELAY_MS)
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
    scheduledRescan?.let(mainHandler::removeCallbacks)
    scheduledRescan = null
    overlay?.dismiss()
    overlay = null
  }
}
