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
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.TalkBackService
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
  private var serviceRef: WeakReference<TalkBackService>? = null
  private var pipelineRef: WeakReference<Pipeline.FeedbackReturner>? = null
  private var focusMonitorRef: WeakReference<AccessibilityFocusMonitor>? = null

  @Volatile var capturedScreenSummary: String = ""
  @Volatile var capturedPackageName: String = ""
  @Volatile var capturedScreenshotBase64: String? = null
  @Volatile var pendingSteps: List<AiActionStep> = emptyList()

  @JvmStatic
  fun captureFromService(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    focusMonitor: AccessibilityFocusMonitor?,
  ) {
    serviceRef = WeakReference(service)
    pipelineRef = WeakReference(pipeline)
    focusMonitorRef = focusMonitor?.let { WeakReference(it) }
    val root = service.rootInActiveWindow?.let(AccessibilityNodeInfoCompat::wrap)
    capturedPackageName = root?.packageName?.toString().orEmpty()
    capturedScreenSummary = summarizeTree(root)
    capturedScreenshotBase64 = null
  }

  fun service(): TalkBackService? = serviceRef?.get()
  fun pipeline(): Pipeline.FeedbackReturner? = pipelineRef?.get()
  fun focusMonitor(): AccessibilityFocusMonitor? = focusMonitorRef?.get()

  private fun summarizeTree(root: AccessibilityNodeInfoCompat?): String {
    if (root == null) return "(Không đọc được cây giao diện màn hình)"
    val lines = ArrayList<String>()
    fun walk(node: AccessibilityNodeInfoCompat) {
      if (lines.size >= 120) return
      if (!node.isVisibleToUser) return
      val t = node.text?.toString()?.trim().orEmpty()
      val d = node.contentDescription?.toString()?.trim().orEmpty()
      val label = listOf(t, d).filter { it.isNotEmpty() }.distinct().joinToString(" / ")
      if (label.isNotEmpty() || node.isClickable || node.isEditable || node.isScrollable) {
        val flags = buildList {
          if (node.isClickable) add("clickable")
          if (node.isLongClickable) add("longClickable")
          if (node.isEditable) add("editable")
          if (node.isScrollable) add("scrollable")
        }.joinToString(",")
        val desc = if (label.isNotEmpty()) "\"$label\"" else "(unlabeled)"
        lines.add("- $desc [$flags]")
      }
      for (i in 0 until node.childCount) {
        val child = node.getChild(i) ?: continue
        walk(child)
      }
    }
    walk(root)
    return if (lines.isEmpty()) "(Màn hình không có phần tử văn bản)" else lines.joinToString("\n")
  }
}
