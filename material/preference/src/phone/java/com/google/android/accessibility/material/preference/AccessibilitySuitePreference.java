/*
 * Copyright (C) 2022 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.android.accessibility.material.preference;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.preference.Preference;
import androidx.preference.PreferenceViewHolder;
import org.checkerframework.checker.nullness.qual.Nullable;

/** The class is used to inherit the {@link Preference} for the phone platform. */
public class AccessibilitySuitePreference extends Preference {
  public AccessibilitySuitePreference(Context context) {
    super(context);
  }

  public AccessibilitySuitePreference(Context context, @Nullable AttributeSet attrs) {
    super(context, attrs);
  }

  @Override
  public void onBindViewHolder(PreferenceViewHolder holder) {
    super.onBindViewHolder(holder);
    if (!isSelectable()) {
      View view = holder.itemView;
      view.post(
          () -> {
            AccessibilityDelegateCompat current = ViewCompat.getAccessibilityDelegate(view);
            if (current instanceof NonSelectablePreferenceDelegate) {
              current = ((NonSelectablePreferenceDelegate) current).inner;
            }
            ViewCompat.setAccessibilityDelegate(
                view, new NonSelectablePreferenceDelegate(current));
          });
    }
  }

  private static class NonSelectablePreferenceDelegate extends AccessibilityDelegateCompat {
    private final @Nullable AccessibilityDelegateCompat inner;

    NonSelectablePreferenceDelegate(@Nullable AccessibilityDelegateCompat inner) {
      this.inner = inner;
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfoCompat info) {
      if (inner != null) {
        inner.onInitializeAccessibilityNodeInfo(host, info);
      } else {
        super.onInitializeAccessibilityNodeInfo(host, info);
      }
      info.setCollectionItemInfo(null);
    }
  }

  /** Inform the preference which should be updated with its content changed */
  @Override
  public void notifyChanged() {
    super.notifyChanged();
  }
}
