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

package com.google.android.accessibility.talkback.macro

import android.content.Context
import android.content.SharedPreferences
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.utils.SharedPreferencesUtils
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

enum class MacroStepType(val labelRes: Int) {
  CLICK_LABEL(R.string.macro_step_type_click_label),
  LONG_CLICK_LABEL_OR_FOCUSED(R.string.macro_step_type_long_click_label_or_focused),
  CLICK_FOCUSED(R.string.macro_step_type_click_focused),
  LONG_CLICK_FOCUSED(R.string.macro_step_type_long_click_focused),
  SET_TEXT(R.string.macro_step_type_set_text),
  SCROLL_FORWARD(R.string.macro_step_type_scroll_forward),
  SCROLL_BACKWARD(R.string.macro_step_type_scroll_backward),
  SYSTEM_BACK(R.string.macro_step_type_system_back),
  SYSTEM_HOME(R.string.macro_step_type_system_home),
  SCREEN_SEARCH(R.string.macro_step_type_screen_search),
  TRANSLATE_FOCUS(R.string.macro_step_type_translate_focus),
  SPEAK(R.string.macro_step_type_speak),
  DELAY(R.string.macro_step_type_delay),
  LONG_PRESS_SCREEN_CENTER(R.string.macro_step_type_long_press_center),
  FOCUS_LABEL(R.string.macro_step_type_focus_label),
  SWIPE_RIGHT_TO_SWITCH(R.string.macro_step_type_swipe_right_to_switch),
  SWIPE_LEFT_FOCUS(R.string.macro_step_type_swipe_left_focus),
  ENABLE_SWITCH_LABEL(R.string.macro_step_type_enable_switch_label);

  fun needsTargetLabels(): Boolean =
    this == CLICK_LABEL ||
      this == LONG_CLICK_LABEL_OR_FOCUSED ||
      this == SET_TEXT ||
      this == FOCUS_LABEL ||
      this == ENABLE_SWITCH_LABEL

  fun needsInputText(): Boolean = this == SET_TEXT || this == SPEAK

  fun supportsAutoScroll(): Boolean =
    this == CLICK_LABEL || this == SET_TEXT || this == FOCUS_LABEL || this == ENABLE_SWITCH_LABEL

  fun supportsBranching(): Boolean =
    this == CLICK_LABEL ||
      this == LONG_CLICK_LABEL_OR_FOCUSED ||
      this == CLICK_FOCUSED ||
      this == LONG_CLICK_FOCUSED ||
      this == SET_TEXT ||
      this == SCROLL_FORWARD ||
      this == SCROLL_BACKWARD ||
      this == LONG_PRESS_SCREEN_CENTER ||
      this == FOCUS_LABEL ||
      this == SWIPE_RIGHT_TO_SWITCH ||
      this == SWIPE_LEFT_FOCUS ||
      this == ENABLE_SWITCH_LABEL
}

enum class MacroSuccessAction(val labelRes: Int) {
  NEXT(R.string.macro_on_success_next),
  STOP(R.string.macro_on_success_stop),
  SKIP_NEXT(R.string.macro_on_success_skip_next),
}

enum class MacroFailureAction(val labelRes: Int) {
  STOP_UNAVAILABLE(R.string.macro_on_failure_stop_unavailable),
  CONTINUE(R.string.macro_on_failure_continue),
}

