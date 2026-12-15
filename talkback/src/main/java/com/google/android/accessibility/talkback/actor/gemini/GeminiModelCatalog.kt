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
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.android.accessibility.talkback.actor.gemini

import android.content.Context
import com.android.volley.DefaultRetryPolicy
import com.android.volley.Request
import com.android.volley.RequestQueue
import com.android.volley.toolbox.JsonObjectRequest
import com.android.volley.toolbox.Volley
import org.json.JSONArray
import org.json.JSONObject

/**
 * Retrieves Gemini models available to the supplied API key.
 *
 * The Models API reports supported generation methods, not a reliable per-model vision
 * capability flag. This catalog therefore only identifies models that advertise generateContent;
 * callers must not interpret membership as proof that image input is supported.
 */
internal object GeminiModelCatalog {
  private const val MODELS_URL =
    "https://generativelanguage.googleapis.com/v1beta/models?pageSize=100"
  private const val TIMEOUT_MS = 15_000

  @Volatile private var requestQueue: RequestQueue? = null

  private fun queue(context: Context): RequestQueue =
    requestQueue
      ?: synchronized(this) {
        requestQueue
          ?: Volley.newRequestQueue(context.applicationContext).also { requestQueue = it }
      }

  fun fetch(context: Context, apiKey: String, callback: (List<String>?, GeminiFailure?) -> Unit) {
    if (apiKey.isBlank()) {
      callback(null, GeminiFailure(GeminiFailure.Kind.API_KEY, message = "No Gemini API key"))
      return
    }
    val request =
      object : JsonObjectRequest(
        Request.Method.GET,
        MODELS_URL,
        null,
        { response -> callback(parse(response), null) },
        { error -> callback(null, GeminiFailure.fromVolleyError(error)) },
      ) {
        override fun getHeaders(): MutableMap<String, String> =
          HashMap<String, String>().apply {
            put("x-goog-api-key", apiKey)
          }
      }
    request.retryPolicy =
      DefaultRetryPolicy(TIMEOUT_MS, 0, DefaultRetryPolicy.DEFAULT_BACKOFF_MULT)
    queue(context).add(request)
  }

  internal fun parse(response: JSONObject): List<String> {
    val models = response.optJSONArray("models") ?: JSONArray()
    return buildList {
      for (index in 0 until models.length()) {
        val model = models.optJSONObject(index) ?: continue
        val name = model.optString("name").removePrefix("models/").trim()
        if (name.isEmpty()) continue
        val methods = model.optJSONArray("supportedGenerationMethods") ?: continue
        if (!supportsGenerateContent(methods)) continue
        val desc = model.optString("description").lowercase()
        val display = model.optString("displayName").lowercase()
        if (isDeprecatedOrSpecialized(name.lowercase(), desc, display)) continue
        add(name)
      }
    }.distinct().sorted()
  }

  private fun isDeprecatedOrSpecialized(name: String, desc: String, display: String): Boolean {
    val badName =
      listOf(
        "embedding",
        "aqa",
        "tts",
        "imagen",
        "veo",
        "lyria",
        "robotics",
        "computer-use",
        "deep-research",
        "native-audio",
        "live",
        "bisheng",
        "learnlm",
        "gemini-1.0",
        "gemini-1.5",
        "gemini-2.0",
      )
    if (badName.any { name.contains(it) }) return true
    if (desc.contains("deprecated") || desc.contains("discontinued")) return true
    if (display.contains("embedding") || display.contains("imagen") || display.contains("veo")) {
      return true
    }
    return false
  }

  private fun supportsGenerateContent(methods: JSONArray): Boolean =
    (0 until methods.length()).any { methods.optString(it) == "generateContent" }
}
