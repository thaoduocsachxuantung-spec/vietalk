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

package com.google.android.accessibility.utils.output;

import android.text.TextUtils;
import com.google.android.accessibility.utils.R;
import java.util.Locale;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Shortens spoken previews of source code, very long URLs, and dense technical strings so TTS does
 * not stall or drone on, while leaving clipboard, Braille, and accessibility node text intact.
 */
public final class CodeAndUrlSpeechShortener {
  /** SharedPreferences key stored inside text-to-speech settings. */
  public static final String PREF_KEY = "pref_shorten_code_and_urls";

  private static final int URL_MIN_LENGTH = 80;
  private static final int URL_PREVIEW_LENGTH = 55;
  private static final int URL_MIN_KEEP = 32;
  private static final int URL_TAIL_LENGTH = 16;

  private static final int CODE_MIN_LENGTH = 160;
  private static final int CODE_PREVIEW_LENGTH = 120;
  private static final int CODE_MIN_KEEP = 80;

  private static final int LONG_TOKEN_MIN_LENGTH = 100;
  private static final int LONG_TOKEN_PREVIEW_LENGTH = 55;

  private static final int SCAN_LIMIT = 1500;
  private static final int SNAP_BACK_WINDOW = 18;

  private static final String[] CODE_KEYWORDS = {
    "function",
    "const",
    "let",
    "var",
    "return",
    "import",
    "export",
    "class",
    "public",
    "private",
    "protected",
    "static",
    "final",
    "void",
    "override",
    "fun",
    "def",
    "select",
    "insert",
    "update",
    "delete",
    "package",
    "namespace",
    "struct",
    "typedef",
    "interface",
    "implements",
    "extends",
    "async",
    "await",
    "try",
    "catch",
    "throw",
    "throws",
    "switch",
    "case",
    "elif",
    "lambda",
    "println",
    "console"
  };

  private static volatile boolean enabled = false;

  private CodeAndUrlSpeechShortener() {}

  /** Updates whether long code and URLs should be shortened for TTS playback. */
  public static void setEnabled(boolean isEnabled) {
    enabled = isEnabled;
  }

  /** Returns whether shortening is currently enabled. */
  public static boolean isEnabled() {
    return enabled;
  }

  /** Result of inspecting an utterance for spoken shortening. */
  public static final class Result {
    public final CharSequence text;
    public final boolean truncated;
    public final int soundResId;

    private Result(CharSequence text, boolean truncated, int soundResId) {
      this.text = text;
      this.truncated = truncated;
      this.soundResId = soundResId;
    }

    static Result unchanged(CharSequence text) {
      return new Result(text, /* truncated= */ false, /* soundResId= */ 0);
    }

    static Result shortened(CharSequence text, int soundResId) {
      return new Result(text, /* truncated= */ true, soundResId);
    }
  }

