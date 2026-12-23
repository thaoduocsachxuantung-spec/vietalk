package com.google.android.accessibility.talkback.actor.gemini;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import com.google.android.accessibility.talkback.actor.gemini.DataFieldUtils.GeminiResponse;
import com.google.android.accessibility.talkback.actor.gemini.local.LocalModel;
import com.google.android.accessibility.talkback.actor.gemini.local.LocalModelManager;
import com.google.android.accessibility.talkback.actor.gemini.local.LocalModelTask;
import com.google.android.accessibility.talkback.actor.gemini.local.OnDeviceAiSettings;
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger;
import com.google.android.accessibility.talkback.imagecaption.IconProviderEntry;
import com.google.android.accessibility.talkback.imagecaption.ImagePriorityManager;
import com.google.android.accessibility.utils.SharedPreferencesUtils;
import com.google.android.libraries.accessibility.utils.log.LogUtils;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/**
 * Sends Gemini requests through the on-device Gemma model when the user enabled it, or through the
 * user's OpenAI-compatible AI service (including OpenRouter) or Google's REST API, with automatic
 * multi-key rotation, rate-limit throttling, and global System Instruction injection.
 */
public class LocalGemmaRequestPerformer extends GeminiRestRequestPerformer {

  private static final String TAG = "LocalGemmaRequest";

  private final Context context;
  private final SharedPreferences prefs;
  private final LocalGemmaRunner runner;
  private final LocalModelTask task;
  private final AiServiceRequestPerformer aiService;
  private final Handler mainHandler = new Handler(Looper.getMainLooper());
  private final Object delayedRequestToken = new Object();
  private final Object delayedRequestLock = new Object();
  private final AtomicReference<AtomicBoolean> activeLocalRequest = new AtomicReference<>();
  private GeminiRestResponseCallback delayedRequestCallback;
  private boolean isShutdown;

  public LocalGemmaRequestPerformer(Context context) {
    this(
        context,
        AiRequestController.policy(AiRequestController.Task.SCREEN_QA).getTimeoutMs(),
        AiRequestController.policy(AiRequestController.Task.SCREEN_QA).getMaxBusyRetries());
  }

  public LocalGemmaRequestPerformer(Context context, int timeoutMs, int maxBusyRetries) {
    this(context, timeoutMs, maxBusyRetries, LocalModelTask.IMAGE_DESCRIPTION);
  }

