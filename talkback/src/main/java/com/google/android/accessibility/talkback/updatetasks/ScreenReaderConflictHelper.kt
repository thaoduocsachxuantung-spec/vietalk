package com.google.android.accessibility.talkback.updatetasks

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.style.LocaleSpan
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.TalkBackService
import com.google.android.accessibility.talkback.actor.SystemActionPerformer
import com.google.android.accessibility.talkback.migration.AppIdMove
import com.google.android.accessibility.talkback.migration.ComponentLists
import com.google.android.accessibility.talkback.updatetasks.ConflictReaderFinder.OtherReader
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import com.google.android.libraries.accessibility.utils.log.LogUtils
import java.util.Locale

/**
 * Executes turn-off actions for the startup screen-reader conflict dialog:
 * - VieTalk: always instant via [AccessibilityService.disableSelf].
 * - Other reader: direct removal with WRITE_SECURE_SETTINGS, or multi-device UI cascade
 *   (Accessibility Button Chooser -> Accessibility Settings -> checked toggle -> Stop/Turn off).
 */
object ScreenReaderConflictHelper {
  private const val TAG = "ScreenReaderConflict"
  private const val WATCH_INTERVAL_MS = 350L
  private const val CHOOSER_FIND_TIMEOUT_MS = 2_200L
  private const val CHOOSER_DISABLE_TIMEOUT_MS = 2_500L
  private const val TOTAL_TIMEOUT_MS = 18_000L
  private const val CLICK_COOLDOWN_MS = 700L
  private const val MAX_SCROLLS_PER_STAGE = 4

  private enum class Stage {
    IDLE,
    CHOOSER_FIND,
    CHOOSER_WAIT_DISABLE,
    SETTINGS,
  }

  private val handler = Handler(Looper.getMainLooper())
  private var stage = Stage.IDLE
  private var activeService: TalkBackService? = null
  private var activePipeline: Pipeline.FeedbackReturner? = null
  private var observer: ContentObserver? = null
  private val pendingTargets = ArrayDeque<OtherReader>()
  private var currentTarget: OtherReader? = null
  private var originalNames = ""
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
        val target = currentTarget ?: return
        if (stage == Stage.IDLE) return

