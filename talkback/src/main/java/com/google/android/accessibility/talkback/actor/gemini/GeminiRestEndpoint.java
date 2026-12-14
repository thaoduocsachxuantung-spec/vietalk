/*
 * Copyright (C) 2024 The Android Open Source Project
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

package com.google.android.accessibility.talkback.actor.gemini;

import static com.google.android.accessibility.talkback.actor.gemini.DataFieldUtils.FINISH_REASON_STOP;
import static com.google.android.accessibility.talkback.actor.gemini.GeminiActor.Action.UNKNOWN;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Base64;
import androidx.annotation.VisibleForTesting;
import com.google.android.accessibility.talkback.actor.gemini.DataFieldUtils.GeminiResponse;
import com.google.android.accessibility.talkback.actor.gemini.GeminiActor.ErrorReason;
import com.google.android.accessibility.talkback.actor.gemini.GeminiActor.FinishReason;
import com.google.android.accessibility.talkback.actor.gemini.GeminiActor.GeminiEndpoint;
import com.google.android.accessibility.talkback.actor.gemini.GeminiActor.GeminiResponseListener;
import com.google.android.accessibility.talkback.actor.gemini.GeminiCommand.CommonRequest;
import com.google.android.accessibility.talkback.actor.gemini.GeminiRestRequestPerformer.GeminiRestResponseCallback;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import com.google.android.accessibility.talkback.actor.gemini.local.OnDeviceAiSettings;
import com.google.android.accessibility.talkback.actor.gemini.screenqa.OverviewResponse;
import com.google.android.accessibility.utils.SharedPreferencesUtils;
import com.google.android.libraries.accessibility.utils.log.LogUtils;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Util class to communicate with Gemini APIs */
public class GeminiRestEndpoint implements GeminiEndpoint {

  private static final String TAG = "GeminiEndpoint";
  private static final String GEMINI_URL =
      "https://generativelanguage.googleapis.com/v1beta/models/";
  private static final String GEMINI_URL_NO_PARAM = ":generateContent";

  private final Context context;
  private final SharedPreferences prefs;
  private final String builtInApiKey;
  private final GeminiRestRequestPerformer requestPerformer;
  private final Handler keyRetryHandler = new Handler(Looper.getMainLooper());
  private final Object providerFallbackToken = new Object();
  private final ProviderFallbackState providerFallbackState = new ProviderFallbackState();
  private final Object keyRotationLock = new Object();
  private long keyRotationGeneration = 0L;
  private final Set<KeyRotationOperation> keyRotationOperations =
      Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
  private volatile AiServiceRequestPerformer aiServiceRequestPerformer;
  // Prevent delayed provider fallback work from starting after service teardown.
  private volatile boolean isShutdown = false;
  private final String safetyThresholdHarassment;
  private final String safetyThresholdHateSpeech;
  private final String safetyThresholdSexuallyExplicit;
  private final String safetyThresholdDangerousContent;
  private final String prefixPrompt;
  private final ScreenOverviewRequester screenOverviewRequester;

  /**
   * @param builtInApiKey the key built into the app, used only while the user has not entered one
   *     in settings
   */
  public GeminiRestEndpoint(
      Context context, String builtInApiKey, GeminiRestRequestPerformer requestPerformer) {
    this.context = context;
    this.builtInApiKey = builtInApiKey;
    this.requestPerformer = requestPerformer;
    safetyThresholdHarassment = GeminiConfiguration.getSafetyThresholdHarassment(context);
    safetyThresholdHateSpeech = GeminiConfiguration.getSafetyThresholdHateSpeech(context);
    safetyThresholdSexuallyExplicit =
        GeminiConfiguration.getSafetyThresholdSexuallyExplicit(context);
    safetyThresholdDangerousContent =
        GeminiConfiguration.getSafetyThresholdDangerousContent(context);
    prefixPrompt = GeminiConfiguration.getPrefixPrompt(context);
    screenOverviewRequester =
        new ScreenOverviewRequester(
            () -> {
              SharedPreferences settings = SharedPreferencesUtils.getSharedPreferences(context);
              if (!isOnDeviceRequest()) {
                return PromptStyle.CLOUD;
              }
              return OnDeviceAiSettings.INSTANCE.shortPrompts(settings)
                  ? PromptStyle.ON_DEVICE_SHORT
                  : PromptStyle.ON_DEVICE;
            },
            (postData, callback) -> {
              performWithProviderFallback(url(), postData, callback);
              return kotlin.Unit.INSTANCE;
            },
            failure -> failure.userMessage(context));
    prefs = SharedPreferencesUtils.getSharedPreferences(context);
  }

