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
import java.net.URI
import java.net.URISyntaxException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * An AI service with an OpenAI-compatible chat completions API. The current integration uses it
 * for AI features configured in Automatic descriptions settings. OpenRouter credentials are shared
 * with translation. OpenRouter is pinned to its free-model router, which filters image requests to
 * endpoints advertising image input. Requests are converted from Gemini's JSON shape to chat
 * completions and the answers back into Gemini's response type.
 */
object AiService {
  const val PREF_ADDRESS = "pref_ai_service_address"
  const val PREF_MODEL = "pref_ai_service_model"
  // "api_key" in the name keeps it out of settings backups, as the Gemini key is.
  const val PREF_API_KEY = "pref_ai_service_api_key"

  private const val FINISH_STOP = "stop"
  private const val FINISH_LENGTH = "length"
  const val FINISH_EMPTY = "EMPTY"

  private const val OPENROUTER_DEFAULT_ADDRESS = "https://openrouter.ai/api/v1"

  private fun hasSharedOpenRouterKey(prefs: SharedPreferences): Boolean {
    if (!prefs.getBoolean("pref_translate_openrouter_enabled", true)) return false
    val raw = prefs.getString(OpenRouterTranslationKeyPreference.PREF_KEY, null)
    return ApiKeyRotator.parseKeys(raw).isNotEmpty()
  }

  fun address(prefs: SharedPreferences): String {
    val explicit = prefs.getString(PREF_ADDRESS, null)?.trim() ?: ""
    if (explicit.isNotEmpty()) return explicit
    return if (hasSharedOpenRouterKey(prefs)) OPENROUTER_DEFAULT_ADDRESS else ""
  }

  /** OpenRouter is deliberately pinned to its free-model router. */
  fun model(prefs: SharedPreferences): String =
    if (isOpenRouterAddress(address(prefs))) "openrouter/free"
    else prefs.getString(PREF_MODEL, null)?.trim() ?: ""

  /** Raw key pool, one key per line. OpenRouter uses the shared OpenRouter key setting. */
  fun rawApiKeys(prefs: SharedPreferences): String {
    val raw =
      if (isOpenRouterAddress(address(prefs))) {
        prefs.getString(OpenRouterTranslationKeyPreference.PREF_KEY, null)
          ?.takeIf { ApiKeyRotator.parseKeys(it).isNotEmpty() }
          ?: prefs.getString(PREF_API_KEY, null)
      } else {
        prefs.getString(PREF_API_KEY, null)
      }
    return ApiKeyRotator.parseKeys(raw).joinToString("\n")
  }

  /** First key for legacy callers; multi-key callers should use [rawApiKeys]. */
  fun apiKey(prefs: SharedPreferences): String = ApiKeyRotator.parseKeys(rawApiKeys(prefs)).firstOrNull().orEmpty()

  /** Saves settings. OpenRouter credentials are shared with translation and all AI features. */
  fun save(prefs: SharedPreferences, address: String, model: String, apiKey: String) {
    val cleanedKeys = ApiKeyRotator.parseKeys(apiKey).joinToString("\n")
    val openRouter = isOpenRouterAddress(address)
    val editor = prefs.edit()
    if (address.isBlank()) {
      editor.remove(PREF_ADDRESS).remove(PREF_MODEL).remove(PREF_API_KEY)
    } else {
      editor.putString(PREF_ADDRESS, address.trim())
      editor.putString(PREF_MODEL, if (openRouter) "openrouter/free" else model.trim())
      if (openRouter) {
        editor.remove(PREF_API_KEY)
        if (cleanedKeys.isEmpty()) editor.remove(OpenRouterTranslationKeyPreference.PREF_KEY)
        else editor.putString(OpenRouterTranslationKeyPreference.PREF_KEY, cleanedKeys)
      } else {
        if (cleanedKeys.isEmpty()) editor.remove(PREF_API_KEY)
        else editor.putString(PREF_API_KEY, cleanedKeys)
      }
    }
    editor.apply()
  }

  fun isOpenRouterAddress(address: String): Boolean =
    try {
      URI(address.trim()).host.equals("openrouter.ai", ignoreCase = true)
    } catch (e: URISyntaxException) {
      false
    }