data class MacroStep(
  val type: MacroStepType,
  val targetLabels: String = "",
  val inputText: String = "",
  val autoScroll: Boolean = false,
  val exactMatchOnly: Boolean = false,
  val delayAfterMs: Long = DEFAULT_DELAY_MS,
  val onSuccess: MacroSuccessAction = MacroSuccessAction.NEXT,
  val onFailure: MacroFailureAction = MacroFailureAction.STOP_UNAVAILABLE,
  val appPackages: List<String> = emptyList(),
) {
  fun toJson(): JSONObject =
    JSONObject().apply {
      put("type", type.name)
      put("targetLabels", targetLabels)
      put("inputText", inputText)
      put("autoScroll", autoScroll)
      put("exactMatchOnly", exactMatchOnly)
      put("delayAfterMs", delayAfterMs)
      put("onSuccess", onSuccess.name)
      put("onFailure", onFailure.name)
      if (appPackages.isNotEmpty()) {
        put("appPackages", JSONArray(appPackages))
      }
    }

  companion object {
    const val DEFAULT_DELAY_MS = 400L

    fun fromJson(obj: JSONObject): MacroStep {
      val type =
        runCatching { MacroStepType.valueOf(obj.optString("type")) }
          .getOrDefault(MacroStepType.CLICK_LABEL)
      val onSuccess =
        runCatching { MacroSuccessAction.valueOf(obj.optString("onSuccess")) }
          .getOrDefault(MacroSuccessAction.NEXT)
      val onFailure =
        runCatching { MacroFailureAction.valueOf(obj.optString("onFailure")) }
          .getOrDefault(MacroFailureAction.STOP_UNAVAILABLE)
      return MacroStep(
        type = type,
        targetLabels = obj.optString("targetLabels", ""),
        inputText = obj.optString("inputText", ""),
        autoScroll = obj.optBoolean("autoScroll", false),
        exactMatchOnly = obj.optBoolean("exactMatchOnly", false),
        delayAfterMs = obj.optLong("delayAfterMs", DEFAULT_DELAY_MS).coerceAtLeast(0L),
        onSuccess = onSuccess,
        onFailure = onFailure,
        appPackages =
          obj.optJSONArray("appPackages")?.let { arr ->
            buildList {
              for (i in 0 until arr.length()) {
                arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(::add)
              }
            }
          } ?: emptyList(),
      )
    }
  }
}

data class Macro(
  val id: String = UUID.randomUUID().toString(),
  val name: String,
  val appPackages: List<String> = emptyList(),
  val steps: List<MacroStep> = emptyList(),
  val showInMainMenu: Boolean = false,
) {
  fun matchesPackage(packageName: CharSequence?): Boolean {
    if (appPackages.isEmpty()) return true
    val pkg = packageName?.toString()?.trim().orEmpty()
    if (pkg.isEmpty()) return false
    return appPackages.any { it.equals(pkg, ignoreCase = true) }
  }

  fun toJson(): JSONObject =
    JSONObject().apply {
      put("id", id)
      put("name", name)
      put("appPackages", JSONArray(appPackages))
      put("steps", JSONArray().apply { steps.forEach { put(it.toJson()) } })
      put("showInMainMenu", showInMainMenu)
    }

  companion object {
    fun fromJson(obj: JSONObject): Macro {
      val pkgs = ArrayList<String>()
      val pkgArray = obj.optJSONArray("appPackages")
      if (pkgArray != null) {
        for (i in 0 until pkgArray.length()) {
          val p = pkgArray.optString(i).trim()
          if (p.isNotEmpty()) pkgs.add(p)
        }
      }
      val steps = ArrayList<MacroStep>()
      val stepArray = obj.optJSONArray("steps")
      if (stepArray != null) {
        for (i in 0 until stepArray.length()) {
          stepArray.optJSONObject(i)?.let { steps.add(MacroStep.fromJson(it)) }
        }
      }
      return Macro(
        id = obj.optString("id").ifEmpty { UUID.randomUUID().toString() },
        name = obj.optString("name", ""),
        appPackages = pkgs,
        steps = steps,
        showInMainMenu = obj.optBoolean("showInMainMenu", false),
      )
    }
  }
}

