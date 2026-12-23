/*
 * Copyright 2026 VietTalk contributors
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

/** Manages user-defined drag-and-drop priority order for image description models and APIs. */
object ImagePriorityManager {
  const val PREF_IMAGE_PRIORITY_ORDER = "pref_image_priority_order"
  const val ID_API_GEMINI = "api_gemini"
  const val ID_API_OPENROUTER = "api_openrouter"
  const val PREFIX_LOCAL_MODEL = "local:"

  @JvmStatic
  fun hasSavedOrder(context: Context): Boolean {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    return !prefs.getString(PREF_IMAGE_PRIORITY_ORDER, null).isNullOrBlank()
  }

  @JvmStatic
  fun getAvailableOrderedEntries(context: Context): List<IconProviderEntry> {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val available = ArrayList<IconProviderEntry>()

    // 1. Installed on-device VLM models that support IMAGE_DESCRIPTION.
    val localModels = LocalModelManager.get(context).modelsForTask(LocalModelTask.IMAGE_DESCRIPTION)
    for (model in localModels) {
      available.add(
        IconProviderEntry(
          id = "$PREFIX_LOCAL_MODEL${model.id}",
          title = context.getString(R.string.icon_priority_local_model_format, model.name),
          isRemoteApi = false,
        )
      )
    }

    // 2. Configured online APIs.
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
        .getString(PREF_IMAGE_PRIORITY_ORDER, null)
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
  fun isFirstProviderRemoteApi(context: Context): Boolean =
    getAvailableOrderedEntries(context).firstOrNull()?.isRemoteApi == true

  @JvmStatic
  fun preferredLocalModelId(context: Context): String? =
    getAvailableOrderedEntries(context)
      .firstOrNull { !it.isRemoteApi && it.id.startsWith(PREFIX_LOCAL_MODEL) }
      ?.id
      ?.removePrefix(PREFIX_LOCAL_MODEL)

  @JvmStatic
  fun saveOrder(context: Context, entries: List<IconProviderEntry>) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    prefs.edit().putString(PREF_IMAGE_PRIORITY_ORDER, entries.joinToString(",") { it.id }).apply()
  }

  @JvmStatic
  fun resetOrder(context: Context) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    prefs.edit().remove(PREF_IMAGE_PRIORITY_ORDER).apply()
  }
}
