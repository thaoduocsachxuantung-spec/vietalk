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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.google.android.accessibility.talkback.actor.gemini.DataFieldUtils.GeminiResponse;
import com.google.android.accessibility.talkback.actor.gemini.GeminiRestRequestPerformer.GeminiRestResponseCallback;
import java.util.List;
import org.junit.Test;

public class ProviderFallbackStateTest {
  private static final class RecordingCallback implements GeminiRestResponseCallback {
    int cancelledCount;

    @Override
    public void onResponse(GeminiResponse response) {}

    @Override
    public void onFailure(GeminiFailure failure) {}

    @Override
    public void onCancelled() {
      cancelledCount++;
    }
  }

  @Test
  public void queuedFallbackIsReportedAsPendingAndCanBeLaunched() {
    ProviderFallbackState state = new ProviderFallbackState();
    RecordingCallback callback = new RecordingCallback();
    int generation = state.generation();

    assertTrue(state.registerQueued(generation, callback));
    assertEquals(1, state.pendingCount());
    assertTrue(state.markLaunched(generation, callback));
    assertEquals(1, state.pendingCount());

    state.finishOne(generation);
    assertEquals(0, state.pendingCount());
  }

  @Test
  public void cancellingQueuedFallbackInvalidatesItAndReturnsItsCallback() {
    ProviderFallbackState state = new ProviderFallbackState();
    RecordingCallback callback = new RecordingCallback();
    int generation = state.generation();
    assertTrue(state.registerQueued(generation, callback));

    List<GeminiRestResponseCallback> cancelled = state.cancelAll();

    assertEquals(1, cancelled.size());
    assertSame(callback, cancelled.get(0));
    cancelled.get(0).onCancelled();
    assertEquals(1, callback.cancelledCount);
    assertFalse(state.isCurrent(generation));
    assertFalse(state.registerQueued(generation, callback));
    assertFalse(state.markLaunched(generation, callback));
    assertEquals(0, state.pendingCount());
  }

  @Test
  public void launchedFallbackIsNotReturnedAsQueuedOnCancellation() {
    ProviderFallbackState state = new ProviderFallbackState();
    RecordingCallback callback = new RecordingCallback();
    int generation = state.generation();

    assertTrue(state.registerQueued(generation, callback));
    assertTrue(state.markLaunched(generation, callback));

    List<GeminiRestResponseCallback> cancelled = state.cancelAll();

    assertTrue(cancelled.isEmpty());
    assertEquals(0, state.pendingCount());
    assertFalse(state.isCurrent(generation));
  }

  @Test
  public void completingAfterCancellationDoesNotMakePendingCountNegative() {
    ProviderFallbackState state = new ProviderFallbackState();
    RecordingCallback callback = new RecordingCallback();
    int generation = state.generation();
    assertTrue(state.registerQueued(generation, callback));

    state.cancelAll();
    state.finishOne(generation);

    assertEquals(0, state.pendingCount());
  }

  @Test
  public void staleCompletionDoesNotDecrementNewGenerationPendingCount() {
    ProviderFallbackState state = new ProviderFallbackState();
    RecordingCallback oldCallback = new RecordingCallback();
    int oldGeneration = state.generation();
    assertTrue(state.registerQueued(oldGeneration, oldCallback));
    assertTrue(state.markLaunched(oldGeneration, oldCallback));

    state.cancelAll();
    int newGeneration = state.generation();
    RecordingCallback newCallback = new RecordingCallback();
    assertTrue(state.registerQueued(newGeneration, newCallback));

    state.finishOne(oldGeneration);

    assertEquals(1, state.pendingCount());
    assertTrue(state.isCurrent(newGeneration));
  }

  @Test
  public void cancellingMultipleQueuedFallbacksReturnsEveryCallbackOnce() {
    ProviderFallbackState state = new ProviderFallbackState();
    RecordingCallback first = new RecordingCallback();
    RecordingCallback second = new RecordingCallback();
    int generation = state.generation();

    assertTrue(state.registerQueued(generation, first));
    assertTrue(state.registerQueued(generation, second));
    assertEquals(2, state.pendingCount());

    List<GeminiRestResponseCallback> cancelled = state.cancelAll();

    assertEquals(2, cancelled.size());
    for (GeminiRestResponseCallback callback : cancelled) {
      callback.onCancelled();
    }
    assertEquals(1, first.cancelledCount);
    assertEquals(1, second.cancelledCount);
    assertEquals(0, state.pendingCount());
  }

  @Test
  public void cancellingRepeatedCallbackInstancesNotifiesEachQueuedOperation() {
    ProviderFallbackState state = new ProviderFallbackState();
    RecordingCallback shared = new RecordingCallback();
    int generation = state.generation();

    assertTrue(state.registerQueued(generation, shared));
    assertTrue(state.registerQueued(generation, shared));
    assertEquals(2, state.pendingCount());

    List<GeminiRestResponseCallback> cancelled = state.cancelAll();

    assertEquals(2, cancelled.size());
    for (GeminiRestResponseCallback callback : cancelled) {
      callback.onCancelled();
    }
    assertEquals(2, shared.cancelledCount);
    assertEquals(0, state.pendingCount());
  }

  @Test
  public void localGemmaPerformerDoesNotReceiveDuplicateEndpointFallback() {
    assertFalse(
        GeminiRestEndpoint.shouldUseEndpointLocalFallback(
            /* onDeviceRequest= */ false,
            /* localGemmaPerformer= */ true,
            /* hasLocalFallback= */ true));
  }

  @Test
  public void plainApiPerformerCanStillUseEndpointLocalFallback() {
    assertTrue(
        GeminiRestEndpoint.shouldUseEndpointLocalFallback(
            /* onDeviceRequest= */ false,
            /* localGemmaPerformer= */ false,
            /* hasLocalFallback= */ true));
  }

  @Test
  public void localFirstAndUnavailableFallbackDoNotStartEndpointFallback() {
    assertFalse(
        GeminiRestEndpoint.shouldUseEndpointLocalFallback(
            /* onDeviceRequest= */ true,
            /* localGemmaPerformer= */ false,
            /* hasLocalFallback= */ true));
    assertFalse(
        GeminiRestEndpoint.shouldUseEndpointLocalFallback(
            /* onDeviceRequest= */ false,
            /* localGemmaPerformer= */ false,
            /* hasLocalFallback= */ false));
  }

}
