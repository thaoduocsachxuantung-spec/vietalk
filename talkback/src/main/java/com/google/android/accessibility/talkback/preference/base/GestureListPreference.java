/*
 * Copyright (C) 2020 Google Inc.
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

package com.google.android.accessibility.talkback.preference.base;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.content.res.TypedArray;
import android.os.Parcel;
import android.os.Parcelable;
import android.text.TextUtils;
import android.util.AttributeSet;
import androidx.annotation.IntDef;
import androidx.annotation.Nullable;
import com.google.android.accessibility.material.preference.AccessibilitySuiteDialogPreference;
import com.google.android.accessibility.talkback.R;
import com.google.android.accessibility.talkback.actor.GestureReporter;
import com.google.android.accessibility.talkback.actor.ImageCaptioner;
import com.google.android.accessibility.talkback.actor.gemini.GeminiConfiguration;
import com.google.android.accessibility.talkback.flags.FeatureFlagReader;
import com.google.android.accessibility.talkback.gesture.GestureShortcutMapping;
import com.google.android.accessibility.talkback.gesture.NavigationGestureActions;
import com.google.android.accessibility.talkback.macro.Macro;
import com.google.android.accessibility.talkback.macro.MacroStore;
import com.google.android.accessibility.talkback.utils.TalkbackFeatureSupport;
import com.google.android.accessibility.utils.FeatureSupport;
import com.google.android.accessibility.utils.FormFactorUtils;
import com.google.android.accessibility.utils.SettingsUtils;
import com.google.android.accessibility.utils.SharedPreferencesUtils;
import com.google.android.accessibility.utils.StringBuilderUtils;
import com.google.android.libraries.accessibility.utils.log.LogUtils;
import com.google.common.collect.ImmutableList;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.Optional;

/**
 * A {@link DialogPreference} which contains a list for all TalkBack supported actions. It works
 * with {@link GesturePreferenceFragmentCompat} to provide a customized dialog for gesture setting.
 *
 * <p><b>Use {@link #createDialogFragment()} to create the dialog fragment.<b/>
 */
public final class GestureListPreference extends AccessibilitySuiteDialogPreference {
  private static final String TAG = "GestureListPreference";

  /** Type of view style for the action list. */
  @IntDef({TYPE_TITLE, TYPE_ACTION_ITEM, TYPE_NOTE})
  @Retention(RetentionPolicy.SOURCE)
  private @interface ActionViewType {}

  /** A category of actions. */
  static final int TYPE_TITLE = 0;

  /** A supported action. */
  static final int TYPE_ACTION_ITEM = 1;

  /** An informational note inside a category. */
  static final int TYPE_NOTE = 2;

  static final String PREF_GESTURE_FALLBACK_PREFIX = "pref_gesture_fallback_";
  static final String VALUE_DETACH_MACRO = "__DETACH_MACRO__";
  static final String VALUE_OPEN_APP_PICKER = "__OPEN_APP_PICKER__";
  static final String OPEN_APP_PREFIX = "OPEN_APP:";

  // Every item in the page, contains titles and actions.
  private ImmutableList<ActionItem> items;
  private String initialValue;
  // A customized summary which is used when the preference is in disable state
  @Nullable private String summaryWhenDisabled;

  public GestureListPreference(Context context, AttributeSet attributeSet) {
    super(context, attributeSet);
    // Change preference title to multi-line style.
    setSingleLineTitle(false);
    populateActionItems();
  }

  @Override
  public CharSequence getSummary() {
    return getCurrentActionText();
  }

  @Override
  protected Object onGetDefaultValue(TypedArray a, int index) {
    initialValue = a.getString(index);
    return initialValue;
  }

  /** Updates the summary of preference to default value. */
  void updateSummaryToDefaultValue() {
    String actionString = GestureShortcutMapping.getActionString(getContext(), initialValue);
    setSummary(actionString);
  }

