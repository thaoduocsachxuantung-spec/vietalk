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

package com.google.android.accessibility.talkback.contextmenu

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.BoolRes
import androidx.annotation.IdRes
import androidx.annotation.StringRes
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.macro.MacroStore
import com.google.android.accessibility.utils.SharedPreferencesUtils

data class MenuOrderEntry(
  val key: String,
  @IdRes val itemId: Int,
  @StringRes val titleRes: Int,
  @StringRes val showPrefKeyRes: Int = 0,
  @BoolRes val showPrefDefaultRes: Int = 0,
) {
  fun isShownInMenu(context: Context, prefs: SharedPreferences): Boolean {
    if (showPrefKeyRes == 0) return true
    return SharedPreferencesUtils.getBooleanPref(
      prefs,
      context.resources,
      showPrefKeyRes,
      showPrefDefaultRes,
    )
  }
}

/** Manages user-defined ordering of items in the Vietalk main context menu. */
object MenuOrderManager {
  private const val PREF_MENU_ORDER = "pref_context_menu_order"

  private val defaultEntries =
    listOf(
      MenuOrderEntry("typo_suggestions", R.id.typo_suggestions_menu, R.string.title_edittext_typo_suggestions, R.string.pref_show_context_menu_typo_suggestions_setting_key, R.bool.pref_show_context_menu_typo_suggestions_default),
      MenuOrderEntry("custom_actions", R.id.custom_action_menu, R.string.title_custom_action, R.string.pref_show_context_menu_custom_action_setting_key, R.bool.pref_show_context_menu_custom_action_default),
      MenuOrderEntry("direct_click_focused", R.id.direct_click_focused, R.string.title_direct_click_focused),
      MenuOrderEntry("global_macros", R.id.macro_item, R.string.macro_pinned_global_menu_order_title),
      MenuOrderEntry("macros", R.id.macro_menu, R.string.title_pref_macros),
      MenuOrderEntry("viewpager", R.id.viewpager_menu, R.string.title_viewpager_controls, R.string.pref_show_context_menu_page_navigation_setting_key, R.bool.pref_show_context_menu_page_navigation_default),
      MenuOrderEntry("labeling", R.id.labeling_breakout_add_label, R.string.title_labeling_controls, R.string.pref_show_context_menu_labeling_setting_key, R.bool.pref_show_context_menu_labeling_default),
      MenuOrderEntry("image_caption", R.id.image_caption_menu, R.string.title_image_caption, R.string.pref_show_context_menu_image_caption_setting_key, R.bool.pref_show_context_menu_image_caption_default),
      MenuOrderEntry("summarize_view", R.id.summarize_view_menu, R.string.title_summarize_view, R.string.pref_show_context_menu_summarize_view_setting_key, R.bool.pref_show_context_menu_summarize_view_default),
      MenuOrderEntry("ai_assistant", R.id.ai_assistant_menu, R.string.title_ai_assistant),
      MenuOrderEntry("hidden_buttons", R.id.hidden_buttons_menu, R.string.title_hidden_buttons),
      MenuOrderEntry("virtual_screen", R.id.virtual_screen_menu, R.string.title_virtual_screen),
      MenuOrderEntry("granularity", R.id.granularity_menu, R.string.title_granularity, R.string.pref_show_context_menu_granularity_setting_key, R.bool.pref_show_context_menu_granularity_default),
      MenuOrderEntry("read_from_top", R.id.read_from_top, R.string.shortcut_read_from_top, R.string.pref_show_context_menu_read_from_top_setting_key, R.bool.pref_show_context_menu_read_from_top_default),
      MenuOrderEntry("read_from_current", R.id.read_from_current, R.string.shortcut_read_from_current, R.string.pref_show_context_menu_read_from_current_setting_key, R.bool.pref_show_context_menu_read_from_current_default),
      MenuOrderEntry("copy_last", R.id.copy_last_utterance_to_clipboard, R.string.title_copy_last_spoken_phrase, R.string.pref_show_context_menu_copy_last_spoken_phrase_setting_key, R.bool.pref_show_context_menu_copy_last_spoken_phrase_default),
      MenuOrderEntry("append_last", R.id.append_last_utterance_to_clipboard, R.string.title_append_last_spoken_phrase, R.string.pref_show_context_menu_append_last_spoken_phrase_setting_key, R.bool.pref_show_context_menu_append_last_spoken_phrase_default),
      MenuOrderEntry("spell_last", R.id.spell_last_utterance, R.string.title_spell_last_spoken_phrase, R.string.pref_show_context_menu_spell_last_spoken_phrase_setting_key, R.bool.pref_show_context_menu_spell_last_spoken_phrase_default),
      MenuOrderEntry("repeat_last", R.id.repeat_last_utterance, R.string.title_repeat_last_spoken_phrase, R.string.pref_show_context_menu_repeat_last_spoken_phrase_setting_key, R.bool.pref_show_context_menu_repeat_last_spoken_phrase_default),
      MenuOrderEntry("verbosity", R.id.verbosity, R.string.title_pref_selector_verbosity, R.string.pref_show_context_menu_verbosity_setting_key, R.bool.pref_show_context_menu_verbosity_default),
      MenuOrderEntry("text_formatting", R.id.text_formatting, R.string.title_text_formatting_menu, R.string.pref_show_context_menu_text_formatting_setting_key, R.bool.pref_show_context_menu_text_formatting_default),
      MenuOrderEntry("languages", R.id.language_menu, R.string.language_options, R.string.pref_show_context_menu_language_setting_key, R.bool.pref_show_context_menu_language_default),
      MenuOrderEntry("emoji", R.id.emoji_menu, R.string.title_pref_emoji_speech, R.string.pref_show_context_menu_emoji_setting_key, R.bool.pref_show_context_menu_emoji_default),
      MenuOrderEntry("voice_profiles", R.id.voice_profile_menu, R.string.title_selector_voice_profile, R.string.pref_show_context_menu_voice_profile_setting_key, R.bool.pref_show_context_menu_voice_profile_default),
      MenuOrderEntry("audio_ducking", R.id.audio_ducking, R.string.title_pref_use_audio_focus, R.string.pref_show_context_menu_audio_ducking_setting_key, R.bool.pref_show_context_menu_audio_ducking_default),
      MenuOrderEntry("sound_feedback", R.id.sound_feedback, R.string.title_pref_soundback, R.string.pref_show_context_menu_sound_feedback_setting_key, R.bool.pref_show_context_menu_sound_feedback_default),
      MenuOrderEntry("vibration_feedback", R.id.vibration_feedback, R.string.title_pref_vibration, R.string.pref_show_context_menu_vibration_feedback_setting_key, R.bool.pref_show_context_menu_vibration_feedback_default),
      MenuOrderEntry("screen_search", R.id.screen_search, R.string.title_show_screen_search, R.string.pref_show_context_menu_find_on_screen_setting_key, R.bool.pref_show_context_menu_find_on_screen_default),
      MenuOrderEntry("simulated_screen_lock", R.id.simulated_screen_lock, R.string.title_simulated_screen_lock, R.string.pref_show_context_menu_simulated_screen_lock_setting_key, R.bool.pref_show_context_menu_simulated_screen_lock_default),
      MenuOrderEntry("dim_screen", R.id.enable_dimming, R.string.shortcut_enable_dimming, R.string.pref_show_context_menu_dim_or_brighten_setting_key, R.bool.pref_show_context_menu_dim_or_brighten_default),
      MenuOrderEntry("pause_backtalk", R.id.pause_backtalk, R.string.title_pause_backtalk, R.string.pref_show_context_menu_pause_backtalk_setting_key, R.bool.pref_show_context_menu_pause_backtalk_default),
      MenuOrderEntry("voice_commands", R.id.voice_commands, R.string.title_show_voice_commands, R.string.pref_show_context_menu_voice_commands_setting_key, R.bool.pref_show_context_menu_voice_commands_default),
      MenuOrderEntry("keyboard_shortcuts", R.id.show_keyboard_shortcuts, R.string.title_show_keyboard_shortcuts, R.string.pref_show_context_menu_show_keyboard_shortcuts_setting_key, R.bool.pref_show_context_menu_show_keyboard_shortcuts_default),
      MenuOrderEntry("talkback_settings", R.id.talkback_settings, R.string.talkback_show_talkback_settings, R.string.pref_show_context_menu_talkback_settings_setting_key, R.bool.pref_show_context_menu_talkback_settings_default),
      MenuOrderEntry("tts_settings", R.id.tts_settings, R.string.tts_preferences_title, R.string.pref_show_context_menu_tts_settings_setting_key, R.bool.pref_show_context_menu_tts_settings_default),
      MenuOrderEntry("system_actions", R.id.window_menu, R.string.system_actions, R.string.pref_show_context_menu_system_action_setting_key, R.bool.pref_show_context_menu_system_action_default),
      MenuOrderEntry("braille_display_settings", R.id.braille_display_settings, R.string.title_show_braille_display_settings, R.string.pref_show_context_menu_braille_display_settings_setting_key, R.bool.pref_show_context_menu_braille_display_settings_default),
      MenuOrderEntry("inspect_item", R.id.inspect_item, R.string.shortcut_inspect_item, R.string.pref_show_context_menu_inspect_item_setting_key, R.bool.pref_show_context_menu_inspect_item_default),
      MenuOrderEntry("copy_screen_tree", R.id.copy_screen_tree, R.string.shortcut_copy_screen_tree, R.string.pref_show_context_menu_copy_screen_tree_setting_key, R.bool.pref_show_context_menu_copy_screen_tree_default),
      MenuOrderEntry("tell_time", R.id.enable_telling_time, R.string.shortcut_control_speak_time),
      MenuOrderEntry("switch_to_talkback", R.id.switch_to_talkback, R.string.title_switch_to_talkback, R.string.pref_show_context_menu_switch_to_talkback_setting_key, R.bool.pref_show_context_menu_switch_to_talkback_default),
    )