  /**
   * Tries Gemini first, then the user's configured OpenRouter free router for recoverable failures.
   * The router filters image requests to endpoints that support image input. Only inline image data
   * is transferable; fileData references are rejected by AiService.canRouteRequest().
   */
  private void performWithProviderFallback(
      String requestUrl, JSONObject postData, GeminiRestResponseCallback callback) {
    if (isShutdown) {
      callback.onCancelled();
      return;
    }
    int requestGeneration = providerFallbackState.generation();
    // Snapshot the task-specific route for this request. The local performer owns its single
    // local-to-API fallback; the endpoint must not start a second provider fallback afterward.
    final boolean onDeviceRequest = isOnDeviceRequest();
    final boolean hasApiProvider =
        GeminiApiKey.hasKey(prefs, builtInApiKey) || AiService.isSetUp(prefs);
    // API-first must still work when its API is not configured: use the enabled local model as
    // the secondary provider instead of sending an empty-key cloud request.
    if (!onDeviceRequest && !hasApiProvider && hasLocalFallbackForRequest()) {
      performLocalFallbackIfCurrent(requestGeneration, postData, callback);
      return;
    }
    performWithKeyRotation(
        requestUrl,
        postData,
        onDeviceRequest,
        new GeminiRestResponseCallback() {
          @Override
          public void onResponse(GeminiResponse response) {
            // Treat an empty or unfinished API answer as a provider failure. Preserve explicit
            // safety blocks rather than bypassing them with a different model.
            if (!onDeviceRequest
                && hasLocalFallbackForRequest()
                && response.blockReason() == null
                && (!FINISH_REASON_STOP.equals(response.finishReason())
                    || TextUtils.isEmpty(response.text()))) {
              performLocalFallbackIfCurrent(requestGeneration, postData, callback);
              return;
            }
            callback.onResponse(response);
          }

          @Override
          public void onFailure(GeminiFailure failure) {
            if (!providerFallbackState.isCurrent(requestGeneration)) {
              callback.onCancelled();
              return;
            }
            // API-first falls back to a compatible local model after the API route fails.
            // This is the opposite direction from LocalGemmaRequestPerformer's local-first
            // fallback, so it is deliberately handled here and is never retried twice.
            if (shouldUseEndpointLocalFallback(
                onDeviceRequest,
                requestPerformer instanceof LocalGemmaRequestPerformer,
                hasLocalFallbackForRequest())) {
              performLocalFallbackIfCurrent(requestGeneration, postData, callback);
              return;
            }
            String address = AiService.INSTANCE.address(prefs);
            boolean openRouterAvailable =
                AiService.isSetUp(prefs)
                    && AiService.INSTANCE.isOpenRouterAddress(address)
                    && AiService.INSTANCE.canRouteRequest(address, postData);
            boolean hasFallbackProvider =
                AiRequestController.providerOrder(
                        AiRequestController.Provider.GEMINI,
                        /* geminiAvailable= */ true,
                        openRouterAvailable)
                    .contains(AiRequestController.Provider.OPENROUTER);
            // LocalGemmaRequestPerformer has already tried its local-to-API fallback when the
            // preferred route was local. Do not start a second endpoint-level provider attempt.
            // Also avoid retrying OpenRouter when it was already the primary AI service.
            if (onDeviceRequest
                || failure.getAiService()
                || !AiRequestController.shouldSwitchProvider(failure)
                || !hasFallbackProvider) {
              callback.onFailure(failure);
              return;
            }
            AtomicBoolean fallbackFinished = new AtomicBoolean(false);
            int fallbackGeneration = requestGeneration;
            if (!providerFallbackState.registerQueued(fallbackGeneration, callback)) {
              callback.onCancelled();
              return;
            }
            Runnable finishFallback = () -> providerFallbackState.finishOne(fallbackGeneration);
            keyRetryHandler.postAtTime(
                () -> {
                  if (isShutdown || !providerFallbackState.isCurrent(fallbackGeneration)) return;
                  AiServiceRequestPerformer performer = aiServiceRequestPerformer;
                  if (performer == null) {
                    synchronized (GeminiRestEndpoint.this) {
                      performer = aiServiceRequestPerformer;
                      if (performer == null) {
                        // Screen overview/query fallback uses the same bounded policy as other screen QA work.
                        AiRequestController.Policy policy =
                            AiRequestController.policy(AiRequestController.Task.SCREEN_QA);
                        performer =
                            new AiServiceRequestPerformer(
                                context, policy.getTimeoutMs(), policy.getMaxBusyRetries());
                        aiServiceRequestPerformer = performer;
                      }
                    }
                  }
                  synchronized (GeminiRestEndpoint.this) {
                    if (isShutdown
                        || !providerFallbackState.markLaunched(fallbackGeneration, callback)) return;
                    performer.performRequest(
                      address,
                      AiService.INSTANCE.model(prefs),
                      AiService.INSTANCE.rawApiKeys(prefs),
                      postData,
                      new GeminiRestResponseCallback() {
                        @Override
                        public void onResponse(GeminiResponse response) {
                          if (!fallbackFinished.compareAndSet(false, true)) return;
                          finishFallback.run();
                          if (!providerFallbackState.isCurrent(fallbackGeneration)) {
                            callback.onCancelled();
                            return;
                          }
                          callback.onResponse(response);
                        }

                        @Override
                        public void onFailure(GeminiFailure fallbackFailure) {
                          if (!fallbackFinished.compareAndSet(false, true)) return;
                          finishFallback.run();
                          if (!providerFallbackState.isCurrent(fallbackGeneration)) {
                            callback.onCancelled();
                            return;
                          }
                          callback.onFailure(fallbackFailure);
                        }

                        @Override
                        public void onCancelled() {
                          if (!fallbackFinished.compareAndSet(false, true)) return;
                          finishFallback.run();
                          callback.onCancelled();
                        }
                      });
                  }
                },
                providerFallbackToken,
                android.os.SystemClock.uptimeMillis() + AiRequestController.PROVIDER_SWITCH_DELAY_MS);
          }

          @Override
          public void onCancelled() {
            callback.onCancelled();
          }
        });
  }