  /**
   * Creates a fragment to show the available action items for this gesture preference. The style of
   * this fragment is subject to the form factor.
   *
   * <p>The base classes for the {@link GesturePreferenceFragmentCompat} are as follows:
   *
   * <ul>
   *   <li>Handset: {@link androidx.preference.PreferenceDialogFragmentCompat}
   *   <li>Auto: {@link androidx.preference.PreferenceDialogFragmentCompat}
   *   <li>Wear: {@link androidx.preference.PreferenceFragmentCompat}
   * </ul>
   */
  public GesturePreferenceFragmentCompat createDialogFragment() {
    return GesturePreferenceFragmentCompat.create(this);
  }

  /** Returns all supported actions. */
  public ActionItem[] getActionItems() {
    populateActionItems();
    return items.toArray(new ActionItem[items.size()]);
  }

  /** The setter of the preference value. */
  public void setValue(String value) {
    applySelectedAction(getContext(), getKey(), initialValue, value);
  }

  /**
   * Persists a selected gesture action. Attaching an app-scoped macro preserves any existing
   * global action in {@code pref_gesture_fallback_<key>}, changing the global action keeps the
   * attached app-scoped macro intact, and {@link #VALUE_DETACH_MACRO} removes the macro.
   */
  public static void applySelectedAction(
      Context context, String key, @Nullable String defaultValue, String value) {
    if (context == null || key == null) {
      return;
    }
    SharedPreferences sharedPreferences = SharedPreferencesUtils.getSharedPreferences(context);
    SharedPreferences.Editor editor = sharedPreferences.edit();
    String fallbackKey = PREF_GESTURE_FALLBACK_PREFIX + key;
    String current = normalizeAliasValue(context, sharedPreferences.getString(key, defaultValue));
    String fallback =
        normalizeAliasValue(
            context,
            sharedPreferences.getString(
                fallbackKey,
                defaultValue != null
                    ? defaultValue
                    : context.getString(R.string.shortcut_value_unassigned)));

    if (VALUE_DETACH_MACRO.equals(value)) {
      editor.putString(key, fallback).remove(fallbackKey).apply();
      return;
    }
    if (isAppScopedMacroAction(context, value)) {
      if (!isAppScopedMacroAction(context, current) && current != null) {
        editor.putString(fallbackKey, current);
      }
      editor.putString(key, value).apply();
      return;
    }
    if (isAppScopedMacroAction(context, current)) {
      editor.putString(fallbackKey, value).apply();
    } else {
      editor.putString(key, value).remove(fallbackKey).apply();
    }
  }

  private static String normalizeAliasValue(Context context, @Nullable String targetValue) {
    if (TextUtils.equals(
        targetValue, context.getString(R.string.shortcut_value_local_breakout))) {
      return context.getString(R.string.shortcut_value_talkback_breakout);
    }
    if (TextUtils.equals(targetValue, context.getString(R.string.shortcut_value_editing))) {
      return context.getString(R.string.shortcut_value_show_custom_actions);
    }
    return targetValue;
  }

  private static boolean isAppScopedMacroAction(Context context, @Nullable String action) {
    if (action == null || !action.startsWith("MACRO:")) {
      return false;
    }
    Macro macro = MacroStore.getById(context, action.substring("MACRO:".length()));
    return macro != null && !macro.getAppPackages().isEmpty();
  }

  /** The setter of the summary for disabled case. */
  public void setSummaryWhenDisabled(String summary) {
    summaryWhenDisabled = summary;
  }

  /**
   * Returns the current value of the preference. For example, "READ_FROM_TOP" if the preference is
   * pointed to the action "Read from top".
   */
  public String getCurrentValue() {
    String targetValue =
        SharedPreferencesUtils.getSharedPreferences(getContext()).getString(getKey(), initialValue);

    // returns "TALKBACK_BREAKOUT" if targetText is "LOCAL_BREAKOUT"
    if (TextUtils.equals(
        targetValue, getContext().getString(R.string.shortcut_value_local_breakout))) {
      return getContext().getString(R.string.shortcut_value_talkback_breakout);
    }
    // returns "SHOW_CUSTOM_ACTIONS" if targetText is "EDITING"
    if (TextUtils.equals(targetValue, getContext().getString(R.string.shortcut_value_editing))) {
      return getContext().getString(R.string.shortcut_value_show_custom_actions);
    }

    return targetValue;
  }

