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
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiKeyRotatorTest {
  @Test
  fun systemInstructionIsAddedWithoutMutatingTheOriginalRequest() {
    val original =
      JSONObject().put(
        "contents",
        JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "hello")))),
      )

    val updated = ApiKeyRotator.injectSystemInstruction(original, "Use Vietnamese.")

    assertNotSame(original, updated)
    assertFalse(original.has("systemInstruction"))
    assertEquals(
      "Use Vietnamese.",
      updated.getJSONObject("systemInstruction")
        .getJSONArray("parts").getJSONObject(0).getString("text"),
    )
  }

  @Test
  fun systemInstructionIsMergedAndOtherPartsArePreserved() {
    val imagePart = JSONObject().put("inlineData", JSONObject().put("mimeType", "image/png").put("data", "AA=="))
    val secondTextPart = JSONObject().put("text", "Keep this context.")
    val originalSystem =
      JSONObject()
        .put("role", "system")
        .put(
          "parts",
          JSONArray()
            .put(JSONObject().put("text", "Original instruction."))
            .put(imagePart)
            .put(secondTextPart),
        )
    val original = JSONObject()
      .put("systemInstruction", originalSystem)
      .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "hello")))))

    val updated = ApiKeyRotator.injectSystemInstruction(original, "Global instruction.")
    val updatedSystem = updated.getJSONObject("systemInstruction")
    val parts = updatedSystem.getJSONArray("parts")

    assertEquals("Global instruction.\n\nOriginal instruction.", parts.getJSONObject(0).getString("text"))
    assertEquals(imagePart.toString(), parts.getJSONObject(1).toString())
    assertEquals(secondTextPart.toString(), parts.getJSONObject(2).toString())
    assertEquals("system", updatedSystem.getString("role"))
    assertEquals("Original instruction.", originalSystem.getJSONArray("parts").getJSONObject(0).getString("text"))
    assertTrue(original.getJSONObject("systemInstruction").getJSONArray("parts").length() == 3)
  }

  @Test
  fun applyingTheSameSystemInstructionTwiceDoesNotDuplicateIt() {
    val original =
      JSONObject().put(
        "systemInstruction",
        JSONObject().put(
          "parts",
          JSONArray().put(JSONObject().put("text", "Original instruction.")),
        ),
      )

    val first = ApiKeyRotator.injectSystemInstruction(original, "Global instruction.")
    val second = ApiKeyRotator.injectSystemInstruction(first, "Global instruction.")
    val text =
      second.getJSONObject("systemInstruction")
        .getJSONArray("parts").getJSONObject(0).getString("text")

    assertEquals("Global instruction.\n\nOriginal instruction.", text)
  }

  @Test
  fun systemInstructionIsPrependedWhenExistingPartsContainNoText() {
    val imagePart = JSONObject().put("inlineData", JSONObject().put("mimeType", "image/png").put("data", "AA=="))
    val original = JSONObject()
      .put("systemInstruction", JSONObject().put("parts", JSONArray().put(imagePart)))
      .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "hello")))))

    val parts = ApiKeyRotator.injectSystemInstruction(original, "Global instruction.")
      .getJSONObject("systemInstruction").getJSONArray("parts")

    assertEquals("Global instruction.", parts.getJSONObject(0).getString("text"))
    assertEquals(imagePart.toString(), parts.getJSONObject(1).toString())
  }
}