  /**
   * Sends a Gemini request and rotates through configured keys only for key-specific failures.
   * The same request body is reused; image data is never sent to another provider here.
   */
  private static final class KeyRotationOperation {
    final Object token = new Object();
    final GeminiRestResponseCallback callback;
    final long generation;
    final AtomicBoolean finished = new AtomicBoolean(false);

    KeyRotationOperation(GeminiRestResponseCallback callback, long generation) {
      this.callback = callback;
      this.generation = generation;
    }
  }

  private void finishKeyRotation(KeyRotationOperation operation, Runnable action) {
    synchronized (operation) {
      if (!operation.finished.compareAndSet(false, true)) return;
    }
    keyRetryHandler.removeCallbacksAndMessages(operation.token);
    keyRotationOperations.remove(operation);
    action.run();
  }

  @VisibleForTesting
  static boolean shouldUseEndpointLocalFallback(
      boolean onDeviceRequest, boolean localGemmaPerformer, boolean hasLocalFallback) {
    // LocalGemmaRequestPerformer owns both API-to-local and local-to-API routing. Calling its
    // local fallback again here would repeat a failed inference after its own fallback completed.
    return !onDeviceRequest && !localGemmaPerformer && hasLocalFallback;
  }

  private boolean isOnDeviceRequest() {
    return requestPerformer instanceof LocalGemmaRequestPerformer
        && ((LocalGemmaRequestPerformer) requestPerformer).willUseOnDeviceForCurrentTask();
  }

