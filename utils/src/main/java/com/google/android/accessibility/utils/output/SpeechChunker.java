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

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Splits long speech into pieces of about a sentence. Some engines only notice a stop request
 * between the blocks they synthesize, and treat a whole utterance as one block, so stopping a long
 * paragraph took up to 850 ms and held back the next item's speech. A short piece stops quickly,
 * and is queued right behind the one before it.
 *
 * <p>Each piece is a separate request, which many engines start and end with silence and
 * sentence-final intonation, so pieces only end at sentences, where the engine pauses anyway.
 */
public final class SpeechChunker {
  /** Longest piece, in characters. */
  static final int MAX_CHUNK = 450;

  /**
   * Shortest piece, in characters, so short labels stay whole, and engines still get enough of a
   * phrase to read abbreviations and intonation right. A shorter sentence joins the next piece.
   */
  static final int MIN_CHUNK = 25;

  private SpeechChunker() {}

  /**
   * Returns the start offset of each piece of {@code text}, beginning with 0. Text up to {@link
   * #MAX_CHUNK} long is one piece. Longer text splits at paragraph breaks ({@code \n}) first, and
   * only splits inside a paragraph at sentence boundaries (or punctuation/spaces as fallback) when
   * the piece would otherwise exceed {@link #MAX_CHUNK}.
   */
  public static List<Integer> chunkStarts(CharSequence text, Locale locale) {
    List<Integer> starts = new ArrayList<>();
    starts.add(0);
    int length = text.length();
    if (length <= MAX_CHUNK) {
      return starts;
    }
    String string = text.toString();
    BreakIterator sentences = BreakIterator.getSentenceInstance(locale);
    sentences.setText(string);

    int chunkStart = 0;
    int paraStart = 0;
    while (paraStart < length) {
      int newline = string.indexOf('\n', paraStart);
      int paraEnd = (newline >= 0) ? newline + 1 : length;
      if (paraEnd - chunkStart <= MAX_CHUNK) {
        if (paraEnd < length && paraEnd - chunkStart >= MIN_CHUNK && length - paraEnd >= MIN_CHUNK) {
          starts.add(paraEnd);
          chunkStart = paraEnd;
        }
      } else {
        chunkStart = splitLongRangeAtSentences(string, sentences, starts, chunkStart, paraEnd, length);
      }
      paraStart = paraEnd;
    }

    if (starts.get(starts.size() - 1) >= length) {
      starts.remove(starts.size() - 1);
    }
    return starts;
  }

  private static int splitLongRangeAtSentences(
      String text,
      BreakIterator sentences,
      List<Integer> starts,
      int chunkStart,
      int rangeEnd,
      int totalLength) {
    int pos = sentences.following(chunkStart);
    int lastGoodBoundary = -1;
    while (pos != BreakIterator.DONE && pos <= rangeEnd) {
      if (pos - chunkStart > MAX_CHUNK) {
        if (lastGoodBoundary > chunkStart && lastGoodBoundary - chunkStart >= MIN_CHUNK) {
          starts.add(lastGoodBoundary);
          chunkStart = lastGoodBoundary;
          lastGoodBoundary = -1;
          if (pos - chunkStart <= MAX_CHUNK) {
            if (totalLength - pos >= MIN_CHUNK) {
              lastGoodBoundary = pos;
            }
            pos = sentences.next();
            continue;
          }
        }
        chunkStart = addPieces(text, starts, chunkStart, pos, totalLength);
        lastGoodBoundary = -1;
      } else if (pos - chunkStart >= MIN_CHUNK && totalLength - pos >= MIN_CHUNK) {
        lastGoodBoundary = pos;
      }
      pos = sentences.next();
    }

    if (rangeEnd - chunkStart > MAX_CHUNK) {
      if (lastGoodBoundary > chunkStart && lastGoodBoundary - chunkStart >= MIN_CHUNK) {
        starts.add(lastGoodBoundary);
        chunkStart = lastGoodBoundary;
      }
      chunkStart = addPieces(text, starts, chunkStart, rangeEnd, totalLength);
    }

    if (rangeEnd < totalLength
        && rangeEnd - chunkStart >= MIN_CHUNK
        && totalLength - rangeEnd >= MIN_CHUNK) {
      starts.add(rangeEnd);
      return rangeEnd;
    }
    return chunkStart;
  }

  /**
   * Adds the starts of pieces after {@code start}, up to {@code end}, cutting any longer than
   * {@link #MAX_CHUNK}. The last piece is kept at least {@link #MIN_CHUNK} long.
   */
  private static int addPieces(
      String text, List<Integer> starts, int start, int end, int totalLength) {
    while (end - start > MAX_CHUNK) {
      int limit = Math.min(start + MAX_CHUNK, totalLength - MIN_CHUNK);
      if (limit <= start + MIN_CHUNK) {
        break;
      }
      start = softBreak(text, start, limit);
      starts.add(start);
    }
    if (end < totalLength && end - start >= MIN_CHUNK && totalLength - end >= MIN_CHUNK) {
      starts.add(end);
      return end;
    }
    return start;
  }

  /**
   * Returns where to cut text longer than {@link #MAX_CHUNK}, preferring sentence-ending
   * punctuation, then clause punctuation, then whitespace.
   */
  private static int softBreak(String text, int start, int limit) {
    for (int i = limit - 1; i >= start + MIN_CHUNK; i--) {
      char c = text.charAt(i);
      if (c == '.' || c == '!' || c == '?' || c == '…' || c == ';') {
        return i + 1;
      }
    }
    for (int i = limit - 1; i >= start + MIN_CHUNK; i--) {
      char c = text.charAt(i);
      if (c == ',' || c == ':') {
        return i + 1;
      }
    }
    for (int i = limit - 1; i >= start + MIN_CHUNK; i--) {
      if (Character.isWhitespace(text.charAt(i))) {
        return i + 1;
      }
    }
    return limit;
  }
}
