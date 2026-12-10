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

package com.google.android.accessibility.talkback.preference.base;

import static androidx.core.view.accessibility.AccessibilityNodeInfoCompat.CollectionInfoCompat.SELECTION_MODE_NONE;

import android.os.Bundle;
import android.view.View;
import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.CollectionInfoCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.CollectionItemInfoCompat;
import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.RecyclerViewAccessibilityDelegate;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Adjusts {@link CollectionInfoCompat} and {@link CollectionItemInfoCompat} on a {@link
 * RecyclerView} so excluded items (such as category headers or non-interactive text rows) do not
 * inflate the total count or leave gaps in the remaining items' indices.
 */
public class CollectionNumberingDelegate extends RecyclerViewAccessibilityDelegate {

  /** Determines whether the adapter item at {@code position} should be counted in the list. */
  public interface PositionPredicate {
    boolean isCounted(int position);
  }

  private final RecyclerView recyclerView;
  private final @Nullable RecyclerViewAccessibilityDelegate wrapped;
  private final PositionPredicate isCountedPosition;
  private final AccessibilityDelegateCompat itemDelegate;

  public CollectionNumberingDelegate(
      RecyclerView recyclerView,
      @Nullable RecyclerViewAccessibilityDelegate wrapped,
      PositionPredicate isCountedPosition) {
    super(recyclerView);
    this.recyclerView = recyclerView;
    this.wrapped = wrapped;
    this.isCountedPosition = isCountedPosition;
    AccessibilityDelegateCompat innerItemDelegate =
        wrapped != null ? wrapped.getItemDelegate() : super.getItemDelegate();
    this.itemDelegate = new NumberedItemDelegate(innerItemDelegate);
  }

  @Override
  public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfoCompat info) {
    if (wrapped != null) {
      wrapped.onInitializeAccessibilityNodeInfo(host, info);
    } else {
      super.onInitializeAccessibilityNodeInfo(host, info);
    }
    RecyclerView.Adapter<?> adapter = recyclerView.getAdapter();
    if (adapter == null) {
      return;
    }
    int countedRows = 0;
    int total = adapter.getItemCount();
    for (int i = 0; i < total; i++) {
      if (isCountedPosition.isCounted(i)) {
        countedRows++;
      }
    }
    CollectionInfoCompat existing = info.getCollectionInfo();
    int colCount = existing != null ? existing.getColumnCount() : 1;
    boolean hierarchical = existing != null && existing.isHierarchical();
    int selectionMode = existing != null ? existing.getSelectionMode() : SELECTION_MODE_NONE;
    info.setCollectionInfo(
        CollectionInfoCompat.obtain(countedRows, colCount, hierarchical, selectionMode));
  }

  @Override
  public AccessibilityDelegateCompat getItemDelegate() {
    return itemDelegate;
  }

  private class NumberedItemDelegate extends AccessibilityDelegateCompat {
    private final @Nullable AccessibilityDelegateCompat inner;

    NumberedItemDelegate(@Nullable AccessibilityDelegateCompat inner) {
      this.inner = inner;
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfoCompat info) {
      if (inner != null) {
        inner.onInitializeAccessibilityNodeInfo(host, info);
      } else {
        super.onInitializeAccessibilityNodeInfo(host, info);
      }
      int pos = recyclerView.getChildAdapterPosition(host);
      if (pos == RecyclerView.NO_POSITION) {
        return;
      }
      if (!isCountedPosition.isCounted(pos)) {
        info.setCollectionItemInfo(null);
        return;
      }
      int countedIndex = 0;
      for (int i = 0; i < pos; i++) {
        if (isCountedPosition.isCounted(i)) {
          countedIndex++;
        }
      }
      CollectionItemInfoCompat existing = info.getCollectionItemInfo();
      int rowSpan = existing != null ? existing.getRowSpan() : 1;
      int colIndex = existing != null ? existing.getColumnIndex() : 0;
      int colSpan = existing != null ? existing.getColumnSpan() : 1;
      boolean heading = existing != null && existing.isHeading();
      boolean selected = existing != null && existing.isSelected();
      info.setCollectionItemInfo(
          CollectionItemInfoCompat.obtain(
              countedIndex, rowSpan, colIndex, colSpan, heading, selected));
    }

    @Override
    public boolean performAccessibilityAction(View host, int action, @Nullable Bundle args) {
      if (inner != null) {
        return inner.performAccessibilityAction(host, action, args);
      }
      return super.performAccessibilityAction(host, action, args);
    }
  }
}
