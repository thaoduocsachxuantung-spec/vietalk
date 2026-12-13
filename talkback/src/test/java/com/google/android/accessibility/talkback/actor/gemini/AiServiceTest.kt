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

import com.google.android.accessibility.talkback.directtouch.FakeSharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiServiceTest {
  private fun geminiRequest(json: Boolean = false): JSONObject {
    val parts =
      JSONArray()
        .put(JSONObject().put("text", "Describe this image."))
        .put(
          JSONObject()
            .put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", "QUJD"))
        )
    val config = JSONObject().put("temperature", 0.0).put("topP", 0.85).put("topK", 1)
    if (json) config.put("responseMimeType", "application/json")
    return JSONObject()
      .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
      .put("safetySettings", JSONArray())
      .put("generationConfig", config)
  }

  @Test
  fun notSetUpWithoutAnAddressAndAModel() {
    val prefs = FakeSharedPreferences()
    assertFalse(AiService.isSetUp(prefs))
    AiService.save(prefs, "https://openrouter.ai/api/v1", " ", "")
    assertFalse(AiService.isSetUp(prefs))
    AiService.save(prefs, "https://openrouter.ai/api/v1", "google/gemma-3-27b-it", "key-one\nkey-two")
    assertTrue(AiService.isSetUp(prefs))
    assertEquals("openrouter/free", AiService.model(prefs))
    assertEquals(listOf("key-one", "key-two"), ApiKeyRotator.parseKeys(AiService.rawApiKeys(prefs)))
    assertEquals("key-one\nkey-two", prefs.getString(OpenRouterTranslationKeyPreference.PREF_KEY, null))
    assertFalse(prefs.contains(AiService.PREF_API_KEY))
    assertEquals("key-one", AiService.apiKey(prefs))
  }

  @Test
  fun clearingTheAddressGoesBackToGemini() {
    val prefs = FakeSharedPreferences()
    AiService.save(prefs, "https://api.groq.com/openai/v1", "model", "key")
    AiService.save(prefs, "", "model", "key")
    assertFalse(AiService.isSetUp(prefs))
  }

  @Test
  fun onlyHttpsAddressesCanBeUsed() {
    assertTrue(AiService.isValidAddress("https://ollama.com/v1"))
    assertFalse(AiService.isValidAddress("http://192.168.1.5:11434/v1"))
    assertFalse(AiService.isValidAddress("ollama.com/v1"))
    assertFalse(AiService.isValidAddress("https://"))
  }

  @Test
  fun chatUrlAddsThePathOnce() {
    assertEquals(
      "https://api.mistral.ai/v1/chat/completions",
      AiService.chatUrl("https://api.mistral.ai/v1/"),
    )
    assertEquals(
      "https://api.mistral.ai/v1/chat/completions",
      AiService.chatUrl("https://api.mistral.ai/v1/chat/completions"),
    )
  }

  @Test
  fun imageInputIsDetectedForVisionRouting() {
    assertTrue(AiService.hasImageInput(geminiRequest()))
    val fileDataRequest =
      JSONObject().put(
        "contents",
        JSONArray().put(
          JSONObject().put(
            "parts",
            JSONArray().put(
              JSONObject().put(
                "fileData",
                JSONObject().put("mimeType", "image/png").put("fileUri", "https://example.test/image"),
              ),
            ),
          ),
        ),
      )
    assertTrue(AiService.hasImageInput(fileDataRequest))
    val imageInLaterContent =
      JSONObject().put(
        "contents",
        JSONArray()
          .put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "first"))))
          .put(JSONObject().put("parts", JSONArray().put(JSONObject().put("inlineData", JSONObject())))),
      )
    assertTrue(AiService.hasImageInput(imageInLaterContent))
    val imageInSystemInstruction =
      JSONObject()
        .put(
          "systemInstruction",
          JSONObject().put(
            "parts",
            JSONArray().put(
              JSONObject().put(
                "inlineData",
                JSONObject().put("mimeType", "image/png").put("data", "YWJj"),
              ),
            ),
          ),
        )
        .put(
          "contents",
          JSONArray().put(
            JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "Describe it"))),
          ),
        )
    assertTrue(AiService.hasImageInput(imageInSystemInstruction))
    assertTrue(
      AiService.canRouteRequest("https://openrouter.ai/api/v1", imageInSystemInstruction)
    )
    assertFalse(
      AiService.canRouteRequest("https://api.example.com/v1", imageInSystemInstruction)
    )
    val textOnly = JSONObject().put(
      "contents",
      JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "hello")))),
    )
    assertFalse(AiService.hasImageInput(textOnly))
  }

  @Test
  fun openRouterFreeRouterCanReceiveImagesAndSelectsVisionEndpoints() {
    val imageRequest = geminiRequest()
    assertTrue(AiService.canRouteRequest("https://openrouter.ai/api/v1", imageRequest))
    assertFalse(AiService.canRouteRequest("https://api.example.com/v1", imageRequest))
    val textOnly = JSONObject().put(
      "contents",
      JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "hello")))),
    )
    assertTrue(AiService.canRouteRequest("https://openrouter.ai/api/v1", textOnly))
    assertTrue(AiService.canRouteRequest("https://api.example.com/v1", textOnly))
  }

  @Test
  fun fileDataReferencesAreNotForwardedToAnotherProvider() {
    val fileDataRequest =
      JSONObject().put(
        "contents",
        JSONArray().put(
          JSONObject().put("parts", JSONArray().put(JSONObject().put("fileData", JSONObject()))),
        ),
      )
    assertFalse(AiService.canRouteRequest("https://openrouter.ai/api/v1", fileDataRequest))
    assertFalse(AiService.canRouteRequest("https://api.example.com/v1", fileDataRequest))
  }

  @Test
  fun geminiRequestBecomesOneUserMessageWithTextAndImage() {
    val chat = AiService.toChatRequest(geminiRequest(), "claude-sonnet-5-5")

    assertEquals("claude-sonnet-5-5", chat.getString("model"))
    assertFalse(chat.has("temperature"))
    assertFalse(chat.has("response_format"))
    val messages = chat.getJSONArray("messages")
    assertEquals(1, messages.length())
    val message = messages.getJSONObject(0)
    assertEquals("user", message.getString("role"))
    val content = message.getJSONArray("content")
    assertEquals("text", content.getJSONObject(0).getString("type"))
    assertEquals("Describe this image.", content.getJSONObject(0).getString("text"))
    assertEquals("image_url", content.getJSONObject(1).getString("type"))
    assertEquals(
      "data:image/jpeg;base64,QUJD",
      content.getJSONObject(1).getJSONObject("image_url").getString("url"),
    )
  }

  @Test
  fun conversionPreservesSystemInstructionAndMultipleTurns() {
    val request =
      JSONObject()
        .put(
          "systemInstruction",
          JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "Be concise."))),
        )
        .put(
          "contents",
          JSONArray()
            .put(
              JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", "First question"))),
            )
            .put(
              JSONObject()
                .put("role", "model")
                .put("parts", JSONArray().put(JSONObject().put("text", "First answer"))),
            )
            .put(
              JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", "Follow-up"))),
            ),
        )

    val messages = AiService.toChatRequest(request, "test-model").getJSONArray("messages")
    assertEquals(4, messages.length())
    assertEquals("system", messages.getJSONObject(0).getString("role"))
    assertEquals("Be concise.", messages.getJSONObject(0).getJSONArray("content")
      .getJSONObject(0).getString("text"))
    assertEquals("user", messages.getJSONObject(1).getString("role"))
    assertEquals("assistant", messages.getJSONObject(2).getString("role"))
    assertEquals("user", messages.getJSONObject(3).getString("role"))
  }

  @Test
  fun unsupportedGeminiPartsAreNotEligibleForProviderFallback() {
    val request =
      JSONObject().put(
        "contents",
        JSONArray().put(
          JSONObject().put(
            "parts",
            JSONArray().put(JSONObject().put("functionCall", JSONObject().put("name", "doThing"))),
          ),
        ),
      )
    assertFalse(AiService.canRouteRequest("https://openrouter.ai/api/v1", request))
  }

  @Test
  fun conversionRejectsUnsupportedGeminiPartsInsteadOfDroppingThem() {
    val request =
      JSONObject().put(
        "contents",
        JSONArray().put(
          JSONObject().put(
            "role",
            "user",
          ).put(
            "parts",
            JSONArray().put(JSONObject().put("functionCall", JSONObject().put("name", "doThing"))),
          ),
        ),
      )
    try {
      AiService.toChatRequest(request, "test-model")
      throw AssertionError("Unsupported part should not be silently discarded")
    } catch (expected: org.json.JSONException) {
      assertTrue(expected.message.orEmpty().contains("Unsupported Gemini part"))
    }
  }

  @Test
  fun conversionRejectsFileDataAndMalformedInlineImages() {
    val fileData =
      JSONObject().put(
        "contents",
        JSONArray().put(
          JSONObject().put(
            "parts",
            JSONArray().put(JSONObject().put("fileData", JSONObject().put("fileUri", "https://example.test"))),
          ),
        ),
      )
    try {
      AiService.toChatRequest(fileData, "test-model")
      throw AssertionError("fileData must not be forwarded")
    } catch (expected: org.json.JSONException) {
      assertTrue(expected.message.orEmpty().contains("fileData"))
    }

    val malformedImage =
      JSONObject().put(
        "contents",
        JSONArray().put(
          JSONObject().put(
            "parts",
            JSONArray().put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/png"))),
          ),
        ),
      )
    try {
      AiService.toChatRequest(malformedImage, "test-model")
      throw AssertionError("Malformed inlineData must be rejected")
    } catch (expected: org.json.JSONException) {
      assertTrue(expected.message.orEmpty().contains("inlineData"))
    }

    val audioData =
      JSONObject().put(
        "contents",
        JSONArray().put(
          JSONObject().put(
            "parts",
            JSONArray().put(
              JSONObject().put(
                "inlineData",
                JSONObject().put("mimeType", "audio/mpeg").put("data", "YWJj"),
              ),
            ),
          ),
        ),
      )
    assertFalse(AiService.hasImageInput(audioData))
    assertFalse(AiService.canRouteRequest("https://openrouter.ai/api/v1", audioData))
    try {
      AiService.toChatRequest(audioData, "test-model")
      throw AssertionError("Non-image inlineData must not be mislabeled as an image")
    } catch (expected: org.json.JSONException) {
      assertTrue(expected.message.orEmpty().contains("image mimeType"))
    }
  }

  private fun chatResponse(content: Any, finish: Any = "stop") =
    JSONObject()
      .put(
        "choices",
        JSONArray()
          .put(
            JSONObject()
              .put("index", 0)
              .put("message", JSONObject().put("role", "assistant").put("content", content))
              .put("finish_reason", finish)
          ),
      )

  @Test
  fun chatAnswerBecomesAGeminiAnswer() {
    val response = AiService.parseChatResponse(chatResponse(" A cat on a sofa. "), false)
    assertEquals("A cat on a sofa.", response.text())
    assertEquals(DataFieldUtils.FINISH_REASON_STOP, response.finishReason())
  }

  @Test
  fun answerCutOffAtTheLengthLimitIsStillAnAnswer() {
    val response = AiService.parseChatResponse(chatResponse("A cat on", "length"), false)
    assertEquals("A cat on", response.text())
    assertEquals(DataFieldUtils.FINISH_REASON_STOP, response.finishReason())
  }

  @Test
  fun answerWithANullFinishReasonIsAnAnswer() {
    val response = AiService.parseChatResponse(chatResponse("A cat.", JSONObject.NULL), false)
    assertEquals("A cat.", response.text())
    assertEquals(DataFieldUtils.FINISH_REASON_STOP, response.finishReason())
  }

  @Test
  fun answerInPartsIsJoined() {
    val parts =
      JSONArray()
        .put(JSONObject().put("type", "text").put("text", "A cat"))
        .put(JSONObject().put("type", "text").put("text", " on a sofa."))
    assertEquals("A cat on a sofa.", AiService.parseChatResponse(chatResponse(parts), false).text())
  }

  @Test
  fun jsonAnswerLosesItsFence() {
    val response =
      AiService.parseChatResponse(chatResponse("```json\n{\"a\": 1}\n```"), wantsJson = true)
    assertEquals("{\"a\": 1}", response.text())
    assertTrue(AiService.wantsJson(geminiRequest(json = true)))
    assertFalse(AiService.wantsJson(geminiRequest()))
  }

  @Test
  fun emptyOrFilteredAnswerIsNotAStop() {
    val empty = AiService.parseChatResponse(chatResponse(" "), false)
    assertNull(empty.text())
    assertEquals(AiService.FINISH_EMPTY, empty.finishReason())
    val filtered = AiService.parseChatResponse(chatResponse("", "content_filter"), false)
    assertEquals("CONTENT_FILTER", filtered.finishReason())
  }
}
