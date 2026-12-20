/*
 * Copyright (C) 2026 VieTalk contributors
 * Licensed under the Apache License, Version 2.0.
 */

package com.google.android.accessibility.utils.traversal;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.view.accessibility.AccessibilityNodeInfo;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class WorkingTreeTest {

  private static WorkingTree tree(String text) {
    AccessibilityNodeInfo raw = AccessibilityNodeInfo.obtain();
    raw.setText(text);
    raw.setClassName("android.widget.TextView");
    return new WorkingTree(AccessibilityNodeInfoCompat.wrap(raw), null);
  }

  private static WorkingTree childOf(WorkingTree parent, String text) {
    WorkingTree child = tree(text);
    child.setParent(parent);
    parent.addChild(child);
    return child;
  }

  @Test
  public void hasDescendant_trueForDescendantAndSelf() {
    WorkingTree root = tree("root");
    WorkingTree child = childOf(root, "child");
    WorkingTree grandchild = childOf(child, "grandchild");

    assertTrue(root.hasDescendant(grandchild));
    assertTrue(root.hasDescendant(root));
    assertFalse(grandchild.hasDescendant(root));
  }

  @Test
  public void hasDescendant_falseForUnrelatedTree() {
    WorkingTree root = tree("root");
    WorkingTree other = tree("other");

    assertFalse(root.hasDescendant(other));
    assertFalse(root.hasDescendant(null));
  }

  @Test
  public void hasDescendant_terminatesWhenTargetChainHasLoop() {
    WorkingTree root = tree("root");
    WorkingTree a = childOf(root, "a");
    WorkingTree b = childOf(a, "b");
    // Simulate a cycle created by earlier reorder moves: b's ancestor chain loops
    // (b -> a -> root -> b). The receiver is found before the chain repeats.
    root.setParent(b);

    assertTrue(a.hasDescendant(b));
    assertTrue(b.ancestorsHaveLoop());

    // A separate looped chain not containing the receiver terminates with false.
    WorkingTree x = tree("x");
    WorkingTree y = childOf(x, "y");
    x.setParent(y);
    assertFalse(a.hasDescendant(x));
  }

  @Test
  public void hasDescendant_terminatesWhenOwnChainHasLoop() {
    WorkingTree root = tree("root");
    WorkingTree a = childOf(root, "a");
    root.setParent(a);

    assertTrue(a.ancestorsHaveLoop());
    assertTrue(a.hasDescendant(root));
  }
}