  /**
   * Returns a shortened copy of {@code text} for speech playback if it contains source code, a very
   * long URL, or a very long unbroken technical token. Returns {@code unchanged} otherwise.
   */
  public static Result shortenIfNeeded(@Nullable CharSequence text) {
    if (!enabled || TextUtils.isEmpty(text)) {
      return Result.unchanged(text == null ? "" : text);
    }

    final int length = text.length();
    if (length < URL_MIN_LENGTH) {
      return Result.unchanged(text);
    }

    // 1. Check for very long URLs first (handles standalone URLs >= 80 chars and prose + long URL).
    int urlStart = findLongUrlStart(text, length);
    if (urlStart >= 0) {
      int urlEnd = findUrlEnd(text, urlStart, length);
      int domainSlashEnd = findUrlDomainSlashEnd(text, urlStart, urlEnd);
      int cutEnd = Math.min(urlEnd, Math.max(domainSlashEnd, urlStart + URL_PREVIEW_LENGTH));
      if (cutEnd > domainSlashEnd) {
        cutEnd =
            snapToBoundary(
                text, Math.max(domainSlashEnd, urlStart + URL_MIN_KEEP), cutEnd, /* isUrl= */ true);
      }
      int tailStart = Math.max(cutEnd, urlEnd - URL_TAIL_LENGTH);
      tailStart = avoidLowSurrogateSplit(text, tailStart);
      if (tailStart > cutEnd + 4 && tailStart < urlEnd) {
        StringBuilder sb = new StringBuilder();
        sb.append(text.subSequence(0, cutEnd));
        sb.append("...");
        sb.append(text.subSequence(tailStart, length));
        return Result.shortened(sb.toString(), R.raw.hyperlink);
      }
    }

    // 2. Check for source code, markup, JSON, or Markdown fenced blocks.
    if (length > CODE_MIN_LENGTH) {
      int codeFence = indexOfFence(text, Math.min(length, SCAN_LIMIT));
      if (codeFence >= 0) {
        int previewStart = codeFence;
        int targetEnd = Math.min(length, previewStart + CODE_PREVIEW_LENGTH);
        if (targetEnd < length - 8) {
          int cutEnd = snapToBoundary(text, Math.min(targetEnd, previewStart + CODE_MIN_KEEP), targetEnd, false);
          return Result.shortened(
              trimTrailingEdge(text.subSequence(0, cutEnd)) + "...", R.raw.formatting);
        }
      } else if (looksLikeCode(text, length)) {
        int codeLineStart = findLikelyCodeStart(text, length);
        int baseStart = codeLineStart >= 0 && codeLineStart <= 240 ? codeLineStart : 0;
        int targetEnd = Math.min(length, baseStart + CODE_PREVIEW_LENGTH);
        if (targetEnd < length - 8) {
          int cutEnd = snapToBoundary(text, Math.min(targetEnd, baseStart + CODE_MIN_KEEP), targetEnd, false);
          return Result.shortened(
              trimTrailingEdge(text.subSequence(0, cutEnd)) + "...", R.raw.formatting);
        }
      }
    }

    // 3. Check for very long unbroken non-whitespace technical tokens (hashes, JWTs, base64, etc.).
    int tokenStart = findLongTokenStart(text, length);
    if (tokenStart >= 0) {
      int cutEnd = Math.min(length, tokenStart + LONG_TOKEN_PREVIEW_LENGTH);
      cutEnd = avoidHighSurrogateSplit(text, cutEnd);
      if (cutEnd < length) {
        return Result.shortened(
            trimTrailingEdge(text.subSequence(0, cutEnd)) + "...", R.raw.formatting);
      }
    }

    return Result.unchanged(text);
  }

  private static int findLongUrlStart(CharSequence text, int length) {
    int limit = Math.min(length, SCAN_LIMIT);
    int i = 0;
    while (i < limit - 7) {
      if (startsWithUrlScheme(text, i, length)) {
        // Ensure scheme is at start of text or preceded by non-letter/digit (or opening bracket).
        if (i == 0 || !Character.isLetterOrDigit(text.charAt(i - 1))) {
          int urlEnd = findUrlEnd(text, i, length);
          if (urlEnd - i >= URL_MIN_LENGTH) {
            return i;
          }
          i = urlEnd;
          continue;
        }
      }
      i++;
    }
    return -1;
  }

  private static boolean startsWithUrlScheme(CharSequence text, int index, int length) {
    return startsWithIgnoreCase(text, index, length, "https://")
        || startsWithIgnoreCase(text, index, length, "http://")
        || startsWithIgnoreCase(text, index, length, "ftp://")
        || startsWithIgnoreCase(text, index, length, "www.");
  }

  private static boolean startsWithIgnoreCase(
      CharSequence text, int index, int length, String prefix) {
    int pLen = prefix.length();
    if (index + pLen > length) {
      return false;
    }
    for (int j = 0; j < pLen; j++) {
      if (Character.toLowerCase(text.charAt(index + j)) != prefix.charAt(j)) {
        return false;
      }
    }
    return true;
  }

  private static int findUrlDomainSlashEnd(CharSequence text, int urlStart, int urlEnd) {
    int i = urlStart;
    if (startsWithIgnoreCase(text, i, urlEnd, "https://")) {
      i += 8;
    } else if (startsWithIgnoreCase(text, i, urlEnd, "http://")) {
      i += 7;
    } else if (startsWithIgnoreCase(text, i, urlEnd, "ftp://")) {
      i += 6;
    } else if (startsWithIgnoreCase(text, i, urlEnd, "www.")) {
      i += 4;
    }
    while (i < urlEnd) {
      char c = text.charAt(i);
      if (c == '/') {
        return i + 1;
      }
      if (c == '?' || c == '#') {
        return i;
      }
      i++;
    }
    return urlEnd;
  }

