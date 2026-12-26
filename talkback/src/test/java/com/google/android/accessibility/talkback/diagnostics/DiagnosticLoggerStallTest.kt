/*
 * Copyright 2026 VieTalk contributors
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

package com.google.android.accessibility.talkback.diagnostics

import android.app.ApplicationExitInfo
import android.content.ComponentCallbacks2
import android.content.Context
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiagnosticLoggerStallTest {
  private lateinit var context: Context

  @Before
  fun setUp() {
    context = RuntimeEnvironment.getApplication()
    DiagnosticLogger.clearLogs(context)
  }

  @Test
  fun isMainLooperIdle_detectsNativePollOnce() {
    val idleStack =
      arrayOf(
        StackTraceElement("android.os.MessageQueue", "nativePollOnce", "MessageQueue.java", -2),
        StackTraceElement("android.os.MessageQueue", "next", "MessageQueue.java", 335),
      )
    assertTrue(DiagnosticLogger.isMainLooperIdle(idleStack))

    val blockedStack =
      arrayOf(
        StackTraceElement("com.example.Test", "blockingCall", "Test.kt", 42),
        StackTraceElement("android.os.Handler", "handleCallback", "Handler.java", 958),
      )
    assertFalse(DiagnosticLogger.isMainLooperIdle(blockedStack))
  }

  @Test
  fun recordMainThreadStallSync_writesTraceAndErrorIntoReport() {
    val stack =
      arrayOf(
        StackTraceElement("com.google.android.accessibility.talkback.TestClass", "hangMethod", "TestClass.java", 123),
        StackTraceElement("android.os.Looper", "loopOnce", "Looper.java", 205),
      )

    DiagnosticLogger.recordMainThreadStallSync(context, 3100L, Thread.State.RUNNABLE, stack)
    DiagnosticLogger.logEventSync(context, "app", "service_unbound")

    val report = JSONObject(DiagnosticLogger.buildReportJson(context))
    val incidents = report.getJSONObject("incidents")
    val anrTraces = incidents.getString("anr_traces")
    val errors = incidents.getString("errors")
    val timeline = incidents.getString("timeline")
    val events = report.getJSONObject("activity_and_usage").getString("events")

    assertTrue(anrTraces.contains("LIVE_STALL_TRACE"))
    assertTrue(anrTraces.contains("hangMethod"))
    assertTrue(errors.contains("main_thread_stall"))
    assertTrue(errors.contains("3100ms"))
    assertTrue(timeline.contains("main_thread_stall"))
    assertTrue(events.contains("service_unbound"))
  }

  @Test
  fun shouldAutoKill_onlyAfterThresholdAndOutsideCooldown() {
    val now = 10_000_000L
    // Below threshold: never kill, even with no previous kill.
    assertFalse(DiagnosticLogger.shouldAutoKill(DiagnosticLogger.AUTO_KILL_THRESHOLD_MS - 1, 0L, now))
    // At threshold with no previous kill: kill.
    assertTrue(DiagnosticLogger.shouldAutoKill(DiagnosticLogger.AUTO_KILL_THRESHOLD_MS, 0L, now))
    // Inside cooldown since the last auto-kill: do not kill again.
    assertFalse(
      DiagnosticLogger.shouldAutoKill(
        DiagnosticLogger.AUTO_KILL_THRESHOLD_MS,
        now - DiagnosticLogger.AUTO_KILL_COOLDOWN_MS + 1,
        now,
      )
    )
    // Cooldown elapsed: kill again.
    assertTrue(
      DiagnosticLogger.shouldAutoKill(
        DiagnosticLogger.AUTO_KILL_THRESHOLD_MS,
        now - DiagnosticLogger.AUTO_KILL_COOLDOWN_MS,
        now,
      )
    )
  }

  @Test
  fun shouldRecordExit_includesLowMemoryAndOemKills_skipsUnknownAndSelf() {
    assertTrue(DiagnosticLogger.shouldRecordExit(ApplicationExitInfo.REASON_LOW_MEMORY))
    assertTrue(DiagnosticLogger.shouldRecordExit(ApplicationExitInfo.REASON_SIGNALED))
    assertTrue(DiagnosticLogger.shouldRecordExit(ApplicationExitInfo.REASON_OTHER))
    assertTrue(DiagnosticLogger.shouldRecordExit(ApplicationExitInfo.REASON_USER_STOPPED))
    assertTrue(DiagnosticLogger.shouldRecordExit(ApplicationExitInfo.REASON_FREEZER))
    assertTrue(DiagnosticLogger.shouldRecordExit(ApplicationExitInfo.REASON_ANR))
    assertFalse(DiagnosticLogger.shouldRecordExit(ApplicationExitInfo.REASON_EXIT_SELF))
    assertFalse(DiagnosticLogger.shouldRecordExit(ApplicationExitInfo.REASON_UNKNOWN))

    assertTrue(DiagnosticLogger.exitReasonName(ApplicationExitInfo.REASON_LOW_MEMORY) == "LOW_MEMORY")
    assertTrue(DiagnosticLogger.exitReasonName(ApplicationExitInfo.REASON_FREEZER) == "FREEZER")
  }

  @Test
  fun logTrimMemory_filtersMildLevelsAndThrottlesSevereOnes() {
    DiagnosticLogger.resetTrimMemoryThrottleForTest()
    // Mild levels are ignored.
    assertFalse(
      DiagnosticLogger.logTrimMemory(context, "main", ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, 1_000L)
    )
    assertFalse(
      DiagnosticLogger.logTrimMemory(
        context, "main", ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE, 2_000L
      )
    )
    // Severe level logs once, then throttles within 2 minutes for the same source.
    assertTrue(
      DiagnosticLogger.logTrimMemory(
        context, "main", ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, 10_000L
      )
    )
    assertFalse(
      DiagnosticLogger.logTrimMemory(
        context, "main", ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, 60_000L
      )
    )
    // Different source is tracked independently.
    assertTrue(
      DiagnosticLogger.logTrimMemory(
        context, ":ondeviceai", ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, 60_000L
      )
    )
    // Same source logs again after throttle interval.
    assertTrue(
      DiagnosticLogger.logTrimMemory(
        context, "main", ComponentCallbacks2.TRIM_MEMORY_COMPLETE, 10_000L + 120_000L
      )
    )
  }

  @Test
  fun currentProcessLabel_returnsMainForAppProcess() {
    assertTrue(DiagnosticLogger.currentProcessLabel(context) == "main")
  }
}