  @JvmStatic
  fun getOrderedEntries(context: Context): List<MenuOrderEntry> {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val saved =
      prefs
        .getString(PREF_MENU_ORDER, null)
        ?.split(",")
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        .orEmpty()
    if (saved.isEmpty()) return defaultEntries
    val byKey = defaultEntries.associateBy { it.key }
    val result = ArrayList<MenuOrderEntry>()
    val seen = HashSet<String>()
    for (k in saved) {
      val entry = byKey[k] ?: continue
      if (seen.add(k)) result.add(entry)
    }
    // Place newly added "hidden_buttons" right above "virtual_screen" for upgrading users who
    // already had a saved menu order before "hidden_buttons" existed.
    if (!seen.contains("hidden_buttons")) {
      val hiddenEntry = byKey["hidden_buttons"]
      val virtualIndex = result.indexOfFirst { it.key == "virtual_screen" }
      if (hiddenEntry != null && virtualIndex >= 0 && seen.add("hidden_buttons")) {
        result.add(virtualIndex, hiddenEntry)
      }
    }
    for (entry in defaultEntries) {
      if (seen.add(entry.key)) result.add(entry)
    }
    return result
  }

  @JvmStatic
  fun getVisibleOrderedEntries(context: Context): List<MenuOrderEntry> {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val hasPinnedGlobalMacros =
      MacroStore.getAll(context).any { it.showInMainMenu && it.appPackages.isEmpty() }
    return getOrderedEntries(context).filter {
      it.isShownInMenu(context, prefs) && (it.key != "global_macros" || hasPinnedGlobalMacros)
    }
  }