  private boolean hasLocalFallbackForRequest() {
    return requestPerformer instanceof LocalGemmaRequestPerformer
        && ((LocalGemmaRequestPerformer) requestPerformer).hasLocalFallbackForCurrentTask();
  }

  private void performLocalFallback(
      JSONObject postData, GeminiRestResponseCallback callback) {
    if (requestPerformer instanceof LocalGemmaRequestPerformer localPerformer) {
      localPerformer.performLocalFallback(postData, callback);
    } else {
      callback.onFailure(GeminiFailure.other("No local fallback is available"));
    }
  }

  /**
   * Admits API-to-local fallback under the same lock used by cancelCommand(). A request that was
   * cancelled while its API callback was arriving must not start a new local inference afterward.
   */
  private void performLocalFallbackIfCurrent(
      int requestGeneration, JSONObject postData, GeminiRestResponseCallback callback) {
    synchronized (keyRotationLock) {
      if (isShutdown || !providerFallbackState.isCurrent(requestGeneration)) {
        callback.onCancelled();
        return;
      }
      performLocalFallback(postData, callback);
    }
  }

  private void performWithKeyRotation(
      String requestUrl,
      JSONObject postData,
      boolean onDeviceRequest,
      GeminiRestResponseCallback callback) {
    // Local Gemma and the configured AI service do not use Gemini API keys. Their own performers
    // own cancellation and key rotation; retrying them with another Gemini key repeats the same
    // provider request without changing its credentials.
    // LocalGemmaRequestPerformer owns its own Gemini/OpenRouter key rotation. Letting this
    // endpoint rotate keys around it would nest two retry loops and can submit duplicate requests.
    if (requestPerformer instanceof LocalGemmaRequestPerformer) {
      requestPerformer.performRequest(requestUrl, builtInApiKey, postData, callback);
      return;
    }
    if (!AiRequestController.shouldRotateGeminiKeys(
        onDeviceRequest, AiService.isSetUp(prefs))) {
      requestPerformer.performRequest(requestUrl, "", postData, callback);
      return;
    }
    final long requestGeneration;
    synchronized (keyRotationLock) {
      requestGeneration = keyRotationGeneration;
    }
    String rawKeys = GeminiApiKey.INSTANCE.rawUserKeys(prefs);
    List<String> configuredKeys = ApiKeyRotator.parseKeys(rawKeys);
    String builtInKey = GeminiApiKey.clean(builtInApiKey);
    String firstKey =
        configuredKeys.isEmpty()
            ? builtInKey
            : ApiKeyRotator.pickKey(rawKeys, ApiKeyRotator.getRpmLimit(prefs));
    List<String> orderedKeys = new ArrayList<>();
    if (!TextUtils.isEmpty(firstKey)) orderedKeys.add(firstKey);
    for (String key : configuredKeys) {
      if (!orderedKeys.contains(key)) orderedKeys.add(key);
    }
    if (!TextUtils.isEmpty(builtInKey) && !orderedKeys.contains(builtInKey)) {
      orderedKeys.add(builtInKey);
    }
    if (orderedKeys.isEmpty()) {
      if (requestPerformer.isKeylessInitialized()) {
        orderedKeys.add("");
      } else {
        callback.onFailure(GeminiFailure.other("No Gemini API key is configured."));
        return;
      }
    }

    KeyRotationOperation operation = new KeyRotationOperation(callback, requestGeneration);
    synchronized (keyRotationLock) {
      if (requestGeneration != keyRotationGeneration) {
        callback.onCancelled();
        return;
      }
      keyRotationOperations.add(operation);
    }

    class KeyAttempt {
      void send(int index, boolean rpmDelayReserved) {
        if (operation.finished.get()) return;
        synchronized (keyRotationLock) {
          if (operation.generation != keyRotationGeneration) return;
        }
        if (index >= orderedKeys.size()) {
          finishKeyRotation(
              operation,
              () -> callback.onFailure(
                  GeminiFailure.other(
                      "All configured Gemini API keys were rejected or rate-limited.")));
          return;
        }
        String key = orderedKeys.get(index);
        long cooldownMs = ApiKeyRotator.cooldownDelayMs(key);
        long rpmDelayMs =
            !rpmDelayReserved && configuredKeys.contains(key)
                ? ApiKeyRotator.computeDelayMs(rawKeys, key, ApiKeyRotator.getRpmLimit(prefs))
                : 0L;
        long delayMs = Math.max(cooldownMs, rpmDelayMs);
        if (delayMs > 0L) {
          synchronized (keyRotationLock) {
            if (operation.generation != keyRotationGeneration) return;
            synchronized (operation) {
              if (operation.finished.get()) return;
              keyRetryHandler.postAtTime(
                  () -> send(index, true),
                  operation.token,
                  android.os.SystemClock.uptimeMillis() + delayMs);
            }
          }
          return;
        }
        synchronized (keyRotationLock) {
          if (operation.generation != keyRotationGeneration) return;
          synchronized (operation) {
            if (operation.finished.get()) return;
            requestPerformer.performRequest(
              requestUrl,
              key,
              postData,
              new GeminiRestResponseCallback() {
              @Override
              public void onResponse(GeminiResponse response) {
                finishKeyRotation(operation, () -> callback.onResponse(response));
              }

              @Override
              public void onFailure(GeminiFailure failure) {
                boolean terminal;
                synchronized (operation) {
                  if (operation.finished.get()) return;
                  boolean keySpecific =
                      failure.getKind() == GeminiFailure.Kind.API_KEY
                          || failure.getKind() == GeminiFailure.Kind.QUOTA;
                  terminal = !keySpecific || index + 1 >= orderedKeys.size();
                  if (!terminal) {
                    if (failure.getKind() == GeminiFailure.Kind.QUOTA) {
                      ApiKeyRotator.markRateLimited(key);
                    }
                    long switchDelayMs =
                        AiRequestController.keySwitchDelayMs(
                            failure.getKind() == GeminiFailure.Kind.QUOTA);
                    keyRetryHandler.postAtTime(
                        () -> send(index + 1, false),
                        operation.token,
                        android.os.SystemClock.uptimeMillis() + switchDelayMs);
                  }
                }
                if (terminal) {
                  finishKeyRotation(operation, () -> callback.onFailure(failure));
                }
              }

              @Override
              public void onCancelled() {
                finishKeyRotation(operation, callback::onCancelled);
              }
            });
          }
        }
      }
    }
    new KeyAttempt().send(0, false);
  }