  private static int avoidLowSurrogateSplit(CharSequence text, int start) {
    if (start > 0 && start < text.length() && Character.isLowSurrogate(text.charAt(start))) {
      return start + 1;
    }
    return start;
  }

  private static int findUrlEnd(CharSequence text, int start, int length) {
    int i = start;
    while (i < length) {
      char c = text.charAt(i);
      if (Character.isWhitespace(c)
          || c == '"'
          || c == '\''
          || c == '<'
          || c == '>'
          || c == ')'
          || c == ']'
          || c == '}') {
        break;
      }
      i++;
    }
    while (i > start && (text.charAt(i - 1) == '.' || text.charAt(i - 1) == ',' || text.charAt(i - 1) == ';')) {
      i--;
    }
    return i;
  }

  private static int findLongTokenStart(CharSequence text, int length) {
    int limit = Math.min(length, SCAN_LIMIT);
    int runStart = -1;
    for (int i = 0; i < length && (i < limit || runStart >= 0); i++) {
      char c = text.charAt(i);
      if (Character.isWhitespace(c)) {
        if (runStart >= 0 && i - runStart >= LONG_TOKEN_MIN_LENGTH) {
          return runStart;
        }
        runStart = -1;
      } else if (runStart < 0) {
        runStart = i;
      }
    }
    if (runStart >= 0 && length - runStart >= LONG_TOKEN_MIN_LENGTH) {
      return runStart;
    }
    return -1;
  }

  private static int indexOfFence(CharSequence text, int limit) {
    for (int i = 0; i <= limit - 3; i++) {
      if (text.charAt(i) == '`' && text.charAt(i + 1) == '`' && text.charAt(i + 2) == '`') {
        return i;
      }
    }
    return -1;
  }

  private static boolean looksLikeCode(CharSequence text, int length) {
    int limit = Math.min(length, SCAN_LIMIT);
    int braces = 0;
    int brackets = 0;
    int semicolons = 0;
    int angleTags = 0;
    int codeOps = 0;
    int quoteColon = 0;
    int newlines = 0;
    int symbolScore = 0;
    int keywordHits = 0;

    int wordStart = -1;
    for (int i = 0; i < limit; i++) {
      char c = text.charAt(i);
      char next = (i + 1 < limit) ? text.charAt(i + 1) : '\0';

      if (c == '\n') {
        newlines++;
      } else if (c == '{' || c == '}') {
        braces++;
        symbolScore++;
      } else if (c == '[' || c == ']') {
        brackets++;
      } else if (c == ';') {
        semicolons++;
        symbolScore++;
      } else if (c == '\\' || c == '|' || c == '~' || c == '^' || c == '=') {
        symbolScore++;
      } else if (c == '<') {
        symbolScore++;
        if (next == '/' || next == '!' || (next >= 'A' && next <= 'Z') || (next >= 'a' && next <= 'z')) {
          if (hasClosingAngleSoon(text, i + 1, limit)) {
            angleTags++;
          }
        }
      } else if (c == '>') {
        symbolScore++;
      }

      if ((c == '"' || c == '\'') && next == ':') {
        quoteColon++;
      }
      if ((c == '=' && next == '>')
          || (c == '-' && next == '>')
          || (c == '!' && next == '=')
          || (c == '=' && next == '=')
          || (c == '&' && next == '&')
          || (c == '|' && next == '|')
          || (c == ':' && next == ':')
          || (c == '<' && next == '/')
          || (c == '/' && next == '>')
          || (c == '/' && next == '*')
          || (c == '*' && next == '/')
          || (c == '/' && next == '/')
          || (c == ':' && next == '=')) {
        codeOps++;
      }

      if (isWordChar(c)) {
        if (wordStart < 0) {
          wordStart = i;
        }
      } else if (wordStart >= 0) {
        if (isCodeKeyword(text, wordStart, i)) {
          keywordHits++;
        }
        wordStart = -1;
      }
    }
    if (wordStart >= 0 && isCodeKeyword(text, wordStart, limit)) {
      keywordHits++;
    }

    // JSON / object literals
    if (quoteColon >= 3 && (braces >= 2 || brackets >= 2)) {
      return true;
    }
    // HTML / XML markup
    if (angleTags >= 3) {
      return true;
    }
    // Brace-based languages (Java, Kotlin, JS, C, C++, CSS, Go, Rust, etc.)
    if (braces >= 2 && (semicolons >= 2 || codeOps >= 2 || keywordHits >= 1)) {
      return true;
    }
    // Multi-line code (Python, SQL, Kotlin, Shell, etc.)
    if (newlines >= 2 && (keywordHits >= 2 || (semicolons >= 3 && (brackets >= 2 || braces >= 1 || codeOps >= 1)))) {
      return true;
    }
    // Compact code snippets packed with keywords
    if (keywordHits >= 3 && (braces >= 1 || semicolons >= 1 || codeOps >= 1 || newlines >= 1)) {
      return true;
    }
    // Dense technical syntax
    float symbolRatio = (float) symbolScore / Math.max(1, limit);
    return symbolScore >= 10 && symbolRatio >= 0.08f;
  }

