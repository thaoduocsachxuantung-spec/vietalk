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

package com.google.android.accessibility.utils.output;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.junit.Test;

public class SpeechChunkerTest {
  private static final String SENTENCE =
      "Same price, current silicon, current design, and full support ahead of it. ";

  @Test
  public void textUpToTheLimitIsOnePiece() {
    String text = "x".repeat(SpeechChunker.MAX_CHUNK);
    assertEquals(Collections.singletonList(0), SpeechChunker.chunkStarts(text, Locale.US));
  }

  @Test
  public void itemDescriptionWithClausesStaysWhole() {
    String text = "Wi-Fi, On, Connected to Home network, Button, Double-tap to toggle";
    assertEquals(Collections.singletonList(0), SpeechChunker.chunkStarts(text, Locale.US));
  }

  @Test
  public void shortClausesStayWhole() {
    String text = "Wi-Fi, On, Connected to Home network, Button";
    assertEquals(Collections.singletonList(0), SpeechChunker.chunkStarts(text, Locale.US));
  }

  @Test
  public void splitsAtParagraphBreaksWhenLong() {
    String p1 = "First paragraph with enough characters to stand on its own easily.\n";
    String p2 = "Second paragraph also has enough content to exceed the chunk limit overall. "
        .repeat(6) + "\n";
    String p3 = "Third paragraph stays at the end with enough length.";
    List<Integer> starts = SpeechChunker.chunkStarts(p1 + p2 + p3, Locale.US);
    assertEquals(0, (int) starts.get(0));
    assertTrue(starts.contains(p1.length()));
    assertTrue(starts.contains(p1.length() + p2.length()));
  }

  @Test
  public void splitsLongParagraphAtSentenceBoundaries() {
    List<Integer> starts = SpeechChunker.chunkStarts(SENTENCE.repeat(8), Locale.US);
    assertTrue(starts.size() >= 2);
    for (int i = 1; i < starts.size(); i++) {
      assertEquals(0, starts.get(i) % SENTENCE.length());
    }
  }

  @Test
  public void doesNotSplitNumbers() {
    String text = "The population grew from 1,000,000 to 2,500,000 over the following decade.";
    assertEquals(Collections.singletonList(0), SpeechChunker.chunkStarts(text, Locale.US));
  }

  @Test
  public void shortSentenceJoinsNextPiece() {
    String text = "Dr. William Moon invented an embossed alphabet in 1845.";
    assertEquals(Collections.singletonList(0), SpeechChunker.chunkStarts(text, Locale.US));
  }

  @Test
  public void splitsLongClauseAtSpace() {
    String text = "word ".repeat(110);
    List<Integer> starts = SpeechChunker.chunkStarts(text, Locale.US);
    assertEquals(2, starts.size());
    assertEquals(' ', text.charAt(starts.get(1) - 1));
  }

  @Test
  public void splitsUnbrokenTextAtLimit() {
    String text = "x".repeat(SpeechChunker.MAX_CHUNK * 2 + 1);
    // The second cut comes early, so that the last piece is not tiny.
    assertEquals(
        Arrays.asList(0, SpeechChunker.MAX_CHUNK, text.length() - SpeechChunker.MIN_CHUNK),
        SpeechChunker.chunkStarts(text, Locale.US));
  }

  @Test
  public void lastPieceIsNeverTiny() {
    for (String text :
        Arrays.asList(
            "word ".repeat(92) + "tail end.", "x".repeat(SpeechChunker.MAX_CHUNK + 10))) {
      List<Integer> starts = SpeechChunker.chunkStarts(text, Locale.US);
      int last = starts.get(starts.size() - 1);
      assertTrue(text.length() - last >= SpeechChunker.MIN_CHUNK);
    }
  }

  @Test
  public void piecesCoverTextInOrderWithinLimit() {
    String text = SENTENCE.repeat(8) + "word ".repeat(110) + SENTENCE;
    List<Integer> starts = SpeechChunker.chunkStarts(text, Locale.US);
    assertEquals(0, (int) starts.get(0));
    for (int i = 0; i < starts.size(); i++) {
      int end = i + 1 < starts.size() ? starts.get(i + 1) : text.length();
      assertTrue(end > starts.get(i));
      assertTrue(end - starts.get(i) <= SpeechChunker.MAX_CHUNK);
    }
  }
}
