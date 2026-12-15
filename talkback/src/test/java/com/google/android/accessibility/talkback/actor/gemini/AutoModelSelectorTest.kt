/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at http://www.apache.org/licenses/LICENSE-2.0
 */

package com.google.android.accessibility.talkback.actor.gemini

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class AutoModelSelectorTest {

  @Test
  fun rankGeminiModels_prefersNewestFlashForHeavyAndLiteForLight() {
    val pool =
      listOf(
        "gemini-2.0-flash",
        "gemini-2.5-flash-lite",
        "gemini-2.5-flash",
        "gemini-3.5-flash",
        "gemini-2.5-pro",
        "text-embedding-004",
        "gemini-2.5-flash-tts",
      )

    val heavy = AutoModelSelector.rankGeminiModels(pool, preferLite = false)
    assertEquals(
      listOf("gemini-3.5-flash", "gemini-2.5-flash", "gemini-2.5-flash-lite", "gemini-2.5-pro"),
      heavy,
    )

    val light = AutoModelSelector.rankGeminiModels(pool, preferLite = true)
    assertEquals(
      listOf("gemini-2.5-flash-lite", "gemini-3.5-flash", "gemini-2.5-flash", "gemini-2.5-pro"),
      light,
    )
  }

  @Test
  fun parseOpenRouterFreeModels_filtersPaidAndSeparatesVision() {
    val payload =
      JSONObject().apply {
        put(
          "data",
          JSONArray()
            .put(
              JSONObject()
                .put("id", "google/gemma-3-27b-it:free")
                .put("pricing", JSONObject().put("prompt", "0").put("completion", "0"))
                .put("architecture", JSONObject().put("modality", "text+image->text"))
            )
            .put(
              JSONObject()
                .put("id", "nvidia/nemotron-3.5-lightning:free")
                .put("pricing", JSONObject().put("prompt", "0").put("completion", "0"))
                .put("architecture", JSONObject().put("modality", "text->text"))
            )
            .put(
              JSONObject()
                .put("id", "openai/gpt-4o")
                .put("pricing", JSONObject().put("prompt", "0.005").put("completion", "0.015"))
                .put("architecture", JSONObject().put("modality", "text+image->text"))
            )
        )
      }

    val catalog = AutoModelSelector.parseOpenRouterFreeModels(payload)
    assertEquals(listOf("google/gemma-3-27b-it:free"), catalog.visionModels)
    assertEquals(
      listOf("google/gemma-3-27b-it:free", "nvidia/nemotron-3.5-lightning:free"),
      catalog.textModels,
    )
  }

  @Test
  fun shouldTryNextModel_retriesTimeoutQuotaBusyAnd404() {
    assertTrue(AutoModelSelector.shouldTryNextModel(GeminiFailure(GeminiFailure.Kind.TIMEOUT)))
    assertTrue(AutoModelSelector.shouldTryNextModel(GeminiFailure(GeminiFailure.Kind.QUOTA)))
    assertTrue(AutoModelSelector.shouldTryNextModel(GeminiFailure(GeminiFailure.Kind.BUSY)))
    assertTrue(
      AutoModelSelector.shouldTryNextModel(GeminiFailure(GeminiFailure.Kind.OTHER, statusCode = 404))
    )
    assertFalse(AutoModelSelector.shouldTryNextModel(GeminiFailure(GeminiFailure.Kind.API_KEY)))
    assertFalse(AutoModelSelector.shouldTryNextModel(GeminiFailure(GeminiFailure.Kind.NO_CONNECTION)))
  }
}