  private static boolean hasClosingAngleSoon(CharSequence text, int start, int limit) {
    int end = Math.min(limit, start + 64);
    for (int i = start; i < end; i++) {
      char c = text.charAt(i);
      if (c == '>') {
        return true;
      }
      if (c == '<') {
        return false;
      }
    }
    return false;
  }

  private static int findLikelyCodeStart(CharSequence text, int length) {
    int limit = Math.min(length, 320);
    int lineStart = 0;
    while (lineStart < limit) {
      int lineEnd = lineStart;
      while (lineEnd < limit && text.charAt(lineEnd) != '\n') {
        lineEnd++;
      }
      if (lineLooksLikeCode(text, lineStart, lineEnd)) {
        return lineStart;
      }
      lineStart = lineEnd + 1;
    }
    return -1;
  }

  private static boolean lineLooksLikeCode(CharSequence text, int start, int end) {
    int wordStart = -1;
    for (int i = start; i < end; i++) {
      char c = text.charAt(i);
      if (c == '{' || c == '}' || c == ';' || c == '<') {
        return true;
      }
      if (i + 1 < end) {
        char next = text.charAt(i + 1);
        if ((c == '"' && next == ':') || (c == '=' && next == '>') || (c == ':' && next == '=')) {
          return true;
        }
      }
      if (isWordChar(c)) {
        if (wordStart < 0) {
          wordStart = i;
        }
      } else if (wordStart >= 0) {
        if (isCodeKeyword(text, wordStart, i)) {
          return true;
        }
        wordStart = -1;
      }
    }
    return wordStart >= 0 && isCodeKeyword(text, wordStart, end);
  }

  private static boolean isWordChar(char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
  }

  private static boolean isCodeKeyword(CharSequence text, int start, int end) {
    int len = end - start;
    if (len < 3 || len > 12) {
      return false;
    }
    String word = text.subSequence(start, end).toString().toLowerCase(Locale.ROOT);
    for (String kw : CODE_KEYWORDS) {
      if (kw.equals(word)) {
        return true;
      }
    }
    return false;
  }

  private static int snapToBoundary(CharSequence text, int minKeep, int targetEnd, boolean isUrl) {
    int floor = Math.max(minKeep, targetEnd - SNAP_BACK_WINDOW);
    for (int i = targetEnd; i >= floor; i--) {
      char c = text.charAt(i - 1);
      if (Character.isWhitespace(c)
          || c == ','
          || c == ';'
          || (isUrl && (c == '/' || c == '?' || c == '&' || c == '-' || c == '_'))) {
        return avoidHighSurrogateSplit(text, i);
      }
    }
    return avoidHighSurrogateSplit(text, targetEnd);
  }

  private static int avoidHighSurrogateSplit(CharSequence text, int cutEnd) {
    if (cutEnd > 0 && cutEnd < text.length() && Character.isHighSurrogate(text.charAt(cutEnd - 1))) {
      return cutEnd - 1;
    }
    return cutEnd;
  }

  private static CharSequence trimTrailingEdge(CharSequence seq) {
    int end = seq.length();
    while (end > 0 && Character.isWhitespace(seq.charAt(end - 1))) {
      end--;
    }
    return (end == seq.length()) ? seq : seq.subSequence(0, end);
  }
}
