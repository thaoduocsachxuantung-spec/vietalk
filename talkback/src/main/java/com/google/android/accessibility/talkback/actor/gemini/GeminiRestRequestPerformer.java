/*
 * Copyright (C) 2024 The Android Open Source Project
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package com.google.android.accessibility.talkback.actor.gemini;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import androidx.annotation.Nullable;
import com.android.volley.AuthFailureError;
import com.android.volley.DefaultRetryPolicy;
import com.android.volley.Request;
import com.android.volley.RequestQueue;
import com.android.volley.toolbox.JsonObjectRequest;
import com.android.volley.toolbox.Volley;
import com.google.android.accessibility.talkback.actor.gemini.DataFieldUtils.GeminiResponse;
import com.google.android.libraries.accessibility.utils.log.LogUtils;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONException;
import org.json.JSONObject;

/** Performs Gemini REST requests. */
public class GeminiRestRequestPerformer {
  private static final String TAG = "GeminiRequest";
  private static final String API_KEY_HEADER = "x-goog-api-key";
  private static final int MAX_RETRIES = 0;
  private final int timeoutMs;
  private final int maxBusyRetries;
  private static final long[] BUSY_RETRY_DELAYS_MS = {1_000, 2_000};
  private static final long RETRY_WINDOW_MS = 20_000;

  public interface GeminiRestResponseCallback {
    void onResponse(GeminiResponse response);
    void onFailure(GeminiFailure failure);
    void onCancelled();
  }

  private static final class Operation {
    final GeminiRestResponseCallback callback;
    boolean cancelled;
    boolean completed;
    Operation(GeminiRestResponseCallback callback) { this.callback = callback; }
  }

  private final RequestQueue requestQueue;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final Set<Operation> operations =
      Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));

  public GeminiRestRequestPerformer(Context context) {
    this(context, AiRequestController.policy(AiRequestController.Task.SCREEN_QA).getTimeoutMs(),
        AiRequestController.policy(AiRequestController.Task.SCREEN_QA).getMaxBusyRetries());
  }

  public GeminiRestRequestPerformer(Context context, int timeoutMs) {
    this(context, timeoutMs, AiRequestController.policy(AiRequestController.Task.SCREEN_QA).getMaxBusyRetries());
  }

  public GeminiRestRequestPerformer(Context context, int timeoutMs, int maxBusyRetries) {
    requestQueue = Volley.newRequestQueue(context);
    this.timeoutMs = Math.max(1_000, timeoutMs);
    this.maxBusyRetries = Math.max(0, maxBusyRetries);
  }

  public boolean isKeylessInitialized() { return false; }

  public void performRequest(
      String url, String apiKey, JSONObject postData, GeminiRestResponseCallback unloggedCallback) {
    Operation operation = new Operation(loggingFailures(unloggedCallback));
    operations.add(operation);
    send(url, apiKey, postData, operation, 0, SystemClock.uptimeMillis());
  }

  private void finish(Operation operation, Runnable action) {
    synchronized (operation) {
      if (operation.cancelled || operation.completed) return;
      operation.completed = true;
    }
    operations.remove(operation);
    action.run();
  }

  private static @Nullable String extractModelFromUrl(String url) {
    if (url == null) {
      return null;
    }
    int idx = url.indexOf("/models/");
    if (idx < 0) {
      return null;
    }
    int start = idx + "/models/".length();
    int end = url.indexOf(':', start);
    if (end < 0) {
      end = url.indexOf('?', start);
    }
    if (end < 0) {
      end = url.length();
    }
    String name = url.substring(start, end).trim();
    return name.isEmpty() ? null : name;
  }

  private void send(
      String url, String apiKey, JSONObject postData, Operation operation, int attempt, long firstAt) {
    synchronized (operation) {
      if (operation.cancelled || operation.completed) return;
    }
    JsonObjectRequest request =
        new JsonObjectRequest(
            Request.Method.POST, url, postData,
            response -> {
              try {
                GeminiResponse result =
                    DataFieldUtils.parseGeminiResponse(response)
                        .withModelName(extractModelFromUrl(url));
                finish(operation, () -> operation.callback.onResponse(result));
              } catch (JSONException e) {
                finish(operation, () -> operation.callback.onFailure(
                    GeminiFailure.other("Could not read the answer: " + e)));
              }
            },
            error -> {
              GeminiFailure failure = GeminiFailure.fromVolleyError(error);
              long now = SystemClock.uptimeMillis();
              synchronized (operation) {
                // Cancellation may race with a Volley error callback. Do not enqueue a retry
                // after cancellation has already removed this operation's pending callbacks.
                if (operation.cancelled || operation.completed) return;
                if (failure.getKind() == GeminiFailure.Kind.BUSY
                    && attempt < Math.min(BUSY_RETRY_DELAYS_MS.length, maxBusyRetries)
                    && now - firstAt < RETRY_WINDOW_MS) {
                  LogUtils.w(TAG, "Gemini is busy, asking again: %s", failure.getLogMessage());
                  handler.postAtTime(
                      () -> send(url, apiKey, postData, operation, attempt + 1, firstAt),
                      operation, now + BUSY_RETRY_DELAYS_MS[attempt]);
                  return;
                }
              }
              finish(operation, () -> operation.callback.onFailure(failure));
            }) {
          @Override
          public Map<String, String> getHeaders() throws AuthFailureError {
            if (TextUtils.isEmpty(apiKey)) return super.getHeaders();
            Map<String, String> headers = new HashMap<>(super.getHeaders());
            headers.put(API_KEY_HEADER, apiKey);
            return headers;
          }
        };
    request.setRetryPolicy(
        new DefaultRetryPolicy(timeoutMs, MAX_RETRIES, DefaultRetryPolicy.DEFAULT_BACKOFF_MULT));
    synchronized (operation) {
      if (!operation.cancelled && !operation.completed) {
        request.setTag(operation);
        requestQueue.add(request);
      }
    }
  }

  static GeminiRestResponseCallback loggingFailures(GeminiRestResponseCallback callback) {
    return new GeminiRestResponseCallback() {
      @Override public void onResponse(GeminiResponse response) { callback.onResponse(response); }
      @Override public void onFailure(GeminiFailure failure) {
        LogUtils.e(TAG, "Gemini request failed: %s", failure.getLogMessage());
        callback.onFailure(failure);
      }
      @Override public void onCancelled() { callback.onCancelled(); }
    };
  }

  /** Cancels active HTTP requests and delayed retries, notifying each operation once. */
  public void cancelExistingRequestIfNeeded() {
    List<Operation> snapshot;
    synchronized (operations) { snapshot = new ArrayList<>(operations); }
    for (Operation operation : snapshot) {
      boolean notify;
      synchronized (operation) {
        notify = !operation.cancelled && !operation.completed;
        if (notify) {
          operation.cancelled = true;
          operation.completed = true;
        }
      }
      if (!notify) continue;
      handler.removeCallbacksAndMessages(operation);
      requestQueue.cancelAll(operation);
      operations.remove(operation);
      // One faulty client callback must not prevent cancellation of later operations.
      try {
        operation.callback.onCancelled();
      } catch (RuntimeException e) {
        LogUtils.e(TAG, "Cancellation callback failed: %s", e.getMessage());
      }
    }
  }

  /** Cancels outstanding work and stops the Volley queue when the owning service is destroyed. */
  public void shutdown() {
    cancelExistingRequestIfNeeded();
    requestQueue.stop();
  }

  public boolean hasPendingTransaction() { return !operations.isEmpty(); }
}