  /** Looked up for each request, so that a model entered in settings is used at once. */
  private String url() {
    return GEMINI_URL + GeminiConfiguration.getGeminiModel(context) + GEMINI_URL_NO_PARAM;
  }

  private boolean isSupported() {
    return GeminiApiKey.hasKey(prefs, builtInApiKey)
        || requestPerformer.isKeylessInitialized()
        || hasLocalFallbackForRequest();
  }

  @Override
  public boolean createRequestGeminiCommand(
      String command,
      Bitmap screenshotCapture,
      boolean manualTrigger,
      GeminiResponseListener geminiResponseListener) {
    return createRequestGeminiCommand(
        new CommonRequest(
            UNKNOWN,
            command,
            DataFieldUtils.encodeImageToByteArray(screenshotCapture),
            manualTrigger,
            geminiResponseListener));
  }

  @Override
  public boolean createRequestGeminiCommand(GeminiCommand command) {
    LogUtils.v(TAG, "createRequestGeminiCommand - %s", GeminiConfiguration.getGeminiModel(context));
    String text;
    byte[] imageByteArray;
    GeminiResponseListener geminiResponseListener;
    if (command instanceof GeminiCommand.CommonRequest commonRequest) {
      text = commonRequest.getText();
      imageByteArray = commonRequest.getScreenshot();
      geminiResponseListener = commonRequest.getListener();
    } else if (command instanceof GeminiCommand.ScreenOverview
        || command instanceof GeminiCommand.ScreenQuery) {
      return requestScreenOverviewOrQuery(command);
    } else {
      LogUtils.v(TAG, "Not a common request - Return.");
      return false;
    }

    if (!checkGeminiAvailability(text, imageByteArray, geminiResponseListener)) {
      return false;
    }

    try {
      // Set safety settings
      JSONArray safetySettings =
          DataFieldUtils.createSafetySettingsJson(
              safetyThresholdHarassment,
              safetyThresholdHateSpeech,
              safetyThresholdSexuallyExplicit,
              safetyThresholdDangerousContent);

      // Encode screenshot in base64
      String encodedImage = Base64.encodeToString(imageByteArray, Base64.NO_WRAP);
      if (TextUtils.isEmpty(encodedImage)) {
        LogUtils.e(TAG, "Bitmap compression failed!");
        geminiResponseListener.onError(ErrorReason.BITMAP_COMPRESSION_FAIL);
        return false;
      }

      JSONObject postData =
          DataFieldUtils.createPostDataJson(prefixPrompt + text, encodedImage, safetySettings);

      performWithProviderFallback(
          url(),
          postData,
          new GeminiRestResponseCallback() {
            @Override
            public void onResponse(GeminiResponse response) {
              if (response.finishReason() != null
                  && response.finishReason().equals(FINISH_REASON_STOP)) { // Positive acknowledge
                geminiResponseListener.onResponse(FinishReason.STOP, response.text());
                LogUtils.v(TAG, "Gemini succeeds");
              } else { // Redefine the hint of these kinds when the use cases are understood.
                geminiResponseListener.onResponse(FinishReason.ERROR_BLOCKED, /* response= */ null);
                LogUtils.e(
                    TAG,
                    "Gemini gave no answer, finish or block reason: %s",
                    (response.blockReason() != null)
                        ? response.blockReason()
                        : response.finishReason());
              }
            }

            @Override
            public void onFailure(GeminiFailure failure) {
              // The request performer has logged the failure. The listener speaks the text.
              geminiResponseListener.onResponse(
                  FinishReason.ERROR_RESPONSE, failure.userMessage(context));
            }

            @Override
            public void onCancelled() {
              LogUtils.v(TAG, "Cancelled a pending task.");
              geminiResponseListener.onError(ErrorReason.JOB_CANCELLED);
            }
          });
    } catch (JSONException e) {
      LogUtils.e(TAG, "Error processing Gemini request: " + e.getMessage());
      return false;
    }
    return true;
  }