  @JvmStatic
  fun saveOrder(context: Context, entries: List<MenuOrderEntry>) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    prefs.edit().putString(PREF_MENU_ORDER, entries.joinToString(",") { it.key }).apply()
  }

  @JvmStatic
  fun resetOrder(context: Context) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    prefs.edit().remove(PREF_MENU_ORDER).apply()
  }

  @JvmStatic
  fun applyOrder(context: Context, menu: ContextMenu) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    if (!prefs.contains(PREF_MENU_ORDER)) return
    val orderedIds =
      listOf(
        R.id.macro_stop_recording,
        R.id.copy_extracted_link,
        R.id.open_extracted_link,
        R.id.copy_extracted_phone,
        R.id.call_extracted_phone,
        R.id.open_edit_menu,
        R.id.expand_see_more,
        R.id.macro_pinned_app_item,
      ) +
        getOrderedEntries(context)
          .map { it.itemId }
          .filter {
            it != R.id.macro_stop_recording &&
              it != R.id.copy_extracted_link &&
              it != R.id.open_extracted_link &&
              it != R.id.copy_extracted_phone &&
              it != R.id.call_extracted_phone &&
              it != R.id.open_edit_menu &&
              it != R.id.expand_see_more &&
              it != R.id.macro_pinned_app_item
          }
    menu.reorderByIds(orderedIds)
  }
}