        if (!ConflictReaderFinder.isServiceEnabled(service, target)) {
          advanceOrFinish(service)
          return
        }
        val now = System.currentTimeMillis()
        if (now - startTimeMs >= TOTAL_TIMEOUT_MS) {
          fallbackToManual(service, target)
          return
        }
        when (stage) {
          Stage.CHOOSER_FIND -> {
            if (tryClickChooserRow(service, target)) {
              stage = Stage.CHOOSER_WAIT_DISABLE
              stageStartMs = now
            } else if (now - stageStartMs >= CHOOSER_FIND_TIMEOUT_MS) {
              enterSettingsStage(service)
            }
          }
          Stage.CHOOSER_WAIT_DISABLE -> {
            if (now - stageStartMs >= CHOOSER_DISABLE_TIMEOUT_MS) enterSettingsStage(service)
          }
          Stage.SETTINGS -> runSettingsStep(service, target)
          Stage.IDLE -> {}
        }
        if (stage != Stage.IDLE) handler.postDelayed(this, WATCH_INTERVAL_MS)
      }
    }

  @JvmStatic
  fun turnOffVieTalk(context: Context) {
    cancel()
    if (ConflictReaderFinder.hasWriteSecureSettings(context)) {
      runCatching {
        val cr = context.contentResolver
        val enabled = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        val own = AppIdMove.serviceName(context.packageName)
        ComponentLists.remove(enabled, own)?.let { updated ->
          Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated)
        }
      }
    }
    (context as? AccessibilityService)?.disableSelf()
  }

  @JvmStatic
  fun turnOffOtherReaders(
    context: Context,
    others: List<OtherReader>,
    pipeline: Pipeline.FeedbackReturner?,
  ) {
    if (others.isEmpty()) return
    cancel()
    val names = ConflictReaderFinder.formatOtherNames(context, others)

    if (ConflictReaderFinder.hasWriteSecureSettings(context) && removeDirectly(context, others)) {
      speak(context, pipeline, context.getString(R.string.conflict_disable_done, names))
      return
    }

    val service = context as? TalkBackService
    if (service == null) {
      openAccessibilitySettings(context)
      speak(context, pipeline, context.getString(R.string.conflict_disable_manual_fallback, names))
      return
    }

    activeService = service
    activePipeline = pipeline
    originalNames = names
    pendingTargets.clear()
    pendingTargets.addAll(others)
    currentTarget = pendingTargets.removeFirstOrNull() ?: return
    startTimeMs = System.currentTimeMillis()
    lastClickMs = 0L
    resetPerTargetState()
    registerObserver(service)

    val useChooser =
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        ConflictReaderFinder.hasShortcutAssigned(service, others)
    if (useChooser) {
      val opened =
        runCatching {
            service.performGlobalAction(SystemActionPerformer.GLOBAL_ACTION_ACCESSIBILITY_BUTTON_CHOOSER)
          }
          .getOrDefault(false)
      if (opened) {
        stage = Stage.CHOOSER_FIND
        stageStartMs = System.currentTimeMillis()
        speak(service, pipeline, context.getString(R.string.conflict_disable_starting, names))
        handler.postDelayed(tickRunnable, WATCH_INTERVAL_MS)
        return
      }
    }
    speak(service, pipeline, context.getString(R.string.conflict_disable_starting, names))
    enterSettingsStage(service)
    handler.postDelayed(tickRunnable, WATCH_INTERVAL_MS)
  }

  @JvmStatic
  fun onAccessibilityEvent(service: TalkBackService, event: AccessibilityEvent) {
    if (stage == Stage.IDLE || activeService !== service) return
    val type = event.eventType
    if (
      type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
        type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
        type != AccessibilityEvent.TYPE_WINDOWS_CHANGED
    ) {
      return
    }
    handler.post {
      val target = currentTarget ?: return@post
      if (stage == Stage.IDLE) return@post
      if (!ConflictReaderFinder.isServiceEnabled(service, target)) {
        advanceOrFinish(service)
        return@post
      }
      when (stage) {
        Stage.CHOOSER_FIND ->
          if (tryClickChooserRow(service, target)) {
            stage = Stage.CHOOSER_WAIT_DISABLE
            stageStartMs = System.currentTimeMillis()
          }
        Stage.SETTINGS -> runSettingsStep(service, target)
        else -> {}
      }
    }
  }

  @JvmStatic
  fun cancel() {
    handler.removeCallbacks(tickRunnable)
    val service = activeService
    observer?.let { obs -> runCatching { service?.contentResolver?.unregisterContentObserver(obs) } }
    observer = null
    activeService = null
    activePipeline = null
    pendingTargets.clear()
    currentTarget = null
    stage = Stage.IDLE
    resetPerTargetState()
  }

  private fun resetPerTargetState() {
    settingsOpened = false
    switchClicked = false
    scrollCount = 0
    clickedLabels.clear()
  }

  private fun advanceOrFinish(service: TalkBackService) {
    while (
      pendingTargets.isNotEmpty() &&
        !ConflictReaderFinder.isServiceEnabled(service, pendingTargets.first())
    ) {
      pendingTargets.removeFirst()
    }
    if (pendingTargets.isNotEmpty()) {
      currentTarget = pendingTargets.removeFirst()
      resetPerTargetState()
      stage = Stage.SETTINGS
      stageStartMs = System.currentTimeMillis()
      enterSettingsStage(service)
      return
    }
    val pipeline = activePipeline
    val names = originalNames
    cancel()
    speak(service, pipeline, service.getString(R.string.conflict_disable_done, names))
  }

  private fun fallbackToManual(service: TalkBackService, target: OtherReader) {
    val pipeline = activePipeline
    val label = target.label
    if (!settingsOpened) openAccessibilitySettings(service)
    cancel()
    speak(service, pipeline, service.getString(R.string.conflict_disable_manual_fallback, label))
  }

  private fun enterSettingsStage(service: TalkBackService) {
    stage = Stage.SETTINGS
    stageStartMs = System.currentTimeMillis()
    if (!settingsOpened) {
      settingsOpened = true
      openAccessibilitySettings(service)
    }
  }

  private fun removeDirectly(context: Context, others: List<OtherReader>): Boolean =
    runCatching {
        val cr = context.contentResolver
        var value = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        var changed = false
        for (other in others) {
          ComponentLists.remove(value, other.componentName)?.let {
            value = it
            changed = true
          }
        }
        if (changed) {
          Settings.Secure.putString(
            cr,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            value.orEmpty(),
          )
        }
        true
      }
      .onFailure { LogUtils.w(TAG, "Direct disable failed: %s", it) }
      .getOrDefault(false)

  private fun tryClickChooserRow(service: TalkBackService, target: OtherReader): Boolean {
    if (!canClickNow()) return false
    for (root in ConflictReaderFinder.externalRoots(service)) {
      ConflictReaderFinder.findTargetRow(root, target)?.let { row ->
        if (performClick(row)) return true
      }
    }
    return false
  }

  private fun runSettingsStep(service: TalkBackService, target: OtherReader) {
    if (!canClickNow()) return
    val roots = ConflictReaderFinder.externalRoots(service)
    if (roots.isEmpty()) return

    // 1. Always confirm a Stop/Turn off dialog first.
    for (root in roots) {
      ConflictReaderFinder.findStopConfirmButton(root, target)?.let { btn ->
        if (performClick(btn)) return
      }
    }
    // 2. On the target detail page, only turn OFF a toggle that is currently CHECKED.
    for (root in roots) {
      ConflictReaderFinder.findCheckedToggle(root, target)?.let { toggle ->
        if (performClick(toggle)) {
          switchClicked = true
          return
        }
      }
    }
    if (switchClicked) return
    // 3. On the Accessibility list, click the target reader row.
    for (root in roots) {
      ConflictReaderFinder.findTargetRow(root, target)?.let { row ->
        val key = "row:${ConflictReaderFinder.nodeLabel(row)}"
        if (clickedLabels.add(key) && performClick(row)) {
          scrollCount = 0
          return
        }
      }
    }
    // 4. Enter OEM submenu (Downloaded apps / Installed services).
    for (root in roots) {
      ConflictReaderFinder.findCategoryRow(root)?.let { cat ->
        val key = "cat:${ConflictReaderFinder.nodeLabel(cat)}"
        if (clickedLabels.add(key) && performClick(cat)) {
          scrollCount = 0
          return
        }
      }
    }
    // 5. Scroll down the largest scrollable container (bounded).
    if (scrollCount < MAX_SCROLLS_PER_STAGE) {
      roots
        .mapNotNull { ConflictReaderFinder.findLargestScrollable(it) }
        .maxByOrNull { ConflictReaderFinder.area(it) }
        ?.let { scroller ->
          if (scroller.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
            scrollCount++
            lastClickMs = System.currentTimeMillis()
          }
        }
    }
  }

  private fun registerObserver(service: TalkBackService) {
    val obs =
      object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
          val target = currentTarget ?: return
          if (!ConflictReaderFinder.isServiceEnabled(service, target)) advanceOrFinish(service)
        }
      }
    observer = obs
    runCatching {
      val uri = Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
      service.contentResolver.registerContentObserver(uri, false, obs)
    }
  }

  private fun performClick(node: AccessibilityNodeInfo): Boolean {
    var cur: AccessibilityNodeInfo? = node
    repeat(4) {
      val n = cur ?: return false
      if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
        lastClickMs = System.currentTimeMillis()
        return true
      }
      cur = n.parent
    }
    return false
  }

  private fun canClickNow(): Boolean = System.currentTimeMillis() - lastClickMs >= CLICK_COOLDOWN_MS

  private fun openAccessibilitySettings(context: Context) {
    val intent =
      Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    runCatching { context.startActivity(intent) }
  }

  private fun speak(context: Context, pipeline: Pipeline.FeedbackReturner?, text: String) {
    if (pipeline == null || text.isEmpty()) return
    val isVi =
      if (
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
          context.resources.configuration.locales.size() > 0
      ) {
        context.resources.configuration.locales[0]?.language.equals("vi", ignoreCase = true)
      } else {
        Locale.getDefault().language.equals("vi", ignoreCase = true)
      }
    val spoken: CharSequence =
      if (isVi) {
        SpannableString(text).apply {
          setSpan(
            LocaleSpan(Locale.forLanguageTag("vi")),
            0,
            length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
          )
        }
      } else {
        text
      }
    pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.requestedSpeech(spoken))
  }
}
