/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at http://www.apache.org/licenses/LICENSE-2.0
 */

package com.google.android.accessibility.talkback.actor.gemini

/**
 * Shared, deliberately small policy for requests sent to the two remote AI providers.
 *
 * HTTP transport and provider-specific response parsing remain in their existing performers.
 * This class only decides request limits and whether a failed primary-provider request is eligible
 * for a provider fallback. Local OCR and device actions do not pass through this controller.
 */
object AiRequestController {
  enum class Task {
    ICON_RECOGNITION,
    SCREEN_QA,
    TRANSLATION_SEGMENT,
  }

  enum class Provider {
    GEMINI,
    OPENROUTER,
  }

  data class Policy(
    val timeoutMs: Int,
    val maxBusyRetries: Int,
  )

  /** Returns the configured provider order, with at most one fallback provider. */
  @JvmStatic
  fun providerOrder(
    preferred: Provider,
    geminiAvailable: Boolean,
    openRouterAvailable: Boolean,
  ): List<Provider> =
    when (preferred) {
      Provider.GEMINI ->
        buildList {
          if (geminiAvailable) add(Provider.GEMINI)
          if (openRouterAvailable) add(Provider.OPENROUTER)
        }
      Provider.OPENROUTER ->
        buildList {
          if (openRouterAvailable) add(Provider.OPENROUTER)
          if (geminiAvailable) add(Provider.GEMINI)
        }
    }

  @JvmStatic
  fun policy(task: Task): Policy =
    when (task) {
      Task.ICON_RECOGNITION -> Policy(timeoutMs = 15_000, maxBusyRetries = 1)
      Task.SCREEN_QA -> Policy(timeoutMs = 30_000, maxBusyRetries = 2)
      Task.TRANSLATION_SEGMENT -> Policy(timeoutMs = 30_000, maxBusyRetries = 1)
    }

  /** Gemini errors that justify trying the configured OpenRouter fallback. */
  @JvmStatic
  fun shouldSwitchProvider(failure: GeminiFailure): Boolean =
    when (failure.kind) {
      GeminiFailure.Kind.API_KEY,
      GeminiFailure.Kind.QUOTA,
      GeminiFailure.Kind.BUSY,
      GeminiFailure.Kind.NO_CONNECTION,
      GeminiFailure.Kind.TIMEOUT -> true
      GeminiFailure.Kind.ON_DEVICE,
      GeminiFailure.Kind.OTHER -> false
    }

  /**
   * Gemini key rotation is only valid when Gemini is the active provider. On-device inference and
   * the configured OpenAI-compatible service manage their own execution and key lifecycle.
   */
  @JvmStatic
  fun shouldRotateGeminiKeys(onDeviceRequest: Boolean, aiServiceConfigured: Boolean): Boolean =
    !onDeviceRequest && !aiServiceConfigured

  /** Delay before trying another key after a key-specific failure. */
  @JvmStatic
  fun keySwitchDelayMs(isQuota: Boolean): Long = if (isQuota) 1_000L else 250L

  /** Delay before trying the second configured provider. */
  const val PROVIDER_SWITCH_DELAY_MS = 500L
}
