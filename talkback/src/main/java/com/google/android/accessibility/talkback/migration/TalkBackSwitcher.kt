package com.google.android.accessibility.talkback.migration

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.TalkBackService
import com.google.android.accessibility.talkback.actor.SystemActionPerformer
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import com.google.android.accessibility.utils.output.FeedbackItem
import com.google.android.accessibility.utils.output.SpeechController
import com.google.android.accessibility.utils.output.SpeechController.SpeakOptions
import com.google.android.libraries.accessibility.utils.log.LogUtils

/**
 * Switches from VieTalk to system TalkBack with a safe fallback cascade:
 * 1) Direct swap in ENABLED_ACCESSIBILITY_SERVICES when WRITE_SECURE_SETTINGS is granted (ADB).
 * 2) Automated UI cascade: Accessibility Button Chooser (API 30+) -> Accessibility Settings
 *    (Pixel, Samsung, Xiaomi, Oppo, Vivo, Realme) -> toggle -> Allow dialog.
 * 3) Manual fallback: keeps VieTalk enabled if TalkBack could not be turned on automatically.
 */
object TalkBackSwitcher {
  private const val TAG = "TalkBackSwitcher"
  private const val DIRECT_DISABLE_DELAY_MS = 300L
  private const val WATCH_INTERVAL_MS = 350L
  private const val CHOOSER_FIND_TIMEOUT_MS = 2_200L
  private const val CHOOSER_ENABLE_TIMEOUT_MS = 2_500L
  private const val TOTAL_TIMEOUT_MS = 18_000L
  private const val CLICK_COOLDOWN_MS = 700L
  private const val MAX_SCROLLS_PER_STAGE = 4

  private enum class Stage {
    IDLE,
    DIRECT,
    CHOOSER_FIND,
    CHOOSER_WAIT_ENABLE,
    SETTINGS,
  }

  private val handler = Handler(Looper.getMainLooper())
  private var stage = Stage.IDLE
  private var targetComponent: String? = null
  private var activeService: TalkBackService? = null
  private var activePipeline: Pipeline.FeedbackReturner? = null
  private var observer: ContentObserver? = null
  private var startTimeMs = 0L
  private var stageStartMs = 0L
  private var lastClickMs = 0L
  private var scrollCount = 0
  private var settingsOpened = false
  private var switchClicked = false
  private val clickedLabels = mutableSetOf<String>()

  private val tickRunnable =
    object : Runnable {
      override fun run() {
        val service = activeService ?: return
        val target = targetComponent ?: return
        if (stage == Stage.IDLE) return

        if (TalkBackNodeFinder.isServiceEnabled(service, target)) {
          finishAndDisableSelf(service)
          return
        }
        val now = System.currentTimeMillis()
        if (now - startTimeMs >= TOTAL_TIMEOUT_MS) {
          fallbackToManual(service)
          return
        }
        when (stage) {
          Stage.DIRECT -> if (now - stageStartMs >= 1_500L) finishAndDisableSelf(service)
          Stage.CHOOSER_FIND -> {
            if (tryClickChooserRow(service)) {
              stage = Stage.CHOOSER_WAIT_ENABLE
              stageStartMs = now
            } else if (now - stageStartMs >= CHOOSER_FIND_TIMEOUT_MS) {
              enterSettingsStage(service)
            }
          }
          Stage.CHOOSER_WAIT_ENABLE -> {
            if (now - stageStartMs >= CHOOSER_ENABLE_TIMEOUT_MS) enterSettingsStage(service)
          }
          Stage.SETTINGS -> runSettingsStep(service)
          Stage.IDLE -> {}
        }
        if (stage != Stage.IDLE) handler.postDelayed(this, WATCH_INTERVAL_MS)
      }
    }

