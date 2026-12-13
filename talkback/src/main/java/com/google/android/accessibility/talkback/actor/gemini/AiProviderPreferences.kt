/*
 * Copyright 2026 Backtalk contributors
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

package com.google.android.accessibility.talkback.actor.gemini

import android.content.SharedPreferences

/**
 * Independent provider-order preferences for image descriptions, icon descriptions, and translation.
 *
 * These preferences only express an order. They do not enable a feature, download a model, or
 * change routing by themselves. The request router must check whether the preferred provider is
 * ready and fall back without changing the original request.
 */
object AiProviderPreferences {
  const val PREF_IMAGE_DESCRIPTION_PRIORITY = "pref_image_description_provider_priority"
  const val PREF_ICON_DESCRIPTION_PRIORITY = "pref_icon_description_provider_priority"
  const val PREF_TRANSLATION_PRIORITY = "pref_translation_provider_priority"

  const val PRIORITY_LOCAL_FIRST = "local_first"
  const val PRIORITY_API_FIRST = "api_first"

  /** Invalid or absent values preserve the current cloud/API-first behavior. */
  fun priority(prefs: SharedPreferences, preferenceKey: String): String =
    prefs.getString(preferenceKey, PRIORITY_API_FIRST)
      ?.takeIf { it == PRIORITY_LOCAL_FIRST || it == PRIORITY_API_FIRST }
      ?: PRIORITY_API_FIRST

  /**
   * Local AI is the final fallback for all tasks. Keep reading the legacy preference key so old
   * settings remain compatible, but do not let it override the shared Gemini -> OpenRouter -> local
   * provider order.
   */
  @Suppress("UNUSED_PARAMETER")
  fun isLocalFirst(prefs: SharedPreferences, preferenceKey: String): Boolean = false
}
