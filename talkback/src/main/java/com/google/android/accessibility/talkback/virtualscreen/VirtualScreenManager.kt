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
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.TalkBackService
import com.google.android.accessibility.talkback.actor.gemini.AiRequestController
import com.google.android.accessibility.talkback.actor.gemini.GeminiFailure
import com.google.android.accessibility.talkback.actor.gemini.IconAiLabeler
import com.google.android.accessibility.talkback.actor.gemini.progress.DefaultProgressToneProvider
import com.google.android.accessibility.talkback.actor.gemini.progress.ProgressTonePlayer
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger
import com.google.android.accessibility.talkback.imagecaption.CaptionLabelMemory
import com.google.android.accessibility.talkback.imagecaption.ImageCaptionUtils
import com.google.android.accessibility.talkback.labeling.TalkBackLabelManager
import com.google.android.accessibility.talkback.translate.FocusTranslator
import com.google.android.accessibility.talkback.translate.LabelTranslator
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils
import com.google.android.accessibility.utils.Filter
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import com.google.android.accessibility.utils.ocr.OcrController
import com.google.android.accessibility.utils.ocr.OcrInfo
import com.google.android.accessibility.utils.output.FeedbackItem
import com.google.android.accessibility.utils.output.SpeechController.QUEUE_MODE_UNINTERRUPTIBLE_BY_NEW_SPEECH
import com.google.android.accessibility.utils.output.SpeechController.SpeakOptions
import com.google.android.accessibility.utils.screencapture.ScreenshotCapture
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * Builds and manages the unified coordinate-aligned Virtual Screen plane:
 * - Combines live TalkBack-focusable controls (reusing existing/custom/session/icon-cache labels
 *   without re-running OCR/AI on them) with recognized unreachable elements and sub-items split
 *   out of giant merged image menus.
 * - Persists Virtual Screen recognitions independently in [VirtualScreenCache] (default 72h TTL).
 * - Ensures recognized labels are displayed in Vietnamese via [LabelTranslator].
 * - Tries ACTION_CLICK on a linked node first, falling back to direct gesture tap on failure.
 */
object VirtualScreenManager {
  enum class Mode {
    FULL_VIRTUAL_SCREEN,
    HIDDEN_BUTTONS,
  }

  const val RESCAN_DELAY_MS = 1500L
  const val HIDDEN_BUTTONS_RESCAN_DELAY_MS = 1000L
  private const val AUTO_OPEN_DELAY_MS = 600L
  private const val CLICK_DELAY_MS = 120L
  private const val MAX_AI_ICON_REQUESTS_PER_SCREEN = 20
  private const val MAX_TREE_NODES = 2000
  private const val MAX_CANDIDATE_NODES = 500
  private const val MAX_TRANSLATE_OCR_PER_SCREEN = 24

  private val mainHandler = Handler(Looper.getMainLooper())
  private var overlay: VirtualScreenOverlay? = null
  private var sessionActive = false
  private var activeMode: Mode = Mode.FULL_VIRTUAL_SCREEN
  private var activePackage: String = ""
  private var activeScreenKey: String = ""
  private var lastItems: List<VirtualScreenItem> = emptyList()
  private var lastImeTop: Int = -1
  private var isScanning = false
  private var scheduledRescan: Runnable? = null
  private var activePipeline: Pipeline.FeedbackReturner? = null
  private var progressTonePlayer: ProgressTonePlayer? = null

  private fun startProgressTones(
    pipeline: Pipeline.FeedbackReturner?,
    timeoutMs: Long,
  ) {
    stopProgressTones()
    val feedbackPipeline = pipeline ?: return
    val player =
      ProgressTonePlayer(
        DefaultProgressToneProvider(),
        { tone -> feedbackPipeline.returnFeedback(EVENT_ID_UNTRACKED, tone.tone) },
        { timeoutMs },
        { /* Timeout is handled by the request callback. */ },
      )
    progressTonePlayer = player
    player.play(/* playTone= */ true, /* delayPlayTone= */ false)
  }

  private fun stopProgressTones() {
    progressTonePlayer?.stop()
    progressTonePlayer = null
  }

  private fun isTopProviderRemoteApi(service: TalkBackService): Boolean =
    VirtualScreenSettings.isAutoLabelEnabled(service) &&
      VirtualScreenSettings.isEnhancedRecognitionEnabled(service) &&
      VirtualScreenPriorityManager.getAvailableOrderedEntries(service).firstOrNull()?.isRemoteApi == true

  @JvmStatic
  fun isActive(): Boolean = overlay?.isShowing == true

  @JvmStatic
  fun isFullVirtualScreenActive(): Boolean =
    isActive() && activeMode == Mode.FULL_VIRTUAL_SCREEN

  @JvmStatic
  fun isHiddenButtonsActive(): Boolean =
    isActive() && activeMode == Mode.HIDDEN_BUTTONS

  @JvmStatic
  fun isHiddenButtonsListMode(service: TalkBackService): Boolean =
    VirtualScreenSettings.isHiddenButtonsListMode(service)

