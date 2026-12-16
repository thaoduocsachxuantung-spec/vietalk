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

import static com.google.android.accessibility.talkback.preference.base.GestureListPreference.OPEN_APP_PREFIX;
import static com.google.android.accessibility.talkback.preference.base.GestureListPreference.PREF_GESTURE_FALLBACK_PREFIX;
import static com.google.android.accessibility.talkback.preference.base.GestureListPreference.TYPE_ACTION_ITEM;
import static com.google.android.accessibility.talkback.preference.base.GestureListPreference.TYPE_NOTE;
import static com.google.android.accessibility.talkback.preference.base.GestureListPreference.TYPE_TITLE;
import static com.google.android.accessibility.talkback.preference.base.GestureListPreference.VALUE_OPEN_APP_PICKER;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import androidx.appcompat.app.AlertDialog;
import android.os.Bundle;
import android.os.Parcelable;
import androidx.fragment.app.FragmentActivity;
import androidx.fragment.app.FragmentManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.RecyclerView.LayoutManager;
import androidx.recyclerview.widget.RecyclerView.Recycler;
import androidx.recyclerview.widget.RecyclerView.State;
import android.text.TextUtils;
import android.view.View;
import androidx.annotation.NonNull;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.CollectionInfoCompat;
import androidx.preference.Preference;
import androidx.preference.Preference.OnPreferenceClickListener;
import androidx.preference.PreferenceScreen;
import com.google.android.accessibility.material.preference.AccessibilitySuitePreferenceCategory;
import com.google.android.accessibility.material.preference.AccessibilitySuiteRadioButtonPreference;
import com.google.android.accessibility.talkback.R;
import com.google.android.accessibility.talkback.preference.base.GestureListPreference.ActionItem;
import com.google.android.accessibility.utils.PreferenceSettingsUtils;
import com.google.android.accessibility.utils.SharedPreferencesUtils;
import com.google.android.libraries.accessibility.utils.log.LogUtils;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * A fragment contains a customized list view for TalkBack supported actions.
 *
 * <p>Note: This class is only for Phone.
 */
public class GesturePreferenceFragmentCompat extends TalkbackBaseFragment {
  private static final String TAG = "GesturePreferenceFragmentCompat";

  private static final String GESTURE_TITLE = "GESTURE_TITLE";
  private static final String GESTURE_INITIAL_VALUE = "GESTURE_INITIAL_VALUE";
  private static final String GESTURE_ACTION_ITEMS = "GESTURE_ACTION_ITEMS";

  private Parcelable[] items;
  private CharSequence title;
  private String initialValue;
  private String preferenceKey;

  private final OnPreferenceClickListener onPreferenceClickListener =
      new OnPreferenceClickListener() {
        @Override
        public boolean onPreferenceClick(Preference preference) {

          ActionItem item = (ActionItem) items[preference.getOrder()];
          boolean checked = TextUtils.equals(item.value, initialValue);
          if (checked) {
            // The selected action is clicked again and it is going to be unchecked. We should
            // return false to ignore it and don't set the value to targetGestureListPreference.
            popBackStack();
            return false;
          }

          if (VALUE_OPEN_APP_PICKER.equals(item.value)) {
            showOpenAppPickerDialog();
            return true;
          }
          GestureListPreference.applySelectedAction(
              getContext(), preferenceKey, initialValue, item.value);
          popBackStack();
          return true;
        }
      };

