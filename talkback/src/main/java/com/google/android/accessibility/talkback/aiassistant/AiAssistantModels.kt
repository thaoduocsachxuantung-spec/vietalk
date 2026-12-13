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

package com.google.android.accessibility.talkback.aiassistant

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.TalkBackService
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger
import com.google.android.accessibility.talkback.focusmanagement.AccessibilityFocusMonitor
import com.google.android.accessibility.utils.SharedPreferencesUtils
import java.lang.ref.WeakReference
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

data class AiSavedPrompt(
  val id: String = UUID.randomUUID().toString(),
  val title: String,
  val prompt: String,
) {
  fun toJson(): JSONObject =
    JSONObject().apply {
      put("id", id)
      put("title", title)
      put("prompt", prompt)
    }

  companion object {
    fun fromJson(obj: JSONObject): AiSavedPrompt =
      AiSavedPrompt(
        id = obj.optString("id").ifEmpty { UUID.randomUUID().toString() },
        title = obj.optString("title", ""),
        prompt = obj.optString("prompt", ""),
      )
  }
}

/** Stored in SharedPreferences so [SettingsBackup] exports and restores it automatically. */
object AiPromptStore {
  private const val PREF_SAVED_PROMPTS = "pref_ai_saved_prompts"
  private const val PREF_PROMPTS_SEEDED = "pref_ai_saved_prompts_seeded"

  @JvmStatic
  fun getAll(context: Context): List<AiSavedPrompt> {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    ensureSeeded(context, prefs)
    val raw = prefs.getString(PREF_SAVED_PROMPTS, null) ?: return emptyList()
    return try {
      val arr = JSONArray(raw)
      buildList {
        for (i in 0 until arr.length()) {
          arr.optJSONObject(i)?.let { add(AiSavedPrompt.fromJson(it)) }
        }
      }
    } catch (_: Exception) {
      emptyList()
    }
  }

  @JvmStatic
  fun save(context: Context, item: AiSavedPrompt) {
    val list = getAll(context).toMutableList()
    val idx = list.indexOfFirst { it.id == item.id }
    if (idx >= 0) list[idx] = item else list.add(item)
    saveAll(context, list)
  }

  @JvmStatic
  fun delete(context: Context, id: String) {
    saveAll(context, getAll(context).filterNot { it.id == id })
  }

  private fun saveAll(context: Context, items: List<AiSavedPrompt>) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val arr = JSONArray().apply { items.forEach { put(it.toJson()) } }
    prefs.edit().putBoolean(PREF_PROMPTS_SEEDED, true).putString(PREF_SAVED_PROMPTS, arr.toString()).apply()
  }

  private fun ensureSeeded(context: Context, prefs: SharedPreferences) {
    if (prefs.getBoolean(PREF_PROMPTS_SEEDED, false)) return
    val defaults =
      listOf(
        AiSavedPrompt(
          id = "default_summarize",
          title = context.getString(R.string.ai_prompt_default_summarize_title),
          prompt = context.getString(R.string.ai_prompt_default_summarize_body),
        ),
        AiSavedPrompt(
          id = "default_find_send",
          title = context.getString(R.string.ai_prompt_default_send_title),
          prompt = context.getString(R.string.ai_prompt_default_send_body),
        ),
        AiSavedPrompt(
          id = "default_translate",
          title = context.getString(R.string.ai_prompt_default_translate_title),
          prompt = context.getString(R.string.ai_prompt_default_translate_body),
        ),
      )
    saveAll(context, defaults)
  }
}

data class AiActionStep(
  val action: String,
  val target: String = "",
  val text: String = "",
  val sensitive: Boolean = false,
)

data class AiPlanResponse(
  val reply: String,
  val needsConfirmation: Boolean = false,
  val confirmationReason: String = "",
  val isSimple: Boolean = false,
  val steps: List<AiActionStep> = emptyList(),
)

/** Holds active service references and the captured screen context before opening chat UI. */
object AiAssistantSession {
  private const val MAX_TREE_DEPTH = 24
  private const val MAX_TREE_NODES = 500
  private const val MAX_SUMMARY_LINES = 120
  private const val MAX_SUMMARY_CHARS = 12000
  private const val MAX_NODE_LABEL_CHARS = 500
  private const val MAX_CAPTURE_DURATION_MS = 250L

  private var serviceRef: WeakReference<TalkBackService>? = null
  private var pipelineRef: WeakReference<Pipeline.FeedbackReturner>? = null
  private var focusMonitorRef: WeakReference<AccessibilityFocusMonitor>? = null

  @Volatile var capturedScreenSummary: String = ""
  @Volatile var capturedPackageName: String = ""
  @Volatile var capturedScreenshotBase64: String? = null
  @Volatile var pendingSteps: List<AiActionStep> = emptyList()

  /** Prepares a normal assistant session without reading the active screen tree. */
  @JvmStatic
  fun prepareForAssistant(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    focusMonitor: AccessibilityFocusMonitor?,
  ) {
    prepareSession(service, pipeline, focusMonitor, captureScreen = false)
  }

  /** Captures screen context safely; failure must not prevent the assistant Activity from opening. */
  @JvmStatic
  fun captureFromService(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    focusMonitor: AccessibilityFocusMonitor?,
  ) {
    prepareSession(service, pipeline, focusMonitor, captureScreen = true)
  }

