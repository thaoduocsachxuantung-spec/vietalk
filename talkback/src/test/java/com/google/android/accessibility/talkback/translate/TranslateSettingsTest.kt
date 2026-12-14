/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.google.android.accessibility.talkback.translate

import org.junit.Assert.assertEquals
import com.google.android.accessibility.talkback.actor.gemini.AiProviderPreferences
import org.robolectric.RuntimeEnvironment
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TranslateSettingsTest {
  @Test
  fun offlineLanguageDetectionSupportsEnglishAndChineseRegionalTags() {
    assertEquals(
      OfflineTranslationManager.Pair.ENGLISH_TO_VIETNAMESE,
      OfflineTranslationManager.pairForDetectedLanguage("en"),
    )
    assertEquals(
      OfflineTranslationManager.Pair.ENGLISH_TO_VIETNAMESE,
      OfflineTranslationManager.pairForDetectedLanguage("en-US"),
    )
    assertEquals(
      OfflineTranslationManager.Pair.CHINESE_TO_VIETNAMESE,
      OfflineTranslationManager.pairForDetectedLanguage("zh"),
    )
    assertEquals(
      OfflineTranslationManager.Pair.CHINESE_TO_VIETNAMESE,
      OfflineTranslationManager.pairForDetectedLanguage("zh-Hans"),
    )
    assertEquals(
      OfflineTranslationManager.Pair.CHINESE_TO_VIETNAMESE,
      OfflineTranslationManager.pairForDetectedLanguage("zh-Hant-TW"),
    )
  }

  @Test
  fun offlineLanguageDetectionSupportsJapaneseAndKoreanRegionalTags() {
    assertEquals(
      OfflineTranslationManager.Pair.JAPANESE_TO_VIETNAMESE,
      OfflineTranslationManager.pairForDetectedLanguage("ja"),
    )
    assertEquals(
      OfflineTranslationManager.Pair.JAPANESE_TO_VIETNAMESE,
      OfflineTranslationManager.pairForDetectedLanguage("ja-JP"),
    )
    assertEquals(
      OfflineTranslationManager.Pair.KOREAN_TO_VIETNAMESE,
      OfflineTranslationManager.pairForDetectedLanguage("ko"),
    )
    assertEquals(
      OfflineTranslationManager.Pair.KOREAN_TO_VIETNAMESE,
      OfflineTranslationManager.pairForDetectedLanguage("ko-KR"),
    )
    assertEquals(null, OfflineTranslationManager.pairForDetectedLanguage("fr"))
  }

  @Test
  fun geminiAutoModeUsesFreeModelsInPreferredOrderAndManualModeStaysFixed() {
    assertEquals(
      listOf("gemini-3.8-flash", "gemini-3.5-flash-lite"),
      com.google.android.accessibility.talkback.actor.gemini.GeminiTranslationModel.modelSequence("auto"),
    )
    assertEquals(
      listOf("gemini-3.5-flash-lite"),
      com.google.android.accessibility.talkback.actor.gemini.GeminiTranslationModel.modelSequence("gemini-3.5-flash-lite"),
    )
    assertEquals(
      emptyList<String>(),
      com.google.android.accessibility.talkback.actor.gemini.GeminiTranslationModel.modelSequence("paid-or-unknown-model"),
    )
    val quotaFailure =
      com.google.android.accessibility.talkback.actor.gemini.GeminiFailure(
        com.google.android.accessibility.talkback.actor.gemini.GeminiFailure.Kind.QUOTA)
    val connectionFailure =
      com.google.android.accessibility.talkback.actor.gemini.GeminiFailure(
        com.google.android.accessibility.talkback.actor.gemini.GeminiFailure.Kind.NO_CONNECTION)
    assertEquals(
      true,
      com.google.android.accessibility.talkback.actor.gemini.GeminiTranslationModel
        .shouldTryNextModel("auto", quotaFailure),
    )
    assertEquals(
      false,
      com.google.android.accessibility.talkback.actor.gemini.GeminiTranslationModel
        .shouldTryNextModel("gemini-3.8-flash", quotaFailure),
    )
    assertEquals(
      false,
      com.google.android.accessibility.talkback.actor.gemini.GeminiTranslationModel
        .shouldTryNextModel("auto", connectionFailure),
    )
  }

  @Test
  fun openRouterTranslationModelAutoAndManualSelectionsStayOnFreeModels() {
    val model = com.google.android.accessibility.talkback.actor.gemini.OpenRouterTranslationModel
    assertEquals("openrouter/free", model.modelId("auto"))
    assertEquals(
      "google/gemma-4-31b-it:free",
      model.modelId("google/gemma-4-31b-it:free"),
    )
    assertEquals(
      "openrouter/free",
      model.modelId("openai/gpt-6.3-astra"),
    )
    assertEquals(
      "openrouter/free",
      model.modelId(""),
    )
  }

  @Test
  fun providerPriorityIsStoredIndependentlyForEachTask() {
    val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("provider-priority-test", 0)
    prefs.edit()
      .putString(AiProviderPreferences.PREF_IMAGE_DESCRIPTION_PRIORITY, AiProviderPreferences.PRIORITY_LOCAL_FIRST)
      .putString(AiProviderPreferences.PREF_ICON_DESCRIPTION_PRIORITY, AiProviderPreferences.PRIORITY_API_FIRST)
      .putString(AiProviderPreferences.PREF_TRANSLATION_PRIORITY, AiProviderPreferences.PRIORITY_LOCAL_FIRST)
      .commit()

    assertEquals(
      true,
      AiProviderPreferences.isLocalFirst(prefs, AiProviderPreferences.PREF_IMAGE_DESCRIPTION_PRIORITY),
    )
    assertEquals(
      false,
      AiProviderPreferences.isLocalFirst(prefs, AiProviderPreferences.PREF_ICON_DESCRIPTION_PRIORITY),
    )
    assertEquals(
      true,
      AiProviderPreferences.isLocalFirst(prefs, AiProviderPreferences.PREF_TRANSLATION_PRIORITY),
    )
  }

  @Test
  fun localFirstUsesLocalThenGoogleGeminiAndOpenRouter() {
    assertEquals(
      listOf(TranslateSettings.PROVIDER_LOCAL, TranslateSettings.PROVIDER_GOOGLE, TranslateSettings.PROVIDER_GEMINI, TranslateSettings.PROVIDER_OPENROUTER),
      TranslateSettings.providerOrder(
        localAiEnabled = true,
        googleEnabled = true,
        geminiEnabled = true,
        openRouterEnabled = true,
        localFirst = true,
      ),
    )
  }

  @Test
  fun apiFirstKeepsLocalAiAsLastFallback() {
    assertEquals(
      listOf(
        TranslateSettings.PROVIDER_GOOGLE,
        TranslateSettings.PROVIDER_GEMINI,
        TranslateSettings.PROVIDER_OPENROUTER,
        TranslateSettings.PROVIDER_LOCAL,
      ),
      TranslateSettings.providerOrder(
        localAiEnabled = true,
        googleEnabled = true,
        geminiEnabled = true,
        openRouterEnabled = true,
        localFirst = false,
      ),
    )
  }

  @Test
  fun cloudTranslationKeepsGoogleThenGeminiThenOpenRouterOrder() {
    assertEquals(
      listOf(
        TranslateSettings.PROVIDER_GOOGLE,
        TranslateSettings.PROVIDER_GEMINI,
        TranslateSettings.PROVIDER_OPENROUTER,
      ),
      TranslateSettings.providerOrder(
        localAiEnabled = false,
        googleEnabled = true,
        geminiEnabled = true,
        openRouterEnabled = true,
      ),
    )
  }


  @Test
  fun localAiUsesAKeylessRequestAndNeverUsesGeminiKeys() {
    assertEquals(
      listOf(""),
      TranslateSettings.resolveRequestKeys(
        localAiEnabled = true,
        keylessProviderReady = true,
        configuredKeys = listOf("gemini-key"),
      ),
    )
  }

  @Test
  fun localAiNotReadyDoesNotCreateACloudRequest() {
    assertEquals(
      emptyList<String>(),
      TranslateSettings.resolveRequestKeys(
        localAiEnabled = true,
        keylessProviderReady = false,
        configuredKeys = listOf("gemini-key"),
      ),
    )
  }

  @Test
  fun configuredAiServiceCanUseItsOwnKeyPoolWithoutGeminiKeys() {
    assertEquals(
      listOf(""),
      TranslateSettings.resolveRequestKeys(
        localAiEnabled = false,
        keylessProviderReady = true,
        configuredKeys = emptyList(),
      ),
    )
  }

  @Test
  fun translationCacheLookupFollowsTheSelectedPriority() {
    assertEquals(
      listOf("local", "auto"),
      TranslateSettings.cacheLookupOrder(localAiEnabled = true, localFirst = true),
    )
    assertEquals(
      listOf("auto", "local"),
      TranslateSettings.cacheLookupOrder(localAiEnabled = true, localFirst = false),
    )
    assertEquals(
      listOf("auto"),
      TranslateSettings.cacheLookupOrder(localAiEnabled = false, localFirst = true),
    )
  }

  @Test
  fun cancellationAndLocalResourceFailureDoNotStartAnotherProvider() {
    assertEquals(false, TranslateSettings.shouldContinueProviderFallback(cancelled = true))
    assertEquals(true, TranslateSettings.shouldContinueProviderFallback(cancelled = false))
    assertEquals(
      false,
      TranslateSettings.shouldContinueProviderFallback(
        cancelled = false,
        terminalLocalFailure = true,
      ),
    )
  }

  @Test
  fun translationCacheSeparatesProviderAndTargetLanguage() {
    val context = RuntimeEnvironment.getApplication()
    val preferences = context.getSharedPreferences("vietalk_translation_cache", 0)
    preferences.edit().clear().commit()
    val cache = TranslationCache(context)

    cache.put("auto", "vi", "Hello", "Xin chào")

    assertEquals("Xin chào", cache.get("auto", "vi", "Hello"))
    assertEquals(null, cache.get("local", "vi", "Hello"))
    assertEquals(null, cache.get("auto", "zh", "Hello"))
    assertEquals(null, cache.get("auto", "vi", "Goodbye"))

    preferences.edit().clear().commit()
  }

  @Test
  fun localAndCloudTranslationsUseSeparateCacheNamespaces() {
    assertEquals("local", TranslateSettings.cacheNamespace(localAiEnabled = true))
    assertEquals("auto", TranslateSettings.cacheNamespace(localAiEnabled = false))
  }

  @Test
  fun cancelledGeminiTranslationDoesNotFallBackToAnotherCloudProvider() {
    assertEquals(
      false,
      TranslateSettings.shouldFallbackAfterGeminiFailure(
        cancelled = true,
        localAiEnabled = false,
      ),
    )
    assertEquals(
      true,
      TranslateSettings.shouldFallbackAfterGeminiFailure(
        cancelled = false,
        localAiEnabled = false,
      ),
    )
    assertEquals(
      false,
      TranslateSettings.shouldFallbackAfterGeminiFailure(
        cancelled = false,
        localAiEnabled = true,
      ),
    )
  }

  @Test
  fun shortTranslationTextIsPreserved() {
    assertEquals("Short text", TranslateSettings.limitTranslationText("  Short text  "))
    assertEquals(false, TranslateSettings.exceedsTranslationLimit("x".repeat(800)))
  }

  @Test
  fun longTranslationTextIsLimitedToAtMost800UnicodeCodePoints() {
    val input = "x".repeat(801)
    val limited = TranslateSettings.limitTranslationText(input)
    assertEquals(800, limited.codePointCount(0, limited.length))
    assertEquals(true, TranslateSettings.exceedsTranslationLimit(input))
  }

  @Test
  fun translationLimitDoesNotSplitSurrogatePairs() {
    val input = "😀".repeat(801)
    val limited = TranslateSettings.limitTranslationText(input)
    assertEquals(800, limited.codePointCount(0, limited.length))
    assertEquals(1600, limited.length)
  }

  @Test
  fun translationLimitPrefersSentenceBoundaryWithinShortTextLimit() {
    val input = "a".repeat(500) + ". " + "b".repeat(400)
    val limited = TranslateSettings.limitTranslationText(input)
    assertEquals("a".repeat(500) + ".", limited)
    assertEquals(true, TranslateSettings.exceedsTranslationLimit(input))
  }

  @Test
  fun disabledCloudProvidersAreNotAdded() {
    assertEquals(
      listOf(TranslateSettings.PROVIDER_OPENROUTER),
      TranslateSettings.providerOrder(
        localAiEnabled = false,
        googleEnabled = false,
        geminiEnabled = false,
        openRouterEnabled = true,
      ),
    )
  }
}
