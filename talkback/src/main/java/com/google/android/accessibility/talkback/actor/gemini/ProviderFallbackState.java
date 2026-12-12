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
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See
 * the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.android.accessibility.talkback.actor.gemini;

import com.google.android.accessibility.talkback.actor.gemini.GeminiRestRequestPerformer.GeminiRestResponseCallback;
import java.util.ArrayList;
import java.util.List;

/** Tracks queued provider fallbacks and invalidates them when a command is cancelled. */
final class ProviderFallbackState {
  private int generation;
  private int pendingCount;
  private final List<GeminiRestResponseCallback> queuedCallbacks = new ArrayList<>();

  synchronized int generation() {
    return generation;
  }

  synchronized boolean isCurrent(int expectedGeneration) {
    return generation == expectedGeneration;
  }

  synchronized boolean registerQueued(
      int expectedGeneration, GeminiRestResponseCallback callback) {
    if (generation != expectedGeneration) {
      return false;
    }
    pendingCount++;
    queuedCallbacks.add(callback);
    return true;
  }

  synchronized boolean markLaunched(
      int expectedGeneration, GeminiRestResponseCallback callback) {
    if (generation != expectedGeneration) {
      return false;
    }
    queuedCallbacks.remove(callback);
    return true;
  }

  synchronized void finishOne(int expectedGeneration) {
    // A completion from a cancelled generation must not decrement a newer request's count.
    if (generation == expectedGeneration && pendingCount > 0) {
      pendingCount--;
    }
  }

  synchronized int pendingCount() {
    return pendingCount;
  }

  synchronized List<GeminiRestResponseCallback> cancelAll() {
    generation++;
    pendingCount = 0;
    List<GeminiRestResponseCallback> cancelled = new ArrayList<>(queuedCallbacks);
    queuedCallbacks.clear();
    return cancelled;
  }
}