  private void showOpenAppPickerDialog() {
    Context context = getContext();
    if (context == null) {
      return;
    }
    PackageManager pm = context.getPackageManager();
    Intent mainIntent = new Intent(Intent.ACTION_MAIN, null);
    mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);
    java.util.List<ResolveInfo> resolveInfos = pm.queryIntentActivities(mainIntent, 0);
    java.util.LinkedHashMap<String, String> pkgToLabel = new java.util.LinkedHashMap<>();
    for (ResolveInfo info : resolveInfos) {
      if (info.activityInfo == null || info.activityInfo.packageName == null) {
        continue;
      }
      String pkg = info.activityInfo.packageName;
      if (pkgToLabel.containsKey(pkg)) {
        continue;
      }
      CharSequence label = info.loadLabel(pm);
      pkgToLabel.put(pkg, label != null && label.length() > 0 ? label.toString() : pkg);
    }
    java.util.List<java.util.Map.Entry<String, String>> entries =
        new java.util.ArrayList<>(pkgToLabel.entrySet());
    entries.sort((a, b) -> a.getValue().compareToIgnoreCase(b.getValue()));
    if (entries.isEmpty()) {
      return;
    }
    String[] labels = new String[entries.size()];
    String[] packages = new String[entries.size()];
    for (int i = 0; i < entries.size(); i++) {
      packages[i] = entries.get(i).getKey();
      labels[i] = entries.get(i).getValue();
    }
    new AlertDialog.Builder(context)
        .setTitle(R.string.shortcut_open_app_dialog_title)
        .setItems(
            labels,
            (dialog, which) -> {
              GestureListPreference.applySelectedAction(
                  context, preferenceKey, initialValue, OPEN_APP_PREFIX + packages[which]);
              popBackStack();
            })
        .setNegativeButton(android.R.string.cancel, null)
        .show();
  }

  private int selectedPosition;

  // Backtalk: the selected action and its category, which stays expanded when the others collapse.
  @Nullable private Preference selectedPreference;
  @Nullable private AccessibilitySuitePreferenceCategory selectedCategory;

  /** Creates the fragment from given {@link GestureListPreference}. */
  @Nullable
  public static GesturePreferenceFragmentCompat create(GestureListPreference preference) {
    // Do nothing.
    return null;
  }

  public static Bundle createBundleForFragmentArguments(GestureListPreference preference) {
    Bundle bundle = new Bundle();
    bundle.putString(ARG_PREFERENCE_ROOT, preference.getKey());
    bundle.putCharSequence(GESTURE_TITLE, preference.getTitle());
    bundle.putString(GESTURE_INITIAL_VALUE, preference.getCurrentValue());
    bundle.putParcelableArray(GESTURE_ACTION_ITEMS, preference.getActionItems());
    return bundle;
  }

  @Override
  public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
    super.onViewCreated(view, savedInstanceState);
    if (savedInstanceState == null) {
      // We post a runnable to scroll to the selected position in the 1st time.
      scrollToSelectedPosition();
    }
  }

  @NonNull
  @Override
  public LayoutManager onCreateLayoutManager() {
    return new LinearLayoutManager(requireContext()) {
      @Override
      public int getSelectionModeForAccessibility(
          @NonNull Recycler recycler, @NonNull State state) {
        return CollectionInfoCompat.SELECTION_MODE_SINGLE;
      }
    };
  }

  /** Pops back the fragment and restores the a11y importance attribute for the parent fragment. */
  private void popBackStack() {
    FragmentActivity activity = getActivity();
    if (activity == null) {
      return;
    }
    FragmentManager fragmentManager = getParentFragmentManager();
    fragmentManager.popBackStackImmediate();
    if (fragmentManager.getBackStackEntryCount() == 0) {
      activity.finish();
    }
  }

  @Override
  protected CharSequence getTitle() {
    return title;
  }

  @Override
  public void onCreatePreferences(@Nullable Bundle savedInstanceState, @Nullable String rootKey) {
    Bundle bundle = getArguments();
    if (bundle == null) {
      throw new IllegalArgumentException();
    }
    title = bundle.getCharSequence(GESTURE_TITLE);
    initialValue = bundle.getString(GESTURE_INITIAL_VALUE);
    items = bundle.getParcelableArray(GESTURE_ACTION_ITEMS);
    preferenceKey = rootKey;

    PreferenceSettingsUtils.setPreferenceScreen(this, createPreferenceScreen());
    collapseActionCategories();
  }

  /**
   * Backtalk: makes each category of actions a collapsed group, as the gestures are, so that the
   * list is quick to move through. The category of the selected action starts expanded. The first
   * category has no title, and holds the action that unassigns the gesture, so it stays as it is.
   */
  private void collapseActionCategories() {
    PreferenceScreen screen = getPreferenceScreen();
    Context context = getContext();
    if (screen == null || context == null) {
      return;
    }
    for (int i = 0; i < screen.getPreferenceCount(); i++) {
      Preference preference = screen.getPreference(i);
      if (preference instanceof AccessibilitySuitePreferenceCategory
          && !TextUtils.isEmpty(preference.getTitle())) {
        AccessibilitySuitePreferenceCategory category =
            (AccessibilitySuitePreferenceCategory) preference;
        category.setCollapsible(
            context.getString(R.string.category_collapsed),
            context.getString(R.string.category_expanded));
        category.setCollapsed(category != selectedCategory);
      }
    }
  }

  private PreferenceScreen createPreferenceScreen() {
    PreferenceScreen preferenceScreen = getPreferenceManager().createPreferenceScreen(getContext());
    Context context = getContext();

    AccessibilitySuitePreferenceCategory category = null;
    String fallbackValue =
        SharedPreferencesUtils.getSharedPreferences(context)
            .getString(PREF_GESTURE_FALLBACK_PREFIX + preferenceKey, null);
    ActionItem item;
    for (int order = 0; order < items.length; order++) {
      item = (ActionItem) items[order];
      switch (item.viewType) {
        case TYPE_TITLE -> {
          category = new AccessibilitySuitePreferenceCategory(getContext());
          category.setTitle(item.text);
          preferenceScreen.addPreference(category);
        }
        case TYPE_NOTE -> {
          Preference notePreference = new Preference(context);
          notePreference.setSummary(item.text);
          notePreference.setSelectable(false);
          notePreference.setSingleLineTitle(false);
          notePreference.setOrder(order);
          if (category == null) {
            category = new AccessibilitySuitePreferenceCategory(getContext());
            preferenceScreen.addPreference(category);
          }
          category.addPreference(notePreference);
        }
        case TYPE_ACTION_ITEM -> {
          AccessibilitySuiteRadioButtonPreference radioButtonPreference =
              new AccessibilitySuiteRadioButtonPreference(context);
          String openAppAction =
              initialValue != null && initialValue.startsWith(OPEN_APP_PREFIX)
                  ? initialValue
                  : (fallbackValue != null && fallbackValue.startsWith(OPEN_APP_PREFIX)
                      ? fallbackValue
                      : null);
          boolean isOpenAppPicker = VALUE_OPEN_APP_PICKER.equals(item.value);
          radioButtonPreference.setTitle(
              isOpenAppPicker && openAppAction != null
                  ? com.google.android.accessibility.talkback.gesture.GestureShortcutMapping
                      .getActionString(context, openAppAction)
                  : item.text);
          boolean checked =
              TextUtils.equals(item.value, initialValue)
                  || (fallbackValue != null && TextUtils.equals(item.value, fallbackValue))
                  || (isOpenAppPicker && openAppAction != null);
          radioButtonPreference.setChecked(checked);
          radioButtonPreference.setOnPreferenceClickListener(onPreferenceClickListener);
          radioButtonPreference.setOrder(order);
          radioButtonPreference.setSingleLineTitle(false);
          if (category == null) {
            // We create a category without title to add the beginning preference (e.g., "Tap to
            // assign").
            category = new AccessibilitySuitePreferenceCategory(getContext());
            preferenceScreen.addPreference(category);
          }
          radioButtonPreference.setKey(item.text);
          category.addPreference(radioButtonPreference);
          if (checked) {
            selectedPosition = order;
            selectedPreference = radioButtonPreference;
            selectedCategory = category;
          }
          radioButtonPreference.setRequestInitialAccessibilityFocus(checked);
        }
        default -> {}
      }
    }

    return preferenceScreen;
  }

  private int getSelectedPositionInAdapter() {
    // In SettingsBasePreferenceFragment, it has an unknown item in the beginning for the
    // RecyclerView. So, we offset one position for the selected preference.
    return selectedPosition + 1;
  }

  private void scrollToSelectedPosition() {
    // Backtalk: collapsed categories hide actions, so the position is found by the list itself.
    if (selectedPreference != null) {
      scrollToPreference(selectedPreference);
      return;
    }
    RecyclerView recyclerView = getListView();
    if (recyclerView == null) {
      LogUtils.w(TAG, "RecyclerView has been cleared.");
      return;
    }

    LinearLayoutManager linearLayoutManager = (LinearLayoutManager) recyclerView.getLayoutManager();
    if (linearLayoutManager != null) {
      linearLayoutManager.scrollToPositionWithOffset(getSelectedPositionInAdapter(), 0);
    }
  }
}