  private boolean requestScreenOverviewOrQuery(GeminiCommand command) {
    GeminiResponseCallback<OverviewResponse> listener =
        command instanceof GeminiCommand.ScreenOverview overview
            ? overview.getListener()
            : ((GeminiCommand.ScreenQuery) command).getListener();
    if (!isSupported()) {
      listener.onError(ErrorReason.UNSUPPORTED);
      return false;
    }
    // A verified local model must remain usable without internet. Cloud routes still require
    // connectivity; if local inference later fails, its performer handles the API fallback.
    if (!hasLocalFallbackForRequest() && !GeminiFunctionUtils.canReachModel(context)) {
      listener.onError(ErrorReason.NETWORK_ERROR);
      return false;
    }
    try {
      JSONArray safetySettings =
          DataFieldUtils.createSafetySettingsJson(
              safetyThresholdHarassment,
              safetyThresholdHateSpeech,
              safetyThresholdSexuallyExplicit,
              safetyThresholdDangerousContent);
      if (command instanceof GeminiCommand.ScreenOverview overview) {
        screenOverviewRequester.requestOverview(overview, safetySettings);
      } else {
        screenOverviewRequester.requestQuery((GeminiCommand.ScreenQuery) command, safetySettings);
      }
    } catch (JSONException e) {
      LogUtils.e(TAG, "Error processing screen overview request: " + e.getMessage());
      return false;
    }
    return true;
  }

