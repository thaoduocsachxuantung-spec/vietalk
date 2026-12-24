/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License.
 */

package com.google.android.accessibility.talkback.actor.gemini

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import com.google.android.accessibility.talkback.BuildConfig
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger
import com.google.android.accessibility.talkback.actor.gemini.GeminiRestRequestPerformer.GeminiRestResponseCallback
import com.google.android.accessibility.talkback.actor.gemini.local.LocalModelManager
import com.google.android.accessibility.talkback.actor.gemini.local.LocalModelTask
import com.google.android.accessibility.talkback.actor.gemini.local.OnDeviceAiSettings
import com.google.android.accessibility.utils.SharedPreferencesUtils
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject

/** What an icon request asks the model for. */
enum class IconPromptMode {
  /** A short label for the control; readable text is returned as it is. */
  LABEL,
  /** Only the icon itself is named; badges and counts are ignored. */
  ICON_ONLY,
}

/**
 * Gives a short label to an otherwise unlabeled screen icon.
 *
 * Gemini is tried first when the user has supplied a Gemini key. The configured OpenAI-compatible
 * service (for example OpenRouter) is used when Gemini is unavailable or cannot provide a label.
 * No built-in key is used, so this background feature cannot silently consume a paid app key.
 */
object IconAiLabeler {
  private const val GEMINI_URL =
    "https://generativelanguage.googleapis.com/v1beta/models/%s:generateContent"
  private const val PROMPT =
    "Look at this UI element. If it contains readable text (even alongside an icon), reply with " +
      "only the exact text written on it. If it has only an icon or image without text, reply with " +
      "only a brief Vietnamese description of the icon itself (for example: 'biểu tượng điện thoại', " +
      "'biểu tượng kính lúp'), 2 to 5 words, without guessing an action. If unrecognizable, " +
      "reply exactly UNKNOWN."

  /**
   * Used when the element already has a short changing text on it (such as a cart badge "3"):
   * only the icon itself is named, and numbers or badges are ignored.
   */
  private const val ICON_ONLY_PROMPT =
    "Look at this UI element. Ignore any small number, count or badge on it. Reply with only a " +
      "brief Vietnamese name of the icon itself (for example: 'giỏ hàng', 'kính lúp', " +
      "'thông báo'), 2 to 5 words, without guessing an action. If unrecognizable, " +
      "reply exactly UNKNOWN."

  /** Longest label (in characters) that is accepted and stored automatically. */
  const val MAX_LABEL_CHARS = 120

  /** Most words an automatically accepted label may have. */
  const val MAX_LABEL_WORDS = 30

  /** How long a cloud provider is awaited before the next provider is tried. */
  private const val CLOUD_PROVIDER_WAIT_MS = 10_000L

  private val fallbackHandler = Handler(Looper.getMainLooper())

  @Volatile private var geminiPerformer: GeminiRestRequestPerformer? = null
  @Volatile private var aiServicePerformer: AiServiceRequestPerformer? = null
  @Volatile private var globalVisionGeminiPerformer: GeminiRestRequestPerformer? = null
  @Volatile private var globalVisionAiServicePerformer: AiServiceRequestPerformer? = null
  @Volatile private var localPerformer: LocalGemmaRequestPerformer? = null

  private data class LocalLabelRequest(
    val context: Context,
    val prefs: SharedPreferences,
    val request: JSONObject,
    val orderedGeminiKeys: List<String>,
    val geminiModel: String,
    val useGemini: Boolean,
    val useAiService: Boolean,
    val apiAlreadyTried: Boolean,
    val callback: (String?) -> Unit,
    /** The local model the user ranked for this request, or null to use the lightest one. */
    val localModelId: String? = null,
    /** True for a label the user is waiting for; it goes before background work such as scans. */
    val foreground: Boolean = false,
  )

  // LocalGemmaRunner deliberately runs one inference at a time and cancels a replaced request.
  // VirtualScreen can discover several distinct icons in one scan, so serialize those requests
  // here rather than allowing each new icon to cancel the previous one.
  private val localQueueLock = Any()
  private val localQueue = ArrayDeque<LocalLabelRequest>()
  private var localRequestInFlight = false

