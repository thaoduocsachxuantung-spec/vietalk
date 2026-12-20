/*
 * Copyright (C) 2015 The Android Open Source Project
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

package com.google.android.accessibility.utils.traversal;

import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import com.google.android.accessibility.utils.NodeOverrides;
import com.google.android.libraries.accessibility.utils.log.LogUtils;
import com.google.common.collect.Iterables;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/** Tree that represents Accessibility node hierarchy. It lets reorder the structure of the tree. */
public class WorkingTree {

  private static final String TAG = "WorkingTree";

  private final AccessibilityNodeInfoCompat node;
  private @Nullable WorkingTree parent;
  private final List<WorkingTree> children = new ArrayList<>();

  public WorkingTree(@NonNull AccessibilityNodeInfoCompat node, @Nullable WorkingTree parent) {
    this.node = node;
    this.parent = parent;
  }

  public @NonNull AccessibilityNodeInfoCompat getNode() {
    return node;
  }

  public @Nullable WorkingTree getParent() {
    return parent;
  }

  public void setParent(@Nullable WorkingTree parent) {
    this.parent = parent;
  }

  public void addChild(WorkingTree node) {
    children.add(node);
  }

  public boolean removeChild(WorkingTree child) {
    return children.remove(child);
  }

  /** Checks whether subTree is a descendant of this WorkingTree node. */
  public boolean hasDescendant(@Nullable WorkingTree tree) {
    // Compare WorkingTree references, not AccessibilityNodeInfoCompat.equals: within one
    // traversal tree each node has exactly one WorkingTree, and node.equals() is expensive
    // enough to stall the main thread on large trees. The visited set bounds the walk when
    // the target's ancestor chain contains a loop (created by earlier reorder moves), so
    // this returns false instead of looping forever on the main thread.
    Set<WorkingTree> visited = Collections.newSetFromMap(new IdentityHashMap<>());
    for (WorkingTree subTree = tree; subTree != null; subTree = subTree.getParent()) {
      if (subTree == this) {
        return true;
      }
      if (!visited.add(subTree)) {
        LogUtils.w(TAG, "Looped ancestors line in hasDescendant target chain");
        return false;
      }
    }

    return false;
  }

  /** Checks whether subTree is a descendant of this WorkingTree node. */
  public boolean ancestorsHaveLoop() {
    Set<WorkingTree> visitedNodes = Collections.newSetFromMap(new IdentityHashMap<>());

    // For each ancestor node...
    for (WorkingTree workNode = this; workNode != null; workNode = workNode.getParent()) {
      if (!visitedNodes.add(workNode)) {
        return true;
      }
    }
    return false;
  }

  public void swapChild(WorkingTree swappedChild, WorkingTree newChild) {
    int position = children.indexOf(swappedChild);
    if (position < 0) {
      LogUtils.e(TAG, "WorkingTree IllegalStateException: swap child not found");
      return;
    }

    children.set(position, newChild);
  }

  public @Nullable WorkingTree getNext() {
    if (!children.isEmpty()) {
      return children.get(0);
    }

    WorkingTree startNode = this;
    while (startNode != null) {
      WorkingTree nextSibling = startNode.getNextSibling();
      if (nextSibling != null) {
        return nextSibling;
      }

      startNode = startNode.getParent();
    }

    return null;
  }

  public @Nullable WorkingTree getNextSibling() {
    WorkingTree parent = getParent();
    if (parent == null) {
      return null;
    }

    int currentIndex = parent.children.indexOf(this);
    if (currentIndex < 0) {
      LogUtils.e(TAG, "WorkingTree IllegalStateException: swap child not found");
      return null;
    }

    currentIndex++;

    if (currentIndex >= parent.children.size()) {
      // it was last child
      return null;
    }

    return parent.children.get(currentIndex);
  }

  public @Nullable WorkingTree getPrevious() {
    WorkingTree previousSibling = getPreviousSibling();
    if (previousSibling != null) {
      return previousSibling.getLastNode();
    }

    return getParent();
  }

  public @Nullable WorkingTree getPreviousSibling() {
    WorkingTree parent = getParent();
    if (parent == null) {
      return null;
    }

    int currentIndex = parent.children.indexOf(this);
    if (currentIndex < 0) {
      LogUtils.e(TAG, "WorkingTree IllegalStateException: swap child not found");
      return null;
    }

    currentIndex--;

    if (currentIndex < 0) {
      // it was first child
      return null;
    }

    return parent.children.get(currentIndex);
  }

  public WorkingTree getLastNode() {
    WorkingTree node = this;
    while (!node.children.isEmpty()) {
      node = Iterables.getLast(node.children);
    }

    return node;
  }

  public @Nullable WorkingTree findDescendant(
      NodeOverrides.Order order, @Nullable WorkingTree excluded) {
    for (WorkingTree child : children) {
      if (child == excluded) {
        continue;
      }
      if (order.isTarget(child.node)) {
        return child;
      }
      WorkingTree found = child.findDescendant(order, excluded);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  public WorkingTree getRoot() {
    WorkingTree root = this;
    WorkingTree parent;
    while ((parent = root.getParent()) != null) {
      root = parent;
    }

    return root;
  }
}
