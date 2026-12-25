/*
 * Copyright 2026 VieTalk contributors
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

package com.google.android.accessibility.talkback.gesture

import org.junit.Assert.assertEquals
import org.junit.Test

/** Unit tests for [SpellingVoiceInputHelper]. */
class SpellingVoiceInputHelperTest {

  @Test
  fun format_mergesTokensVerbatimAndRemovesUnwantedSpaces() {
    assertEquals("hello", SpellingVoiceInputHelper.format("h e l l o"))
    assertEquals("seeyou", SpellingVoiceInputHelper.format("see you"))
    assertEquals("beokay", SpellingVoiceInputHelper.format("be okay"))
    assertEquals("vietnam", SpellingVoiceInputHelper.format("v i e t n a m"))
  }

  @Test
  fun format_separatesWordsOnlyOnSpaceKeywords() {
    assertEquals("hello world", SpellingVoiceInputHelper.format("h e l l o cách w o r l d"))
    assertEquals("my app", SpellingVoiceInputHelper.format("m y dài dấu cách a p p"))
    assertEquals("go now", SpellingVoiceInputHelper.format("g o space n o w"))
    assertEquals("ab", SpellingVoiceInputHelper.format("space a b space"))
  }

  @Test
  fun format_preservesPunctuationAndSpecialCharacters() {
    assertEquals("user@mail.com", SpellingVoiceInputHelper.format("u s e r @ m a i l . c o m"))
    assertEquals("a@b.c!", SpellingVoiceInputHelper.format("a a còng b chấm c chấm than"))
    assertEquals("hi,ok?", SpellingVoiceInputHelper.format("h i, o k?"))
    assertEquals("foo_bar-1", SpellingVoiceInputHelper.format("f o o gạch dưới b a r gạch ngang 1"))
  }

  @Test
  fun format_supportsUppercaseMarkersAndDefaultsToLowercase() {
    assertEquals("hello", SpellingVoiceInputHelper.format("H E L L O"))
    assertEquals("Hello", SpellingVoiceInputHelper.format("H E L L O", preserveLeadingCapital = true))
    assertEquals("GTB", SpellingVoiceInputHelper.format("giờ hoa tờ hoa bờ hoa"))
    assertEquals("GtB", SpellingVoiceInputHelper.format("g hoa t b hoa"))
    assertEquals("Hello", SpellingVoiceInputHelper.format("capital h e l l o"))
    assertEquals("Ab", SpellingVoiceInputHelper.format("a chữ hoa b"))
  }

  @Test
  fun format_mapsBareYToIAndYLongToY() {
    assertEquals("hi", SpellingVoiceInputHelper.format("h y"))
    assertEquals("my", SpellingVoiceInputHelper.format("m y dài"))
    assertEquals("I", SpellingVoiceInputHelper.format("y hoa"))
    assertEquals("Y", SpellingVoiceInputHelper.format("y dài hoa"))
    assertEquals("ai", SpellingVoiceInputHelper.format("a i ngắn"))
    assertEquals("ay", SpellingVoiceInputHelper.format("a i dài"))
  }

  @Test
  fun extractAddedSuffix_returnsOnlyNewlyDictatedText() {
    assertEquals("h e l l o", SpellingVoiceInputHelper.extractAddedSuffix("Hi ", "Hi h e l l o"))
    assertEquals("abc", SpellingVoiceInputHelper.extractAddedSuffix("", "abc"))
    assertEquals("", SpellingVoiceInputHelper.extractAddedSuffix("Hi ", "Other"))
  }
}
