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

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class GeminiModelCatalogTest {
  @Test
  fun listsOnlyModelsAdvertisingGenerateContent() {
    val response =
      JSONObject().put(
        "models",
        JSONArray()
          .put(
            JSONObject()
              .put("name", "models/gemini-2.5-flash")
              .put("supportedGenerationMethods", JSONArray().put("generateContent")),
          )
          .put(
            JSONObject()
              .put("name", "models/text-embedding-004")
              .put("supportedGenerationMethods", JSONArray().put("embedContent")),
          )
          .put(
            JSONObject()
              .put("name", "models/gemini-2.5-pro")
              .put(
                "supportedGenerationMethods",
                JSONArray().put("countTokens").put("generateContent"),
              ),
          ),
      )

    assertEquals(
      listOf("gemini-2.5-flash", "gemini-2.5-pro"),
      GeminiModelCatalog.parse(response),
    )
  }

  @Test
  fun missingOrDuplicateModelsAreHandled() {
    assertEquals(emptyList<String>(), GeminiModelCatalog.parse(JSONObject()))
    val response =
      JSONObject().put(
        "models",
        JSONArray()
          .put(
            JSONObject()
              .put("name", "models/gemini-flash")
              .put("supportedGenerationMethods", JSONArray().put("generateContent")),
          )
          .put(
            JSONObject()
              .put("name", "gemini-flash")
              .put("supportedGenerationMethods", JSONArray().put("generateContent")),
          ),
      )
    assertEquals(listOf("gemini-flash"), GeminiModelCatalog.parse(response))
  }
}