  @JvmStatic
  fun start(service: TalkBackService, pipeline: Pipeline.FeedbackReturner) {
    cancel()
    val target = TalkBackNodeFinder.findSystemTalkBack(service)
    if (target == null) {
      speak(pipeline, service.getString(R.string.switch_to_talkback_not_found))
      return
    }
    if (TalkBackNodeFinder.isServiceEnabled(service, target)) {
      speak(pipeline, service.getString(R.string.switch_to_talkback_done))
      handler.postDelayed({ service.disableSelf() }, DIRECT_DISABLE_DELAY_MS)
      return
    }

    activeService = service
    activePipeline = pipeline
    targetComponent = target
    startTimeMs = System.currentTimeMillis()
    stageStartMs = startTimeMs
    lastClickMs = 0L
    scrollCount = 0
    settingsOpened = false
    switchClicked = false
    clickedLabels.clear()
    registerEnabledObserver(service, target)

    if (tryDirectSwitch(service, target)) {
      stage = Stage.DIRECT
      speak(pipeline, service.getString(R.string.switch_to_talkback_switching))
      handler.postDelayed({ if (stage == Stage.DIRECT) finishAndDisableSelf(service) }, DIRECT_DISABLE_DELAY_MS)
      return
    }

    speak(pipeline, service.getString(R.string.switch_to_talkback_switching))
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
      service.performGlobalAction(SystemActionPerformer.GLOBAL_ACTION_ACCESSIBILITY_BUTTON_CHOOSER)
    ) {
      stage = Stage.CHOOSER_FIND
      stageStartMs = System.currentTimeMillis()
    } else {
      enterSettingsStage(service)
    }
    handler.postDelayed(tickRunnable, WATCH_INTERVAL_MS)
  }

  @JvmStatic
  fun onAccessibilityEvent(service: TalkBackService, event: AccessibilityEvent?) {
    if (stage == Stage.IDLE || event == null) return
    val target = targetComponent ?: return
    if (TalkBackNodeFinder.isServiceEnabled(service, target)) {
      finishAndDisableSelf(service)
      return
    }
    val type = event.eventType
    if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
      type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
    ) {
      handler.removeCallbacks(tickRunnable)
      handler.postDelayed(tickRunnable, 120L)
    }
  }

  @JvmStatic
  fun cancel() {
    handler.removeCallbacks(tickRunnable)
    val service = activeService
    observer?.let {
      try {
        service?.contentResolver?.unregisterContentObserver(it)
      } catch (_: RuntimeException) {}
    }
    observer = null
    stage = Stage.IDLE
    targetComponent = null
    activeService = null
    activePipeline = null
    clickedLabels.clear()
  }

  private fun tryDirectSwitch(service: TalkBackService, target: String): Boolean {
    if (service.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) !=
      PackageManager.PERMISSION_GRANTED
    ) {
      return false
    }
    return try {
      val resolver = service.contentResolver
      val current = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
      val myComponent = AppIdMove.serviceName(service.packageName)
      val updated =
        ComponentLists.replace(current, myComponent, target)
          ?: if (current.isNullOrEmpty()) target else "$current:$target"
      Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated)
    } catch (e: RuntimeException) {
      LogUtils.w(TAG, "Direct switch failed, falling back to UI: %s", e)
      false
    }
  }

  private fun enterSettingsStage(service: TalkBackService) {
    stage = Stage.SETTINGS
    stageStartMs = System.currentTimeMillis()
    scrollCount = 0
    if (!settingsOpened) openAccessibilitySettings(service)
  }

  private fun openAccessibilitySettings(service: TalkBackService) {
    try {
      service.startActivity(
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      )
      settingsOpened = true
    } catch (e: RuntimeException) {
      LogUtils.e(TAG, "Cannot open accessibility settings: %s", e)
    }
  }

  private fun finishAndDisableSelf(service: TalkBackService) {
    val pipeline = activePipeline
    cancel()
    if (pipeline != null) speak(pipeline, service.getString(R.string.switch_to_talkback_done))
    service.disableSelf()
  }

  private fun fallbackToManual(service: TalkBackService) {
    val pipeline = activePipeline
    val opened = settingsOpened
    cancel()
    if (!opened) openAccessibilitySettings(service)
    if (pipeline != null) speak(pipeline, service.getString(R.string.switch_to_talkback_manual))
  }

  private fun registerEnabledObserver(service: TalkBackService, target: String) {
    val obs =
      object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
          if (stage != Stage.IDLE && TalkBackNodeFinder.isServiceEnabled(service, target)) {
            finishAndDisableSelf(service)
          }
        }
      }
    observer = obs
    try {
      service.contentResolver.registerContentObserver(
        Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
        false,
        obs,
      )
    } catch (_: RuntimeException) {}
  }

  private fun tryClickChooserRow(service: TalkBackService): Boolean {
    if (!canClickNow()) return false
    for (root in TalkBackNodeFinder.externalRoots(service)) {
      val node = TalkBackNodeFinder.findTalkBackRow(root)
      if (node != null && TalkBackNodeFinder.clickSelfOrParent(node)) {
        lastClickMs = System.currentTimeMillis()
        return true
      }
    }
    return false
  }

  private fun runSettingsStep(service: TalkBackService) {
    if (!canClickNow()) return
    val roots = TalkBackNodeFinder.externalRoots(service)
    if (roots.isEmpty()) return

    // 1. Confirmation dialog ("Allow TalkBack...").
    for (root in roots) {
      if (TalkBackNodeFinder.containsText(root, "talkback")) {
        val confirm = TalkBackNodeFinder.findPositiveDialogButton(root)
        if (confirm != null && TalkBackNodeFinder.clickSelfOrParent(confirm)) {
          lastClickMs = System.currentTimeMillis()
          return
        }
      }
    }
    // 2. TalkBack detail page toggle switch.
    if (!switchClicked) {
      for (root in roots) {
        val toggle = TalkBackNodeFinder.findTalkBackToggle(root)
        if (toggle != null && TalkBackNodeFinder.clickSelfOrParent(toggle)) {
          switchClicked = true
          lastClickMs = System.currentTimeMillis()
          return
        }
      }
    }
    // 3. Accessibility list: click TalkBack row.
    for (root in roots) {
      val row = TalkBackNodeFinder.findTalkBackRow(root)
      val key = "row:${TalkBackNodeFinder.nodeLabel(row)}"
      if (row != null && !clickedLabels.contains(key) && TalkBackNodeFinder.clickSelfOrParent(row)) {
        clickedLabels.add(key)
        scrollCount = 0
        lastClickMs = System.currentTimeMillis()
        return
      }
    }
    // 4. OEM sub-menu ("Downloaded apps", "Installed services", ...).
    for (root in roots) {
      val category = TalkBackNodeFinder.findCategoryRow(root)
      val key = "cat:${TalkBackNodeFinder.nodeLabel(category)}"
      if (category != null && !clickedLabels.contains(key) && TalkBackNodeFinder.clickSelfOrParent(category)) {
        clickedLabels.add(key)
        scrollCount = 0
        lastClickMs = System.currentTimeMillis()
        return
      }
    }
    // 5. Scroll forward to reveal TalkBack or its category.
    if (scrollCount < MAX_SCROLLS_PER_STAGE) {
      for (root in roots) {
        val scrollable = TalkBackNodeFinder.findLargestScrollable(root)
        if (scrollable != null && scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
          scrollCount++
          lastClickMs = System.currentTimeMillis()
          return
        }
      }
    }
  }

  private fun canClickNow(): Boolean = System.currentTimeMillis() - lastClickMs >= CLICK_COOLDOWN_MS

  private fun speak(pipeline: Pipeline.FeedbackReturner, text: String) {
    val options =
      SpeakOptions.create()
        .setQueueMode(SpeechController.QUEUE_MODE_INTERRUPT)
        .setFlags(FeedbackItem.FLAG_FORCE_FEEDBACK_ALL)
    pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.speech(text, options))
  }
}
