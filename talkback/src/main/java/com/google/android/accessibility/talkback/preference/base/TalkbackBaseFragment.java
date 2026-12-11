/*
 * Copyright (C) 2021 The Android Open Source Project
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

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Bundle;
import android.view.View;
import androidx.annotation.StringRes;
import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.ViewCompat;
import androidx.preference.Preference;
import androidx.preference.PreferenceCategory;
import androidx.preference.PreferenceGroupAdapter;
import androidx.preference.PreferenceScreen;
import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.RecyclerViewAccessibilityDelegate;
import com.google.android.accessibility.material.preference.AccessibilitySuitePreferenceCategory;
import com.google.android.accessibility.talkback.R;
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger;
import com.google.android.accessibility.talkback.preference.TalkBackPreferenceFilter;
import com.google.android.accessibility.utils.preference.BasePreferencesFragment;
import org.checkerframework.checker.nullness.qual.Nullable;

/** Panel holding a set of base fragment for preferences. */
public abstract class TalkbackBaseFragment extends BasePreferencesFragment {
  private static final int INVALID_VALUE = -1;

  private final int xmlResId;

  public TalkbackBaseFragment() {
    xmlResId = INVALID_VALUE;
  }

  public TalkbackBaseFragment(int xmlResId) {
    this.xmlResId = xmlResId;
  }

  /**
   * This function is used to get the sub title which the fragment likes to show on app bar. The
   * child class implements this function and will show sub title on app bar. If the child class
   * doesn't implement this function, sub title will not show anything.
   *
   * @return The sub title of the fragment will show on app bar.
   */
  @Override
  public @Nullable CharSequence getSubTitle() {
    return null;
  }

  @Override
  public int getXmlResId() {
    return xmlResId;
  }

  /** Preferences managed by this fragment. */
  @Override
  public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
    if (xmlResId != INVALID_VALUE) {
      super.onCreatePreferences(savedInstanceState, rootKey);

      final Context context = getContext();
      if (context == null) {
        return;
      }
      TalkBackPreferenceFilter talkBackPreferenceFilter = new TalkBackPreferenceFilter(context);
      talkBackPreferenceFilter.filterPreferences(getPreferenceScreen());
    }
  }

  @Override
  public void onResume() {
    super.onResume();
    Context context = getContext();
    if (context != null) {
      String feature = getClass().getSimpleName();
      DiagnosticLogger.trackFeature(context, feature);
      DiagnosticLogger.logEvent(context, feature, "screen_opened");
    }
  }

  /**
   * Collapses every category of the screen. Call after the preferences have their final
   * visibility.
   */
  protected void collapseCategories() {
    PreferenceScreen screen = getPreferenceScreen();
    Context context = getContext();
    if (screen == null || context == null) {
      return;
    }
    for (int i = 0; i < screen.getPreferenceCount(); i++) {
      Preference preference = screen.getPreference(i);
      if (preference instanceof AccessibilitySuitePreferenceCategory) {
        ((AccessibilitySuitePreferenceCategory) preference)
            .setCollapsible(
                context.getString(R.string.category_collapsed),
                context.getString(R.string.category_expanded));
      }
    }
  }

  @Override
  public void onViewCreated(View view, @Nullable Bundle savedInstanceState) {
    super.onViewCreated(view, savedInstanceState);
    RecyclerView recyclerView = getListView();
    if (recyclerView == null) {
      return;
    }
    AccessibilityDelegateCompat current = ViewCompat.getAccessibilityDelegate(recyclerView);
    RecyclerViewAccessibilityDelegate wrapped =
        (current instanceof RecyclerViewAccessibilityDelegate)
            ? (RecyclerViewAccessibilityDelegate) current
            : null;
    recyclerView.setAccessibilityDelegateCompat(
        new CollectionNumberingDelegate(
            recyclerView,
            wrapped,
            position -> isAdapterPositionCounted(recyclerView.getAdapter(), position)));
  }

  /**
   * Returns whether the adapter item at {@code position} should be included in list numbering.
   * Excludes category headers and non-selectable preferences by default.
   */
  @SuppressLint("RestrictedApi")
  protected boolean isAdapterPositionCounted(
      RecyclerView.@Nullable Adapter<?> adapter, int position) {
    if (!(adapter instanceof PreferenceGroupAdapter)
        || position < 0
        || position >= adapter.getItemCount()) {
      return false;
    }
    Preference preference = ((PreferenceGroupAdapter) adapter).getItem(position);
    return preference != null
        && !(preference instanceof PreferenceCategory)
        && preference.isSelectable();
  }

  /** Turns a preference on or off, selecting the preference by key-resource-ID. */
  public void setEnabled(Context context, int preferenceKeyResId, boolean enable) {
    Preference preference = findPreference(context.getString(preferenceKeyResId));
    if (preference != null) {
      preference.setEnabled(enable);
    }
  }

  /** Returns the preference associated with the specified resource identifier. */
  public Preference findPreferenceByResId(@StringRes int resId) {
    return findPreference(getString(resId));
  }
}
