/*
 * Copyright (C) 2026 VieTalk contributors
 * Licensed under the Apache License, Version 2.0.
 */
package com.google.android.accessibility.talkback.diagnostics

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * Local, bounded diagnostics. Ordinary events are written asynchronously; fatal errors are
 * persisted synchronously before delegating to Android's previous uncaught-exception handler.
 */
object DiagnosticLogger {
  private const val PREFS = "vietalk_diagnostic_usage"
  private const val MAX_LOG_BYTES = 2 * 1024 * 1024L
  private const val PRUNE_INTERVAL_MS = 30L * 60L * 1000L
  private const val USAGE_RETENTION_DAYS = 30L
  private const val ACTIVITY_RETENTION_DAYS = 7L
  private const val ERROR_RETENTION_DAYS = 30L
  private const val DAY_MS = 24L * 60L * 60L * 1000L
  private val lock = Any()
  private val usageLock = Any()
  private val breadcrumbLock = Any()
  private val breadcrumbs = ArrayDeque<String>()
  private const val MAX_BREADCRUMBS = 40
  private const val MAX_BREADCRUMB_BYTES = 48 * 1024
  private const val MAX_ANR_TRACE_BYTES = 48 * 1024
  private val formatter = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US)
  // Counts diagnostic records rejected while the bounded writer queue is full.
  private val droppedQueueEvents = AtomicLong(0L)
  private val writer = ThreadPoolExecutor(
    1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(256),
    { task -> Thread(task, "VieTalk-Diagnostics").apply { isDaemon = true } },
    ThreadPoolExecutor.AbortPolicy()
  )

  private const val WATCHDOG_INTERVAL_MS = 1000L
  private const val STALL_THRESHOLD_MS = 2500L
  private const val STALL_REPEAT_MS = 10000L

  // Last-resort recovery: a main-thread stall this long means the accessibility service is
  // wedged (e.g. an unbounded loop) and cannot process gestures, service binds, or its own
  // UI until the process dies. Ending the process lets Android rebind the still-enabled
  // accessibility service, instead of requiring a reboot. The cooldown (persisted across
  // process deaths) stops a crash loop when the same screen re-triggers the stall.
  @VisibleForTesting const val AUTO_KILL_THRESHOLD_MS = 30_000L
  @VisibleForTesting const val AUTO_KILL_COOLDOWN_MS = 5L * 60L * 1000L
  private const val KEY_LAST_AUTO_KILL_MS = "last_auto_kill_ms"
  private const val KEY_LAST_EXIT_RECORDED_MS = "last_exit_recorded_ms"
  private const val TRIM_MEMORY_LOG_INTERVAL_MS = 2L * 60L * 1000L
  private val trimMemoryLastLoggedMs = HashMap<String, Long>()
  private val trimMemoryLock = Any()
  private val watchdogLock = Any()
  @Volatile private var watchdogRunning = false
  private var watchdogThread: Thread? = null
  @Volatile private var lastMainHeartbeatMs = 0L
  @Volatile private var mainPingPending = false

  @Volatile private var initialized = false
  @Volatile private var lastPruneAtMs = 0L
  @Volatile private var sessionId: String = UUID.randomUUID().toString()
  @Volatile private var previousHandler: Thread.UncaughtExceptionHandler? = null

  @JvmStatic
  fun initialize(context: Context) {
    if (initialized) return
    synchronized(lock) {
      if (initialized) return
      try {
        val app = context.applicationContext
        sessionId = UUID.randomUUID().toString()
        val dir = diagnosticsDir(app)
        dir.mkdirs()
        val marker = File(dir, "session.active")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
          recordRecentHistoricalExits(app, dir, marker)
        }
        marker.writeText(System.currentTimeMillis().toString())
        prune(app)
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
          try {
            val incidentId = UUID.randomUUID().toString()
            val fatalRecord = record(
              "FATAL", "uncaught", "${error.javaClass.name}: ${safe(error.message ?: "")}\n" +
                error.stackTraceToString().take(24000), incidentId
            )
            appendSync(File(dir, "crash.log"), fatalRecord)
            appendIncidentTimeline(dir, incidentId, snapshotBreadcrumbs(), fatalRecord)
            marker.delete()
          } catch (_: Throwable) {
            // Never prevent Android's crash handling.
          }
          previousHandler?.uncaughtException(thread, error)
        }
        initialized = true
        logEvent(app, "app", "session_started process=${currentProcessLabel(app)}")
      } catch (_: Throwable) {
        // Diagnostics must never prevent the screen reader from starting.
        initialized = true
      }
    }
  }

  @VisibleForTesting
  internal fun currentProcessLabel(context: Context): String {
    val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      try {
        Application.getProcessName()
      } catch (_: Throwable) {
        context.packageName
      }
    } else {
      context.packageName
    }
    return if (name == context.packageName) {
      "main"
    } else {
      name.removePrefix(context.packageName).ifBlank { name }
    }
  }

  private fun recordRecentHistoricalExits(app: Context, dir: File, marker: File) {
    val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val lastRecordedMs = prefs.getLong(KEY_LAST_EXIT_RECORDED_MS, 0L)
    val markerMs = if (marker.exists()) marker.readText().toLongOrNull() ?: 0L else 0L
    val sinceMs = maxOf(lastRecordedMs, markerMs)
    val exits = app.getSystemService(ActivityManager::class.java)
      ?.getHistoricalProcessExitReasons(app.packageName, 0, 10)
      ?: return
    val newExits = exits
      .filter { it.timestamp > sinceMs && shouldRecordExit(it.reason) }
      .sortedBy { it.timestamp }
    if (newExits.isEmpty()) return
    var maxTs = lastRecordedMs
    for (exit in newExits) {
      persistHistoricalExit(dir, exit)
      if (exit.timestamp > maxTs) maxTs = exit.timestamp
    }
    if (maxTs > lastRecordedMs) {
      prefs.edit().putLong(KEY_LAST_EXIT_RECORDED_MS, maxTs).apply()
    }
  }

  @VisibleForTesting
  internal fun shouldRecordExit(reason: Int): Boolean =
    reason != ApplicationExitInfo.REASON_UNKNOWN &&
      reason != ApplicationExitInfo.REASON_EXIT_SELF

  @VisibleForTesting
  internal fun exitReasonName(reason: Int): String = when (reason) {
    ApplicationExitInfo.REASON_ANR -> "ANR"
    ApplicationExitInfo.REASON_CRASH -> "CRASH"
    ApplicationExitInfo.REASON_CRASH_NATIVE -> "NATIVE_CRASH"
    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
    ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
    ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
    ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
    ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
    ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
    ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
    ApplicationExitInfo.REASON_OTHER -> "OTHER"
    ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
    else -> "UNKNOWN_$reason"
  }

  /**
   * Persists evidence for the previous process exit. Android only exposes ANR traces for
   * historical exits on API 30+; the stream is bounded and never includes app screen contents.
   */
  private fun persistHistoricalExit(
    dir: File,
    exit: ApplicationExitInfo
  ) {
    val incidentId = UUID.randomUUID().toString()
    val reason = exitReasonName(exit.reason)
    val process = safe(exit.processName.ifBlank { "unknown" })
    val description = safe(exit.description ?: "")
    val detail = "Previous process exited: process=$process; reason=$reason; status=${exit.status}; " +
      "timestamp=${exit.timestamp}; importance=${exit.importance}; pss=${exit.pss}; rss=${exit.rss}; " +
      "description=$description"
    val warning = record("WARNING", "process_exit", detail, incidentId)
    appendSync(File(dir, "warning.log"), warning)

    if (exit.reason == ApplicationExitInfo.REASON_ANR) {
      val anrRecord = record("ERROR", "anr", detail, incidentId)
      appendSync(File(dir, "error.log"), anrRecord)
      appendIncidentTimeline(dir, incidentId, emptyList(), anrRecord)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        try {
          val trace = exit.traceInputStream?.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            var remaining = MAX_ANR_TRACE_BYTES
            while (remaining > 0) {
              val count = input.read(buffer, 0, minOf(buffer.size, remaining))
              if (count <= 0) break
              output.write(buffer, 0, count)
              remaining -= count
            }
            redactSecrets(output.toString(Charsets.UTF_8.name()))
          }.orEmpty()
          if (trace.isNotBlank()) {
            val traceFile = File(dir, "anr_trace.log")
            rotateIfNeeded(traceFile)
            appendSync(
              traceFile,
              "=== ANR_TRACE incident_id=$incidentId timestamp=${exit.timestamp} truncated=${trace.toByteArray(Charsets.UTF_8).size >= MAX_ANR_TRACE_BYTES} ==="
            )
            appendSync(traceFile, trace.take(MAX_ANR_TRACE_BYTES))
          }
        } catch (error: Exception) {
          appendSync(
            File(dir, "error.log"),
            record("WARNING", "anr_trace", "Unable to read historical ANR trace: ${error.javaClass.simpleName}", incidentId)
          )
        }
      }
    }
  }

  @JvmStatic
  fun logEvent(context: Context, feature: String, event: String) {
    val line = record("EVENT", feature, event)
    rememberBreadcrumb(line)
    enqueue(context, "activity.log", line)
  }

  /**
   * Persists a critical lifecycle event synchronously so it is not lost if the service is
   * immediately unbound or stopped.
   */
  @JvmStatic
  fun logEventSync(context: Context, feature: String, event: String) {
    val app = context.applicationContext
    val line = record("EVENT", feature, event)
    rememberBreadcrumb(line)
    synchronized(lock) {
      val file = File(diagnosticsDir(app), "activity.log")
      rotateIfNeeded(file)
      appendSync(file, line)
    }
  }

  /**
   * Starts a lightweight main-thread stall watchdog while TalkBackService is connected.
   * Captures a live stack trace into anr_trace.log and error.log when the main thread stalls
   * for >= 2500ms while not idle in MessageQueue.nativePollOnce, even if the user disables
   * the accessibility service before Android triggers a system ANR.
   */
  @JvmStatic
  fun startMainThreadWatchdog(context: Context) {
    val app = context.applicationContext
    synchronized(watchdogLock) {
      if (watchdogRunning) return
      watchdogRunning = true
      val mainLooper = Looper.getMainLooper()
      val mainHandler = Handler(mainLooper)
      lastMainHeartbeatMs = SystemClock.uptimeMillis()
      mainPingPending = false
      val thread = Thread({
        var activeStallStartMs = 0L
        var lastStallLoggedMs = 0L
        while (watchdogRunning) {
          try {
            Thread.sleep(WATCHDOG_INTERVAL_MS)
          } catch (_: InterruptedException) {
            if (!watchdogRunning) break
          }
          if (!watchdogRunning) break

          val now = SystemClock.uptimeMillis()
          if (!mainPingPending) {
            if (activeStallStartMs != 0L) {
              val recoveredDuration = now - activeStallStartMs
              logWarning(app, "main_thread_stall", "recovered durationMs=$recoveredDuration")
              activeStallStartMs = 0L
              lastStallLoggedMs = 0L
            }
            mainPingPending = true
            lastMainHeartbeatMs = now
            mainHandler.post {
              lastMainHeartbeatMs = SystemClock.uptimeMillis()
              mainPingPending = false
            }
            continue
          }

          val stallMs = now - lastMainHeartbeatMs
          if (stallMs < STALL_THRESHOLD_MS) continue

          val pm = app.getSystemService(PowerManager::class.java)
          if (pm != null && !pm.isInteractive) continue

          val mainThread = mainLooper.thread
          val stack = mainThread.stackTrace
          if (isMainLooperIdle(stack)) {
            // Main thread is sleeping in MessageQueue.nativePollOnce; reset baseline.
            lastMainHeartbeatMs = now
            continue
          }

          if (activeStallStartMs == 0L) {
            activeStallStartMs = lastMainHeartbeatMs
          }
          if (lastStallLoggedMs == 0L || now - lastStallLoggedMs >= STALL_REPEAT_MS) {
            lastStallLoggedMs = now
            recordMainThreadStallSync(app, stallMs, mainThread.state, stack)
          }
          if (maybeAutoKillProcess(app, stallMs)) {
            break
          }
        }
      }, "VieTalk-MainWatchdog").apply { isDaemon = true }
      watchdogThread = thread
      thread.start()
    }
  }

  /**
   * Ends this process when the main thread has been stalled past [AUTO_KILL_THRESHOLD_MS]
   * and the cooldown since the previous auto-kill has elapsed. Returns true when the process
   * kill was issued. Runs on the watchdog thread, which stays alive while main is wedged.
   */
  @VisibleForTesting
  internal fun shouldAutoKill(stallMs: Long, lastKillMs: Long, nowMs: Long): Boolean =
    stallMs >= AUTO_KILL_THRESHOLD_MS && nowMs - lastKillMs >= AUTO_KILL_COOLDOWN_MS

  private fun maybeAutoKillProcess(app: Context, stallMs: Long): Boolean {
    val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val nowMs = System.currentTimeMillis()
    val lastKillMs = prefs.getLong(KEY_LAST_AUTO_KILL_MS, 0L)
    if (!shouldAutoKill(stallMs, lastKillMs, nowMs)) {
      return false
    }
    prefs.edit().putLong(KEY_LAST_AUTO_KILL_MS, nowMs).commit()
    try {
      logError(
        app,
        "main_thread_stall",
        IllegalStateException(
          "main_thread_stall auto-kill after ${stallMs}ms; process ending so Android " +
            "can rebind the accessibility service instead of requiring a reboot"
        ),
      )
    } catch (_: Exception) {
      // Logging must never block the recovery kill.
    }
    android.os.Process.killProcess(android.os.Process.myPid())
    return true
  }

  /**
   * Manual restart requested from the settings screen ("Restart VietTalk"): records the
   * request synchronously, then ends this process so Android rebinds the still-enabled
   * accessibility service. Note this cannot run while the main thread is wedged — in that
   * case the watchdog auto-kill above is the recovery path.
   */
  @JvmStatic
  fun restartProcess(context: Context) {
    try {
      logEventSync(context, "app", "manual_restart_requested")
    } catch (_: Exception) {
      // Logging must never block the restart.
    }
    android.os.Process.killProcess(android.os.Process.myPid())
  }

  @JvmStatic
  fun stopMainThreadWatchdog() {
    synchronized(watchdogLock) {
      watchdogRunning = false
      watchdogThread?.interrupt()
      watchdogThread = null
    }
  }

  @VisibleForTesting
  internal fun isMainLooperIdle(stack: Array<StackTraceElement>): Boolean {
    val top = stack.firstOrNull() ?: return false
    return top.className == "android.os.MessageQueue" && top.methodName == "nativePollOnce"
  }

  @VisibleForTesting
  internal fun recordMainThreadStallSync(
    context: Context,
    stallMs: Long,
    threadState: Thread.State,
    stack: Array<StackTraceElement>
  ) {
    val dir = diagnosticsDir(context.applicationContext)
    val incidentId = UUID.randomUUID().toString()
    val frames = stack.take(40).joinToString("\n") { "  at $it" }
    val topFrame = stack.firstOrNull()?.toString() ?: "unknown"
    val detail = "Main thread stalled for ${stallMs}ms; state=${threadState.name}; top=$topFrame"
    val stallRecord = record("ERROR", "main_thread_stall", detail, incidentId)
    val contextRows = snapshotBreadcrumbs()
    synchronized(lock) {
      val traceFile = File(dir, "anr_trace.log")
      rotateIfNeeded(traceFile)
      appendSync(
        traceFile,
        "=== LIVE_STALL_TRACE incident_id=$incidentId timestamp=${System.currentTimeMillis()} stallMs=$stallMs state=${threadState.name} ==="
      )
      appendSync(traceFile, redactSecrets(frames))
      val errorFile = File(dir, "error.log")
      rotateIfNeeded(errorFile)
      appendSync(errorFile, stallRecord)
      appendIncidentTimeline(dir, incidentId, contextRows, stallRecord)
    }
  }

  @JvmStatic
  fun logWarning(context: Context, feature: String, message: String) {
    enqueueIncident(context, "warning.log",
      record("WARNING", feature, message, UUID.randomUUID().toString()))
  }

  /**
   * Logs severe memory-pressure callbacks with per-source throttling so low-memory events are
   * visible in diagnostics without spamming disk or slowing down the device.
   */
  @JvmStatic
  @JvmOverloads
  fun logTrimMemory(
    context: Context,
    source: String,
    level: Int,
    nowMs: Long = SystemClock.elapsedRealtime(),
  ): Boolean {
    if (!shouldLogTrimMemory(level)) return false
    synchronized(trimMemoryLock) {
      val lastMs = trimMemoryLastLoggedMs[source] ?: Long.MIN_VALUE
      if (lastMs != Long.MIN_VALUE && nowMs - lastMs < TRIM_MEMORY_LOG_INTERVAL_MS) {
        return false
      }
      trimMemoryLastLoggedMs[source] = nowMs
    }
    logWarning(context, "memory_pressure", "source=$source level=${trimMemoryLevelName(level)}($level)")
    return true
  }

  @VisibleForTesting
  internal fun shouldLogTrimMemory(level: Int): Boolean =
    level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
      level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
      level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
      level == ComponentCallbacks2.TRIM_MEMORY_MODERATE

  private fun trimMemoryLevelName(level: Int): String = when (level) {
    ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> "RUNNING_MODERATE"
    ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> "RUNNING_LOW"
    ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> "RUNNING_CRITICAL"
    ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> "UI_HIDDEN"
    ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> "BACKGROUND"
    ComponentCallbacks2.TRIM_MEMORY_MODERATE -> "MODERATE"
    ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "COMPLETE"
    else -> "UNKNOWN"
  }

  @VisibleForTesting
  internal fun resetTrimMemoryThrottleForTest() {
    synchronized(trimMemoryLock) {
      trimMemoryLastLoggedMs.clear()
    }
  }

  @JvmStatic
  fun logError(context: Context, feature: String, error: Throwable) {
    val detail = "${error.javaClass.name}: ${safe(error.message ?: "")}\n" +
      error.stackTraceToString().take(24000)
    enqueueIncident(context, "error.log",
      record("ERROR", feature, detail, UUID.randomUUID().toString()))
  }

  /** Records failures caught by background workers or coroutine boundaries. */
  @JvmStatic
  fun logBackgroundFailure(context: Context, feature: String, error: Throwable) {
    logError(context, feature, error)
  }

  /**
   * Explicit hook for coroutine owners using a SupervisorJob or a local exception handler.
   * Unhandled root coroutine failures still reach the process uncaught-exception handler.
   */
  @JvmStatic
  fun logCoroutineFailure(context: Context, feature: String, error: Throwable) {
    logError(context, "coroutine_$feature", error)
  }

  /** Records feature usage without collecting text, screen content, or user input. */
  @JvmStatic
  fun trackFeature(context: Context, feature: String) {
    val app = context.applicationContext
    val day = System.currentTimeMillis() / DAY_MS
    val key = "${day}|${safeFeature(feature)}"
    val prefs = usagePrefs(app)
    synchronized(usageLock) {
      prefs.edit().putInt(key, prefs.getInt(key, 0) + 1).apply()
      if (prefs.getLong("last_usage_prune_day", -1L) != day) {
        pruneUsage(prefs)
        prefs.edit().putLong("last_usage_prune_day", day).apply()
      }
    }
  }

  /**
   * Builds one labelled JSON report. Incident evidence is inserted first and receives
   * a protected character budget; routine activity is the first section shortened.
   */
  @JvmStatic
  @JvmOverloads
  fun buildReportJson(context: Context, forEmail: Boolean = false): String {
    val app = context.applicationContext
    try {
      val barrier = java.util.concurrent.CountDownLatch(1)
      writer.execute { barrier.countDown() }
      barrier.await(2, TimeUnit.SECONDS)
    } catch (_: Exception) {
      // Include all records already persisted if the writer cannot drain in time.
    }
    val packageInfo = app.packageManager.getPackageInfo(app.packageName, 0)
    val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) packageInfo.longVersionCode else packageInfo.versionCode.toLong()
    val enabledServices = android.provider.Settings.Secure.getString(app.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
    val serviceEnabled = enabledServices.split(':').any { it.startsWith(app.packageName + "/") }

    val crashesText: String
    val errorsText: String
    val anrText: String
    val warningsText: String
    val timelineText: String
    val eventsText: String
    if (forEmail) {
      var remaining = 240_000
      crashesText = readReportLog(app, "crash.log", remaining.coerceAtMost(40_000))
      remaining = (remaining - crashesText.length).coerceAtLeast(0)
      errorsText = readReportLog(app, "error.log", remaining.coerceAtMost(70_000))
      remaining = (remaining - errorsText.length).coerceAtLeast(0)
      anrText = readReportLog(app, "anr_trace.log", remaining.coerceAtMost(30_000))
      remaining = (remaining - anrText.length).coerceAtLeast(0)
      warningsText = readReportLog(app, "warning.log", remaining.coerceAtMost(40_000))
      remaining = (remaining - warningsText.length).coerceAtLeast(0)
      val timelineCap = (remaining * 2 / 3).coerceAtLeast(10_000).coerceAtMost(remaining)
      timelineText = readReportLog(app, "incident_timeline.log", timelineCap)
      remaining = (remaining - timelineText.length).coerceAtLeast(0)
      eventsText = readReportLog(app, "activity.log", remaining.coerceAtLeast(4_000))
    } else {
      crashesText = readReportLog(app, "crash.log", 100_000)
      errorsText = readReportLog(app, "error.log", 250_000)
      anrText = readReportLog(app, "anr_trace.log", 100_000)
      warningsText = readReportLog(app, "warning.log", 150_000)
      timelineText = readReportLog(app, "incident_timeline.log", 150_000)
      eventsText = readReportLog(app, "activity.log", 150_000)
    }

    val incidents = JSONObject()
    incidents.put("label", "NHAT_KY_SU_CO_UU_TIEN")
    incidents.put("crashes", crashesText)
    incidents.put("errors", errorsText)
    incidents.put("anr_traces", anrText)
    incidents.put("warnings", warningsText)
    incidents.put("timeline", timelineText)

    val activity = JSONObject()
    activity.put("label", "NHAT_KY_HOAT_DONG")
    activity.put("events", eventsText)
    activity.put("feature_usage_30_days", JSONObject(buildUsageSummary(app)))

    val report = JSONObject()
    report.put("report_type", "vietalk_diagnostic_report")
    report.put("report_schema_version", 2)
    report.put("created_at", synchronized(formatter) { formatter.format(Date()) })
    report.put("app", JSONObject().put("name", "VieTalk").put("version", packageInfo.versionName ?: "unknown").put("build", versionCode))
    report.put("device", JSONObject().put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL).put("android_version", Build.VERSION.RELEASE).put("android_sdk", Build.VERSION.SDK_INT).put("accessibility_service_enabled", serviceEnabled))
    report.put("incidents", incidents)
    report.put("activity_and_usage", activity)
    report.put("diagnostic_writer", JSONObject()
      .put("queue_capacity", 256)
      .put("dropped_records_this_process", droppedQueueEvents.get()))
    return report.toString(2)
  }

  /**
   * Keeps the newest tail of each log and pins newest entries first for line-oriented logs so AI
   * and human readers see critical recent failures at the top.
   */
  private fun readReportLog(context: Context, name: String, maxChars: Int): String {
    val content = readLogs(context, name, maxChars + 1)
    val truncated = content.length > maxChars
    val marker = "[PINNED NEWEST FIRST - older records omitted]\n"
    val body = if (truncated) {
      content.takeLast((maxChars - marker.length).coerceAtLeast(0))
    } else {
      content
    }
    val ordered = if (name in setOf("error.log", "warning.log", "incident_timeline.log", "activity.log")) {
      body.lines().filter { it.isNotEmpty() }.asReversed().joinToString("\n")
    } else {
      body
    }
    return if (truncated) marker + ordered else ordered
  }
  /** Combines warning, error, and crash records for a compact in-app view. */
  @JvmStatic
  fun readIncidentLogs(context: Context): String {
    val sections = listOf(
      "=== CẢNH BÁO ===" to readLogs(context, "warning.log"),
      "=== LỖI ===" to readLogs(context, "error.log"),
      "=== SỰ CỐ / CRASH ===" to readLogs(context, "crash.log"),
      "=== ANR TRACE ===" to readLogs(context, "anr_trace.log"),
      "=== DIỄN TIẾN TRƯỚC SỰ CỐ ===" to readLogs(context, "incident_timeline.log")
    ).filter { it.second.isNotBlank() }
    return sections.joinToString("\n\n") { (title, content) -> "$title\n$content" }
  }

  @JvmStatic
  fun getUsageSummary(context: Context): String {
    val totals = collectUsageTotals(context.applicationContext)
    if (totals.isEmpty()) return ""
    return totals.entries.sortedByDescending { it.value }
      .joinToString("\n") { "${it.key}: ${it.value}" }
  }

  @JvmStatic
  fun clearActivityAndUsage(context: Context) {
    synchronized(lock) {
      val dir = diagnosticsDir(context.applicationContext)
      listOf("activity.log", "activity.previous.log").forEach { File(dir, it).delete() }
    }
    clearUsage(context)
  }

  @JvmStatic
  fun clearIncidentLogs(context: Context) {
    synchronized(lock) {
      val dir = diagnosticsDir(context.applicationContext)
      listOf("warning.log", "error.log", "crash.log", "incident_timeline.log", "anr_trace.log", "warning.previous.log", "error.previous.log", "crash.previous.log", "incident_timeline.previous.log", "anr_trace.previous.log").forEach { File(dir, it).delete() }
    }
  }
  @JvmStatic
  fun clearLogs(context: Context) {
    synchronized(lock) {
      val dir = diagnosticsDir(context.applicationContext)
      listOf("activity.log", "warning.log", "error.log", "crash.log", "incident_timeline.log", "anr_trace.log", "activity.previous.log", "warning.previous.log", "error.previous.log", "crash.previous.log", "incident_timeline.previous.log", "anr_trace.previous.log").forEach {
        File(dir, it).delete()
      }
    }
  }

  @JvmStatic
  fun clearUsage(context: Context) {
    synchronized(usageLock) {
      usagePrefs(context.applicationContext).edit().clear().apply()
    }
  }

  @JvmStatic
  @JvmOverloads
  fun readLogs(context: Context, name: String, maxChars: Int = 600000): String {
    if (name !in setOf("activity.log", "warning.log", "error.log", "crash.log", "incident_timeline.log", "anr_trace.log")) return ""
    if (maxChars <= 0) return ""
    return synchronized(lock) {
      val file = File(diagnosticsDir(context.applicationContext), name)
      val current = if (file.isFile) file.readText() else ""
      if (current.length >= maxChars) {
        current.takeLast(maxChars)
      } else {
        val previous = File(file.parentFile, file.nameWithoutExtension + ".previous.log")
        val remaining = maxChars - current.length
        (if (previous.isFile && remaining > 0) previous.readText().takeLast(remaining) else "") + current
      }
    }
  }

  /** Builds a compact report containing only diagnostic records from the last 12 hours. */
  @JvmStatic
  fun buildRecentReportJson(context: Context): String {
    val app = context.applicationContext
    val cutoff = System.currentTimeMillis() - 12L * 60L * 60L * 1000L
    val report = JSONObject()
    report.put("report_type", "vietalk_recent_diagnostic_report")
    report.put("window_hours", 12)
    report.put("created_at", synchronized(formatter) { formatter.format(Date()) })
    report.put("app_version", runCatching {
      val info = app.packageManager.getPackageInfo(app.packageName, 0)
      val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
      "${info.versionName ?: "unknown"} (build $code)"
    }.getOrDefault("unknown"))
    report.put("device", "${Build.MANUFACTURER} ${Build.MODEL}".trim())

    val logs = JSONObject()
    val names = listOf("crash.log", "error.log", "warning.log", "incident_timeline.log", "activity.log")
    names.forEach { name ->
      val recent = readLogs(app, name, 100_000).lineSequence().filter { line ->
        val timestamp = line.substringBefore('\t').toLongOrNull()
        timestamp != null && timestamp >= cutoff
      }.toList().asReversed().joinToString("\n")
      logs.put(name.removeSuffix(".log"), recent.take(9_000))
    }

    val trace = readLogs(app, "anr_trace.log", 100_000)
    var includeTrace = false
    val recentTrace = trace.lineSequence().mapNotNull { line ->
      if (line.startsWith("===")) {
        val timestamp = Regex("""timestamp=(\d+)""").find(line)?.groupValues?.getOrNull(1)?.toLongOrNull()
        includeTrace = timestamp != null && timestamp >= cutoff
      }
      if (includeTrace) line else null
    }.joinToString("\n")
    logs.put("anr_traces", recentTrace.takeLast(5_000))
    report.put("logs", logs)

    var json = report.toString(2)
    if (json.length > 50_000) {
      names.forEach { name ->
        val key = name.removeSuffix(".log")
        val value = logs.optString(key, "")
        if (value.length > 2_000) logs.put(key, value.take(2_000))
      }
      logs.put("anr_traces", logs.optString("anr_traces", "").takeLast(1_000))
      json = report.toString(2)
    }
    if (json.length > 50_000) {
      names.forEach { name -> logs.put(name.removeSuffix(".log"), "") }
      logs.put("anr_traces", "")
      json = report.toString(2)
    }
    return json
  }

  private fun buildUsageSummary(context: Context): String {
    val totals = collectUsageTotals(context)
    val root = JSONObject()
    root.put("period_days", 30)
    root.put("features", JSONObject(totals as Map<*, *>))
    return root.toString(2)
  }

  private fun collectUsageTotals(context: Context): Map<String, Int> =
    synchronized(usageLock) {
      val prefs = usagePrefs(context)
      val nowDay = System.currentTimeMillis() / DAY_MS
      val totals = sortedMapOf<String, Int>()
      prefs.all.forEach { (key, value) ->
        val day = key.substringBefore('|').toLongOrNull() ?: return@forEach
        if (nowDay - day in 0L..(USAGE_RETENTION_DAYS - 1)) {
          val feature = key.substringAfter('|', "unknown")
          totals[feature] = (totals[feature] ?: 0) + (value as? Int ?: 0)
        }
      }
      totals
    }

  private fun enqueue(context: Context, fileName: String, line: String) {
    val dir = diagnosticsDir(context.applicationContext)
    try {
      writer.execute {
        synchronized(lock) {
          val file = File(dir, fileName)
          rotateIfNeeded(file)
          appendSync(file, line)
          maybePruneLocked(context.applicationContext)
        }
      }
    } catch (_: RejectedExecutionException) {
      droppedQueueEvents.incrementAndGet()
    }
  }

  /**
   * Persists an incident together with a bounded snapshot of recent activity.
   * Copied context rows keep their original event IDs and are tagged with this incident ID.
   */
  private fun enqueueIncident(context: Context, fileName: String, line: String) {
    val dir = diagnosticsDir(context.applicationContext)
    val incidentId = line.split('\t').getOrNull(5).orEmpty()
    val contextRows = snapshotBreadcrumbs()
    try {
      writer.execute {
        synchronized(lock) {
          val incidentFile = File(dir, fileName)
          rotateIfNeeded(incidentFile)
          appendSync(incidentFile, line)
          appendIncidentTimeline(dir, incidentId, contextRows, line)
          maybePruneLocked(context.applicationContext)
        }
      }
    } catch (_: RejectedExecutionException) {
      // Count dropped incident writes too; fatal crashes are separately written synchronously.
      droppedQueueEvents.incrementAndGet()
    }
  }

  private fun rememberBreadcrumb(line: String) {
    synchronized(breadcrumbLock) {
      breadcrumbs.addLast(line)
      while (breadcrumbs.size > MAX_BREADCRUMBS ||
        breadcrumbs.sumOf { it.length } > MAX_BREADCRUMB_BYTES) {
        if (breadcrumbs.isEmpty()) break
        breadcrumbs.removeFirst()
      }
    }
  }

  private fun snapshotBreadcrumbs(): List<String> =
    synchronized(breadcrumbLock) { breadcrumbs.toList() }

  private fun appendIncidentTimeline(
    dir: File,
    incidentId: String,
    contextRows: List<String>,
    incidentRecord: String
  ) {
    val timeline = File(dir, "incident_timeline.log")
    rotateIfNeeded(timeline)
    contextRows.forEach { row ->
      val columns = row.split('\t').toMutableList()
      if (columns.size >= 11) {
        columns[5] = incidentId
        columns[6] = "CONTEXT"
        columns[7] = "CONTEXT"
        appendSync(timeline, columns.joinToString("\t"))
      }
    }
    appendSync(timeline, incidentRecord)
  }

  /** Called while holding [lock]; preserves the existing 7/30-day retention windows. */
  private fun maybePruneLocked(context: Context) {
    val now = System.currentTimeMillis()
    if (now - lastPruneAtMs < PRUNE_INTERVAL_MS) return
    prune(context)
    lastPruneAtMs = now
  }

  private fun prune(context: Context) {
    val dir = diagnosticsDir(context)
    listOf("activity.log", "warning.log", "activity.previous.log", "warning.previous.log").forEach { pruneFile(File(dir, it), ACTIVITY_RETENTION_DAYS) }
    listOf("error.log", "crash.log", "incident_timeline.log", "anr_trace.log", "error.previous.log", "crash.previous.log", "incident_timeline.previous.log", "anr_trace.previous.log").forEach { pruneFile(File(dir, it), ERROR_RETENTION_DAYS) }
    pruneUsage(usagePrefs(context))
    lastPruneAtMs = System.currentTimeMillis()
  }

  private fun pruneFile(file: File, days: Long) {
    if (!file.isFile) return
    val cutoff = System.currentTimeMillis() - days * DAY_MS
    val kept = file.readLines().filter { line ->
      val timestamp = line.substringBefore('\t').toLongOrNull()
      timestamp == null || timestamp >= cutoff
    }
    file.writeText(kept.joinToString("\n", postfix = if (kept.isEmpty()) "" else "\n"))
    rotateIfNeeded(file)
  }

  private fun pruneUsage(prefs: android.content.SharedPreferences) {
    synchronized(usageLock) {
      val cutoffDay = System.currentTimeMillis() / DAY_MS - (USAGE_RETENTION_DAYS - 1)
      val edit = prefs.edit()
      var changed = false
      prefs.all.keys.forEach { key ->
        val day = key.substringBefore('|').toLongOrNull()
        if (day != null && day < cutoffDay) {
          edit.remove(key)
          changed = true
        }
      }
      if (changed) edit.apply()
    }
  }

  private fun rotateIfNeeded(file: File) {
    if (file.exists() && file.length() > MAX_LOG_BYTES) {
      val previous = File(file.parentFile, file.nameWithoutExtension + ".previous.log")
      previous.delete()
      file.renameTo(previous)
    }
  }

  private fun appendSync(file: File, line: String) {
    file.parentFile?.mkdirs()
    BufferedWriter(OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8)).use {
      it.write(line)
      it.newLine()
    }
    rotateIfNeeded(file)
  }

  /**
   * Version 2 tab-delimited event schema. The first column remains epoch milliseconds,
   * preserving compatibility with existing retention and pruning code.
   * Columns: epoch_ms, timestamp, schema_version, session_id, event_id, incident_id,
   * severity, event_type, feature, thread, detail.
   */
  private fun record(
    type: String,
    feature: String,
    detail: String,
    incidentId: String = ""
  ): String {
    val epochMillis = System.currentTimeMillis()
    val timestamp = synchronized(formatter) { formatter.format(Date(epochMillis)) }
    val severity = when (type) {
      "FATAL" -> "CRITICAL"
      "ERROR" -> "ERROR"
      "WARNING" -> "WARNING"
      else -> "INFO"
    }
    val resolvedIncidentId = incidentId.ifBlank {
      if (severity == "CRITICAL" || severity == "ERROR") UUID.randomUUID().toString() else ""
    }
    val eventId = UUID.randomUUID().toString()
    val threadName = safeFeature(Thread.currentThread().name)
    return listOf(
      epochMillis.toString(), timestamp, "2", sessionId, eventId, resolvedIncidentId,
      severity, type, safeFeature(feature), threadName, safe(detail).take(24000)
    ).joinToString("\t")
  }

  private fun safeFeature(value: String): String =
    value.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(80)

  /** Redacts common credential formats while preserving line breaks in stack/ANR traces. */
  private fun redactSecrets(value: String): String {
    var redacted = value
    val keyValuePattern = Regex(
      """(?i)(api[_-]?key|access[_-]?token|refresh[_-]?token|token|password|authorization|secret)(\s*[:=]\s*)(["']?)(Bearer\s+)?([^"'\s,;}&]+)"""
    )
    redacted = keyValuePattern.replace(redacted) { match ->
      match.groupValues[1] + match.groupValues[2] + match.groupValues[3] + "[REDACTED]"
    }
    redacted = Regex("""(?i)Bearer\s+[A-Za-z0-9._~+/=-]+""")
      .replace(redacted, "Bearer [REDACTED]")
    redacted = Regex("""\bAIza[0-9A-Za-z_-]{20,}\b""")
      .replace(redacted, "[REDACTED_GOOGLE_KEY]")
    redacted = Regex("""\bsk-[A-Za-z0-9_-]{16,}\b""")
      .replace(redacted, "[REDACTED_API_KEY]")
    return redacted
  }

  private fun safe(value: String): String =
    redactSecrets(value).replace(Regex("[\\r\n\t]+"), " ").take(24000)

  private fun usagePrefs(context: Context) =
    context.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  private fun diagnosticsDir(context: Context): File = File(context.createDeviceProtectedStorageContext().filesDir, "diagnostics")
}