  public LocalGemmaRequestPerformer(
      Context context, int timeoutMs, int maxBusyRetries, LocalModelTask task) {
    super(context, timeoutMs, maxBusyRetries);
    this.context = context.getApplicationContext();
    this.prefs = SharedPreferencesUtils.getSharedPreferences(context);
    this.task = task;
    ExecutorService worker =
        Executors.newSingleThreadExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "on-device-ai");
              thread.setDaemon(true);
              return thread;
            });
    ExecutorService canceller =
        Executors.newSingleThreadExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "on-device-ai-cancel");
              thread.setDaemon(true);
              return thread;
            });
    this.runner =
        new LocalGemmaRunner(
            () -> LocalModelManager.Companion.get(this.context).llm(task),
            () -> LocalModelManager.Companion.get(this.context).currentLlm(),
            worker,
            canceller,
            mainHandler::post,
            LocalModelManager.Companion.get(this.context).getInferenceLock());
    this.aiService = new AiServiceRequestPerformer(this.context, timeoutMs, maxBusyRetries);
  }

  private boolean hasAvailableLocalModel() {
    return OnDeviceAiSettings.INSTANCE.isOnDevice(prefs)
        && LocalModelManager.Companion.get(context).modelForTask(task) != null;
  }

  private String providerPreferenceKey() {
    switch (task) {
      case ICON_DESCRIPTION:
        return AiProviderPreferences.PREF_ICON_DESCRIPTION_PRIORITY;
      case TRANSLATION:
        return AiProviderPreferences.PREF_TRANSLATION_PRIORITY;
      case IMAGE_DESCRIPTION:
      default:
        return AiProviderPreferences.PREF_IMAGE_DESCRIPTION_PRIORITY;
    }
  }

  private String localModelLabel() {
    LocalModel model = LocalModelManager.Companion.get(context).modelForTask(task);
    return model != null ? model.getId() : "local";
  }

  private boolean useOnDevice() {
    if (task == LocalModelTask.IMAGE_DESCRIPTION && ImagePriorityManager.hasSavedOrder(context)) {
      String modelId = ImagePriorityManager.preferredLocalModelId(context);
      LocalModelManager.Companion.get(context).setPreferredImageModelId(modelId);
      return hasAvailableLocalModel() && !ImagePriorityManager.isFirstProviderRemoteApi(context);
    }
    return hasAvailableLocalModel()
        && AiProviderPreferences.INSTANCE.isLocalFirst(prefs, providerPreferenceKey());
  }

  /**
   * Reports the preferred route for this task. This is deliberately distinct from whether a local
   * model is available as the fallback when API-first is selected.
   */
  public boolean willUseOnDeviceForCurrentTask() {
    return useOnDevice();
  }

  /** Whether an enabled local model can serve as this task's secondary provider. */
  public boolean hasLocalFallbackForCurrentTask() {
    return hasAvailableLocalModel();
  }

  /** Sends a request directly to Gemini, bypassing local AI and other configured AI services. */
  public void performGeminiApiRequest(
      String url, String apiKey, JSONObject postData, GeminiRestResponseCallback callback) {
    synchronized (delayedRequestLock) {
      if (isShutdown) {
        callback.onCancelled();
        return;
      }
      JSONObject finalPayload =
          ApiKeyRotator.injectSystemInstruction(
              postData, ApiKeyRotator.getSystemInstruction(prefs));
      // Admit the request while holding the same lock used by cancellation and shutdown.
      super.performRequest(url, apiKey, finalPayload, callback);
    }
  }

  /**
   * Runs only the local model, either as the selected local-first provider or as an API-first
   * fallback after configured API providers fail. System instructions and cancellation semantics
   * are preserved on both routes.
   */
  public void performLocalFallback(
      JSONObject postData, GeminiRestResponseCallback callback) {
    JSONObject finalPayload =
        ApiKeyRotator.injectSystemInstruction(
            postData, ApiKeyRotator.getSystemInstruction(prefs));
    AtomicBoolean localCancelled = new AtomicBoolean(false);
    AtomicBoolean localResolved = new AtomicBoolean(false);
    synchronized (delayedRequestLock) {
      if (isShutdown) {
        callback.onCancelled();
        return;
      }
      if (!hasAvailableLocalModel()) {
        callback.onFailure(GeminiFailure.other("No enabled local model supports this task"));
        return;
      }
      activeLocalRequest.set(localCancelled);
      runner.run(
          finalPayload,
          new GeminiRestResponseCallback() {
            private void finish(Runnable action) {
              if (!localResolved.compareAndSet(false, true)) return;
              synchronized (delayedRequestLock) {
                activeLocalRequest.compareAndSet(localCancelled, null);
                if (localCancelled.get() || isShutdown) {
                  callback.onCancelled();
                } else {
                  action.run();
                }
              }
            }

            @Override
            public void onResponse(GeminiResponse response) {
              finish(() -> callback.onResponse(response.withModelName(localModelLabel())));
            }

            @Override
            public void onFailure(GeminiFailure failure) {
              finish(() -> callback.onFailure(failure));
            }

            @Override
            public void onCancelled() {
              finish(callback::onCancelled);
            }
          });
    }
  }

  @Override
  public boolean isKeylessInitialized() {
    // A ready local-first model is also a valid keyless route. Otherwise OpenRouter can start
    // without a Gemini key; Gemini key availability is checked by the endpoint itself.
    return useOnDevice() || AiService.isSetUp(prefs);
  }

  @Override
  public void performRequest(
      String url, String apiKey, JSONObject postData, GeminiRestResponseCallback callback) {
    String sysInstruction = ApiKeyRotator.getSystemInstruction(prefs);
    JSONObject finalPayload = ApiKeyRotator.injectSystemInstruction(postData, sysInstruction);

    AtomicBoolean localCancelled = new AtomicBoolean(false);
    AtomicBoolean localResolved = new AtomicBoolean(false);
    synchronized (delayedRequestLock) {
      if (isShutdown) {
        callback.onCancelled();
        return;
      }
      if (task == LocalModelTask.IMAGE_DESCRIPTION && ImagePriorityManager.hasSavedOrder(context)) {
        List<IconProviderEntry> queue = ImagePriorityManager.getAvailableOrderedEntries(context);
        runOrderedImageProviders(url, apiKey, finalPayload, queue, 0, /* lastFailure= */ null, callback);
        return;
      }
      if (useOnDevice()) {
        DiagnosticLogger.logEvent(context, "local_ai", "request_started task=" + task);
        // Admit the request and publish its cancellation token atomically with respect to
        // cancelExistingRequestIfNeeded()/shutdown(). Starting the runner inside this lock
        // prevents cancellation from slipping between token publication and runner admission.
        activeLocalRequest.set(localCancelled);
        runner.run(
            finalPayload,
            new GeminiRestResponseCallback() {
              private void clearActiveRequest() {
                activeLocalRequest.compareAndSet(localCancelled, null);
              }

              @Override
              public void onResponse(GeminiResponse response) {
                if (localResolved.compareAndSet(false, true)) {
                  clearActiveRequest();
                  DiagnosticLogger.logEvent(context, "local_ai", "request_succeeded task=" + task);
                  loggingFailures(callback).onResponse(response.withModelName(localModelLabel()));
                }
              }

              @Override
              public void onFailure(GeminiFailure failure) {
                if (localResolved.compareAndSet(false, true)) {
                  DiagnosticLogger.logWarning(
                      context,
                      "local_ai",
                      "request_failed task="
                          + task
                          + " kind="
                          + failure.getKind()
                          + " status="
                          + failure.getStatusCode());
                  // A device/resource failure is terminal for a local-first request. Do not
                  // silently upload the user's image or screen content to a cloud provider.
                  if (failure.getKind() == GeminiFailure.Kind.ON_DEVICE) {
                    clearActiveRequest();
                    callback.onFailure(failure);
                    return;
                  }
                  LogUtils.w(TAG, "Local inference failed; falling back to configured API: %s",
                      failure.getMessage());
                  DiagnosticLogger.logEvent(
                      context, "local_ai", "fallback_to_api task=" + task);
                  synchronized (delayedRequestLock) {
                    // Keep this request visible to cancellation until the fallback is admitted.
                    // If cancellation wins this lock, no API request is started for the obsolete job.
                    if (localCancelled.get() || isShutdown) {
                      clearActiveRequest();
                      callback.onCancelled();
                    } else {
                      clearActiveRequest();
                      performApiRequest(url, apiKey, finalPayload, callback);
                    }
                  }
                }
              }

              @Override
              public void onCancelled() {
                if (localResolved.compareAndSet(false, true)) {
                  clearActiveRequest();
                  callback.onCancelled();
                }
              }
            });
        return;
      }
    }

    performApiRequest(url, apiKey, finalPayload, callback);
  }

  /** Uses Gemini first, OpenRouter second, and leaves local AI as the endpoint's final fallback. */
  private void performApiRequest(
      String url, String apiKey, JSONObject finalPayload, GeminiRestResponseCallback callback) {
    String userGeminiKeys = prefs.getString(GeminiApiKey.PREF_KEY, null);
    // Keep the user's key pool first and include the built-in key as a final recovery option.
    String rawGeminiKeys =
        (userGeminiKeys == null ? "" : userGeminiKeys)
            + (apiKey == null || apiKey.isEmpty() ? "" : "\n" + apiKey);
    final int payloadBytes = finalPayload.toString().length();
    final String requestedModel = extractModelFromUrl(url);
    final List<String> geminiKeys = ApiKeyRotator.parseKeys(rawGeminiKeys);
    boolean hasGemini = !geminiKeys.isEmpty();
    boolean hasOpenRouter = AiService.isSetUp(prefs);

    if (hasOpenRouter && AiService.INSTANCE.isOpenRouterAddress(AiService.INSTANCE.address(prefs))) {
      AutoModelSelector.refreshOpenRouterIfNeeded(context, prefs);
    }

    if (!hasGemini) {
      if (hasOpenRouter) {
        DiagnosticLogger.logEvent(context, "ai_api", "openrouter_direct task=" + task);
        performOpenRouterFallback(finalPayload, callback);
      } else {
        DiagnosticLogger.logWarning(context, "ai_api", "no_provider_configured task=" + task);
        performLocalFallbackOrFailure(
            finalPayload, callback, GeminiFailure.other("No API provider is configured"));
      }
      return;
    }

    AutoModelSelector.refreshGeminiIfNeeded(context, prefs, geminiKeys.get(0));
    List<String> modelCandidates =
        AutoModelSelector.geminiModelsForTask(prefs, task, requestedModel);
    if (modelCandidates.isEmpty()) {
      modelCandidates = java.util.Collections.singletonList(requestedModel);
    }
    performGeminiModelAt(
        url,
        rawGeminiKeys,
        geminiKeys,
        finalPayload,
        modelCandidates,
        0,
        hasOpenRouter,
        /* allowLocalFallback= */ true,
        payloadBytes,
        callback);
  }

  private void runOrderedImageProviders(
      String url,
      String apiKey,
      JSONObject finalPayload,
      List<IconProviderEntry> queue,
      int index,
      GeminiFailure lastFailure,
      GeminiRestResponseCallback callback) {
    if (isShutdown) {
      callback.onCancelled();
      return;
    }
    if (index >= queue.size()) {
      callback.onFailure(
          lastFailure != null
              ? lastFailure
              : GeminiFailure.other("No image description provider is configured"));
      return;
    }
    IconProviderEntry entry = queue.get(index);
    String id = entry.getId();
    GeminiRestResponseCallback nextOnFailure =
        new GeminiRestResponseCallback() {
          @Override
          public void onResponse(GeminiResponse response) {
            callback.onResponse(response);
          }

          @Override
          public void onFailure(GeminiFailure failure) {
            synchronized (delayedRequestLock) {
              if (isShutdown) {
                callback.onCancelled();
                return;
              }
              runOrderedImageProviders(
                  url, apiKey, finalPayload, queue, index + 1, failure, callback);
            }
          }

          @Override
          public void onCancelled() {
            callback.onCancelled();
          }
        };

    if (id.startsWith(ImagePriorityManager.PREFIX_LOCAL_MODEL)) {
      String modelId = id.substring(ImagePriorityManager.PREFIX_LOCAL_MODEL.length());
      LocalModelManager.Companion.get(context).setPreferredImageModelId(modelId);
      if (!OnDeviceAiSettings.INSTANCE.isOnDevice(prefs)
          || LocalModelManager.Companion.get(context).modelForTask(task) == null) {
        nextOnFailure.onFailure(GeminiFailure.other("Local model is unavailable: " + modelId));
        return;
      }
      AtomicBoolean localCancelled = new AtomicBoolean(false);
      AtomicBoolean localResolved = new AtomicBoolean(false);
      synchronized (delayedRequestLock) {
        if (isShutdown) {
          callback.onCancelled();
          return;
        }
        activeLocalRequest.set(localCancelled);
        runner.run(
            finalPayload,
            new GeminiRestResponseCallback() {
              private void clearActive() {
                activeLocalRequest.compareAndSet(localCancelled, null);
              }

              @Override
              public void onResponse(GeminiResponse response) {
                if (localResolved.compareAndSet(false, true)) {
                  clearActive();
                  callback.onResponse(response.withModelName(modelId));
                }
              }

              @Override
              public void onFailure(GeminiFailure failure) {
                if (localResolved.compareAndSet(false, true)) {
                  // Keep privacy boundary: do not silently upload local-first failure to cloud.
                  if (index == 0 && failure.getKind() == GeminiFailure.Kind.ON_DEVICE) {
                    clearActive();
                    callback.onFailure(failure);
                    return;
                  }
                  synchronized (delayedRequestLock) {
                    if (localCancelled.get() || isShutdown) {
                      clearActive();
                      callback.onCancelled();
                      return;
                    }
                    clearActive();
                    nextOnFailure.onFailure(failure);
                  }
                }
              }

              @Override
              public void onCancelled() {
                if (localResolved.compareAndSet(false, true)) {
                  clearActive();
                  callback.onCancelled();
                }
              }
            });
      }
      return;
    }

    if (ImagePriorityManager.ID_API_GEMINI.equals(id)) {
      String userGeminiKeys = prefs.getString(GeminiApiKey.PREF_KEY, null);
      String rawGeminiKeys =
          (userGeminiKeys == null ? "" : userGeminiKeys)
              + (apiKey == null || apiKey.isEmpty() ? "" : "\n" + apiKey);
      List<String> geminiKeys = ApiKeyRotator.parseKeys(rawGeminiKeys);
      if (geminiKeys.isEmpty()) {
        nextOnFailure.onFailure(GeminiFailure.other("No Gemini API key configured"));
        return;
      }
      final int payloadBytes = finalPayload.toString().length();
      final String requestedModel = extractModelFromUrl(url);
      AutoModelSelector.refreshGeminiIfNeeded(context, prefs, geminiKeys.get(0));
      List<String> modelCandidates =
          AutoModelSelector.geminiModelsForTask(prefs, task, requestedModel);
      if (modelCandidates.isEmpty()) {
        modelCandidates = java.util.Collections.singletonList(requestedModel);
      }
      performGeminiModelAt(
          url,
          rawGeminiKeys,
          geminiKeys,
          finalPayload,
          modelCandidates,
          0,
          /* hasOpenRouter= */ false,
          /* allowLocalFallback= */ false,
          payloadBytes,
          nextOnFailure);
      return;
    }

    if (ImagePriorityManager.ID_API_OPENROUTER.equals(id)) {
      if (!AiService.isSetUp(prefs)) {
        nextOnFailure.onFailure(GeminiFailure.other("OpenRouter API is not configured"));
        return;
      }
      final String address = AiService.INSTANCE.address(prefs);
      final int payloadBytes = finalPayload.toString().length();
      if (AiService.INSTANCE.isOpenRouterAddress(address)) {
        AutoModelSelector.refreshOpenRouterIfNeeded(context, prefs);
      }
      List<String> models =
          AiService.INSTANCE.isOpenRouterAddress(address)
              ? AutoModelSelector.openRouterModelsForTask(
                  prefs, task, payloadHasImage(finalPayload))
              : java.util.Collections.singletonList(AiService.INSTANCE.model(prefs));
      performOpenRouterModelAt(
          address, models, 0, finalPayload, payloadBytes, /* allowLocalFallback= */ false, nextOnFailure);
      return;
    }

    nextOnFailure.onFailure(GeminiFailure.other("Unknown image provider: " + id));
  }

  private void performGeminiModelAt(
      String baseUrl,
      String rawGeminiKeys,
      List<String> geminiKeys,
      JSONObject finalPayload,
      List<String> modelCandidates,
      int modelIndex,
      boolean hasOpenRouter,
      boolean allowLocalFallback,
      int payloadBytes,
      GeminiRestResponseCallback callback) {
    if (isShutdown) {
      callback.onCancelled();
      return;
    }
    final String geminiModel = modelCandidates.get(modelIndex);
    final String url = replaceModelInUrl(baseUrl, geminiModel);
    final long requestStartMs = SystemClock.elapsedRealtime();
    final String keyToUse =
        geminiKeys.size() == 1
            ? ApiKeyRotator.pickKey(rawGeminiKeys, ApiKeyRotator.getRpmLimit(prefs))
            : geminiKeys.get(0);
    final long delayMs =
        geminiKeys.size() == 1
            ? ApiKeyRotator.computeDelayMs(
                rawGeminiKeys, keyToUse, ApiKeyRotator.getRpmLimit(prefs))
            : 0L;

    GeminiRestResponseCallback geminiCallback =
        new GeminiRestResponseCallback() {
          @Override
          public void onResponse(GeminiResponse response) {
            boolean incompleteAnswer =
                response.blockReason() == null
                    && (!"STOP".equals(response.finishReason())
                        || response.text() == null
                        || response.text().toString().trim().isEmpty());
            if (incompleteAnswer && modelIndex + 1 < modelCandidates.size()) {
              DiagnosticLogger.logEvent(
                  context,
                  "ai_api",
                  "gemini_incomplete_rotate from="
                      + geminiModel
                      + " to="
                      + modelCandidates.get(modelIndex + 1));
              performGeminiModelAt(
                  baseUrl,
                  rawGeminiKeys,
                  geminiKeys,
                  finalPayload,
                  modelCandidates,
                  modelIndex + 1,
                  hasOpenRouter,
                  allowLocalFallback,
                  payloadBytes,
                  callback);
            } else if (hasOpenRouter && incompleteAnswer) {
              LogUtils.w(TAG, "Gemini returned an incomplete answer; trying OpenRouter");
              performOpenRouterFallback(finalPayload, callback);
            } else if (incompleteAnswer && allowLocalFallback) {
              performLocalFallbackOrFailure(
                  finalPayload,
                  callback,
                  GeminiFailure.other("Gemini returned an incomplete answer"));
            } else if (incompleteAnswer) {
              callback.onFailure(GeminiFailure.other("Gemini returned an incomplete answer"));
            } else {
              callback.onResponse(response);
            }
          }

          @Override
          public void onFailure(GeminiFailure failure) {
            long elapsedMs = SystemClock.elapsedRealtime() - requestStartMs;
            AutoModelSelector.markFailed("gemini", geminiModel, failure);
            DiagnosticLogger.logWarning(
                context,
                "ai_api",
                buildFailureLog(
                    "gemini_failed",
                    geminiModel,
                    failure,
                    elapsedMs,
                    delayMs,
                    payloadBytes));
            if (AutoModelSelector.shouldTryNextModel(failure)
                && modelIndex + 1 < modelCandidates.size()) {
              String nextModel = modelCandidates.get(modelIndex + 1);
              DiagnosticLogger.logEvent(
                  context,
                  "ai_api",
                  "gemini_model_rotated from="
                      + geminiModel
                      + " to="
                      + nextModel
                      + " kind="
                      + failure.getKind());
              performGeminiModelAt(
                  baseUrl,
                  rawGeminiKeys,
                  geminiKeys,
                  finalPayload,
                  modelCandidates,
                  modelIndex + 1,
                  hasOpenRouter,
                  allowLocalFallback,
                  payloadBytes,
                  callback);
              return;
            }
            if (hasOpenRouter && AiRequestController.shouldSwitchProvider(failure)) {
              LogUtils.w(TAG, "Gemini API failed; trying OpenRouter: %s", failure.getMessage());
              DiagnosticLogger.logEvent(context, "ai_api", "fallback_to_openrouter task=" + task);
              performOpenRouterFallback(finalPayload, callback);
            } else if (allowLocalFallback) {
              performLocalFallbackOrFailure(finalPayload, callback, failure);
            } else {
              callback.onFailure(failure);
            }
          }

          @Override
          public void onCancelled() {
            callback.onCancelled();
          }
        };

    if (geminiKeys.size() > 1) {
      performGeminiWithRotation(url, rawGeminiKeys, finalPayload, geminiKeys.size(), geminiCallback);
      return;
    }
    if (delayMs > 0L) {
      synchronized (delayedRequestLock) {
        if (isShutdown) {
          callback.onCancelled();
          return;
        }
        delayedRequestCallback = callback;
        mainHandler.postAtTime(
            () -> {
              synchronized (delayedRequestLock) {
                if (isShutdown || delayedRequestCallback != callback) return;
                delayedRequestCallback = null;
              }
              super.performRequest(url, keyToUse, finalPayload, geminiCallback);
            },
            delayedRequestToken,
            SystemClock.uptimeMillis() + delayMs);
      }
    } else {
      super.performRequest(url, keyToUse, finalPayload, geminiCallback);
    }
  }

  /** Uses the configured OpenRouter-compatible service after Gemini has failed or is unavailable. */
  private void performOpenRouterFallback(
      JSONObject finalPayload, GeminiRestResponseCallback callback) {
    final String address = AiService.INSTANCE.address(prefs);
    final int payloadBytes = finalPayload.toString().length();
    final List<String> models;
    if (AiService.INSTANCE.isOpenRouterAddress(address)) {
      models =
          AutoModelSelector.openRouterModelsForTask(
              prefs, task, payloadHasImage(finalPayload));
    } else {
      models = java.util.Collections.singletonList(AiService.INSTANCE.model(prefs));
    }
    performOpenRouterModelAt(
        address, models, 0, finalPayload, payloadBytes, /* allowLocalFallback= */ true, callback);
  }

  private void performOpenRouterModelAt(
      String address,
      List<String> models,
      int modelIndex,
      JSONObject finalPayload,
      int payloadBytes,
      boolean allowLocalFallback,
      GeminiRestResponseCallback callback) {
    if (isShutdown) {
      callback.onCancelled();
      return;
    }
    final long startMs = SystemClock.elapsedRealtime();
    final String model = models.get(modelIndex);
    aiService.performRequest(
        address,
        model,
        AiService.INSTANCE.rawApiKeys(prefs),
        finalPayload,
        new GeminiRestResponseCallback() {
          @Override
          public void onResponse(GeminiResponse response) {
            callback.onResponse(response);
          }

          @Override
          public void onFailure(GeminiFailure failure) {
            long elapsedMs = SystemClock.elapsedRealtime() - startMs;
            AutoModelSelector.markFailed("openrouter", model, failure);
            DiagnosticLogger.logWarning(
                context,
                "ai_api",
                buildFailureLog("openrouter_failed", model, failure, elapsedMs, 0L, payloadBytes));
            if (AutoModelSelector.shouldTryNextModel(failure) && modelIndex + 1 < models.size()) {
              DiagnosticLogger.logEvent(
                  context,
                  "ai_api",
                  "openrouter_model_rotated from="
                      + model
                      + " to="
                      + models.get(modelIndex + 1)
                      + " kind="
                      + failure.getKind());
              performOpenRouterModelAt(
                  address,
                  models,
                  modelIndex + 1,
                  finalPayload,
                  payloadBytes,
                  allowLocalFallback,
                  callback);
              return;
            }
            if (allowLocalFallback) {
              performLocalFallbackOrFailure(finalPayload, callback, failure);
            } else {
              callback.onFailure(failure);
            }
          }

          @Override
          public void onCancelled() {
            callback.onCancelled();
          }
        });
  }

  private static String replaceModelInUrl(String url, String model) {
    if (url == null || url.isEmpty() || model == null || model.isEmpty()) {
      return url;
    }
    String existing = extractModelFromUrl(url);
    if ("unknown".equals(existing) || existing.equals(model)) {
      return url;
    }
    return url.replace("models/" + existing, "models/" + model);
  }

  private static boolean payloadHasImage(JSONObject payload) {
    return payload != null && payload.toString().contains("inline_data");
  }

  private String buildFailureLog(
      String event,
      String model,
      GeminiFailure failure,
      long elapsedMs,
      long delayMs,
      int payloadBytes) {
    String msg = sanitizeFailureMessage(failure.getMessage());
    return event
        + " task="
        + task
        + " model="
        + model
        + " kind="
        + failure.getKind()
        + " status="
        + failure.getStatusCode()
        + " elapsedMs="
        + elapsedMs
        + " delayMs="
        + delayMs
        + " payloadBytes="
        + payloadBytes
        + " net="
        + describeNetwork()
        + (msg.isEmpty() ? "" : " msg=" + msg);
  }

  private static String extractModelFromUrl(String url) {
    if (url == null || url.isEmpty()) {
      return "unknown";
    }
    int q = url.indexOf('?');
    String path = q >= 0 ? url.substring(0, q) : url;
    int slash = path.lastIndexOf('/');
    String tail = slash >= 0 ? path.substring(slash + 1) : path;
    int colon = tail.indexOf(':');
    return colon > 0 ? tail.substring(0, colon) : tail;
  }

  private static String sanitizeFailureMessage(String raw) {
    if (raw == null || raw.isEmpty()) {
      return "";
    }
    String cleaned = raw.replaceAll("key=[^&\\s]+", "key=***").replaceAll("\\s+", " ").trim();
    return cleaned.length() > 120 ? cleaned.substring(0, 120) : cleaned;
  }

  private String describeNetwork() {
    try {
      ConnectivityManager cm =
          (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
      if (cm == null) {
        return "UNKNOWN";
      }
      Network active = cm.getActiveNetwork();
      if (active == null) {
        return "NONE";
      }
      NetworkCapabilities caps = cm.getNetworkCapabilities(active);
      if (caps == null) {
        return "NONE";
      }
      String transport;
      if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
        transport = "WIFI";
      } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
        transport = "CELLULAR";
      } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
        transport = "VPN";
      } else {
        transport = "OTHER";
      }
      boolean validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
      return transport + (validated ? "_OK" : "_UNVALIDATED");
    } catch (Exception e) {
      return "ERR";
    }
  }

  /**
   * Completes API-first routing with local AI only after all configured API providers fail.
   * Cancellation is terminal and is never converted into a provider fallback.
   */
  private void performLocalFallbackOrFailure(
      JSONObject payload, GeminiRestResponseCallback callback, GeminiFailure apiFailure) {
    if (!hasLocalFallbackForCurrentTask()) {
      DiagnosticLogger.logWarning(
          context,
          "ai_api",
          "all_providers_failed task="
              + task
              + " kind="
              + apiFailure.getKind()
              + " status="
              + apiFailure.getStatusCode());
      callback.onFailure(apiFailure);
      return;
    }
    LogUtils.w(TAG, "API providers failed; trying the enabled local model for task %s", task);
    DiagnosticLogger.logEvent(context, "ai_api", "fallback_to_local task=" + task);
    performLocalFallback(payload, callback);
  }

  private void performGeminiWithRotation(
      String url,
      String rawKeys,
      JSONObject payload,
      int attemptsRemaining,
      GeminiRestResponseCallback callback) {
    String keyToUse = ApiKeyRotator.pickKey(rawKeys, ApiKeyRotator.getRpmLimit(prefs));
    super.performRequest(
        url,
        keyToUse,
        payload,
        new GeminiRestResponseCallback() {
          @Override
          public void onResponse(GeminiResponse response) {
            callback.onResponse(response);
          }

          @Override
          public void onFailure(GeminiFailure failure) {
            boolean keySpecificFailure =
                failure.getKind() == GeminiFailure.Kind.API_KEY
                    || failure.getKind() == GeminiFailure.Kind.QUOTA
                    || isRateLimitFailure(failure);
            if (failure.getKind() == GeminiFailure.Kind.QUOTA || isRateLimitFailure(failure)) {
              // Cool down a key even when it was the final configured key before provider fallback.
              ApiKeyRotator.markRateLimited(keyToUse);
            }
            if (keySpecificFailure && attemptsRemaining > 1) {
              DiagnosticLogger.logEvent(
                  context,
                  "ai_api",
                  "key_rotated kind="
                      + failure.getKind()
                      + " status="
                      + failure.getStatusCode()
                      + " remaining="
                      + (attemptsRemaining - 1));
              performGeminiWithRotation(
                  url, rawKeys, payload, attemptsRemaining - 1, callback);
            } else {
              callback.onFailure(failure);
            }
          }

          @Override
          public void onCancelled() {
            callback.onCancelled();
          }
        });
  }

  private static boolean isRateLimitFailure(GeminiFailure failure) {
    return failure.getKind() == GeminiFailure.Kind.BUSY || failure.getStatusCode() == 429;
  }

  @Override
  public void cancelExistingRequestIfNeeded() {
    GeminiRestResponseCallback delayedCallback;
    synchronized (delayedRequestLock) {
      AtomicBoolean localRequest = activeLocalRequest.get();
      if (localRequest != null) localRequest.set(true);
      mainHandler.removeCallbacksAndMessages(delayedRequestToken);
      delayedCallback = delayedRequestCallback;
      delayedRequestCallback = null;
    }
    if (delayedCallback != null) {
      try {
        delayedCallback.onCancelled();
      } catch (RuntimeException e) {
        // A client callback must not prevent cancellation of the local model and HTTP queues.
        LogUtils.e(TAG, "Delayed cancellation callback failed: %s", e.getMessage());
      }
    }
    // This performer owns three independent request paths: local Gemma, the configured AI
    // service, and the inherited Gemini Volley queue. Cancel all three on request replacement.
    runner.cancel();
    aiService.cancelExistingRequests();
    super.cancelExistingRequestIfNeeded();
  }

  @Override
  public void shutdown() {
    synchronized (delayedRequestLock) {
      if (isShutdown) return;
      isShutdown = true;
      AtomicBoolean localRequest = activeLocalRequest.get();
      if (localRequest != null) localRequest.set(true);
    }
    // Close each owned request path. The AI service has its own Volley queue and must be stopped
    // separately from the inherited Gemini queue.
    runner.shutdown();
    aiService.shutdown();
    super.shutdown();
  }

  @Override
  public boolean hasPendingTransaction() {
    // Include the configured AI service queue so the endpoint does not admit a second request
    // while an OpenAI-compatible provider is still processing the first one.
    return runner.getHasPending()
        || aiService.hasPendingTransaction()
        || super.hasPendingTransaction();
  }
}
