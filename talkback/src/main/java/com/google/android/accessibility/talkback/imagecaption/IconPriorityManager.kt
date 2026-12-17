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

package com.google.android.accessibility.talkback.imagecaption

import android.content.Context
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.actor.gemini.AiService
import com.google.android.accessibility.talkback.actor.gemini.GeminiApiKey
import com.google.android.accessibility.talkback.actor.gemini.local.LocalModelManager
import com.google.android.accessibility.talkback.actor.gemini.local.LocalModelTask
import com.google.android.accessibility.utils.SharedPreferencesUtils

data class IconProviderEntry(
  val id: String,
  val title: String,
  val isRemoteApi: Boolean,
)

/** Manages user-defined drag-and-drop priority order for icon recognition models and APIs. */
object IconPriorityManager {
  const val PREF_ICON_PRIORITY_ORDER = "pref_icon_priority_order"
  const val ID_LIGHTWEIGHT_TFLITE = "lightweight_tflite"
  const val ID_API_GEMINI = "api_gemini"
  const val ID_API_OPENROUTER = "api_openrouter"
  const val PREFIX_LOCAL_MODEL = "local:"

  @JvmStatic
  fun getAvailableOrderedEntries(context: Context): List<IconProviderEntry> {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val available = ArrayList<IconProviderEntry>()

    // 1. Lightweight TFLite icon model
    available.add(
      IconProviderEntry(
        id = ID_LIGHTWEIGHT_TFLITE,
        title = context.getString(R.string.icon_priority_lightweight_tflite),
        isRemoteApi = false,
      )
    )

    // 2. Installed on-device VLM models that support ICON_DESCRIPTION
    val localModels = LocalModelManager.get(context).modelsForTask(LocalModelTask.ICON_DESCRIPTION)
    for (model in localModels) {
      available.add(
        IconProviderEntry(
          id = "$PREFIX_LOCAL_MODEL${model.id}",
          title = context.getString(R.string.icon_priority_local_model_format, model.name),
          isRemoteApi = false,
        )
      )
    }

    // 3. Configured online APIs (or placeholders if not yet configured so user can pre-order)
    if (GeminiApiKey.hasKey(prefs, "")) {
      available.add(
        IconProviderEntry(
          id = ID_API_GEMINI,
          title = context.getString(R.string.icon_priority_gemini_api),
          isRemoteApi = true,
        )
      )
    }
    if (AiService.isSetUp(prefs) && AiService.isOpenRouterAddress(AiService.address(prefs))) {
      available.add(
        IconProviderEntry(
          id = ID_API_OPENROUTER,
          title = context.getString(R.string.icon_priority_openrouter_api),
          isRemoteApi = true,
        )
      )
    }

    val saved =
      prefs
        .getString(PREF_ICON_PRIORITY_ORDER, null)
        ?.split(",")
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        .orEmpty()
    if (saved.isEmpty()) {
      return available
    }

    val byId = available.associateBy { it.id }
    val ordered = ArrayList<IconProviderEntry>(available.size)
    val seen = HashSet<String>()
    for (id in saved) {
      val entry = byId[id] ?: continue
      if (seen.add(id)) ordered.add(entry)
    }
    for (entry in available) {
      if (seen.add(entry.id)) ordered.add(entry)
    }
    return ordered
  }

  @JvmStatic
  fun isFirstProviderRemoteApi(context: Context): Boolean {
    return getAvailableOrderedEntries(context).firstOrNull()?.isRemoteApi == true
  }

  @JvmStatic
  fun saveOrder(context: Context, entries: List<IconProviderEntry>) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    prefs.edit().putString(PREF_ICON_PRIORITY_ORDER, entries.joinToString(",") { it.id }).apply()
  }

  @JvmStatic
  fun resetOrder(context: Context) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    prefs.edit().remove(PREF_ICON_PRIORITY_ORDER).apply()
  }
}