  /** The host of the service's address, to name it to the user. */
  fun host(prefs: SharedPreferences): String =
    try {
      URI(address(prefs)).host ?: address(prefs)
    } catch (e: URISyntaxException) {
      address(prefs)
    }

  /** Whether requests go to the service: it has an address and a model. */
  @JvmStatic
  fun isSetUp(prefs: SharedPreferences): Boolean =
    address(prefs).isNotEmpty() &&
      model(prefs).isNotEmpty() &&
      (!isOpenRouterAddress(address(prefs)) || rawApiKeys(prefs).isNotEmpty())

  /** Whether [address] can be used: an https address with a host. */
  fun isValidAddress(address: String): Boolean =
    try {
      val uri = URI(address.trim())
      "https".equals(uri.scheme, ignoreCase = true) && !uri.host.isNullOrEmpty()
    } catch (e: URISyntaxException) {
      false
    }

  /** The chat completions address of the service at [address], such as .../v1/chat/completions. */
  fun chatUrl(address: String): String {
    val base = address.trim().trimEnd('/')
    return if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
  }

  /**
   * Converts the supported Gemini request parts to OpenAI chat-completions messages.
   *
   * All contents are preserved in order, including assistant/model turns, and Gemini's
   * systemInstruction becomes a system message. Unsupported part types and fileData references
   * fail explicitly rather than being silently dropped or forwarded with Google-only credentials.
   * Sampling parameters are intentionally left to the destination model.
   */
  @Throws(JSONException::class)
  fun toChatRequest(geminiRequest: JSONObject, model: String): JSONObject {
    val messages = JSONArray()
    val systemInstruction = geminiRequest.optJSONObject("systemInstruction")
    if (systemInstruction != null) {
      val systemContent = convertParts(systemInstruction.optJSONArray("parts"))
      if (systemContent.length() > 0) {
        messages.put(JSONObject().put("role", "system").put("content", systemContent))
      }
    }

    val contents = geminiRequest.optJSONArray("contents")
      ?: throw JSONException("Gemini request is missing contents")
    for (contentIndex in 0 until contents.length()) {
      val item = contents.optJSONObject(contentIndex)
        ?: throw JSONException("Invalid Gemini content at index $contentIndex")
      val role = when (item.optString("role", "user")) {
        "user" -> "user"
        "model" -> "assistant"
        else -> throw JSONException("Unsupported Gemini content role")
      }
      val converted = convertParts(item.optJSONArray("parts"))
      if (converted.length() == 0) {
        throw JSONException("Gemini content has no supported parts")
      }
      messages.put(JSONObject().put("role", role).put("content", converted))
    }
    if (messages.length() == 0) throw JSONException("Gemini request has no messages")

    // No temperature: Gemini's requests ask for 0, which recent Claude models refuse.
    return JSONObject().put("model", model).put("messages", messages)
  }

  @Throws(JSONException::class)
  private fun convertParts(parts: JSONArray?): JSONArray {
    val converted = JSONArray()
    if (parts == null) return converted
    for (index in 0 until parts.length()) {
      val part = parts.optJSONObject(index)
        ?: throw JSONException("Invalid Gemini part at index $index")
      when {
        part.has("text") -> {
          val text = part.optString("text", "")
          converted.put(JSONObject().put("type", "text").put("text", text))
        }
        part.has("inlineData") -> {
          val data = part.getJSONObject("inlineData")
          val mimeType = data.optString("mimeType", "image/jpeg").trim()
          val encoded = data.optString("data", "")
          if (mimeType.isBlank() || !mimeType.startsWith("image/", ignoreCase = true) || encoded.isBlank()) {
            throw JSONException("Gemini inlineData must contain image mimeType and data")
          }
          val url = "data:$mimeType;base64,$encoded"
          converted.put(
            JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", url))
          )
        }
        part.has("fileData") ->
          throw JSONException("Gemini fileData cannot be forwarded to another provider")
        else -> throw JSONException("Unsupported Gemini part at index $index")
      }
    }
    return converted
  }