  public String getDefaultValue() {
    return initialValue;
  }

  /** Returns the text of the action for the current preference value. */
  private String getCurrentActionText() {
    if (!isEnabled() && summaryWhenDisabled != null) {
      return summaryWhenDisabled;
    }
    String value = getCurrentValue();
    if (isAppScopedMacroAction(getContext(), value)) {
      String fallback =
          normalizeAliasValue(
              getContext(),
              SharedPreferencesUtils.getSharedPreferences(getContext())
                  .getString(PREF_GESTURE_FALLBACK_PREFIX + getKey(), null));
      String macroText = resolveActionText(value);
      String unassigned = getContext().getString(R.string.shortcut_value_unassigned);
      if (fallback != null && !TextUtils.equals(fallback, unassigned)) {
        return getContext()
            .getString(
                R.string.shortcut_two_actions_summary,
                resolveActionText(fallback),
                macroText);
      }
      return macroText;
    }
    return resolveActionText(value);
  }

  private String resolveActionText(@Nullable String value) {
    if (value != null && value.startsWith(OPEN_APP_PREFIX)) {
      return GestureShortcutMapping.getActionString(getContext(), value);
    }
    Optional<ActionItem> item =
        items.stream().filter((s) -> TextUtils.equals(s.value, value)).findFirst();
    if (item.isPresent()) {
      return item.get().text;
    }
    LogUtils.w(TAG, "%s - Can't find the value from supported action list.", getTitle());
    return getContext().getResources().getString(R.string.shortcut_unassigned);
  }

  private void populateActionItems() {
    ImmutableList.Builder<ActionItem> builder = ImmutableList.builder();
    builder.add(
        new ActionItem(
            getContext().getResources().getString(R.string.shortcut_unassigned),
            getContext().getResources().getString(R.string.shortcut_value_unassigned),
            TYPE_ACTION_ITEM));
    addActionItemsToList(builder, createBasicNavigation());
    for (NavigationGestureActions.Category category : NavigationGestureActions.CATEGORIES) {
      addActionItemsToList(builder, createNavigationCategory(category));
    }
    addActionItemsToList(builder, createSystemActions());
    addActionItemsToList(builder, createReadingControl());
    addActionItemsToList(builder, createMenuControl());
    addActionItemsToList(builder, createTextEditing());
    addActionItemsToList(builder, createSpecialFeatures());
    addActionItemsToList(builder, createMacrosCategory());
    items = builder.build();
  }

  private static void addActionItemsToList(
      ImmutableList.Builder<ActionItem> builder, ImmutableList<ActionItem> items) {
    // Skips if only has title without any items.
    if ((items.size() == 1) && (items.get(0).viewType == TYPE_TITLE)) {
      return;
    }
    builder.addAll(items);
  }