  private fun prepareSession(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    focusMonitor: AccessibilityFocusMonitor?,
    captureScreen: Boolean,
  ) {
    serviceRef = WeakReference(service)
    pipelineRef = WeakReference(pipeline)
    focusMonitorRef = focusMonitor?.let { WeakReference(it) }
    capturedScreenSummary = ""
    capturedPackageName = ""
    capturedScreenshotBase64 = null
    pendingSteps = emptyList()

    if (!captureScreen) return

    val captureStartedAt = SystemClock.elapsedRealtime()
    DiagnosticLogger.logEvent(service, "screen_overview", "capture_started")
    var root: AccessibilityNodeInfoCompat? = null
    try {
      root = service.rootInActiveWindow?.let(AccessibilityNodeInfoCompat::wrap)
      val activeRoot = root
      if (activeRoot == null) {
        capturedScreenSummary = "(Không đọc được cây giao diện màn hình)"
        DiagnosticLogger.logWarning(service, "screen_overview", "capture_root_unavailable")
        return
      }
      capturedPackageName =
        safeNodeValue("") { activeRoot.packageName?.toString().orEmpty() }
      capturedScreenSummary = summarizeTree(activeRoot)
    } catch (error: RuntimeException) {
      capturedScreenSummary = "(Không thể thu thập nội dung màn hình)"
      DiagnosticLogger.logWarning(
        service, "screen_overview", "capture_failed_${error.javaClass.simpleName}")
    } finally {
      try {
        root?.recycle()
      } catch (_: RuntimeException) {
        // The window may have invalidated the node while it was being inspected.
      }
      val duration = SystemClock.elapsedRealtime() - captureStartedAt
      DiagnosticLogger.logEvent(service, "screen_overview", "capture_finished_${duration}ms")
      if (duration >= MAX_CAPTURE_DURATION_MS) {
        DiagnosticLogger.logWarning(
          service, "screen_overview", "capture_time_budget_exceeded_${duration}ms")
      }
    }
  }

  fun service(): TalkBackService? = serviceRef?.get()
  fun pipeline(): Pipeline.FeedbackReturner? = pipelineRef?.get()
  fun focusMonitor(): AccessibilityFocusMonitor? = focusMonitorRef?.get()

  private inline fun <T> safeNodeValue(defaultValue: T, block: () -> T): T =
    try {
      block()
    } catch (_: RuntimeException) {
      defaultValue
    }

  private fun summarizeTree(root: AccessibilityNodeInfoCompat?): String {
    if (root == null) return "(Không đọc được cây giao diện màn hình)"
    val lines = ArrayList<String>()
    val deadline = SystemClock.elapsedRealtime() + MAX_CAPTURE_DURATION_MS
    var visitedNodes = 0
    var truncated = false

    fun walk(node: AccessibilityNodeInfoCompat, depth: Int) {
      if (depth > MAX_TREE_DEPTH || visitedNodes >= MAX_TREE_NODES ||
        lines.size >= MAX_SUMMARY_LINES || SystemClock.elapsedRealtime() >= deadline
      ) {
        truncated = true
        return
      }
      visitedNodes++

      if (!safeNodeValue(false) { node.isVisibleToUser }) return

      val text = safeNodeValue("") { node.text?.toString()?.trim().orEmpty() }
      val description = safeNodeValue("") { node.contentDescription?.toString()?.trim().orEmpty() }
      val label =
        listOf(text, description)
          .filter { it.isNotEmpty() }
          .distinct()
          .joinToString(" / ")
          .take(MAX_NODE_LABEL_CHARS)
      val clickable = safeNodeValue(false) { node.isClickable }
      val longClickable = safeNodeValue(false) { node.isLongClickable }
      val editable = safeNodeValue(false) { node.isEditable }
      val scrollable = safeNodeValue(false) { node.isScrollable }

      if (label.isNotEmpty() || clickable || editable || scrollable) {
        val flags = buildList {
          if (clickable) add("clickable")
          if (longClickable) add("longClickable")
          if (editable) add("editable")
          if (scrollable) add("scrollable")
        }.joinToString(",")
        val desc = if (label.isNotEmpty()) "\"$label\"" else "(unlabeled)"
        lines.add("- $desc [$flags]")
      }

      val childCount = safeNodeValue(0) { node.childCount.coerceAtMost(MAX_TREE_NODES) }
      for (i in 0 until childCount) {
        if (visitedNodes >= MAX_TREE_NODES || lines.size >= MAX_SUMMARY_LINES ||
          SystemClock.elapsedRealtime() >= deadline
        ) {
          truncated = true
          break
        }
        val child = safeNodeValue<AccessibilityNodeInfoCompat?>(null) { node.getChild(i) }
          ?: continue
        try {
          walk(child, depth + 1)
        } finally {
          try {
            child.recycle()
          } catch (_: RuntimeException) {
            // Ignore nodes invalidated by the accessibility provider.
          }
        }
      }
    }

    walk(root, 0)
    val summary =
      if (lines.isEmpty()) "(Màn hình không có phần tử văn bản)"
      else lines.joinToString("\n")
    val boundedSummary =
      if (summary.length > MAX_SUMMARY_CHARS) summary.take(MAX_SUMMARY_CHARS) else summary
    return if (truncated) "$boundedSummary\n(Đã giới hạn nội dung màn hình để bảo đảm an toàn)"
    else boundedSummary
  }
}