  /** Whether the Gemini [request] contains image data that needs a vision-capable model. */
  fun hasImageInput(request: JSONObject): Boolean {
    fun containsImage(parts: JSONArray?): Boolean {
      if (parts == null) return false
      for (partIndex in 0 until parts.length()) {
        val part = parts.optJSONObject(partIndex) ?: continue
        val inlineData = part.optJSONObject("inlineData")
        val fileData = part.optJSONObject("fileData")
        val inlineMimeType = inlineData?.optString("mimeType", "image/jpeg").orEmpty()
        val fileMimeType = fileData?.optString("mimeType").orEmpty()
        if (inlineData != null && inlineMimeType.startsWith("image/", ignoreCase = true)) return true
        if (fileData != null && (fileMimeType.isEmpty() || fileMimeType.startsWith("image/", ignoreCase = true))) return true
      }
      return false
    }

    if (containsImage(request.optJSONObject("systemInstruction")?.optJSONArray("parts"))) {
      return true
    }
    val contents = request.optJSONArray("contents") ?: return false
    for (contentIndex in 0 until contents.length()) {
      if (containsImage(contents.optJSONObject(contentIndex)?.optJSONArray("parts"))) return true
    }
    return false
  }

  /**
   * Whether this request can be represented safely by the current chat-completions adapter.
   *
   * OpenRouter's openrouter/free router selects only free endpoints supporting the modalities in
   * each request, including image understanding. Gemini fileData references are not converted
   * because their URLs may require Google credentials and are not portable to another provider.
   */
  fun canRouteRequest(address: String, request: JSONObject): Boolean {
    // Do not start a provider fallback if this adapter would have to discard or misrepresent data.
    if (!isConvertibleRequest(request)) return false
    // Only OpenRouter's free router has verified dynamic filtering for image-capable endpoints.
    return !hasImageInput(request) || isOpenRouterAddress(address)
  }

  private fun isConvertibleRequest(request: JSONObject): Boolean =
    try {
      toChatRequest(request, "validation-model")
      true
    } catch (e: JSONException) {
      false
    }

  private fun hasFileDataInput(request: JSONObject): Boolean {
    val contents = request.optJSONArray("contents") ?: return false
    for (contentIndex in 0 until contents.length()) {
      val parts = contents.optJSONObject(contentIndex)?.optJSONArray("parts") ?: continue
      for (partIndex in 0 until parts.length()) {
        if (parts.optJSONObject(partIndex)?.has("fileData") == true) return true
      }
    }
    return false
  }

  /** Whether the Gemini [request] asks for a JSON answer. */
  fun wantsJson(request: JSONObject): Boolean =
    request.optJSONObject("generationConfig")?.optString("responseMimeType") == "application/json"

  /**
   * Reads a chat answer as a Gemini answer. An answer cut off at the service's length limit is still
   * an answer. Returns a response without text when there was none.
   */
  @Throws(JSONException::class)
  fun parseChatResponse(response: JSONObject, wantsJson: Boolean): DataFieldUtils.GeminiResponse {
    val choice = response.getJSONArray("choices").getJSONObject(0)
    val message = choice.optJSONObject("message")
    val raw = message?.let { textOf(it.opt("content")) }.orEmpty()
    val text = if (wantsJson) LocalGemmaRunner.extractJson(raw) else raw.trim()
    // Some services send a null finish reason with a whole answer, which optString would read as
    // "null".
    val finish =
      if (choice.isNull("finish_reason")) FINISH_STOP else choice.getString("finish_reason")
    val builder = DataFieldUtils.GeminiResponse.builder()
    if (text.isNotEmpty()) builder.setText(text)
    val finished = finish == FINISH_STOP || finish == FINISH_LENGTH
    builder.setFinishReason(
      when {
        finished && text.isNotEmpty() -> DataFieldUtils.FINISH_REASON_STOP
        // Not STOP, so that an empty answer counts as none, as an empty one from Gemini does.
        finished -> FINISH_EMPTY
        else -> finish.uppercase()
      }
    )
    return builder.build()
  }

  // Content is a string, or with some services a list of parts.
  private fun textOf(content: Any?): String =
    when (content) {
      is String -> content
      is JSONArray ->
        (0 until content.length())
          .mapNotNull { content.optJSONObject(it)?.optString("text")?.ifEmpty { null } }
          .joinToString("")
      else -> ""
    }
}
