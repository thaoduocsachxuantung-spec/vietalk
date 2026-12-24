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

package com.google.android.accessibility.talkback.focusmanagement.interpreter;

import android.graphics.Rect;
import androidx.annotation.Nullable;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/**
 * Finds the nearest TalkBack-focusable node within {@value #SNAP_RADIUS_DP}dp when a touch lands
 * on empty space, using edge-to-point Euclidean distance and deterministic tie-breaking to avoid
 * conflicts between adjacent controls.
 */
public final class NearbyFocusSnapHelper {
  public static final float SNAP_RADIUS_DP = 24f;
  private static final float TIE_TOLERANCE_DP = 4f;
  private static final float MAX_CONTAINER_AREA_RATIO = 0.40f;
  private static final int MAX_VISITED_NODES = 600;

  private NearbyFocusSnapHelper() {}

  /**
   * Returns the best focusable node within {@value #SNAP_RADIUS_DP}dp of {@code (x, y)}, or {@code
   * null} if none qualifies.
   */
  public static @Nullable AccessibilityNodeInfoCompat findNearestFocusable(
      @Nullable AccessibilityNodeInfoCompat root,
      int x,
      int y,
      int screenWidth,
      int screenHeight,
      float density) {
    if (root == null || density <= 0f || screenWidth <= 0 || screenHeight <= 0) {
      return null;
    }
    float maxRadiusPx = SNAP_RADIUS_DP * density;
    float tieTolerancePx = TIE_TOLERANCE_DP * density;
    long maxContainerArea = (long) (screenWidth * (long) screenHeight * MAX_CONTAINER_AREA_RATIO);

    Map<AccessibilityNodeInfoCompat, Boolean> speakingCache = new HashMap<>();
    ArrayDeque<AccessibilityNodeInfoCompat> queue = new ArrayDeque<>();
    queue.add(root);

    Rect bounds = new Rect();
    AccessibilityNodeInfoCompat bestNode = null;
    float bestDist = Float.MAX_VALUE;
    long bestArea = Long.MAX_VALUE;
    boolean bestFocused = false;
    int bestTop = Integer.MAX_VALUE;
    int bestLeft = Integer.MAX_VALUE;

    int visited = 0;
    while (!queue.isEmpty() && visited < MAX_VISITED_NODES) {
      AccessibilityNodeInfoCompat node = queue.removeFirst();
      visited++;
      if (!node.isVisibleToUser()) {
        continue;
      }
      if (AccessibilityNodeInfoUtils.shouldFocusNode(node, speakingCache)) {
        node.getBoundsInScreen(bounds);
        if (!bounds.isEmpty()) {
          long area = (long) bounds.width() * (long) bounds.height();
          if (area > 0L && area < maxContainerArea) {
            float dist = distanceToRect(x, y, bounds);
            if (dist <= maxRadiusPx) {
              boolean focused = node.isAccessibilityFocused();
              if (isBetterCandidate(
                  dist,
                  area,
                  focused,
                  bounds.top,
                  bounds.left,
                  bestNode,
                  bestDist,
                  bestArea,
                  bestFocused,
                  bestTop,
                  bestLeft,
                  tieTolerancePx)) {
                bestNode = node;
                bestDist = dist;
                bestArea = area;
                bestFocused = focused;
                bestTop = bounds.top;
                bestLeft = bounds.left;
              }
            }
          }
        }
      }
      int childCount = node.getChildCount();
      for (int i = 0; i < childCount; i++) {
        AccessibilityNodeInfoCompat child = node.getChild(i);
        if (child != null) {
          queue.addLast(child);
        }
      }
    }
    return bestNode;
  }

  /** Euclidean distance from {@code (x, y)} to the closest edge of {@code rect} (0 if inside). */
  public static float distanceToRect(int x, int y, Rect rect) {
    float dx = 0f;
    if (x < rect.left) {
      dx = rect.left - x;
    } else if (x > rect.right) {
      dx = x - rect.right;
    }
    float dy = 0f;
    if (y < rect.top) {
      dy = rect.top - y;
    } else if (y > rect.bottom) {
      dy = y - rect.bottom;
    }
    return (float) Math.hypot(dx, dy);
  }

  private static boolean isBetterCandidate(
      float dist,
      long area,
      boolean focused,
      int top,
      int left,
      @Nullable AccessibilityNodeInfoCompat bestNode,
      float bestDist,
      long bestArea,
      boolean bestFocused,
      int bestTop,
      int bestLeft,
      float tieTolerancePx) {
    if (bestNode == null) {
      return true;
    }
    // 1. Strictly closer to the edge wins.
    if (Math.abs(dist - bestDist) > tieTolerancePx) {
      return dist < bestDist;
    }
    // 2. When tied within tolerance, prefer the smaller (more specific) control.
    if (area != bestArea) {
      return area < bestArea;
    }
    // 3. Avoid jumping away from the currently focused node on an exact tie.
    if (focused != bestFocused) {
      return focused;
    }
    // 4. Deterministic reading-order fallback: top, then left.
    if (top != bestTop) {
      return top < bestTop;
    }
    return left < bestLeft;
  }
}
