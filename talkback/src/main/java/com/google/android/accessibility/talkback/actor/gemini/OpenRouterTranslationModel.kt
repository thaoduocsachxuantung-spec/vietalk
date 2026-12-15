/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at http://www.apache.org/licenses/LICENSE-2.0
 */

package com.google.android.accessibility.talkback.actor.gemini

import android.content.SharedPreferences
import com.google.android.accessibility.talkback.actor.gemini.local.LocalModelTask

/**
 * Translation-only OpenRouter model selection. Other VieTalk AI features keep using their
 * existing model configuration.
 *
 * The automatic router is guaranteed by OpenRouter to select from its free model pool. Manual
 * choices are a strict allowlist of free text-generation models; unknown IDs never reach the API.
 */
object OpenRouterTranslationModel {
  const val PREF_KEY = "pref_translate_openrouter_model"
  const val AUTO = "auto"
  const val AUTO_MODEL_ID = "openrouter/free"

  private val freeTextModels = setOf(
    "google/gemma-4-26b-a4b-it:free",
    "google/gemma-4-31b-it:free",
    "nvidia/nemotron-3.5-lightning:free",
    "liquid/lfm-3-1.7b:free",
  )

  fun modelId(prefs: SharedPreferences): String =
    AutoModelSelector.openRouterModelsForTask(prefs, LocalModelTask.TRANSLATION, false)
      .firstOrNull()
      ?: AUTO_MODEL_ID

  internal fun modelId(selection: String): String =
    selection.trim().takeIf { it in freeTextModels } ?: AUTO_MODEL_ID
}