object MacroStore {
  private const val PREF_MACROS_JSON = "pref_macros_json"
  private const val PREF_MACROS_SEEDED = "pref_macros_seeded"
  private const val PREF_TIKTOK_SPEED_V2_MIGRATED = "pref_macro_tiktok_speed_v2_migrated"
  private const val PREF_TIKTOK_SPEED_V3_MIGRATED = "pref_macro_tiktok_speed_v3_migrated"
  private const val PREF_TIKTOK_SPEED_V4_MIGRATED = "pref_macro_tiktok_speed_v4_migrated"
  private const val PREF_TIKTOK_SPEED_V5_MIGRATED = "pref_macro_tiktok_speed_v5_migrated"
  private const val PREF_TIKTOK_SPEED_V6_MIGRATED = "pref_macro_tiktok_speed_v6_migrated"
  private const val PREF_TIKTOK_SPEED_V7_MIGRATED = "pref_macro_tiktok_speed_v7_migrated"
  private const val PREF_TIKTOK_SPEED_V8_MIGRATED = "pref_macro_tiktok_speed_v8_migrated"
  private const val PREF_TIKTOK_SPEED_V9_MIGRATED = "pref_macro_tiktok_speed_v9_migrated"
  private const val PREF_TIKTOK_PLAY_PAUSE_SEEDED = "pref_macro_tiktok_play_pause_seeded"
  private const val PREF_TIKTOK_PLAY_PAUSE_V2_MIGRATED = "pref_macro_tiktok_play_pause_v2_migrated"
  private const val PREF_TIKTOK_PLAY_PAUSE_V3_MIGRATED = "pref_macro_tiktok_play_pause_v3_migrated"
  private const val PREF_TIKTOK_SPEED_LOCK_SEEDED = "pref_macro_tiktok_speed_lock_seeded"
  private const val PREF_TIKTOK_SPEED_LOCK_REMOVED = "pref_macro_tiktok_speed_lock_removed"
  private const val PREF_TIKTOK_NAV_SEEDED = "pref_macro_tiktok_nav_seeded"
  const val ID_TIKTOK_PLAY_PAUSE = "default_tiktok_play_pause"
  const val ID_TIKTOK_SPEED_LOCK = "default_tiktok_speed_lock"
  const val ID_TIKTOK_NEXT_VIDEO = "default_tiktok_next_video"
  const val ID_TIKTOK_PREV_VIDEO = "default_tiktok_prev_video"

  @JvmStatic
  fun getAll(context: Context): List<Macro> {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    ensureSeeded(context, prefs)
    val raw = prefs.getString(PREF_MACROS_JSON, null) ?: return emptyList()
    return try {
      val arr = JSONArray(raw)
      buildList {
        for (i in 0 until arr.length()) {
          arr.optJSONObject(i)?.let { add(Macro.fromJson(it)) }
        }
      }
    } catch (_: Exception) {
      emptyList()
    }
  }

  @JvmStatic
  fun getForPackage(context: Context, packageName: CharSequence?): List<Macro> =
    getAll(context).filter { it.matchesPackage(packageName) }

  @JvmStatic
  fun getById(context: Context, id: String): Macro? = getAll(context).firstOrNull { it.id == id }

  @JvmStatic
  fun save(context: Context, macro: Macro) {
    val list = getAll(context).toMutableList()
    val idx = list.indexOfFirst { it.id == macro.id }
    if (idx >= 0) {
      list[idx] = macro
    } else {
      list.add(macro)
    }
    saveAll(context, list)
  }

  @JvmStatic
  fun delete(context: Context, id: String) {
    val list = getAll(context).filterNot { it.id == id }
    saveAll(context, list)
  }

