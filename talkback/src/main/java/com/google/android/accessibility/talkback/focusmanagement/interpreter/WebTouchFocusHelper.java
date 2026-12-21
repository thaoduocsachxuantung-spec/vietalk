/*
 * Copyright (C) 2026 VieTalk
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

package com.google.android.accessibility.talkback.focusmanagement.interpreter;

import android.graphics.Rect;
import android.os.SystemClock;
import android.text.TextUtils;
import androidx.annotation.Nullable;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils;
import com.google.android.accessibility.utils.Role;
import com.google.android.accessibility.utils.WebInterfaceUtils;

/**
 * Performs a conservative, bounded lookup inside visible WebView subtrees to find the best
 * accessibility-focusable web element at a screen touch point when the browser delays or omits the
 * child node on {@code TYPE_VIEW_HOVER_ENTER}.
 *
 * <p>Stability-first rules:
 *
 * <ul>
 *   <li>Only returns meaningful nodes (text/description/hint/actionable/heading); skips empty
 *       layout wrappers.
 *   <li>Preserves enclosing clickable/link/button containers of reasonable size so roles and
 *       double-tap actions remain accurate.
 *   <li>Stops immediately outside visible WebView subtrees or once the search budget is reached.
 * </ul>
 */
public final class WebTouchFocusHelper {

  private static final int MAX_VISITED_NODES = 160;
  private static final int MAX_DEPTH = 28;
  private static final long MAX_SEARCH_TIME_MS = 20L;
  private static final int TOUCH_SLOP_PADDING_PX = 4;
  private static final float MAX_ENCLOSING_ACTIONABLE_AREA_RATIO = 0.15f;

  private WebTouchFocusHelper() {}

  /**
   * Finds the best meaningful focusable web node containing {@code (x, y)} starting from {@code
   * startNode}. Returns {@code null} when outside a visible WebView or no suitable node is found.
   */
  public static @Nullable AccessibilityNodeInfoCompat findBestWebNodeAt(
      @Nullable AccessibilityNodeInfoCompat startNode, int x, int y) {
    if (startNode == null) {
      return null;
    }
    SearchState state = new SearchState(SystemClock.uptimeMillis() + MAX_SEARCH_TIME_MS);
    boolean startsInWeb = isWebNode(startNode);
    long initialWebArea = 0L;
    if (startsInWeb) {
      if (Role.getRole(startNode) == Role.ROLE_WEB_VIEW && !startNode.isVisibleToUser()) {
        return null;
      }
      startNode.getBoundsInScreen(state.rect);
      if (!boundsContain(state.rect, x, y, TOUCH_SLOP_PADDING_PX)) {
        return null;
      }
      initialWebArea = areaOf(state.rect);
    }
    search(
        startNode,
        x,
        y,
        startsInWeb,
        initialWebArea,
        /* enclosingActionable= */ null,
        /* depth= */ 0,
        state);
    return state.bestNode;
  }

  /** Returns whether {@code node} is a WebView container or exposes web navigation actions. */
  public static boolean isWebNode(@Nullable AccessibilityNodeInfoCompat node) {
    return node != null
        && (Role.getRole(node) == Role.ROLE_WEB_VIEW || WebInterfaceUtils.supportsWebActions(node));
  }

  /** Returns whether {@code (x, y)} falls inside {@code node}'s screen bounds (with padding). */
  public static boolean isPointInNodeBounds(
      @Nullable AccessibilityNodeInfoCompat node, int x, int y, int paddingPx) {
    if (node == null) {
      return false;
    }
    Rect rect = new Rect();
    node.getBoundsInScreen(rect);
    return boundsContain(rect, x, y, paddingPx);
  }

