/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at http://www.apache.org/licenses/LICENSE-2.0
 */

package com.google.android.accessibility.talkback.actor.gemini

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiRequestControllerTest {
  @Test
  fun providerOrderIncludesOnlyConfiguredProviders() {
    assertTrue(
      AiRequestController.providerOrder(
        AiRequestController.Provider.GEMINI,
        geminiAvailable = true,
        openRouterAvailable = false,
      ) == listOf(AiRequestController.Provider.GEMINI)
    )
    assertTrue(
      AiRequestController.providerOrder(
        AiRequestController.Provider.GEMINI,
        geminiAvailable = true,
        openRouterAvailable = true,
      ) ==
        listOf(AiRequestController.Provider.GEMINI, AiRequestController.Provider.OPENROUTER)
    )
  }

  @Test
  fun geminiAlwaysPrecedesOpenRouterRegardlessOfLegacyPreference() {
    assertTrue(
      AiRequestController.providerOrder(
        AiRequestController.Provider.OPENROUTER,
        geminiAvailable = true,
        openRouterAvailable = true,
      ) ==
        listOf(AiRequestController.Provider.GEMINI, AiRequestController.Provider.OPENROUTER)
    )
  }

  @Test
  fun taskPoliciesUseBoundedTimeoutsAndRetryCaps() {
    for (task in AiRequestController.Task.values()) {
      val policy = AiRequestController.policy(task)
      assertTrue(policy.timeoutMs in 10_000..30_000)
      assertTrue(policy.maxBusyRetries in 0..2)
    }
  }

  @Test
  fun translationSegmentsUseThirtySecondTimeoutAndOneBusyRetry() {
    val policy = AiRequestController.policy(AiRequestController.Task.TRANSLATION_SEGMENT)
    assertTrue(policy.timeoutMs == 30_000)
    assertTrue(policy.maxBusyRetries == 1)
  }

  @Test
  fun iconRecognitionHasShorterTimeoutThanScreenQuestions() {
    assertTrue(
      AiRequestController.policy(AiRequestController.Task.ICON_RECOGNITION).timeoutMs <
        AiRequestController.policy(AiRequestController.Task.SCREEN_QA).timeoutMs
    )
  }

  @Test
  fun recoverableGeminiFailuresCanSwitchProvider() {
    for (kind in listOf(
      GeminiFailure.Kind.API_KEY,
      GeminiFailure.Kind.QUOTA,
      GeminiFailure.Kind.BUSY,
      GeminiFailure.Kind.NO_CONNECTION,
      GeminiFailure.Kind.TIMEOUT,
    )) {
      assertTrue(AiRequestController.shouldSwitchProvider(GeminiFailure(kind)))
    }
  }

  @Test
  fun invalidRequestAndOnDeviceFailuresDoNotSwitchProvider() {
    assertFalse(AiRequestController.shouldSwitchProvider(GeminiFailure.other("Invalid request")))
    assertFalse(AiRequestController.shouldSwitchProvider(GeminiFailure.onDevice("Local failure")))
  }

  @Test
  fun geminiKeysAreRotatedOnlyWhenGeminiIsTheActiveProvider() {
    assertTrue(
      AiRequestController.shouldRotateGeminiKeys(
        onDeviceRequest = false,
        aiServiceConfigured = false,
      )
    )
    assertFalse(
      AiRequestController.shouldRotateGeminiKeys(
        onDeviceRequest = true,
        aiServiceConfigured = false,
      )
    )
    assertFalse(
      AiRequestController.shouldRotateGeminiKeys(
        onDeviceRequest = false,
        aiServiceConfigured = true,
      )
    )
  }

  @Test
  fun keySwitchDelayIsLongerForQuotaFailures() {
    assertTrue(
      AiRequestController.keySwitchDelayMs(isQuota = true) >
        AiRequestController.keySwitchDelayMs(isQuota = false)
    )
  }
}