  /** Returns whether an explicitly configured provider can be used for icon labeling. */
  @JvmStatic
  fun isConfigured(context: Context): Boolean {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context.applicationContext)
    val hasGeminiKey = GeminiApiKey.hasKey(prefs, "")
    val geminiModel = GeminiModel.effectiveModel(prefs, BuildConfig.GEMINI_MODEL)
    val useGemini = hasGeminiKey && geminiModel.isNotEmpty()
    // Icon labeling always sends an image. Only OpenRouter's free router is currently
    // verified to select image-capable endpoints; a generic chat-completions URL is not enough.
    val useAiService =
      isAiServiceEligible(AiService.address(prefs), AiService.isSetUp(prefs), imageRequest = null)
    val hasLocalModel =
      OnDeviceAiSettings.isOnDevice(prefs) &&
        LocalModelManager.get(context.applicationContext)
          .modelForTask(LocalModelTask.ICON_DESCRIPTION) != null
    return hasLocalModel || useGemini || useAiService
  }

  @JvmStatic
  fun labelWithProvider(
    context: Context,
    image: Bitmap,
    providerId: String,
    callback: (String?) -> Unit,
  ) = labelWithProvider(context, image, providerId, false, callback)

  /** Like the overload above; [iconOnly] names only the icon and ignores badge numbers or text. */
  @JvmStatic
  fun labelWithProvider(
    context: Context,
    image: Bitmap,
    providerId: String,
    iconOnly: Boolean,
    callback: (String?) -> Unit,
  ) =
    labelWithProvider(
      context,
      image,
      providerId,
      if (iconOnly) IconPromptMode.ICON_ONLY else IconPromptMode.LABEL,
      null,
      callback,
    )

  /** The prompt for [mode], with an optional short [hint] about the control (its internal name). */
  internal fun promptFor(mode: IconPromptMode, hint: String?): String {
    val base =
      when (mode) {
        IconPromptMode.LABEL -> PROMPT
        IconPromptMode.ICON_ONLY -> ICON_ONLY_PROMPT
      }
    val clean = hint?.replace(Regex("[^A-Za-z0-9_.:' -]"), " ")?.trim()?.take(120).orEmpty()
    return if (clean.isEmpty()) base else "$base Context: $clean."
  }

  /**
   * Asks one provider for a label. The [hint] is a short English note about the control, such as
   * its internal id, which helps a model name a single-letter or count badge correctly.
   */
  @JvmStatic
  fun labelWithProvider(
    context: Context,
    image: Bitmap,
    providerId: String,
    mode: IconPromptMode,
    hint: String?,
    callback: (String?) -> Unit,
  ) {
    val prompt = promptFor(mode, hint)
    val appContext = context.applicationContext
    val prefs = SharedPreferencesUtils.getSharedPreferences(appContext)
    val callbackDelivered = AtomicBoolean(false)
    val deliveredEmpty = AtomicBoolean(false)
    val lateDelivered = AtomicBoolean(false)
    val deliver: (String?) -> Unit = { label ->
      if (callbackDelivered.compareAndSet(false, true)) {
        if (label == null) deliveredEmpty.set(true)
        DiagnosticLogger.logEvent(
          appContext,
          "icon_ai",
          "provider=$providerId " +
            if (label != null) "labeled len=${label.length} vi=${hasVietnameseMarks(label)}"
            else "empty_or_failed",
        )
        callback(label)
      } else if (label != null && deliveredEmpty.get() && lateDelivered.compareAndSet(false, true)) {
        // The wait ended with no label, but the provider answered afterwards. Keep the answer so
        // the caller can save it and announce it if the focus has not moved.
        DiagnosticLogger.logEvent(
          appContext,
          "icon_ai",
          "provider=$providerId late_labeled len=${label.length} vi=${hasVietnameseMarks(label)}",
        )
        callback(label)
      }
    }

    val request =
      try {
        val encoded = DataFieldUtils.encodeImage(image)
        if (encoded.isEmpty()) {
          deliver(null)
          return
        }
        val parts =
          JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(
              JSONObject().put(
                "inlineData",
                JSONObject().put("mimeType", "image/jpeg").put("data", encoded),
              )
            )
        JSONObject()
          .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
          .put(
            "safetySettings",
            DataFieldUtils.createSafetySettingsJson(
              "BLOCK_MEDIUM_AND_ABOVE",
              "BLOCK_MEDIUM_AND_ABOVE",
              "BLOCK_MEDIUM_AND_ABOVE",
              "BLOCK_MEDIUM_AND_ABOVE",
            ),
          )
          .put(
            "generationConfig",
            JSONObject().put("temperature", 0.0).put("topP", 0.85).put("topK", 1),
          )
      } catch (e: Exception) {
        deliver(null)
        return
      }

    if (providerId.startsWith("local:")) {
      val hasLocal =
        LocalModelManager.get(appContext).modelForTask(LocalModelTask.ICON_DESCRIPTION) != null
      if (!hasLocal) {
        deliver(null)
        return
      }
      enqueueLocalRequest(
        LocalLabelRequest(
          appContext,
          prefs,
          request,
          orderedGeminiKeys = emptyList(),
          geminiModel = "",
          useGemini = false,
          useAiService = false,
          apiAlreadyTried = true,
          callback = deliver,
          localModelId = providerId.removePrefix("local:").ifEmpty { null },
          foreground = true,
        )
      )
      return
    }

    val geminiKey = GeminiApiKey.effectiveKey(prefs, "")
    val geminiKeys = ApiKeyRotator.parseKeys(GeminiApiKey.rawUserKeys(prefs))
    val orderedGeminiKeys =
      if (geminiKey.isEmpty()) emptyList()
      else listOf(geminiKey) + geminiKeys.filterNot { it == geminiKey }
    val geminiModel = GeminiModel.effectiveModel(prefs, BuildConfig.GEMINI_MODEL)

    if (providerId == "api_gemini") {
      if (orderedGeminiKeys.isEmpty() || geminiModel.isEmpty()) {
        deliver(null)
        return
      }
      fallbackHandler.postDelayed({ deliver(null) }, CLOUD_PROVIDER_WAIT_MS)
      requestApiProviders(
        appContext,
        prefs,
        request,
        orderedGeminiKeys,
        geminiModel,
        useGemini = true,
        useAiService = false,
      ) { label, _ -> deliver(label) }
      return
    }

    if (providerId == "api_openrouter") {
      val useAiService =
        isAiServiceEligible(AiService.address(prefs), AiService.isSetUp(prefs), request)
      if (!useAiService) {
        deliver(null)
        return
      }
      fallbackHandler.postDelayed({ deliver(null) }, CLOUD_PROVIDER_WAIT_MS)
      requestApiProviders(
        appContext,
        prefs,
        request,
        orderedGeminiKeys = emptyList(),
        geminiModel = "",
        useGemini = false,
        useAiService = true,
      ) { label, _ -> deliver(label) }
      return
    }

    label(context, image, callback)
  }

  /**
   * Sends [image] and a custom [prompt] to a specific [providerId] (`api_gemini` or
   * `api_openrouter`) and returns the raw un-truncated response text.
   */
  @JvmStatic
  fun requestRawWithProvider(
    context: Context,
    image: Bitmap,
    providerId: String,
    prompt: String,
    callback: (String?) -> Unit,
  ) {
    requestRawWithProviderDetailed(
      context,
      image,
      providerId,
      prompt,
      CLOUD_PROVIDER_WAIT_MS.toInt(),
    ) { raw, _ ->
      callback(raw)
    }
  }

  /**
   * Sends [image] and a custom [prompt] to a specific [providerId] (`api_gemini` or
   * `api_openrouter`) using the given [timeoutMs], returning the raw response text or the
   * [GeminiFailure] describing why the request failed.
   */
  @JvmStatic
  fun requestRawWithProviderDetailed(
    context: Context,
    image: Bitmap,
    providerId: String,
    prompt: String,
    timeoutMs: Int,
    callback: (String?, GeminiFailure?) -> Unit,
  ) {
    val appContext = context.applicationContext
    val prefs = SharedPreferencesUtils.getSharedPreferences(appContext)
    val callbackDelivered = AtomicBoolean(false)
    val timeoutRunnable = AtomicReference<Runnable?>(null)
    val deliver: (String?, GeminiFailure?) -> Unit = { raw, failure ->
      if (callbackDelivered.compareAndSet(false, true)) {
        timeoutRunnable.getAndSet(null)?.let(fallbackHandler::removeCallbacks)
        callback(raw, failure)
      }
    }

    val request =
      try {
        val encoded = DataFieldUtils.encodeImage(image)
        if (encoded.isEmpty()) {
          deliver(null, GeminiFailure(GeminiFailure.Kind.OTHER))
          return
        }
        val parts =
          JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(
              JSONObject().put(
                "inlineData",
                JSONObject().put("mimeType", "image/jpeg").put("data", encoded),
              )
            )
        JSONObject()
          .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
          .put(
            "safetySettings",
            DataFieldUtils.createSafetySettingsJson(
              "BLOCK_MEDIUM_AND_ABOVE",
              "BLOCK_MEDIUM_AND_ABOVE",
              "BLOCK_MEDIUM_AND_ABOVE",
              "BLOCK_MEDIUM_AND_ABOVE",
            ),
          )
          .put(
            "generationConfig",
            JSONObject().put("temperature", 0.0).put("topP", 0.85).put("topK", 1),
          )
      } catch (_: Exception) {
        deliver(null, GeminiFailure(GeminiFailure.Kind.OTHER))
        return
      }

    val effectiveTimeoutMs = timeoutMs.coerceAtLeast(1_000)
    val useLongTimeout = effectiveTimeoutMs > CLOUD_PROVIDER_WAIT_MS

    if (providerId == "api_gemini") {
      val geminiKey = GeminiApiKey.effectiveKey(prefs, "")
      val geminiKeys = ApiKeyRotator.parseKeys(GeminiApiKey.rawUserKeys(prefs))
      val orderedGeminiKeys =
        if (geminiKey.isEmpty()) emptyList()
        else listOf(geminiKey) + geminiKeys.filterNot { it == geminiKey }
      val geminiModel = GeminiModel.effectiveModel(prefs, BuildConfig.GEMINI_MODEL)
      if (orderedGeminiKeys.isEmpty() || geminiModel.isEmpty()) {
        deliver(null, GeminiFailure(GeminiFailure.Kind.API_KEY))
        return
      }
      val timer = Runnable { deliver(null, GeminiFailure(GeminiFailure.Kind.TIMEOUT)) }
      timeoutRunnable.set(timer)
      fallbackHandler.postDelayed(timer, effectiveTimeoutMs.toLong())
      requestGeminiInternal(
        appContext,
        orderedGeminiKeys,
        geminiModel,
        request,
        cleanResult = false,
        useLongTimeout = useLongTimeout,
        callback = { raw, _, _ ->
          deliver(raw, null)
        },
        onFailureReported = { failure ->
          deliver(null, failure)
        },
      )
      return
    }

    if (providerId == "api_openrouter") {
      val useAiService =
        isAiServiceEligible(AiService.address(prefs), AiService.isSetUp(prefs), request)
      if (!useAiService) {
        deliver(null, GeminiFailure(GeminiFailure.Kind.API_KEY, aiService = true))
        return
      }
      val timer =
        Runnable { deliver(null, GeminiFailure(GeminiFailure.Kind.TIMEOUT, aiService = true)) }
      timeoutRunnable.set(timer)
      fallbackHandler.postDelayed(timer, effectiveTimeoutMs.toLong())
      requestAiServiceInternal(
        appContext,
        prefs,
        request,
        cleanResult = false,
        useLongTimeout = useLongTimeout,
        callback = { raw, _ ->
          deliver(raw, null)
        },
        onFailureReported = { failure ->
          deliver(null, failure)
        },
      )
      return
    }

    deliver(null, GeminiFailure(GeminiFailure.Kind.OTHER))
  }

  @JvmStatic
  fun label(context: Context, image: Bitmap, callback: (String?) -> Unit) {
    val appContext = context.applicationContext
    val prefs = SharedPreferencesUtils.getSharedPreferences(appContext)
    val callbackDelivered = AtomicBoolean(false)
    val deliver: (String?) -> Unit = { label ->
      if (callbackDelivered.compareAndSet(false, true)) {
        DiagnosticLogger.logEvent(
          appContext,
          "icon_ai",
          if (label != null) "labeled len=${label.length}" else "empty_or_failed",
        )
        callback(label)
      }
    }
    val geminiKey = GeminiApiKey.effectiveKey(prefs, "")
    val geminiKeys = ApiKeyRotator.parseKeys(GeminiApiKey.rawUserKeys(prefs))
    val orderedGeminiKeys =
      if (geminiKey.isEmpty()) emptyList()
      else listOf(geminiKey) + geminiKeys.filterNot { it == geminiKey }
    val geminiModel = GeminiModel.effectiveModel(prefs, BuildConfig.GEMINI_MODEL)
    val useGemini = orderedGeminiKeys.isNotEmpty() && geminiModel.isNotEmpty()
    // The request is image-bearing, so eligibility is checked again against its actual payload.
    val request =
      try {
        val encoded = DataFieldUtils.encodeImage(image)
        if (encoded.isEmpty()) {
          deliver(null)
          return
        }
        // Build the body directly: DataFieldUtils.createPostDataJson logs its parts, which
        // would include the base64 screenshot in verbose log output.
        val parts =
          JSONArray()
            .put(JSONObject().put("text", PROMPT))
            .put(
              JSONObject().put(
                "inlineData",
                JSONObject().put("mimeType", "image/jpeg").put("data", encoded),
              )
            )
        JSONObject()
          .put(
            "contents",
            JSONArray().put(JSONObject().put("role", "user").put("parts", parts)),
          )
          .put(
            "safetySettings",
            DataFieldUtils.createSafetySettingsJson(
              "BLOCK_MEDIUM_AND_ABOVE",
              "BLOCK_MEDIUM_AND_ABOVE",
              "BLOCK_MEDIUM_AND_ABOVE",
              "BLOCK_MEDIUM_AND_ABOVE",
            ),
          )
          .put(
            "generationConfig",
            JSONObject().put("temperature", 0.0).put("topP", 0.85).put("topK", 1),
          )
      } catch (e: Exception) {
        deliver(null)
        return
      }

    val useAiService =
      isAiServiceEligible(
        AiService.address(prefs),
        AiService.isSetUp(prefs),
        request,
      )
    val hasLocalModel =
      OnDeviceAiSettings.isOnDevice(prefs) &&
        LocalModelManager.get(appContext).modelForTask(LocalModelTask.ICON_DESCRIPTION) != null
    val useLocal =
      hasLocalModel &&
        AiProviderPreferences.isLocalFirst(
          prefs, AiProviderPreferences.PREF_ICON_DESCRIPTION_PRIORITY)

    if (useLocal) {
      enqueueLocalRequest(
        LocalLabelRequest(
          appContext,
          prefs,
          request,
          orderedGeminiKeys,
          geminiModel,
          useGemini,
          useAiService,
          apiAlreadyTried = false,
          callback = deliver,
        )
      )
      return
    }

    requestApiProviders(
      appContext,
      prefs,
      request,
      orderedGeminiKeys,
      geminiModel,
      useGemini,
      useAiService,
    ) { label, cancelled ->
      if (label != null) {
        deliver(label)
      } else if (cancelled) {
        deliver(null)
      } else if (hasLocalModel) {
        // API-first is a preference, not a prohibition: if the cloud providers cannot label the
        // icon, use the installed local model as the secondary provider.
        enqueueLocalRequest(
          LocalLabelRequest(
            appContext,
            prefs,
            request,
            orderedGeminiKeys,
            geminiModel,
            useGemini,
            useAiService,
            apiAlreadyTried = true,
            callback = deliver,
          )
        )
      } else {
        deliver(null)
      }
    }
  }


  private fun enqueueLocalRequest(request: LocalLabelRequest) {
    val dropped = ArrayList<LocalLabelRequest>()
    val shouldStart = synchronized(localQueueLock) {
      if (request.foreground) {
        // Drop older unstarted foreground icon requests so fast swiping never builds a laggy
        // backlog. Any request already running (localRequestInFlight) finishes and caches silently.
        val iterator = localQueue.iterator()
        while (iterator.hasNext()) {
          val queued = iterator.next()
          if (queued.foreground) {
            iterator.remove()
            dropped.add(queued)
          }
        }
        localQueue.addFirst(request)
      } else {
        localQueue.addLast(request)
      }
      if (localRequestInFlight) {
        false
      } else {
        localRequestInFlight = true
        true
      }
    }
    for (stale in dropped) {
      stale.callback(null)
    }
    if (shouldStart) runNextLocalRequest()
  }

  /** Runs queued local icon requests serially because the local runner owns one inference slot. */
  private fun runNextLocalRequest() {
    val pending = synchronized(localQueueLock) {
      if (localQueue.isEmpty()) {
        localRequestInFlight = false
        null
      } else {
        localQueue.removeFirst()
      }
    } ?: return

    val resolved = AtomicBoolean(false)
    val finish: (String?) -> Unit = { label ->
      if (resolved.compareAndSet(false, true)) {
        try {
          pending.callback(label)
        } finally {
          runNextLocalRequest()
        }
      }
    }

    // Use the model ranked in the icon priority list (the request runs now, one at a time).
    LocalModelManager.get(pending.context).preferredIconModelId = pending.localModelId
    try {
      val performer =
        localPerformer
          ?: synchronized(this) {
            localPerformer
              ?: LocalGemmaRequestPerformer(
                  pending.context,
                  AiRequestController.policy(AiRequestController.Task.ICON_RECOGNITION).timeoutMs,
                  AiRequestController.policy(AiRequestController.Task.ICON_RECOGNITION).maxBusyRetries,
                  LocalModelTask.ICON_DESCRIPTION,
                ).also { localPerformer = it }
          }
      val localCallback = object : GeminiRestResponseCallback {
          override fun onResponse(response: DataFieldUtils.GeminiResponse) {
            val label = cleanAndLog(pending.context, "local", response.text())
            if (label != null) {
              finish(label)
            } else if (pending.apiAlreadyTried) {
              finish(null)
            } else {
              // Local-first received no usable label. Try the configured cloud providers once
              // before advancing to the next queued icon.
              try {
                requestApiProviders(
                  pending.context,
                  pending.prefs,
                  pending.request,
                  pending.orderedGeminiKeys,
                  pending.geminiModel,
                  pending.useGemini,
                  pending.useAiService,
                ) { label, cancelled -> finish(if (cancelled) null else label) }
              } catch (_: Exception) {
                finish(null)
              }
            }
          }

          override fun onFailure(failure: GeminiFailure) {
            if (pending.apiAlreadyTried || !shouldFallbackToApiAfterLocalFailure(failure.kind)) {
              // A local resource/device failure is terminal in local-first mode. Do not upload
              // the icon screenshot to a cloud provider when the phone reports that local
              // inference could not safely run (for example, insufficient memory).
              finish(null)
            } else {
              // Ordinary local inference failures may try the configured API providers once.
              try {
                requestApiProviders(
                  pending.context,
                  pending.prefs,
                  pending.request,
                  pending.orderedGeminiKeys,
                  pending.geminiModel,
                  pending.useGemini,
                  pending.useAiService,
                ) { label, cancelled -> finish(if (cancelled) null else label) }
              } catch (_: Exception) {
                finish(null)
              }
            }
          }

          override fun onCancelled() {
            finish(null)
          }
        }
      performer.performLocalFallback(pending.request, localCallback)
    } catch (_: Exception) {
      finish(null)
    }
  }

  private fun requestApiProviders(
    context: Context,
    prefs: android.content.SharedPreferences,
    request: JSONObject,
    orderedGeminiKeys: List<String>,
    geminiModel: String,
    useGemini: Boolean,
    useAiService: Boolean,
    callback: (String?, Boolean) -> Unit,
  ) {
    if (!useGemini && !useAiService) {
      callback(null, false)
      return
    }
    val providerOrder =
      AiRequestController.providerOrder(
        AiRequestController.Provider.GEMINI,
        geminiAvailable = useGemini,
        openRouterAvailable = useAiService,
      )
    when (providerOrder.firstOrNull()) {
      AiRequestController.Provider.GEMINI ->
        requestGemini(context, orderedGeminiKeys, geminiModel, request) { label, canFallback, cancelled ->
          if (label != null || cancelled) {
            callback(label, cancelled)
          } else if (
            canFallback && AiRequestController.Provider.OPENROUTER in providerOrder
          ) {
            fallbackHandler.postDelayed(
              { requestAiService(context, prefs, request, callback) },
              AiRequestController.PROVIDER_SWITCH_DELAY_MS,
            )
          } else {
            callback(null, false)
          }
        }
      AiRequestController.Provider.OPENROUTER ->
        requestAiService(context, prefs, request, callback)
      null -> callback(null, false)
    }
  }

  private fun requestGemini(
    context: Context,
    orderedKeys: List<String>,
    model: String,
    request: JSONObject,
    callback: (String?, Boolean, Boolean) -> Unit,
  ) = requestGeminiInternal(context, orderedKeys, model, request, cleanResult = true, callback = callback)

  private fun requestGeminiInternal(
    context: Context,
    orderedKeys: List<String>,
    model: String,
    request: JSONObject,
    cleanResult: Boolean,
    useLongTimeout: Boolean = false,
    onFailureReported: ((GeminiFailure) -> Unit)? = null,
    callback: (String?, Boolean, Boolean) -> Unit,
  ) {
    val performer =
      if (useLongTimeout) {
        globalVisionGeminiPerformer
          ?: synchronized(this) {
            globalVisionGeminiPerformer
              ?: GeminiRestRequestPerformer(
                  context,
                  AiRequestController.policy(AiRequestController.Task.GLOBAL_VISION).timeoutMs,
                  AiRequestController.policy(AiRequestController.Task.GLOBAL_VISION).maxBusyRetries,
                ).also { globalVisionGeminiPerformer = it }
          }
      } else {
        geminiPerformer
          ?: synchronized(this) {
            geminiPerformer ?: GeminiRestRequestPerformer(
                context,
                AiRequestController.policy(AiRequestController.Task.ICON_RECOGNITION).timeoutMs,
                AiRequestController.policy(AiRequestController.Task.ICON_RECOGNITION).maxBusyRetries,
              ).also { geminiPerformer = it }
          }
      }

    fun attempt(index: Int, canFallback: Boolean = false) {
      if (index >= orderedKeys.size) {
        callback(null, canFallback, false)
        return
      }
      val apiKey = orderedKeys[index]
      val cooldownMs = ApiKeyRotator.cooldownDelayMs(apiKey)
      if (cooldownMs > 0L) {
        fallbackHandler.postDelayed({ attempt(index, canFallback) }, cooldownMs)
        return
      }
      val requestWithSystemInstruction =
        ApiKeyRotator.injectSystemInstruction(
          request, ApiKeyRotator.getSystemInstruction(SharedPreferencesUtils.getSharedPreferences(context)))
      performer.performRequest(
        GEMINI_URL.format(model),
        apiKey,
        requestWithSystemInstruction,
        object : GeminiRestResponseCallback {
          override fun onResponse(response: DataFieldUtils.GeminiResponse) {
            val rawText = response.text()
            val result =
              if (cleanResult) cleanAndLog(context, "gemini", rawText)
              else rawText?.trim()?.takeIf { it.isNotEmpty() }
            // An empty/uncertain label is not a usable result. Give the next provider one chance.
            callback(result, result == null, false)
          }

          override fun onFailure(failure: GeminiFailure) {
            logFailure(context, "gemini", failure)
            val shouldFallback = AiRequestController.shouldSwitchProvider(failure)
            val canRotate =
              (failure.kind == GeminiFailure.Kind.API_KEY ||
                failure.kind == GeminiFailure.Kind.QUOTA) &&
                index + 1 < orderedKeys.size
            if (failure.kind == GeminiFailure.Kind.QUOTA) {
              ApiKeyRotator.markRateLimited(apiKey)
            }
            if (canRotate) {
              val delayMs =
                AiRequestController.keySwitchDelayMs(
                  failure.kind == GeminiFailure.Kind.QUOTA
                )
              fallbackHandler.postDelayed({ attempt(index + 1, shouldFallback) }, delayMs)
            } else {
              onFailureReported?.invoke(failure)
              callback(null, shouldFallback, false)
            }
          }

          override fun onCancelled() {
            callback(null, false, true)
          }
        },
      )
    }

    attempt(0)
  }

  private fun requestAiService(
    context: Context,
    prefs: android.content.SharedPreferences,
    request: JSONObject,
    callback: (String?, Boolean) -> Unit,
  ) = requestAiServiceInternal(context, prefs, request, cleanResult = true, callback = callback)

  private fun requestAiServiceInternal(
    context: Context,
    prefs: android.content.SharedPreferences,
    request: JSONObject,
    cleanResult: Boolean,
    useLongTimeout: Boolean = false,
    onFailureReported: ((GeminiFailure) -> Unit)? = null,
    callback: (String?, Boolean) -> Unit,
  ) {
    val performer =
      if (useLongTimeout) {
        globalVisionAiServicePerformer
          ?: synchronized(this) {
            globalVisionAiServicePerformer
              ?: AiServiceRequestPerformer(
                  context,
                  AiRequestController.policy(AiRequestController.Task.GLOBAL_VISION).timeoutMs,
                  AiRequestController.policy(AiRequestController.Task.GLOBAL_VISION).maxBusyRetries,
                ).also { globalVisionAiServicePerformer = it }
          }
      } else {
        aiServicePerformer
          ?: synchronized(this) {
            aiServicePerformer ?: AiServiceRequestPerformer(
                context,
                AiRequestController.policy(AiRequestController.Task.ICON_RECOGNITION).timeoutMs,
                AiRequestController.policy(AiRequestController.Task.ICON_RECOGNITION).maxBusyRetries,
              ).also { aiServicePerformer = it }
          }
      }
    val requestWithSystemInstruction =
      ApiKeyRotator.injectSystemInstruction(
        request, ApiKeyRotator.getSystemInstruction(prefs))
    performer.performRequest(
      AiService.address(prefs),
      AiService.model(prefs),
      AiService.rawApiKeys(prefs),
      requestWithSystemInstruction,
      object : GeminiRestResponseCallback {
        override fun onResponse(response: DataFieldUtils.GeminiResponse) {
          val rawText = response.text()
          val result =
            if (cleanResult) cleanAndLog(context, "openrouter", rawText)
            else rawText?.trim()?.takeIf { it.isNotEmpty() }
          callback(result, false)
        }

        override fun onFailure(failure: GeminiFailure) {
          logFailure(context, "openrouter", failure)
          onFailureReported?.invoke(failure)
          callback(null, false)
        }

        override fun onCancelled() {
          callback(null, true)
        }
      },
    )
  }

  /**
   * Icon labeling always contains inline image data. Do not send it to arbitrary compatible
   * endpoints: only the OpenRouter free router has the image-capability routing guarantee used
   * by the shared AI-service adapter.
   *
   * A null request is used by [isConfigured] as a provider-level capability check.
   */
  internal fun isAiServiceEligible(
    address: String,
    isSetUp: Boolean,
    imageRequest: JSONObject?,
  ): Boolean {
    if (!isSetUp || !AiService.isValidAddress(address) || !AiService.isOpenRouterAddress(address)) {
      return false
    }
    return imageRequest == null || AiService.canRouteRequest(address, imageRequest)
  }


  /** Records why a provider failed (kind and HTTP status only; never keys or image data). */
  private fun logFailure(context: Context, provider: String, failure: GeminiFailure) {
    DiagnosticLogger.logEvent(
      context,
      "icon_ai_fail",
      "provider=$provider kind=${failure.kind} status=${failure.statusCode}",
    )
  }

  /** Device/resource failures must not turn a local-first image request into a cloud upload. */
  internal fun shouldFallbackToApiAfterLocalFailure(kind: GeminiFailure.Kind): Boolean =
    kind != GeminiFailure.Kind.ON_DEVICE

  /** Rejects uncertain, verbose, or instruction-like answers instead of inventing a label. */
  /**
   * Why [cleanLabel] would reject this answer, or null when it is accepted. Only the reason is
   * logged, never the answer itself.
   */
  internal fun rejectReason(answer: String?): String? {
    val spaced = answer.orEmpty().trim()
    val value = spaced.trim('"', '\'', '.', ':', ';')
    return when {
      spaced.isEmpty() -> "empty"
      value.equals("UNKNOWN", ignoreCase = true) ||
        value.equals("N/A", ignoreCase = true) ||
        value.equals("UNCLEAR", ignoreCase = true) ||
        value.equals("Không rõ", ignoreCase = true) ||
        value.equals("Không xác định", ignoreCase = true) ||
        value.contains("không thể xác định", ignoreCase = true) ||
        value.contains("không xác định được", ignoreCase = true) -> "unknown"
      value.any { it == '\n' || it == '\r' } -> "multiline"
      value.length > MAX_LABEL_CHARS -> "too_long"
      value.split(Regex("\\s+")).size > MAX_LABEL_WORDS -> "too_many_words"
      value.isEmpty() || !value.any { it.isLetterOrDigit() } -> "no_letters"
      value == PROMPT || value == ICON_ONLY_PROMPT -> "prompt_echo"
      else -> null
    }
  }

  /** True when the text has letters used only in Vietnamese (such as ă, ơ, ư, đ or tone marks). */
  @JvmStatic
  fun hasVietnameseMarks(text: String): Boolean =
    text.any { it in "ăâđêôơưĂÂĐÊÔƠƯàáảãạằắẳẵặầấẩẫậèéẻẽẹềếểễệìíỉĩịòóỏõọồốổỗộờớởỡợùúủũụừứửữựỳýỷỹỵ" }

  /** Cleans an answer and logs why it was rejected (the reason only, never the text). */
  private fun cleanAndLog(context: Context, provider: String, answer: String?): String? {
    val label = cleanLabel(answer)
    if (label == null) {
      DiagnosticLogger.logEvent(context, "icon_ai", "provider=$provider rejected reason=${rejectReason(answer)}")
    }
    return label
  }

  internal fun cleanLabel(answer: String?): String? {
    val value = answer.orEmpty().trim().trim('"', '\'', '.', ':', ';')
    if (
      value.isEmpty() ||
        value.equals("UNKNOWN", ignoreCase = true) ||
        value.equals("N/A", ignoreCase = true) ||
        value.equals("UNCLEAR", ignoreCase = true) ||
        value.equals("Không rõ", ignoreCase = true) ||
        value.equals("Không xác định", ignoreCase = true)
    ) return null
    // Models sometimes answer uncertainty in a full sentence instead of exactly UNKNOWN.
    if (
      value.contains("không thể xác định", ignoreCase = true) ||
        value.contains("không xác định được", ignoreCase = true)
    )
      return null
    if (value.length > MAX_LABEL_CHARS || value.any { it == '\n' || it == '\r' }) return null
    if (value.split(Regex("\\s+")).size > MAX_LABEL_WORDS) return null
    if (!value.any { it.isLetterOrDigit() }) return null
    if (value == PROMPT || value == ICON_ONLY_PROMPT) return null
    return value
  }
}