  private static void search(
      AccessibilityNodeInfoCompat node,
      int x,
      int y,
      boolean inWebSubtree,
      long webViewArea,
      @Nullable AccessibilityNodeInfoCompat enclosingActionable,
      int depth,
      SearchState state) {
    if (depth > MAX_DEPTH
        || state.visitedCount >= MAX_VISITED_NODES
        || SystemClock.uptimeMillis() > state.deadlineMs) {
      return;
    }
    state.visitedCount++;

    int role = Role.getRole(node);
    boolean isWebView = (role == Role.ROLE_WEB_VIEW);
    boolean isWeb = inWebSubtree || isWebView || WebInterfaceUtils.supportsWebActions(node);

    // Outside a WebView subtree, skip invisible branches early.
    if ((!inWebSubtree || isWebView) && !node.isVisibleToUser()) {
      return;
    }

    node.getBoundsInScreen(state.rect);
    if (!boundsContain(state.rect, x, y, TOUCH_SLOP_PADDING_PX)) {
      return;
    }
    long area = areaOf(state.rect);
    long currentWebArea =
        (isWebView && area > 0L) ? area : (isWeb && webViewArea == 0L ? area : webViewArea);

    AccessibilityNodeInfoCompat nextEnclosingActionable = enclosingActionable;
    if (isWeb
        && !isWebView
        && area > 0L
        && AccessibilityNodeInfoUtils.FILTER_SHOULD_FOCUS_EXCEPT_WEB_VIEW.accept(node)) {
      boolean actionable = isActionableOrEditable(node);
      boolean reasonableActionableContainer =
          actionable
              && currentWebArea > 0L
              && area <= currentWebArea * MAX_ENCLOSING_ACTIONABLE_AREA_RATIO;
      if (reasonableActionableContainer) {
        nextEnclosingActionable = node;
      }

      if (isMeaningfulNode(node)) {
        // Keep real button/link container when a nested text child sits inside it.
        AccessibilityNodeInfoCompat candidate =
            (!actionable && enclosingActionable != null) ? enclosingActionable : node;
        if (area < state.bestArea
            || (area == state.bestArea && isActionableOrHeading(node))) {
          state.bestNode = candidate;
          state.bestArea = area;
        }
      }
    }

    int childCount = node.getChildCount();
    for (int i = 0; i < childCount; i++) {
      if (state.visitedCount >= MAX_VISITED_NODES
          || SystemClock.uptimeMillis() > state.deadlineMs) {
        return;
      }
      @Nullable AccessibilityNodeInfoCompat child = node.getChild(i);
      if (child != null) {
        search(
            child,
            x,
            y,
            isWeb,
            currentWebArea,
            nextEnclosingActionable,
            depth + 1,
            state);
      }
    }
  }

  private static boolean isMeaningfulNode(AccessibilityNodeInfoCompat node) {
    return !TextUtils.isEmpty(node.getText())
        || !TextUtils.isEmpty(node.getContentDescription())
        || !TextUtils.isEmpty(AccessibilityNodeInfoUtils.getHintText(node))
        || isActionableOrHeading(node);
  }

  private static boolean isActionableOrEditable(AccessibilityNodeInfoCompat node) {
    return node.isClickable()
        || node.isLongClickable()
        || node.isCheckable()
        || node.isEditable();
  }

  private static boolean isActionableOrHeading(AccessibilityNodeInfoCompat node) {
    return isActionableOrEditable(node) || AccessibilityNodeInfoUtils.isHeading(node);
  }

  private static boolean boundsContain(Rect rect, int x, int y, int paddingPx) {
    if (rect.isEmpty()) {
      return false;
    }
    return x >= rect.left - paddingPx
        && x <= rect.right + paddingPx
        && y >= rect.top - paddingPx
        && y <= rect.bottom + paddingPx;
  }

  private static long areaOf(Rect rect) {
    if (rect.isEmpty()) {
      return 0L;
    }
    return (long) rect.width() * (long) rect.height();
  }

  private static final class SearchState {
    final long deadlineMs;
    final Rect rect = new Rect();
    int visitedCount;
    @Nullable AccessibilityNodeInfoCompat bestNode;
    long bestArea = Long.MAX_VALUE;

    SearchState(long deadlineMs) {
      this.deadlineMs = deadlineMs;
    }
  }
}