  @JvmStatic
  fun toggleHiddenButtonsDisplayMode(service: TalkBackService, pipeline: Pipeline.FeedbackReturner) {
    val nextListMode = VirtualScreenSettings.toggleHiddenButtonsListMode(service)
    DiagnosticLogger.logEvent(
      service,
      "virtual_screen",
      "hidden_view_mode list=$nextListMode items=${lastItems.size}",
    )
    if (isHiddenButtonsActive() && lastItems.isNotEmpty()) {
      showOverlay(service, pipeline, lastItems, lastImeTop)
    }
    val msg =
      if (nextListMode) R.string.hidden_buttons_view_list else R.string.hidden_buttons_view_overlay
    pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.requestedSpeech(service.getString(msg)))
  }

  @JvmStatic
  fun toggle(service: TalkBackService, pipeline: Pipeline.FeedbackReturner) {
    if (isFullVirtualScreenActive()) {
      DiagnosticLogger.logEvent(service, "virtual_screen", "closed mode=FULL_VIRTUAL_SCREEN")
      dismiss()
      pipeline.returnFeedback(
        EVENT_ID_UNTRACKED,
        Feedback.requestedSpeech(service.getString(R.string.virtual_screen_closed)),
      )
    } else {
      open(service, pipeline, forceRescan = false, mode = Mode.FULL_VIRTUAL_SCREEN)
    }
  }

  @JvmStatic
  fun toggleHiddenButtons(service: TalkBackService, pipeline: Pipeline.FeedbackReturner) {
    if (isHiddenButtonsActive()) {
      DiagnosticLogger.logEvent(service, "virtual_screen", "closed mode=HIDDEN_BUTTONS")
      dismiss()
      pipeline.returnFeedback(
        EVENT_ID_UNTRACKED,
        Feedback.requestedSpeech(service.getString(R.string.hidden_buttons_closed)),
      )
    } else {
      open(service, pipeline, forceRescan = false, mode = Mode.HIDDEN_BUTTONS)
    }
  }

  /** Forces a fresh scan for the current screen and updates Virtual Screen memory. */
  @JvmStatic
  fun rescan(service: TalkBackService, pipeline: Pipeline.FeedbackReturner) {
    val root = service.rootInActiveWindow?.let(AccessibilityNodeInfoCompat::wrap)
    if (root == null) {
      pipeline.returnFeedback(
        EVENT_ID_UNTRACKED,
        Feedback.requestedSpeech(service.getString(R.string.virtual_screen_failed)),
      )
      return
    }
    val pkg = root.packageName?.toString().orEmpty()
    val (w, h) = screenDimensions(service)
    val screenKey = VirtualScreenCache.computeScreenKey(root, w, h)
    VirtualScreenCache.remove(service, pkg, screenKey)
    pipeline.returnFeedback(
      EVENT_ID_UNTRACKED,
      Feedback.requestedSpeech(service.getString(R.string.virtual_screen_rescanning)),
    )
    open(service, pipeline, forceRescan = true)
  }

  @JvmStatic
  @JvmOverloads
  fun open(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    forceRescan: Boolean = false,
    mode: Mode = Mode.FULL_VIRTUAL_SCREEN,
  ) {
    val root = service.rootInActiveWindow?.let(AccessibilityNodeInfoCompat::wrap)
    if (root == null) {
      pipeline.returnFeedback(
        EVENT_ID_UNTRACKED,
        Feedback.requestedSpeech(service.getString(R.string.virtual_screen_failed)),
      )
      return
    }
    val pkg = root.packageName?.toString().orEmpty()
    val (screenW, screenH) = screenDimensions(service)
    val screenKey = VirtualScreenCache.computeScreenKey(root, screenW, screenH)
    activeMode = mode
    activePackage = pkg
    activeScreenKey = screenKey
    activePipeline = pipeline
    sessionActive = true
    DiagnosticLogger.logEvent(
      service,
      "virtual_screen",
      "open mode=${mode.name} pkg=$pkg forceRescan=$forceRescan",
    )

    val imeTop = findImeTop(service)
    lastImeTop = imeTop
    val tree = collectAccessibilityAnalysis(service, root, screenW, screenH)
    val liveReachableItems =
      if (mode == Mode.HIDDEN_BUTTONS) emptyList() else buildReachableItems(tree, screenW, screenH)
    val createdSpeech =
      if (mode == Mode.HIDDEN_BUTTONS) R.string.hidden_buttons_created
      else R.string.virtual_screen_created
    val emptySpeech =
      if (mode == Mode.HIDDEN_BUTTONS) R.string.hidden_buttons_empty
      else R.string.virtual_screen_empty

    if (!forceRescan) {
      val ttlMs = VirtualScreenSettings.getVirtualScreenMemoryTtlMs(service)
      val cachedScreen =
        VirtualScreenCache.lookup(service, pkg, screenKey, screenW, screenH, maxAgeMs = ttlMs)
      if (cachedScreen != null && cachedScreen.items.isNotEmpty()) {
        val visibleCached = filterItemsForHiddenButtons(cachedScreen.items, tree.suspectedNodes)
        if (visibleCached.isNotEmpty()) {
          val merged = mergeUnifiedItems(liveReachableItems, visibleCached, imeTop)
          lastItems = merged
          showOverlay(service, pipeline, merged, imeTop)
          pipeline.returnFeedback(
            EVENT_ID_UNTRACKED,
            Feedback.requestedSpeech(service.getString(createdSpeech)),
          )
          if (!cachedScreen.expired && visibleCached.size >= tree.suspectedNodes.size) {
            // Fresh memory hit covering all suspected hidden nodes: skip screenshot, OCR, and AI.
            return
          }
        }
      }
    }

    isScanning = true
    scanCurrentScreen(
      service,
      root,
      pkg,
      onDone = { recognizedItems ->
        isScanning = false
        if (sessionActive && activePackage == pkg && activeScreenKey == screenKey) {
          runCatching { root.refresh() }
          val curImeTop = findImeTop(service)
          lastImeTop = curImeTop
          val freshTree = collectAccessibilityAnalysis(service, root, screenW, screenH)
          val freshReachable =
            if (mode == Mode.HIDDEN_BUTTONS) emptyList()
            else buildReachableItems(freshTree, screenW, screenH)
          val unified = mergeUnifiedItems(freshReachable, recognizedItems, curImeTop)
          lastItems = unified
          saveScreenMemory(service, pkg, screenKey, screenW, screenH, recognizedItems)
          if (unified.isEmpty()) {
            DiagnosticLogger.logEvent(
              service,
              "virtual_screen",
              "empty mode=${mode.name} pkg=$pkg suspected=${freshTree.suspectedNodes.size}",
            )
            overlay?.dismiss()
            overlay = null
            pipeline.returnFeedback(
              EVENT_ID_UNTRACKED,
              Feedback.requestedSpeech(service.getString(emptySpeech)),
            )
          } else {
            val wasShowing = isActive()
            DiagnosticLogger.logEvent(
              service,
              "virtual_screen",
              "shown mode=${mode.name} pkg=$pkg items=${unified.size} recognized=${recognizedItems.size}",
            )
            showOverlay(service, pipeline, unified, curImeTop)
            if (!wasShowing || forceRescan) {
              pipeline.returnFeedback(
                EVENT_ID_UNTRACKED,
                Feedback.requestedSpeech(service.getString(createdSpeech)),
              )
            }
          }
          translateRecognizedItemsIfNeeded(
            service, pkg, screenKey, screenW, screenH, recognizedItems, freshReachable)
        }
      },
      onUpdate = { updatedRecognized ->
        if (sessionActive && activePackage == pkg && activeScreenKey == screenKey) {
          runCatching { root.refresh() }
          val curTree = collectAccessibilityAnalysis(service, root, screenW, screenH)
          val curReachable =
            if (mode == Mode.HIDDEN_BUTTONS) emptyList()
            else buildReachableItems(curTree, screenW, screenH)
          val unified = mergeUnifiedItems(curReachable, updatedRecognized, lastImeTop)
          lastItems = unified
          saveScreenMemory(service, pkg, screenKey, screenW, screenH, updatedRecognized)
          if (unified.isNotEmpty()) {
            if (isActive()) {
              overlay?.update(unified)
            } else {
              showOverlay(service, pipeline, unified, lastImeTop)
            }
          }
        }
      },
      onlyUnreachable = true,
      // Both Hidden Buttons and Full Virtual Screen share the exact same hidden-element detection;
      // Full Virtual Screen simply merges those detected hidden items with live VieTalk focusables.
      hiddenButtonsOnly = true,
    )
  }

  /**
   * Scans the screen with local OCR and shared cache first, then asks the configured AI provider
   * only about suspected controls that remain unlabeled. Used by Virtual Screen (with
   * [onlyUnreachable] = true to avoid duplicating OCR/AI on controls TalkBack can already focus)
   * and by AI Assistant fallback (with default [onlyUnreachable] = false).
   */
  @JvmStatic
  @JvmOverloads
  fun scanCurrentScreen(
    service: TalkBackService,
    rootNode: AccessibilityNodeInfoCompat,
    packageName: String,
    onDone: (List<VirtualScreenItem>) -> Unit,
    onUpdate: ((List<VirtualScreenItem>) -> Unit)? = null,
    onlyUnreachable: Boolean = false,
    hiddenButtonsOnly: Boolean = false,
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
              runCatching { rootNode.refresh() }
              val tree =
                if (onlyUnreachable) {
                  collectAccessibilityAnalysis(service, rootNode, bitmap.width, bitmap.height)
                } else {
                  null
                }
              val ocrSegments = extractOcrSegments(ocrResults)
              val focusables =
                tree?.let {
                  VirtualScreenUnreachableFilter.annotateFocusableBoxes(
                    it.focusables.map { entry -> entry.bounds to entry.className },
                    ocrSegments,
                    bitmap.width,
                    bitmap.height,
                  )
                } ?: emptyList()
              val items =
                buildItems(
                  service,
                  rootNode,
                  packageName,
                  bitmap,
                  ocrSegments,
                  onlyUnreachable,
                  focusables,
                  tree?.suspectedNodes,
                  hiddenButtonsOnly,
                  tree?.visitedCount ?: 0,
                )
              addAiIconLabels(
                service,
                rootNode,
                packageName,
                bitmap,
                items,
                onlyUnreachable,
                focusables,
                tree?.suspectedNodes,
                onDone,
                onUpdate,
                hiddenButtonsOnly,
              )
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

  private fun extractOcrSegments(
    ocrResults: List<OcrInfo>,
  ): List<VirtualScreenUnreachableFilter.OcrSegment> {
    val segments = ArrayList<VirtualScreenUnreachableFilter.OcrSegment>()
    val seen = HashSet<String>()
    for (info in ocrResults) {
      val blocks = info.textBlocks ?: continue
      for (block in blocks) {
        for (line in block.lines) {
          val lineBox = line.boundingBox ?: continue
          val elements =
            line.elements.mapNotNull { element ->
              val box = element.boundingBox ?: return@mapNotNull null
              val text = element.text.trim()
              if (text.isEmpty() || box.isEmpty) null
              else VirtualScreenUnreachableFilter.OcrSegment(text, Rect(box))
            }
          val split =
            VirtualScreenUnreachableFilter.splitOcrLineByGaps(line.text, lineBox, elements)
          for (segment in split) {
            if (seen.add("${segment.text}@${segment.bounds.centerX()},${segment.bounds.centerY()}")) {
              segments.add(segment)
            }
          }
        }
      }
    }
    return segments
  }

  private fun buildItems(
    service: TalkBackService,
    rootNode: AccessibilityNodeInfoCompat,
    packageName: String,
    bitmap: Bitmap,
    ocrSegments: List<VirtualScreenUnreachableFilter.OcrSegment>,
    onlyUnreachable: Boolean,
    focusables: List<VirtualScreenUnreachableFilter.FocusableBox>,
    suspectedNodes: List<AccessibilityNodeInfoCompat>?,
    hiddenButtonsOnly: Boolean = false,
    visitedCount: Int = 0,
  ): List<VirtualScreenItem> {
    val items = ArrayList<VirtualScreenItem>()
    val ocrLabels = ArrayList<Pair<String, Rect>>()
    val autoLabelEnabled = VirtualScreenSettings.isAutoLabelEnabled(service)
    val filterStats = FilterStats()
    val candidateNodes =
      if (onlyUnreachable) {
        filterUnreachableCandidates(
          suspectedNodes.orEmpty(),
          focusables,
          bitmap.width,
          bitmap.height,
          filterStats,
        )
      } else if (autoLabelEnabled) {
        ArrayList<AccessibilityNodeInfoCompat>().also { collectInteractiveNodes(rootNode, it) }
      } else {
        emptyList()
      }
    val candidateBounds =
      if (hiddenButtonsOnly) {
        candidateNodes.mapNotNull { n ->
          Rect().also { n.getBoundsInScreen(it) }.takeIf { !it.isEmpty }
        }
      } else {
        emptyList()
      }
    val giantMergedBounds =
      if (hiddenButtonsOnly) {
        focusables.filter { it.isGiantMerged && !it.bounds.isEmpty }.map { it.bounds }
      } else {
        emptyList()
      }

    var ocrKept = 0
    for (segment in ocrSegments) {
      if (
        onlyUnreachable &&
          VirtualScreenUnreachableFilter.isCoveredBySingleFocusableNode(segment.bounds, focusables)
      ) {
        continue
      }
      ocrLabels.add(segment.text to segment.bounds)
      if (hiddenButtonsOnly) {
        val cx = segment.bounds.centerX()
        val cy = segment.bounds.centerY()
        val inCandidate = candidateBounds.any { it.contains(cx, cy) }
        val inGiantMerged = giantMergedBounds.any { it.contains(cx, cy) }
        if (!inCandidate && !inGiantMerged) {
          continue
        }
      }
      ocrKept++
      items.add(VirtualScreenItem(segment.text, Rect(segment.bounds), VirtualItemSource.OCR))
    }

    var labeledNodes = 0
    var cachedNodes = 0
    for (node in candidateNodes) {
      val existing = resolveExistingLabel(service, node)
      val bounds = Rect()
      node.getBoundsInScreen(bounds)
      if (bounds.width() <= 4 || bounds.height() <= 4) continue
      if (existing.isNotEmpty()) {
        if (onlyUnreachable) {
          labeledNodes++
          items.add(VirtualScreenItem(existing, bounds, VirtualItemSource.ACCESSIBILITY_NODE, node))
        }
        continue
      }
      if (!autoLabelEnabled) continue
      val ocrLabel = findShortOcrLabel(bounds, ocrLabels)
      val cropped = cropForIconHash(bitmap, node, bounds) ?: continue
      val nodeSignature = IconLabelCache.computeNodeSignature(node, bitmap.width, bitmap.height)
      val cached =
        lookupSharedIconCache(service, packageName, cropped, nodeSignature, checkRefresh = false)

      if (ocrLabel != null) {
        if (!VirtualScreenUnreachableFilter.isLikelyDynamicOcrText(ocrLabel)) {
          IconLabelCache.put(service, packageName, cropped, ocrLabel, nodeSignature)
        }
      } else if (cached != null && !cached.needsRefresh) {
        cachedNodes++
        items.add(VirtualScreenItem(cached.label, bounds, VirtualItemSource.ICON_CACHE, node))
      }
      cropped.recycle()
    }

    if (onlyUnreachable) {
      val sampleSuffix =
        if (filterStats.samples.isNotEmpty()) " samples=[${filterStats.samples.joinToString(",")}]"
        else ""
      DiagnosticLogger.logEvent(
        service,
        "virtual_screen",
        "detect mode=${if (hiddenButtonsOnly) "HIDDEN_BUTTONS" else "FULL"} pkg=$packageName " +
          "visited=$visitedCount focusables=${focusables.size} giant=${giantMergedBounds.size} " +
          "suspected=${suspectedNodes?.size ?: 0} kept=${candidateNodes.size} " +
          "dropSmall=${filterStats.droppedSmall} dropLarge=${filterStats.droppedLarge} " +
          "dropCovered=${filterStats.droppedCovered} dropOffscreen=${filterStats.droppedOffscreen} " +
          "dropClass=${filterStats.droppedClass} ocrKept=$ocrKept labeled=$labeledNodes cached=$cachedNodes" +
          sampleSuffix,
      )
    }

    return sortItems(items)
  }

  /**
   * Requests short AI labels only for suspected controls that remain unlabeled after OCR and
   * shared cache lookups, then saves results in both [IconLabelCache] (scoped + shared) and
   * Virtual Screen memory via [onUpdate].
   */
  private fun addAiIconLabels(
    service: TalkBackService,
    rootNode: AccessibilityNodeInfoCompat,
    packageName: String,
    screenshot: Bitmap,
    initialItems: List<VirtualScreenItem>,
    onlyUnreachable: Boolean,
    focusables: List<VirtualScreenUnreachableFilter.FocusableBox>,
    suspectedNodes: List<AccessibilityNodeInfoCompat>?,
    onDone: (List<VirtualScreenItem>) -> Unit,
    onUpdate: ((List<VirtualScreenItem>) -> Unit)?,
    hiddenButtonsOnly: Boolean = false,
  ) {
    val output = initialItems.toMutableList()
    val unlabeledText = service.getString(R.string.value_unlabelled)
    val nodes =
      if (onlyUnreachable) {
        filterUnreachableCandidates(
          suspectedNodes.orEmpty(),
          focusables,
          screenshot.width,
          screenshot.height,
        )
      } else {
        ArrayList<AccessibilityNodeInfoCompat>().also { collectInteractiveNodes(rootNode, it) }
      }

    fun appendUncoveredHiddenPlaceholders() {
      if (!hiddenButtonsOnly) return
      var added = 0
      for (node in nodes) {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.width() <= 4 || bounds.height() <= 4) continue
        val alreadyCovered =
          output.any { existing ->
            existing.bounds.contains(bounds.centerX(), bounds.centerY()) ||
              bounds.contains(existing.bounds.centerX(), existing.bounds.centerY()) ||
              VirtualScreenUnreachableFilter.isDuplicateOverlayBounds(bounds, existing.bounds)
          }
        if (alreadyCovered) continue
        output.add(
          VirtualScreenItem(unlabeledText, Rect(bounds), VirtualItemSource.ACCESSIBILITY_NODE, node)
        )
        added++
      }
      if (added > 0) {
        DiagnosticLogger.logEvent(
          service,
          "virtual_screen",
          "hidden_placeholders pkg=$packageName added=$added",
        )
      }
    }

    val providers = VirtualScreenPriorityManager.getAvailableOrderedEntries(service)
    if (
      !VirtualScreenSettings.isAutoLabelEnabled(service) ||
        !VirtualScreenSettings.isEnhancedRecognitionEnabled(service) ||
        providers.isEmpty()
    ) {
      appendUncoveredHiddenPlaceholders()
      screenshot.recycle()
      mainHandler.post { onDone(sortItems(output)) }
      return
    }

    // When the top priority provider is a remote global vision API, send the softly-dimmed
    // full-screen screenshot once and let the AI decide button boundaries and labels directly.
    if (providers.first().isRemoteApi) {
      appendUncoveredHiddenPlaceholders()
      val nonGiantFocusableBounds =
        focusables.filter { !it.bounds.isEmpty && !it.isGiantMerged }.map { it.bounds }
      DiagnosticLogger.logEvent(
        service,
        "virtual_screen",
        "global_vision_queued pkg=$packageName provider=${providers.first().id} masked=${nonGiantFocusableBounds.size}",
      )
      mainHandler.post { onDone(sortItems(output)) }

      val globalVisionTimeoutMs =
        AiRequestController.policy(AiRequestController.Task.GLOBAL_VISION).timeoutMs.toLong()
      val totalWaitMs = globalVisionTimeoutMs * providers.count { it.isRemoteApi }.coerceAtLeast(1)
      mainHandler.post { startProgressTones(activePipeline, totalWaitMs) }

      var lastGlobalFailure: GeminiFailure? = null
      VirtualScreenBatchLabeler.detectGlobalHiddenControls(
        service,
        packageName,
        screenshot,
        nonGiantFocusableBounds,
        onResult = { detections ->
          mainHandler.post {
            stopProgressTones()
            if (detections.isNotEmpty()) {
              var overwritten = 0
              for (det in detections) {
                val removed =
                  output.removeAll { existing ->
                    VirtualScreenUnreachableFilter.isDuplicateOverlayBounds(det.bounds, existing.bounds)
                  }
                if (removed) overwritten++
                val matchedNode =
                  nodes.firstOrNull { n ->
                    val nb = Rect()
                    n.getBoundsInScreen(nb)
                    !nb.isEmpty &&
                      (nb.contains(det.bounds.centerX(), det.bounds.centerY()) ||
                        VirtualScreenUnreachableFilter.isDuplicateOverlayBounds(det.bounds, nb))
                  }
                output.add(
                  VirtualScreenItem(
                    text = det.label,
                    bounds = Rect(det.bounds),
                    source = VirtualItemSource.ICON_AI,
                    targetNode = matchedNode,
                    roleOverride = det.role,
                  )
                )
              }
              DiagnosticLogger.logEvent(
                service,
                "virtual_screen",
                "global_vision_done pkg=$packageName count=${detections.size} overwritten=$overwritten",
              )
              onUpdate?.invoke(sortItems(output))
            } else {
              val failure = lastGlobalFailure
              DiagnosticLogger.logEvent(
                service,
                "virtual_screen",
                "global_vision_empty pkg=$packageName failure=${failure?.kind?.name ?: "NONE"}",
              )
              val closedMsgRes =
                if (activeMode == Mode.HIDDEN_BUTTONS) R.string.hidden_buttons_closed
                else R.string.virtual_screen_closed
              val reasonMsg =
                if (failure != null) {
                  failure.userMessage(service)
                } else {
                  service.getString(
                    if (activeMode == Mode.HIDDEN_BUTTONS) R.string.hidden_buttons_empty
                    else R.string.virtual_screen_empty
                  )
                }
              val pipelineToSpeak = activePipeline
              if (sessionActive && activePackage == packageName) {
                dismiss()
                pipelineToSpeak?.returnFeedback(
                  EVENT_ID_UNTRACKED,
                  uninterruptibleSpeech("$reasonMsg. ${service.getString(closedMsgRes)}"),
                )
              }
            }
            if (!screenshot.isRecycled) screenshot.recycle()
          }
        },
        onFailure = { failure ->
          lastGlobalFailure = failure
        },
      )
      return
    }

    val ocrLabels =
      initialItems
        .filter { it.source == VirtualItemSource.OCR }
        .map { it.text to it.bounds }
    val groupedBounds = LinkedHashMap<String, MutableList<Pair<Rect, AccessibilityNodeInfoCompat>>>()
    val groupedSignatures = LinkedHashMap<String, String>()
    val iconImages = LinkedHashMap<String, Bitmap>()

    for (node in nodes) {
      if (node.packageName?.toString() != packageName) continue
      if (resolveExistingLabel(service, node).isNotEmpty()) continue
      val bounds = Rect()
      node.getBoundsInScreen(bounds)
      if (bounds.width() <= 4 || bounds.height() <= 4) continue
      if (
        bounds.width() > VirtualScreenUnreachableFilter.MAX_AI_ICON_SIDE_PX ||
          bounds.height() > VirtualScreenUnreachableFilter.MAX_AI_ICON_SIDE_PX ||
          bounds.width() * bounds.height() > VirtualScreenUnreachableFilter.MAX_AI_ICON_AREA_PX
      ) continue
      if (hasOcrTextInBounds(bounds, ocrLabels)) continue

      val cropped = cropForIconHash(screenshot, node, bounds) ?: continue
      val nodeSignature =
        IconLabelCache.computeNodeSignature(node, screenshot.width, screenshot.height)
      val cached =
        lookupSharedIconCache(service, packageName, cropped, nodeSignature, checkRefresh = true)
      if (cached != null && !cached.needsRefresh) {
        cropped.recycle()
        continue
      }

      val hash = "${nodeSignature}:${IconLabelCache.computeAverageHash(cropped)}"
      val existingBounds = groupedBounds[hash]
      if (existingBounds != null) {
        existingBounds.add(Rect(bounds) to node)
        cropped.recycle()
        continue
      }
      if (groupedBounds.size >= MAX_AI_ICON_REQUESTS_PER_SCREEN) {
        cropped.recycle()
        continue
      }
      groupedBounds[hash] = mutableListOf(Rect(bounds) to node)
      groupedSignatures[hash] = nodeSignature
      iconImages[hash] = cropped
    }

    val eligibleKeys =
      iconImages.keys.filter { key ->
        IconLabelCache.shouldAttemptRecognition(
          service,
          packageName,
          iconImages[key] ?: return@filter false,
          groupedSignatures[key].orEmpty(),
        )
      }
    var skippedCooldown = 0
    val iterator = iconImages.entries.iterator()
    while (iterator.hasNext()) {
      val entry = iterator.next()
      if (entry.key !in eligibleKeys) {
        skippedCooldown++
        if (!entry.value.isRecycled) entry.value.recycle()
        iterator.remove()
        groupedBounds.remove(entry.key)
        groupedSignatures.remove(entry.key)
      }
    }

    if (iconImages.isEmpty()) {
      if (skippedCooldown > 0) {
        DiagnosticLogger.logEvent(
          service,
          "virtual_screen",
          "ai_skipped_cooldown pkg=$packageName count=$skippedCooldown",
        )
      }
      appendUncoveredHiddenPlaceholders()
      screenshot.recycle()
      mainHandler.post { onDone(sortItems(output)) }
      return
    }

    val labeledBounds =
      buildList {
        for (f in focusables) {
          if (!f.bounds.isEmpty && !f.isGiantMerged) add(f.bounds)
        }
        for (item in initialItems) {
          if (!item.bounds.isEmpty && !VirtualScreenUnreachableFilter.isLikelyDynamicOcrText(item.text)) {
            add(item.bounds)
          }
        }
      }
    val placeholderItems = HashMap<Int, MutableList<VirtualScreenItem>>()
    val candidates =
      iconImages.entries.mapIndexed { idx, (hash, iconImage) ->
        val index = idx + 1
        val entriesForHash = groupedBounds[hash].orEmpty()
        val representativeBounds = entriesForHash.firstOrNull()?.first ?: Rect()
        val placeholders = ArrayList<VirtualScreenItem>(entriesForHash.size)
        for ((bounds, node) in entriesForHash) {
          val item = VirtualScreenItem(unlabeledText, Rect(bounds), VirtualItemSource.ICON_AI, node)
          placeholders.add(item)
          output.add(item)
        }
        placeholderItems[index] = placeholders
        VirtualScreenBatchLabeler.UnlabeledCandidate(
          index = index,
          bounds = representativeBounds,
          hash = hash,
          signature = groupedSignatures[hash].orEmpty(),
          croppedIcon = iconImage,
          nodes = entriesForHash,
        )
      }

    appendUncoveredHiddenPlaceholders()
    DiagnosticLogger.logEvent(
      service,
      "virtual_screen",
      "ai_queued pkg=$packageName candidates=${candidates.size} skippedCooldown=$skippedCooldown",
    )
    mainHandler.post { onDone(sortItems(output)) }

    VirtualScreenBatchLabeler.labelBatch(
      service,
      packageName,
      screenshot,
      labeledBounds,
      candidates,
    ) { labelsByIndex ->
      mainHandler.post {
        var updatedAny = false
        for (c in candidates) {
          val label = labelsByIndex[c.index]
          if (label != null) {
            IconLabelCache.put(service, packageName, c.croppedIcon, label, c.signature)
            IconLabelCache.put(service, packageName, c.croppedIcon, label, "")
            val placeholders = placeholderItems[c.index].orEmpty()
            output.removeAll(placeholders.toSet())
            for ((bounds, node) in c.nodes) {
              output.add(VirtualScreenItem(label, Rect(bounds), VirtualItemSource.ICON_AI, node))
            }
            updatedAny = true
          }
          if (!c.croppedIcon.isRecycled) c.croppedIcon.recycle()
        }
        if (updatedAny) {
          onUpdate?.invoke(sortItems(output))
        }
        if (!screenshot.isRecycled) screenshot.recycle()
      }
    }
  }

  /** Ensures OCR and cached labels recognized by Virtual Screen are displayed in Vietnamese. */
  private fun translateRecognizedItemsIfNeeded(
    service: TalkBackService,
    pkg: String,
    screenKey: String,
    screenW: Int,
    screenH: Int,
    items: List<VirtualScreenItem>,
    liveReachable: List<VirtualScreenItem>,
  ) {
    val indices =
      items.indices
        .filter { idx ->
          val item = items[idx]
          item.source != VirtualItemSource.ACCESSIBILITY_NODE &&
            item.source != VirtualItemSource.ICON_AI &&
            !VirtualScreenUnreachableFilter.isLikelyDynamicOcrText(item.text) &&
            !LabelTranslator.isVietnameseReady(item.text)
        }
        .take(MAX_TRANSLATE_OCR_PER_SCREEN)
    if (indices.isEmpty()) return

    val mutable = items.toMutableList()
    val pending = AtomicInteger(indices.size)
    for (idx in indices) {
      val original = mutable[idx]
      LabelTranslator.translateToVietnameseIfNeeded(
        service,
        original.text,
        original.source != VirtualItemSource.OCR,
      ) { translated ->
        val clean = translated.trim().ifEmpty { original.text }
        if (clean != original.text) {
          mutable[idx] = original.copy(text = clean)
        }
        if (pending.decrementAndGet() == 0 &&
          sessionActive &&
          activePackage == pkg &&
          activeScreenKey == screenKey
        ) {
          saveScreenMemory(service, pkg, screenKey, screenW, screenH, mutable)
          val unified = mergeUnifiedItems(liveReachable, mutable, lastImeTop)
          lastItems = unified
          if (isActive()) {
            overlay?.update(unified)
          }
        }
      }
    }
  }

  private data class FocusableEntry(
    val node: AccessibilityNodeInfoCompat,
    val bounds: Rect,
    val className: String,
    val label: String,
  )

  private data class AccessibilityAnalysis(
    val focusables: List<FocusableEntry>,
    val suspectedNodes: List<AccessibilityNodeInfoCompat>,
    val visitedCount: Int,
  )

  private data class FilterStats(
    var droppedSmall: Int = 0,
    var droppedLarge: Int = 0,
    var droppedCovered: Int = 0,
    var droppedOffscreen: Int = 0,
    var droppedClass: Int = 0,
    val samples: MutableList<String> = ArrayList(),
  )

  private fun collectAccessibilityAnalysis(
    service: TalkBackService,
    rootNode: AccessibilityNodeInfoCompat,
    screenWidth: Int = 0,
    screenHeight: Int = 0,
  ): AccessibilityAnalysis {
    val focusables = ArrayList<FocusableEntry>()
    val suspected = ArrayList<AccessibilityNodeInfoCompat>()
    val speakingCache = HashMap<AccessibilityNodeInfoCompat, Boolean>()
    val queue = ArrayDeque<AccessibilityNodeInfoCompat>()
    queue.add(rootNode)
    val screenRect =
      if (screenWidth > 0 && screenHeight > 0) Rect(0, 0, screenWidth, screenHeight) else null
    var visited = 0
    while (queue.isNotEmpty() && visited < MAX_TREE_NODES) {
      val node = queue.removeFirst()
      visited++
      if (!node.isVisibleToUser) continue
      val bounds = Rect()
      node.getBoundsInScreen(bounds)
      val onScreen = screenRect == null || (!bounds.isEmpty && Rect.intersects(bounds, screenRect))
      val canFocus = AccessibilityNodeInfoUtils.shouldFocusNode(node, speakingCache)
      if (canFocus) {
        if (!bounds.isEmpty && onScreen) {
          focusables.add(
            FocusableEntry(
              node = node,
              bounds = bounds,
              className = node.className?.toString().orEmpty(),
              label = resolveExistingLabel(service, node),
            )
          )
        }
      } else if (suspected.size < MAX_CANDIDATE_NODES && !bounds.isEmpty && onScreen) {
        val actionable =
          node.isClickable || node.isLongClickable || node.isCheckable || node.isEditable
        if (actionable || VirtualScreenUnreachableFilter.isSuspectedInteractiveClass(node.className)) {
          suspected.add(node)
        }
      }
      for (i in 0 until node.childCount) {
        node.getChild(i)?.let(queue::addLast)
      }
    }
    return AccessibilityAnalysis(focusables, suspected, visited)
  }

  /**
   * Surfaces already-focusable nodes on the unified Virtual Screen plane using their existing
   * labels (custom/session/node text) without re-running OCR or AI on them.
   */
  private fun buildReachableItems(
    tree: AccessibilityAnalysis,
    screenWidth: Int,
    screenHeight: Int,
  ): List<VirtualScreenItem> {
    val screenArea = screenWidth.toLong() * screenHeight.toLong()
    val result = ArrayList<VirtualScreenItem>()
    for (entry in tree.focusables) {
      if (entry.label.isEmpty()) continue
      val area = entry.bounds.width().toLong() * entry.bounds.height().toLong()
      // Skip giant container wrappers so they don't cover individual sub-items on the overlay.
      if (screenArea > 0L && area >= screenArea * 0.45f) continue
      result.add(
        VirtualScreenItem(
          text = entry.label,
          bounds = Rect(entry.bounds),
          source = VirtualItemSource.ACCESSIBILITY_NODE,
          targetNode = entry.node,
        )
      )
    }
    return result
  }

  /** Reads existing label from TalkBack/custom labels and in-memory caption memory. */
  private fun resolveExistingLabel(
    service: TalkBackService,
    node: AccessibilityNodeInfoCompat,
  ): String {
    val nodeText =
      TalkBackLabelManager.getNodeText(node, service.labelManager)?.toString()?.trim().orEmpty()
    if (nodeText.isNotEmpty()) return nodeText
    return CaptionLabelMemory.recall(node)?.trim().orEmpty()
  }

  private fun mergeUnifiedItems(
    reachableItems: List<VirtualScreenItem>,
    recognizedItems: List<VirtualScreenItem>,
    imeTop: Int,
  ): List<VirtualScreenItem> {
    val combined = ArrayList<VirtualScreenItem>(reachableItems.size + recognizedItems.size)
    combined.addAll(reachableItems)
    combined.addAll(recognizedItems)
    val filtered = if (imeTop > 0) combined.filter { it.bounds.centerY() < imeTop } else combined
    return sortItems(filtered)
  }

  private fun saveScreenMemory(
    service: TalkBackService,
    pkg: String,
    screenKey: String,
    screenW: Int,
    screenH: Int,
    items: List<VirtualScreenItem>,
  ) {
    VirtualScreenCache.put(service, pkg, screenKey, screenW, screenH, items)
  }

  private fun sortItems(items: List<VirtualScreenItem>): List<VirtualScreenItem> =
    items.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))

  private fun filterUnreachableCandidates(
    suspectedNodes: List<AccessibilityNodeInfoCompat>,
    focusables: List<VirtualScreenUnreachableFilter.FocusableBox>,
    screenWidth: Int,
    screenHeight: Int = 0,
    stats: FilterStats? = null,
  ): List<AccessibilityNodeInfoCompat> {
    val result = ArrayList<AccessibilityNodeInfoCompat>()
    val screenRect =
      if (screenWidth > 0 && screenHeight > 0) Rect(0, 0, screenWidth, screenHeight) else null
    for (node in suspectedNodes) {
      if (!node.isVisibleToUser) continue
      val bounds = Rect()
      node.getBoundsInScreen(bounds)
      if (screenRect != null && !Rect.intersects(bounds, screenRect)) {
        stats?.let { it.droppedOffscreen++ }
        continue
      }
      val actionable =
        node.isClickable || node.isLongClickable || node.isCheckable || node.isEditable
      val kept =
        VirtualScreenUnreachableFilter.isSuspectedUnreachableCandidate(
          isVisibleToUser = true,
          isFocusableByTalkBack = false,
          isActionable = actionable,
          className = node.className,
          bounds = bounds,
          focusables = focusables,
          screenWidth = screenWidth,
        )
      if (kept) {
        result.add(node)
        if (stats != null && stats.samples.size < 10) {
          val shortCls = node.className?.toString()?.substringAfterLast('.') ?: "?"
          stats.samples.add("KEEP:$shortCls:${bounds.width()}x${bounds.height()}:act=$actionable")
        }
      } else if (stats != null) {
        val w = bounds.width()
        val h = bounds.height()
        val reason =
          when {
            !actionable && !VirtualScreenUnreachableFilter.isSuspectedInteractiveClass(node.className) -> {
              stats.droppedClass++
              "class"
            }
            w < VirtualScreenUnreachableFilter.MIN_UNREACHABLE_NODE_PX ||
              h < VirtualScreenUnreachableFilter.MIN_UNREACHABLE_NODE_PX -> {
              stats.droppedSmall++
              "small"
            }
            VirtualScreenUnreachableFilter.isCoveredBySingleFocusableNode(bounds, focusables) -> {
              stats.droppedCovered++
              "covered"
            }
            else -> {
              stats.droppedLarge++
              "large"
            }
          }
        if (stats.samples.size < 10) {
          val shortCls = node.className?.toString()?.substringAfterLast('.') ?: "?"
          stats.samples.add("DROP($reason):$shortCls:${w}x$h:act=$actionable")
        }
      }
    }
    return result
  }

  /**
   * Checks the scoped Virtual Screen cache key first, then falls back to ImageCaptioner's shared
   * package+imageHash key so auto-labels are reused without duplicate AI calls.
   */
  private fun lookupSharedIconCache(
    service: TalkBackService,
    packageName: String,
    bitmap: Bitmap,
    nodeSignature: String,
    checkRefresh: Boolean,
  ): IconLabelCache.LookupResult? {
    val scoped =
      IconLabelCache.lookupEntry(
        service, packageName, bitmap, checkRefresh = checkRefresh, nodeSignature = nodeSignature)
    if (scoped != null && !scoped.needsRefresh) return scoped
    val shared =
      IconLabelCache.lookupEntry(
        service, packageName, bitmap, checkRefresh = checkRefresh, nodeSignature = "")
    return shared ?: scoped
  }

  private fun cropForIconHash(
    screenshot: Bitmap,
    node: AccessibilityNodeInfoCompat,
    nodeBounds: Rect,
  ): Bitmap? {
    val cropped = safeCrop(screenshot, nodeBounds) ?: return null
    val badge = ImageCaptionUtils.findBadge(node) ?: return cropped
    if (nodeBounds.isEmpty || badge.boundsInScreen.isEmpty) return cropped
    val masked = cropped.copy(Bitmap.Config.ARGB_8888, true) ?: return cropped
    val scaleX = cropped.width / nodeBounds.width().toFloat()
    val scaleY = cropped.height / nodeBounds.height().toFloat()
    val pad = 4
    val area =
      Rect(
        ((badge.boundsInScreen.left - nodeBounds.left) * scaleX).roundToInt() - pad,
        ((badge.boundsInScreen.top - nodeBounds.top) * scaleY).roundToInt() - pad,
        ((badge.boundsInScreen.right - nodeBounds.left) * scaleX).roundToInt() + pad,
        ((badge.boundsInScreen.bottom - nodeBounds.top) * scaleY).roundToInt() + pad,
      )
    if (!area.intersect(0, 0, masked.width, masked.height)) {
      masked.recycle()
      return cropped
    }
    val paint = Paint().apply { color = Color.GRAY }
    Canvas(masked).drawRect(area, paint)
    cropped.recycle()
    return masked
  }

  private fun hasOcrTextInBounds(
    nodeBounds: Rect,
    ocrLabels: List<Pair<String, Rect>>,
  ): Boolean =
    ocrLabels.any { (text, textBounds) ->
      !VirtualScreenUnreachableFilter.isLikelyDynamicOcrText(text) &&
        nodeBounds.contains(textBounds.centerX(), textBounds.centerY())
    }

  private fun findShortOcrLabel(
    nodeBounds: Rect,
    ocrLabels: List<Pair<String, Rect>>,
  ): String? =
    ocrLabels
      .asSequence()
      .filter { (_, textBounds) ->
        nodeBounds.contains(textBounds.centerX(), textBounds.centerY())
      }
      .mapNotNull { (text, _) -> IconLabelCache.normalizeLabel(text) }
      .firstOrNull()

  private fun collectInteractiveNodes(
    node: AccessibilityNodeInfoCompat,
    out: MutableList<AccessibilityNodeInfoCompat>,
  ) {
    if (out.size >= MAX_CANDIDATE_NODES) return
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

  private fun screenDimensions(service: TalkBackService): Pair<Int, Int> {
    val metrics = service.resources.displayMetrics
    return metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
  }

  @JvmStatic
  fun closeAndSpeak(service: TalkBackService, pipeline: Pipeline.FeedbackReturner): Boolean {
    if (!isActive() && !sessionActive) return false
    val mode = activeMode
    dismiss()
    val msgRes =
      if (mode == Mode.HIDDEN_BUTTONS) R.string.hidden_buttons_closed
      else R.string.virtual_screen_closed
    DiagnosticLogger.logEvent(service, "virtual_screen", "closed_by_back mode=${mode.name}")
    pipeline.returnFeedback(
      EVENT_ID_UNTRACKED,
      uninterruptibleSpeech(service.getString(msgRes)),
    )
    return true
  }

  private fun uninterruptibleSpeech(text: CharSequence) =
    Feedback.speech(
      text,
      SpeakOptions.create()
        .setQueueMode(QUEUE_MODE_UNINTERRUPTIBLE_BY_NEW_SPEECH)
        .setFlags(FeedbackItem.FLAG_FORCE_FEEDBACK_ALL or FeedbackItem.FLAG_NO_HISTORY),
    )

  private fun showOverlay(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    items: List<VirtualScreenItem>,
    imeTop: Int = -1,
  ) {
    overlay?.dismiss()
    val displayMode =
      if (activeMode == Mode.HIDDEN_BUTTONS && VirtualScreenSettings.isHiddenButtonsListMode(service)) {
        VirtualScreenOverlay.DisplayMode.LIST
      } else {
        VirtualScreenOverlay.DisplayMode.OVERLAY
      }
    val created =
      VirtualScreenOverlay(
        context = service,
        onItemClick = { item ->
          dismiss()
          mainHandler.postDelayed({ activateItem(service, item) }, CLICK_DELAY_MS)
        },
        onScroll = { forward ->
          val modeToKeep = activeMode
          val skipAutoRescan = isTopProviderRemoteApi(service)
          if (skipAutoRescan) {
            closeAndSpeak(service, pipeline)
            mainHandler.postDelayed({ scrollUnderlying(service, forward) }, CLICK_DELAY_MS)
          } else {
            dismiss()
            mainHandler.postDelayed(
              {
                scrollUnderlying(service, forward)
                val delay =
                  if (modeToKeep == Mode.HIDDEN_BUTTONS) HIDDEN_BUTTONS_RESCAN_DELAY_MS
                  else RESCAN_DELAY_MS
                mainHandler.postDelayed(
                  { open(service, pipeline, forceRescan = false, mode = modeToKeep) },
                  delay,
                )
              },
              CLICK_DELAY_MS,
            )
          }
        },
        onSwitchToOverlay =
          if (displayMode == VirtualScreenOverlay.DisplayMode.LIST) {
            { toggleHiddenButtonsDisplayMode(service, pipeline) }
          } else {
            null
          },
        onClose = { closeAndSpeak(service, pipeline) },
      )
    overlay = created
    created.show(items, imeTop, displayMode)
  }

  /**
   * Tries standard ACTION_CLICK on a linked AccessibilityNodeInfo first; if the node is missing,
   * stale, or rejects ACTION_CLICK, automatically falls back to direct coordinate tap.
   */
  private fun activateItem(service: AccessibilityService, item: VirtualScreenItem) {
    val node = item.targetNode
    if (node != null) {
      val clicked =
        runCatching {
          node.refresh() && node.performAction(AccessibilityNodeInfoCompat.ACTION_CLICK)
        }.getOrDefault(false)
      if (clicked) return
    }
    clickAt(service, item.bounds)
  }

  /**
   * Returns the top Y coordinate of the highest bottom system bar or IME window so the overlay
   * never covers the keyboard or Back / Home / Overview navigation buttons.
   */
  private fun findImeTop(service: TalkBackService): Int {
    val windows = runCatching { service.windows }.getOrNull() ?: return -1
    val (_, screenH) = screenDimensions(service)
    var minTop = -1
    for (window in windows) {
      val bounds = Rect()
      window.getBoundsInScreen(bounds)
      if (bounds.isEmpty || bounds.top <= 0) continue
      val isIme =
        window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD
      val isBottomNavBar =
        window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM &&
          bounds.top >= (screenH * 0.7f).toInt() &&
          bounds.bottom >= screenH - 8
      if (isIme || isBottomNavBar) {
        minTop = if (minTop < 0) bounds.top else minOf(minTop, bounds.top)
      }
    }
    return minTop
  }

  @JvmStatic
  fun onWindowsChanged(service: TalkBackService, pipeline: Pipeline.FeedbackReturner) {
    if (!isActive() || isScanning) return
    val imeTop = findImeTop(service)
    if (imeTop != lastImeTop) {
      val modeToKeep = activeMode
      lastImeTop = imeTop
      dismiss()
      mainHandler.postDelayed(
        { open(service, pipeline, forceRescan = false, mode = modeToKeep) },
        250L,
      )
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
    scheduledRescan = null
    if (isTopProviderRemoteApi(service)) {
      closeAndSpeak(service, pipeline)
      return
    }
    val modeToKeep = activeMode
    val delayMs =
      if (modeToKeep == Mode.HIDDEN_BUTTONS) HIDDEN_BUTTONS_RESCAN_DELAY_MS else RESCAN_DELAY_MS
    val task = Runnable {
      if (isActive() && !isScanning) {
        dismiss()
        open(service, pipeline, forceRescan = false, mode = modeToKeep)
      }
    }
    scheduledRescan = task
    mainHandler.postDelayed(task, delayMs)
  }

  private fun filterItemsForHiddenButtons(
    items: List<VirtualScreenItem>,
    suspectedNodes: List<AccessibilityNodeInfoCompat>,
  ): List<VirtualScreenItem> {
    val suspectedBounds =
      suspectedNodes.mapNotNull { n ->
        Rect().also { n.getBoundsInScreen(it) }.takeIf { !it.isEmpty }
      }
    if (suspectedBounds.isEmpty()) return emptyList()
    return items.filter { item ->
      suspectedBounds.any { it.contains(item.bounds.centerX(), item.bounds.centerY()) }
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
      mainHandler.postDelayed({ open(service, pipeline) }, AUTO_OPEN_DELAY_MS)
    }
  }

  @JvmStatic
  fun dismiss() {
    sessionActive = false
    stopProgressTones()
    activePipeline = null
    scheduledRescan?.let(mainHandler::removeCallbacks)
    scheduledRescan = null
    overlay?.dismiss()
    overlay = null
  }
}