  private ImmutableList<ActionItem> createBasicNavigation() {
    ImmutableList.Builder<ActionItem> builder =
        createActionListBuilder(
            R.string.shortcut_title_basic_navigation,
            R.array.shortcut_basic_navigation,
            R.array.shortcut_value_basic_navigation);
    Resources resources = getContext().getResources();

    // TODO: Remove scroll left/right/up/down once 2-finger pass through is ready.
    if (FeatureSupport.isMultiFingerGestureSupported() && !FormFactorUtils.isAndroidWear()) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_scroll_up),
              resources.getString(R.string.shortcut_value_scroll_up),
              TYPE_ACTION_ITEM));
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_scroll_down),
              resources.getString(R.string.shortcut_value_scroll_down),
              TYPE_ACTION_ITEM));
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_scroll_left),
              resources.getString(R.string.shortcut_value_scroll_left),
              TYPE_ACTION_ITEM));
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_scroll_right),
              resources.getString(R.string.shortcut_value_scroll_right),
              TYPE_ACTION_ITEM));
    }

    if (FeatureFlagReader.enableTableNavigation(getContext())) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_row_up),
              resources.getString(R.string.shortcut_value_row_up),
              TYPE_ACTION_ITEM));
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_row_down),
              resources.getString(R.string.shortcut_value_row_down),
              TYPE_ACTION_ITEM));
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_column_left),
              resources.getString(R.string.shortcut_value_column_left),
              TYPE_ACTION_ITEM));
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_column_right),
              resources.getString(R.string.shortcut_value_column_right),
              TYPE_ACTION_ITEM));
    }

    if (FeatureFlagReader.enableDoubleClickKeyboard(getContext())) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_perform_double_click_action),
              resources.getString(R.string.shortcut_value_perform_double_click_action),
              TYPE_ACTION_ITEM));
    }

    return builder.build();
  }

  private ImmutableList<ActionItem> createNavigationCategory(
      NavigationGestureActions.Category category) {
    ImmutableList.Builder<ActionItem> builder =
        createActionListBuilder(category.getTitleRes(), 0, 0);
    Resources resources = getContext().getResources();
    for (NavigationGestureActions.Action action : category.getActions()) {
      builder.add(
          new ActionItem(
              resources.getString(action.getLabelRes()), action.getValue(), TYPE_ACTION_ITEM));
    }
    return builder.build();
  }

  private ImmutableList<ActionItem> createSystemActions() {
    ImmutableList.Builder<ActionItem> builder =
        createActionListBuilder(
            R.string.shortcut_title_system_actions,
            R.array.shortcut_system_actions,
            R.array.shortcut_value_system_actions);
    Resources resources = getContext().getResources();
    if (FeatureSupport.supportGetSystemActions(getContext())) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_all_apps),
              resources.getString(R.string.shortcut_value_all_apps),
              TYPE_ACTION_ITEM));
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_a11y_button),
              resources.getString(R.string.shortcut_value_a11y_button),
              TYPE_ACTION_ITEM));
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_a11y_button_long_press),
              resources.getString(R.string.shortcut_value_a11y_button_long_press),
              TYPE_ACTION_ITEM));
    }
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_take_screenshot),
              resources.getString(R.string.shortcut_value_take_screenshot),
              TYPE_ACTION_ITEM));
    }
    return builder.build();
  }

  private ImmutableList<ActionItem> createReadingControl() {
    ImmutableList.Builder<ActionItem> builder =
        createActionListBuilder(
            R.string.shortcut_title_reading_control,
            R.array.shortcut_reading_control,
            R.array.shortcut_value_reading_control);
    if (FeatureFlagReader.enableTextFormattingInline(getContext())) {
      Resources resources = getContext().getResources();
      builder.add(
          new ActionItem(
              resources.getString(R.string.title_switch_text_formatting),
              resources.getString(R.string.shortcut_value_control_text_formatting),
              TYPE_ACTION_ITEM));
    }
    if (FeatureFlagReader.enableTextFormattingSummary(getContext())) {
      Resources resources = getContext().getResources();
      builder.add(
          new ActionItem(
              resources.getString(R.string.title_text_formatting_menu),
              resources.getString(R.string.shortcut_value_describe_text_formatting),
              TYPE_ACTION_ITEM));
    }
    builder.add(
        new ActionItem(
            getContext().getString(R.string.shortcut_read_clipboard),
            getContext().getString(R.string.shortcut_value_read_clipboard),
            TYPE_ACTION_ITEM));
    return builder.build();
  }

  private ImmutableList<ActionItem> createMenuControl() {
    return createActionListBuilder(
            R.string.shortcut_title_menu_control,
            R.array.shortcut_menu_control,
            R.array.shortcut_value_menu_control)
        .build();
  }

  private ImmutableList<ActionItem> createTextEditing() {
    ImmutableList.Builder<ActionItem> builder =
        createActionListBuilder(
            R.string.shortcut_title_text_editing,
            R.array.shortcut_text_editing,
            R.array.shortcut_value_text_editing);
    Resources resources = getContext().getResources();
    if (FeatureSupport.supportSwitchToInputMethod() && !FormFactorUtils.isAndroidWear()) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_braille_keyboard),
              resources.getString(R.string.shortcut_value_braille_keyboard),
              TYPE_ACTION_ITEM));
    }

    // EDITING is an alias of SHOW_CUSTOM_ACTIONS in VieTalk. Keep the saved-value
    // compatibility mapping in getCurrentValue(), but show only one menu action.
    ImmutableList<ActionItem> allItems = builder.build();
    ImmutableList.Builder<ActionItem> filtered = ImmutableList.builder();
    String editingValue = resources.getString(R.string.shortcut_value_editing);
    for (ActionItem item : allItems) {
      if (!TextUtils.equals(item.value, editingValue)) {
        filtered.add(item);
      }
    }
    return filtered.build();
  }

  private ImmutableList<ActionItem> createSpecialFeatures() {
    ImmutableList.Builder<ActionItem> builder =
        createActionListBuilder(R.string.shortcut_title_special_features, 0, 0);
    Resources resources = getContext().getResources();

    if (FeatureSupport.supportMediaControls()) {
      // Due to the PH flag should controls the default 2-fingers double tap actions as well but the
      // default is set in xml which does not apply for PH flag. This is a trick that it always
      // invoke voice input + media control action but in the case the flag is false, this action
      // only direct to media control. This design makes we can use the PH flag to control on the
      // air without duplicating xml file.
      builder.add(
          new ActionItem(
              resources.getString(
                  FeatureFlagReader.enableVoiceDictationShortcut(getContext())
                      ? R.string.shortcut_media_control_or_voice_input
                      : R.string.shortcut_media_control),
              resources.getString(R.string.shortcut_value_media_control_or_voice_input),
              TYPE_ACTION_ITEM));

      if (FeatureFlagReader.enableVoiceDictationShortcut(getContext())) {
        builder.add(
            new ActionItem(
                resources.getString(R.string.shortcut_media_control),
                resources.getString(R.string.shortcut_value_media_control),
                TYPE_ACTION_ITEM));
      }

      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_media_stop),
              resources.getString(R.string.shortcut_value_media_stop),
              TYPE_ACTION_ITEM));
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_media_previous),
              resources.getString(R.string.shortcut_value_media_previous),
              TYPE_ACTION_ITEM));
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_media_next),
              resources.getString(R.string.shortcut_value_media_next),
              TYPE_ACTION_ITEM));
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_media_rewind),
              resources.getString(R.string.shortcut_value_media_rewind),
              TYPE_ACTION_ITEM));
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_media_fast_forward),
              resources.getString(R.string.shortcut_value_media_fast_forward),
              TYPE_ACTION_ITEM));
    }

    if (FeatureFlagReader.enableVoiceDictationShortcut(getContext())) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_voice_input),
              resources.getString(R.string.shortcut_value_voice_input),
              TYPE_ACTION_ITEM));
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_voice_spelling_input),
              resources.getString(R.string.shortcut_value_voice_spelling_input),
              TYPE_ACTION_ITEM));
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_focus_edit_box_or_voice_input),
              resources.getString(R.string.shortcut_value_focus_edit_box_or_voice_input),
              TYPE_ACTION_ITEM));
    }

    builder.add(
        new ActionItem(
            resources.getString(R.string.shortcut_increase_volume),
            resources.getString(R.string.shortcut_value_increase_volume),
            TYPE_ACTION_ITEM));

    builder.add(
        new ActionItem(
            resources.getString(R.string.shortcut_decrease_volume),
            resources.getString(R.string.shortcut_value_decrease_volume),
            TYPE_ACTION_ITEM));

    builder.add(
        new ActionItem(
            resources.getString(R.string.shortcut_increase_volume_or_answer_call),
            resources.getString(R.string.shortcut_value_increase_volume_or_answer_call),
            TYPE_ACTION_ITEM));

    builder.add(
        new ActionItem(
            resources.getString(R.string.shortcut_decrease_volume_or_end_call),
            resources.getString(R.string.shortcut_value_decrease_volume_or_end_call),
            TYPE_ACTION_ITEM));

    if (!FormFactorUtils.isAndroidWear()) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_open_app),
              VALUE_OPEN_APP_PICKER,
              TYPE_ACTION_ITEM));
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_expand_see_more),
              resources.getString(R.string.shortcut_value_expand_see_more),
              TYPE_ACTION_ITEM));
    }

    if (TalkbackFeatureSupport.supportSpeechRecognize()) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_voice_commands),
              resources.getString(R.string.shortcut_value_voice_commands),
              TYPE_ACTION_ITEM));
    }

    if (!FormFactorUtils.isAndroidWear()) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.title_show_screen_search),
              resources.getString(R.string.shortcut_value_screen_search),
              TYPE_ACTION_ITEM));
    }

    if (!FormFactorUtils.isAndroidWear() && !FormFactorUtils.isAndroidTv()) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.title_simulated_screen_lock),
              resources.getString(R.string.shortcut_value_simulated_screen_lock),
              TYPE_ACTION_ITEM));
    }

    builder.add(
        new ActionItem(
            resources.getString(R.string.title_show_hide_screen),
            resources.getString(R.string.shortcut_value_show_hide_screen),
            TYPE_ACTION_ITEM));

    builder.add(
        new ActionItem(
            resources.getString(R.string.title_pause_backtalk),
            resources.getString(R.string.shortcut_value_pause_backtalk),
            TYPE_ACTION_ITEM));

    if (FeatureSupport.supportPassthrough()) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_pass_through_next),
              resources.getString(R.string.shortcut_value_pass_through_next_gesture),
              TYPE_ACTION_ITEM));
    }

    SharedPreferences preferences = SharedPreferencesUtils.getSharedPreferences(getContext());
    if (preferences.getBoolean(resources.getString(R.string.pref_tree_debug_key), false)) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_print_node_tree),
              resources.getString(R.string.shortcut_value_print_node_tree),
              TYPE_ACTION_ITEM));
    }

    if (preferences.getBoolean(resources.getString(R.string.pref_performance_stats_key), false)) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_print_performance_stats),
              resources.getString(R.string.shortcut_value_print_performance_stats),
              TYPE_ACTION_ITEM));
    }

    builder.add(
        new ActionItem(
            resources.getString(R.string.shortcut_show_custom_actions),
            resources.getString(R.string.shortcut_value_show_custom_actions),
            TYPE_ACTION_ITEM));

    if (FeatureSupport.supportBrailleDisplay(getContext())) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_braille_display_settings),
              resources.getString(R.string.shortcut_value_braille_display_settings),
              TYPE_ACTION_ITEM));
    }

    builder.add(
        new ActionItem(
            resources.getString(R.string.shortcut_tutorial),
            resources.getString(R.string.shortcut_value_tutorial),
            TYPE_ACTION_ITEM));

    // TODO: We hide it for phone because the announcement is too verbose upon wakeup.
    //  making it not as helpful as wear devices. After we have overall review of speaking time on
    //  phone and fix all technical issues, we would reopen it for phones.
    if (FormFactorUtils.isAndroidWear()) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_control_speak_time),
              resources.getString(R.string.shortcut_value_control_telling_time),
              TYPE_ACTION_ITEM));
    }

    if (FeatureFlagReader.enableAnnounceBatteryState(getContext())) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_announce_battery_state),
              resources.getString(R.string.shortcut_value_announce_battery_state),
              TYPE_ACTION_ITEM));
    }

    builder.add(
        new ActionItem(
            resources.getString(R.string.shortcut_announce_status),
            resources.getString(R.string.shortcut_value_announce_status),
            TYPE_ACTION_ITEM));

    builder.add(
        new ActionItem(
            resources.getString(R.string.shortcut_inspect_item),
            resources.getString(R.string.shortcut_value_inspect_item),
            TYPE_ACTION_ITEM));

    builder.add(
        new ActionItem(
            resources.getString(R.string.shortcut_copy_screen_tree),
            resources.getString(R.string.shortcut_value_copy_screen_tree),
            TYPE_ACTION_ITEM));

    builder.add(
        new ActionItem(
            resources.getString(R.string.shortcut_toggle_scripts),
            resources.getString(R.string.shortcut_value_toggle_scripts),
            TYPE_ACTION_ITEM));

    builder.add(
        new ActionItem(
            resources.getString(R.string.shortcut_translate_focus),
            resources.getString(R.string.shortcut_value_translate_focus),
            TYPE_ACTION_ITEM));

    builder.add(
        new ActionItem(
            resources.getString(R.string.shortcut_open_macros),
            resources.getString(R.string.shortcut_value_open_macros),
            TYPE_ACTION_ITEM));

    builder.add(
        new ActionItem(
            resources.getString(R.string.shortcut_ai_assistant),
            resources.getString(R.string.shortcut_value_ai_assistant),
            TYPE_ACTION_ITEM));

    builder.add(
        new ActionItem(
            resources.getString(R.string.shortcut_virtual_screen),
            resources.getString(R.string.shortcut_value_virtual_screen),
            TYPE_ACTION_ITEM));

    if (FeatureFlagReader.enableAnnounceCurrentTimeAndDate(getContext())) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_announce_current_time_and_date),
              resources.getString(R.string.shortcut_value_announce_current_time_and_date),
              TYPE_ACTION_ITEM));
    }

    if (FeatureFlagReader.enableAnnounceCurrentTitle(getContext())) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_announce_current_title),
              resources.getString(R.string.shortcut_value_announce_current_title),
              TYPE_ACTION_ITEM));
    }

    if (FeatureFlagReader.enableAnnouncePhoneticPronunciation(getContext())) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_announce_phonetic_pronunciation),
              resources.getString(R.string.shortcut_value_announce_phonetic_pronunciation),
              TYPE_ACTION_ITEM));
    }

    if (FeatureFlagReader.enableSpeechPitchKeyboard(getContext())) {
      builder
          .add(
              new ActionItem(
                  resources.getString(R.string.shortcut_speech_pitch_decrease),
                  resources.getString(R.string.shortcut_value_speech_pitch_decrease),
                  TYPE_ACTION_ITEM))
          .add(
              new ActionItem(
                  resources.getString(R.string.shortcut_speech_pitch_increase),
                  resources.getString(R.string.shortcut_value_speech_pitch_increase),
                  TYPE_ACTION_ITEM));
    }

    if (FeatureFlagReader.enableSpeechRateKeyboard(getContext())) {
      builder
          .add(
              new ActionItem(
                  resources.getString(R.string.shortcut_speech_rate_decrease),
                  resources.getString(R.string.shortcut_value_speech_rate_decrease),
                  TYPE_ACTION_ITEM))
          .add(
              new ActionItem(
                  resources.getString(R.string.shortcut_speech_rate_increase),
                  resources.getString(R.string.shortcut_value_speech_rate_increase),
                  TYPE_ACTION_ITEM));
    }

    if (!FormFactorUtils.isAndroidWear()) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_practice_gestures),
              resources.getString(R.string.shortcut_value_practice_gestures),
              TYPE_ACTION_ITEM));
    }

    if (GestureReporter.ENABLED && SettingsUtils.allowLinksOutOfSettings(getContext())) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_report_gesture),
              resources.getString(R.string.shortcut_value_report_gesture),
              TYPE_ACTION_ITEM));
    }

    if (FeatureSupport.supportBrailleDisplay(getContext())
        && FeatureFlagReader.useGestureBrailleDisplayOnOff(getContext())) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_toggle_braille_display),
              resources.getString(R.string.shortcut_value_toggle_braille_display),
              TYPE_ACTION_ITEM));
    }

    if (ImageCaptioner.supportsImageCaption(getContext())) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.title_image_caption),
              resources.getString(R.string.shortcut_value_describe_image),
              TYPE_ACTION_ITEM));
      if (GeminiConfiguration.screenOverviewEnabled(getContext())) {
        builder.add(
            new ActionItem(
                resources.getString(R.string.title_summarize_view),
                resources.getString(R.string.shortcut_value_screen_overview),
                TYPE_ACTION_ITEM));
      }
    }

    return builder.build();
  }

  private ImmutableList<ActionItem> createMacrosCategory() {
    ImmutableList.Builder<ActionItem> builder = ImmutableList.builder();
    Resources resources = getContext().getResources();
    builder.add(new ActionItem(resources.getString(R.string.title_pref_macros), TYPE_TITLE));
    String current = getCurrentValue();
    String fallback =
        SharedPreferencesUtils.getSharedPreferences(getContext())
            .getString(PREF_GESTURE_FALLBACK_PREFIX + getKey(), null);
    String unassigned = resources.getString(R.string.shortcut_value_unassigned);
    boolean hasMacro = current != null && current.startsWith("MACRO:");
    boolean hasGlobalAction =
        (!hasMacro && current != null && !TextUtils.equals(current, unassigned))
            || (hasMacro && fallback != null && !TextUtils.equals(fallback, unassigned));
    if (hasGlobalAction) {
      builder.add(new ActionItem(resources.getString(R.string.shortcut_macro_dual_note), "", TYPE_NOTE));
    }
    if (hasMacro) {
      builder.add(
          new ActionItem(
              resources.getString(R.string.shortcut_detach_macro),
              VALUE_DETACH_MACRO,
              TYPE_ACTION_ITEM));
    }
    for (Macro macro : MacroStore.getAll(getContext())) {
      builder.add(
          new ActionItem(
              macro.getName(),
              "MACRO:" + macro.getId(),
              TYPE_ACTION_ITEM));
    }
    return builder.build();
  }

  private ImmutableList.Builder<ActionItem> createActionListBuilder(
      int titleId, int shortcutId, int valueId) {
    ImmutableList.Builder<ActionItem> builder = ImmutableList.builder();
    Resources resources = getContext().getResources();
    builder.add(new ActionItem(resources.getString(titleId), TYPE_TITLE));
    if (shortcutId != 0) {
      builder.addAll(
          ActionItem.createItemsFromArray(
              resources.getStringArray(shortcutId), resources.getStringArray(valueId)));
    }
    return builder;
  }

  /**
   * Represents a TalkBack action item. It implements {@link Parcelable} to pass the value by
   * arguments of a fragment.
   */
  public static final class ActionItem implements Parcelable {
    public static final Parcelable.Creator<ActionItem> CREATOR =
        new Parcelable.Creator<ActionItem>() {
          @Override
          public ActionItem createFromParcel(Parcel in) {
            String text = in.readString();
            String value = in.readString();
            int viewType = in.readInt();
            return new ActionItem(text, value, viewType);
          }

          @Override
          public ActionItem[] newArray(int size) {
            return new ActionItem[size];
          }
        };

    private static final String ACTION_NO_VALUE = "";
    final String text;
    final String value;
    @ActionViewType final int viewType;

    ActionItem(String text, @ActionViewType int viewType) {
      this(text, ACTION_NO_VALUE, viewType);
    }

    ActionItem(String text, String value, @ActionViewType int viewType) {
      this.text = text;
      this.value = value;
      this.viewType = viewType;
    }

    @Override
    public int describeContents() {
      return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
      dest.writeString(text);
      dest.writeString(value);
      dest.writeInt(viewType);
    }

    private static ImmutableList<ActionItem> createItemsFromArray(String[] texts, String[] values) {
      if (texts.length != values.length) {
        LogUtils.e(TAG, "createItemsFromArray : Length doesn't match.");
        return ImmutableList.of();
      }

      if (texts.length == 0) {
        LogUtils.e(TAG, "createItemsFromArray : Empty array");
        return ImmutableList.of();
      }

      ImmutableList.Builder<ActionItem> listBuilder = ImmutableList.builder();
      for (int i = 0; i < texts.length; ++i) {
        listBuilder.add(new ActionItem(texts[i], values[i], TYPE_ACTION_ITEM));
      }
      return listBuilder.build();
    }

    @Override
    public String toString() {
      return "ActionItem={ "
          + StringBuilderUtils.joinFields(
              StringBuilderUtils.optionalText("title", text),
              StringBuilderUtils.optionalText("value", value),
              StringBuilderUtils.optionalInt("viewType", viewType, /* defaultValue= */ -1))
          + "}";
    }
  }
}