  @JvmStatic
  fun saveAll(context: Context, macros: List<Macro>) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val arr = JSONArray().apply { macros.forEach { put(it.toJson()) } }
    prefs.edit().putBoolean(PREF_MACROS_SEEDED, true).putString(PREF_MACROS_JSON, arr.toString()).apply()
  }

  private fun ensureSeeded(context: Context, prefs: SharedPreferences) {
    if (!prefs.getBoolean(PREF_MACROS_SEEDED, false)) {
      val defaults = createDefaultMacros(context)
      val arr = JSONArray().apply { defaults.forEach { put(it.toJson()) } }
      prefs
        .edit()
        .putBoolean(PREF_MACROS_SEEDED, true)
        .putBoolean(PREF_TIKTOK_SPEED_V2_MIGRATED, true)
        .putBoolean(PREF_TIKTOK_SPEED_V3_MIGRATED, true)
        .putBoolean(PREF_TIKTOK_SPEED_V4_MIGRATED, true)
        .putBoolean(PREF_TIKTOK_SPEED_V5_MIGRATED, true)
        .putBoolean(PREF_TIKTOK_SPEED_V8_MIGRATED, true)
        .putBoolean(PREF_TIKTOK_SPEED_V9_MIGRATED, true)
        .putBoolean(PREF_TIKTOK_PLAY_PAUSE_SEEDED, true)
        .putBoolean(PREF_TIKTOK_PLAY_PAUSE_V2_MIGRATED, true)
        .putBoolean(PREF_TIKTOK_PLAY_PAUSE_V3_MIGRATED, true)
        .putBoolean(PREF_TIKTOK_SPEED_LOCK_SEEDED, true)
        .putBoolean(PREF_TIKTOK_SPEED_LOCK_REMOVED, true)
        .putBoolean(PREF_TIKTOK_NAV_SEEDED, true)
        .putString(PREF_MACROS_JSON, arr.toString())
        .apply()
      return
    }
    if (!prefs.getBoolean(PREF_TIKTOK_SPEED_V8_MIGRATED, false)) {
      migrateDefaultMacroSteps(context, prefs, "default_tiktok_speed", PREF_TIKTOK_SPEED_V8_MIGRATED)
    }
    if (!prefs.getBoolean(PREF_TIKTOK_SPEED_V9_MIGRATED, false)) {
      migrateDefaultMacroSteps(context, prefs, "default_tiktok_speed", PREF_TIKTOK_SPEED_V9_MIGRATED)
    }
    if (!prefs.getBoolean(PREF_TIKTOK_PLAY_PAUSE_SEEDED, false)) {
      seedTikTokPlayPauseMacro(context, prefs)
    }
    if (!prefs.getBoolean(PREF_TIKTOK_PLAY_PAUSE_V3_MIGRATED, false)) {
      migrateDefaultMacroSteps(context, prefs, ID_TIKTOK_PLAY_PAUSE, PREF_TIKTOK_PLAY_PAUSE_V3_MIGRATED)
    }
    if (!prefs.getBoolean(PREF_TIKTOK_SPEED_LOCK_REMOVED, false)) {
      removeMacroById(prefs, ID_TIKTOK_SPEED_LOCK, PREF_TIKTOK_SPEED_LOCK_REMOVED)
    }
    if (!prefs.getBoolean(PREF_TIKTOK_NAV_SEEDED, false)) {
      seedTikTokNavMacros(context, prefs)
    }
  }

  private fun removeMacroById(prefs: SharedPreferences, macroId: String, flagKey: String) {
    val raw = prefs.getString(PREF_MACROS_JSON, null)
    if (raw != null) {
      runCatching {
        val arr = JSONArray(raw)
        val filtered = JSONArray()
        var changed = false
        for (i in 0 until arr.length()) {
          val obj = arr.optJSONObject(i) ?: continue
          if (obj.optString("id") == macroId) {
            changed = true
            continue
          }
          filtered.put(obj)
        }
        val editor = prefs.edit().putBoolean(flagKey, true)
        if (changed) {
          editor.putString(PREF_MACROS_JSON, filtered.toString())
        }
        editor.apply()
        return
      }
    }
    prefs.edit().putBoolean(flagKey, true).apply()
  }

  private fun migrateDefaultMacroSteps(
    context: Context,
    prefs: SharedPreferences,
    macroId: String,
    flagKey: String,
  ) {
    val raw = prefs.getString(PREF_MACROS_JSON, null)
    if (raw != null) {
      runCatching {
        val arr = JSONArray(raw)
        var changed = false
        val updated = createDefaultMacros(context).firstOrNull { it.id == macroId }
        if (updated != null) {
          var found = false
          for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optString("id") == macroId) {
              val existing = Macro.fromJson(obj)
              arr.put(
                i,
                existing.copy(
                  name = updated.name,
                  appPackages = updated.appPackages,
                  steps = updated.steps,
                ).toJson(),
              )
              changed = true
              found = true
              break
            }
          }
          if (!found) {
            arr.put(updated.toJson())
            changed = true
          }
        }
        val editor = prefs.edit().putBoolean(flagKey, true)
        if (changed) {
          editor.putString(PREF_MACROS_JSON, arr.toString())
        }
        editor.apply()
        return
      }
    }
    prefs.edit().putBoolean(flagKey, true).apply()
  }

  private fun seedTikTokPlayPauseMacro(context: Context, prefs: SharedPreferences) {
    val raw = prefs.getString(PREF_MACROS_JSON, null)
    if (raw != null) {
      runCatching {
        val arr = JSONArray(raw)
        var exists = false
        for (i in 0 until arr.length()) {
          if (arr.optJSONObject(i)?.optString("id") == ID_TIKTOK_PLAY_PAUSE) {
            exists = true
            break
          }
        }
        val editor = prefs.edit().putBoolean(PREF_TIKTOK_PLAY_PAUSE_SEEDED, true)
        if (!exists) {
          val macro = createDefaultMacros(context).firstOrNull { it.id == ID_TIKTOK_PLAY_PAUSE }
          if (macro != null) {
            arr.put(macro.toJson())
            editor.putString(PREF_MACROS_JSON, arr.toString())
          }
        }
        editor.apply()
        return
      }
    }
    prefs.edit().putBoolean(PREF_TIKTOK_PLAY_PAUSE_SEEDED, true).apply()
  }

  private fun seedTikTokNavMacros(context: Context, prefs: SharedPreferences) {
    val raw = prefs.getString(PREF_MACROS_JSON, null)
    if (raw != null) {
      runCatching {
        val arr = JSONArray(raw)
        val existingIds = mutableSetOf<String>()
        for (i in 0 until arr.length()) {
          arr.optJSONObject(i)?.optString("id")?.let { existingIds.add(it) }
        }
        val defaults = createDefaultMacros(context)
        val editor = prefs.edit().putBoolean(PREF_TIKTOK_NAV_SEEDED, true)
        var changed = false
        for (targetId in listOf(ID_TIKTOK_NEXT_VIDEO, ID_TIKTOK_PREV_VIDEO)) {
          if (targetId !in existingIds) {
            defaults.firstOrNull { it.id == targetId }?.let {
              arr.put(it.toJson())
              changed = true
            }
          }
        }
        if (changed) {
          editor.putString(PREF_MACROS_JSON, arr.toString())
        }
        editor.apply()
        return
      }
    }
    prefs.edit().putBoolean(PREF_TIKTOK_NAV_SEEDED, true).apply()
  }

  private fun migrateDefaultTikTokSpeedMacro(context: Context, prefs: SharedPreferences) {
    val raw = prefs.getString(PREF_MACROS_JSON, null)
    if (raw != null) {
      runCatching {
        val arr = JSONArray(raw)
        var changed = false
        val newTikTok = createDefaultMacros(context).firstOrNull { it.id == "default_tiktok_speed" }
        if (newTikTok != null) {
          for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optString("id") == "default_tiktok_speed") {
              val existing = Macro.fromJson(obj)
              if (existing.steps.firstOrNull()?.type == MacroStepType.LONG_PRESS_SCREEN_CENTER) {
                arr.put(i, existing.copy(steps = newTikTok.steps).toJson())
                changed = true
              }
              break
            }
          }
        }
        val editor = prefs.edit().putBoolean(PREF_TIKTOK_SPEED_V2_MIGRATED, true)
        if (changed) {
          editor.putString(PREF_MACROS_JSON, arr.toString())
        }
        editor.apply()
        return
      }
    }
    prefs.edit().putBoolean(PREF_TIKTOK_SPEED_V2_MIGRATED, true).apply()
  }

  private fun createDefaultMacros(context: Context): List<Macro> =
    listOf(
      Macro(
        id = "default_send_message",
        name = context.getString(R.string.macro_default_send_message_name),
        appPackages = emptyList(),
        steps =
          listOf(
            MacroStep(
              type = MacroStepType.CLICK_LABEL,
              targetLabels = "Gửi tin nhắn | Gửi | Send | Gửi ngay",
              delayAfterMs = 300L,
              onSuccess = MacroSuccessAction.STOP,
              onFailure = MacroFailureAction.STOP_UNAVAILABLE,
            )
          ),
      ),
      Macro(
        id = "default_tiktok_speed",
        name = context.getString(R.string.macro_default_tiktok_speed_name),
        appPackages =
          listOf("com.ss.android.ugc.trill", "com.zhiliaoapp.musically", "com.facebook.katana"),
        steps =
          listOf(
            // TikTok 1.5x (fallback 2.0x)
            MacroStep(
              type = MacroStepType.LONG_CLICK_LABEL_OR_FOCUSED,
              targetLabels = "id:com.ss.android.ugc.trill:id/jar | id:com.zhiliaoapp.musically:id/jar",
              exactMatchOnly = false,
              delayAfterMs = 300L,
              onSuccess = MacroSuccessAction.NEXT,
              onFailure = MacroFailureAction.STOP_UNAVAILABLE,
              appPackages = listOf("com.ss.android.ugc.trill", "com.zhiliaoapp.musically"),
            ),
            MacroStep(
              type = MacroStepType.CLICK_LABEL,
              targetLabels = "1.5× | 1.5x",
              exactMatchOnly = true,
              delayAfterMs = 300L,
              onSuccess = MacroSuccessAction.STOP,
              onFailure = MacroFailureAction.CONTINUE,
              appPackages = listOf("com.ss.android.ugc.trill", "com.zhiliaoapp.musically"),
            ),
            MacroStep(
              type = MacroStepType.CLICK_LABEL,
              targetLabels = "2.0× | 2.0x | 2× | 2x",
              exactMatchOnly = true,
              delayAfterMs = 300L,
              onSuccess = MacroSuccessAction.STOP,
              onFailure = MacroFailureAction.STOP_UNAVAILABLE,
              appPackages = listOf("com.ss.android.ugc.trill", "com.zhiliaoapp.musically"),
            ),
            // Facebook 1.5x
            MacroStep(
              type = MacroStepType.CLICK_LABEL,
              targetLabels = "Lựa chọn khác | More options",
              exactMatchOnly = true,
              delayAfterMs = 400L,
              onSuccess = MacroSuccessAction.NEXT,
              onFailure = MacroFailureAction.STOP_UNAVAILABLE,
              appPackages = listOf("com.facebook.katana"),
            ),
            MacroStep(
              type = MacroStepType.CLICK_LABEL,
              targetLabels = "Tốc độ phát lại | Playback speed",
              autoScroll = true,
              exactMatchOnly = false,
              delayAfterMs = 400L,
              onSuccess = MacroSuccessAction.NEXT,
              onFailure = MacroFailureAction.STOP_UNAVAILABLE,
              appPackages = listOf("com.facebook.katana"),
            ),
            MacroStep(
              type = MacroStepType.CLICK_LABEL,
              targetLabels = "1,5 | 1.5 | 1,5× | 1.5× | 1,5x | 1.5x",
              exactMatchOnly = true,
              delayAfterMs = 300L,
              onSuccess = MacroSuccessAction.STOP,
              onFailure = MacroFailureAction.STOP_UNAVAILABLE,
              appPackages = listOf("com.facebook.katana"),
            ),
          ),
      ),
      Macro(
        id = ID_TIKTOK_PLAY_PAUSE,
        name = context.getString(R.string.macro_default_tiktok_play_pause_name),
        appPackages = listOf("com.ss.android.ugc.trill", "com.zhiliaoapp.musically"),
        steps =
          listOf(
            MacroStep(
              type = MacroStepType.CLICK_LABEL,
              targetLabels =
                "id:com.ss.android.ugc.trill:id/tv_bt2 | id:com.zhiliaoapp.musically:id/tv_bt2 | Tạm dừng | Tạm dừng video | Dừng | Dừng phát | Pause | Pause video | Stop | Chơi | Phát | Phát video | Bắt đầu | Play | Play video | Video",
              delayAfterMs = 200L,
              onSuccess = MacroSuccessAction.STOP,
              onFailure = MacroFailureAction.STOP_UNAVAILABLE,
            ),
          ),
      ),
      Macro(
        id = ID_TIKTOK_NEXT_VIDEO,
        name = context.getString(R.string.macro_default_tiktok_next_video_name),
        appPackages = listOf("com.ss.android.ugc.trill", "com.zhiliaoapp.musically"),
        steps =
          listOf(
            MacroStep(
              type = MacroStepType.CLICK_LABEL,
              targetLabels =
                "id:com.ss.android.ugc.trill:id/tv_bt3 | id:com.zhiliaoapp.musically:id/tv_bt3 | Tiếp",
              delayAfterMs = 200L,
              onSuccess = MacroSuccessAction.STOP,
              onFailure = MacroFailureAction.STOP_UNAVAILABLE,
            ),
          ),
      ),
      Macro(
        id = ID_TIKTOK_PREV_VIDEO,
        name = context.getString(R.string.macro_default_tiktok_prev_video_name),
        appPackages = listOf("com.ss.android.ugc.trill", "com.zhiliaoapp.musically"),
        steps =
          listOf(
            MacroStep(
              type = MacroStepType.CLICK_LABEL,
              targetLabels =
                "id:com.ss.android.ugc.trill:id/tv_bt1 | id:com.zhiliaoapp.musically:id/tv_bt1 | Trước",
              delayAfterMs = 200L,
              onSuccess = MacroSuccessAction.STOP,
              onFailure = MacroFailureAction.STOP_UNAVAILABLE,
            ),
          ),
      ),
      Macro(
        id = "default_answer_call",
        name = context.getString(R.string.macro_default_answer_call_name),
        appPackages = emptyList(),
        showInMainMenu = false,
        steps =
          listOf(
            MacroStep(
              type = MacroStepType.CLICK_LABEL,
              targetLabels =
                "Trả lời | Nghe máy | Nghe | Chấp nhận | Trả lời cuộc gọi | Answer | Accept | Accept call | Pick up",
              delayAfterMs = 300L,
              onSuccess = MacroSuccessAction.STOP,
              onFailure = MacroFailureAction.STOP_UNAVAILABLE,
            )
          ),
      ),
      Macro(
        id = "default_end_call",
        name = context.getString(R.string.macro_default_end_call_name),
        appPackages = emptyList(),
        showInMainMenu = false,
        steps =
          listOf(
            MacroStep(
              type = MacroStepType.CLICK_LABEL,
              targetLabels =
                "Kết thúc | Kết thúc cuộc gọi | Gác máy | Từ chối | Hủy cuộc gọi | Kết thúc cuộc gọi video | End | End call | Hang up | Decline | Reject",
              delayAfterMs = 300L,
              onSuccess = MacroSuccessAction.STOP,
              onFailure = MacroFailureAction.STOP_UNAVAILABLE,
            )
          ),
      ),
    )
}