  @Override
  public void shutdown() {
    synchronized (this) {
      if (isShutdown) return;
      isShutdown = true;
    }
    // Stop accepting performer work first. Then cancel delayed key/fallback callbacks and close
    // the separately owned OpenAI-compatible fallback queue, if it was ever created.
    requestPerformer.shutdown();
    cancelCommand();
    AiServiceRequestPerformer performer = aiServiceRequestPerformer;
    if (performer != null) {
      performer.shutdown();
    }
  }

  @Override
  public void cancelCommand() {
    List<GeminiRestResponseCallback> scheduled;
    synchronized (this) {
      scheduled = providerFallbackState.cancelAll();
    }
    List<KeyRotationOperation> keyRotations;
    synchronized (keyRotationLock) {
      keyRotationGeneration++;
      synchronized (keyRotationOperations) {
        keyRotations = new ArrayList<>(keyRotationOperations);
      }
      // Cancel currently registered HTTP operations while new key attempts are excluded.
      requestPerformer.cancelExistingRequestIfNeeded();
    }
    for (KeyRotationOperation operation : keyRotations) {
      keyRetryHandler.removeCallbacksAndMessages(operation.token);
      try {
        finishKeyRotation(operation, operation.callback::onCancelled);
      } catch (RuntimeException e) {
        LogUtils.e(TAG, "Gemini cancellation callback failed: %s", e.getMessage());
      }
    }
    keyRetryHandler.removeCallbacksAndMessages(providerFallbackToken);
    for (GeminiRestResponseCallback callback : scheduled) {
      try {
        callback.onCancelled();
      } catch (RuntimeException e) {
        LogUtils.e(TAG, "Fallback cancellation callback failed: %s", e.getMessage());
      }
    }
    AiServiceRequestPerformer performer = aiServiceRequestPerformer;
    if (performer != null) {
      performer.cancelExistingRequests();
    }
  }

  @Override
  public boolean hasPendingTransaction() {
    AiServiceRequestPerformer performer = aiServiceRequestPerformer;
    return requestPerformer.hasPendingTransaction()
        || providerFallbackState.pendingCount() > 0
        || (performer != null && performer.hasPendingTransaction());
  }

  private boolean checkGeminiAvailability(
      String command, byte[] imageByteArray, GeminiResponseListener geminiResponseListener) {
    if (!isSupported()) {
      LogUtils.d(TAG, "Gemini API is not supported");
      geminiResponseListener.onError(ErrorReason.UNSUPPORTED);
      return false;
    }

    // Do not block a task with an available local primary or fallback model just because the device is offline.
    if (!hasLocalFallbackForRequest() && !GeminiFunctionUtils.canReachModel(context)) {
      LogUtils.d(TAG, "Internet is not connected");
      geminiResponseListener.onError(ErrorReason.NETWORK_ERROR);
      return false;
    }

    if (imageByteArray == null || imageByteArray.length == 0) {
      LogUtils.d(TAG, "screenshot is not provided.");
      geminiResponseListener.onError(ErrorReason.NO_IMAGE);
      return false;
    }
    if (TextUtils.isEmpty(command)) {
      LogUtils.d(TAG, "command part is empty.");
      geminiResponseListener.onError(ErrorReason.EMPTY_PROMPT);
      return false;
    }
    return true;
  }
}
