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
 * Translation-only Gemini model selection. This is deliberately separate from [GeminiModel],
 * which controls image and screen description requests.
 *
 * Auto mode only tries the app's curated free-tier text models, in preferred order. A model's
 * appearance in the Models API is not proof that it is free for a particular project.
 */
object GeminiTranslationModel {
  const val PREF_KEY = "pref_translate_gemini_model"
  const val AUTO = "auto"

  private val freeModels = listOf("gemini-3.8-flash", "gemini-3.5-flash-lite")

  fun modelSequence(prefs: SharedPreferences): List<String> =
    AutoModelSelector.geminiModelsForTask(prefs, LocalModelTask.TRANSLATION, null)

  internal fun modelSequence(selection: String): List<String> =
    if (selection == AUTO) freeModels else listOf(selection.trim()).filter { it in freeModels }

  fun shouldTryNextModel(prefs: SharedPreferences, failure: GeminiFailure): Boolean =
    AutoModelSelector.shouldTryNextModel(failure)

  internal fun shouldTryNextModel(selection: String, failure: GeminiFailure): Boolean =
    selection == AUTO &&
      when (failure.kind) {
        GeminiFailure.Kind.QUOTA, GeminiFailure.Kind.BUSY -> true
        GeminiFailure.Kind.OTHER -> failure.statusCode == 404
        GeminiFailure.Kind.NO_CONNECTION,
        GeminiFailure.Kind.TIMEOUT,
        GeminiFailure.Kind.API_KEY,
        GeminiFailure.Kind.ON_DEVICE -> false
      }
}
