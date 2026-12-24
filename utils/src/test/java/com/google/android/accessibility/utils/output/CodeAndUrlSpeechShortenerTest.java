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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.google.android.accessibility.utils.R;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** Unit tests for {@link CodeAndUrlSpeechShortener}. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class CodeAndUrlSpeechShortenerTest {

  @Before
  public void setUp() {
    CodeAndUrlSpeechShortener.setEnabled(true);
  }

  @After
  public void tearDown() {
    CodeAndUrlSpeechShortener.setEnabled(false);
  }

  @Test
  public void disabled_leavesLongUrlAndCodeUnchanged() {
    CodeAndUrlSpeechShortener.setEnabled(false);
    String url =
        "https://example.com/very/long/path/with/many/segments/and/query?token=abcdef1234567890&foo=bar";

    CodeAndUrlSpeechShortener.Result result = CodeAndUrlSpeechShortener.shortenIfNeeded(url);

    assertFalse(result.truncated);
    assertEquals(0, result.soundResId);
    assertEquals(url, result.text.toString());
  }

  @Test
  public void nullEmptyAndShortText_unchanged() {
    CodeAndUrlSpeechShortener.Result nullResult = CodeAndUrlSpeechShortener.shortenIfNeeded(null);
    assertFalse(nullResult.truncated);
    assertEquals("", nullResult.text.toString());

    CodeAndUrlSpeechShortener.Result emptyResult = CodeAndUrlSpeechShortener.shortenIfNeeded("");
    assertFalse(emptyResult.truncated);
    assertEquals("", emptyResult.text.toString());

    String shortUrl = "https://example.com/docs";
    CodeAndUrlSpeechShortener.Result shortResult =
        CodeAndUrlSpeechShortener.shortenIfNeeded(shortUrl);
    assertFalse(shortResult.truncated);
    assertEquals(shortUrl, shortResult.text.toString());
  }

  @Test
  public void longUrl_shortenedWithHyperlinkSound() {
    String url =
        "Xem link này: https://example.com/articles/2026/12/viettalk-accessibility-update?utm_source=test&ref=123456789";

    CodeAndUrlSpeechShortener.Result result = CodeAndUrlSpeechShortener.shortenIfNeeded(url);

    assertTrue(result.truncated);
    assertEquals(R.raw.hyperlink, result.soundResId);
    assertTrue(result.text.length() < url.length());
    String out = result.text.toString();
    assertTrue(out.startsWith("Xem link này: https://example.com/"));
    assertTrue(out.contains("..."));
    assertTrue(out.endsWith("ref=123456789"));
  }

  @Test
  public void longDomainUrl_preservesFullDomainAndTrailingEllipsisAndTail() {
    String url =
        "https://very-long-primary-subdomain.example-vietalk-service.com/"
            + "articles/2026/12/long-path-segment/final-item.html";

    CodeAndUrlSpeechShortener.Result result = CodeAndUrlSpeechShortener.shortenIfNeeded(url);

    assertTrue(result.truncated);
    String out = result.text.toString();
    assertTrue(
        out.startsWith("https://very-long-primary-subdomain.example-vietalk-service.com/..."));
    assertTrue(out.endsWith("/final-item.html"));
  }

  @Test
  public void fencedCodeBlock_shortenedWithFormattingSound() {
    String fenced =
        "Ví dụ mã nguồn:\n```kotlin\n"
            + "fun calculateTotal(items: List<Int>, multiplier: Int): Int {\n"
            + "  var sum = 0\n"
            + "  for (item in items) {\n"
            + "    if (item > 0) { sum += item * multiplier }\n"
            + "  }\n"
            + "  return sum\n"
            + "}\n```";

    CodeAndUrlSpeechShortener.Result result = CodeAndUrlSpeechShortener.shortenIfNeeded(fenced);

    assertTrue(result.truncated);
    assertEquals(R.raw.formatting, result.soundResId);
    assertTrue(result.text.length() < fenced.length());
    assertTrue(result.text.toString().endsWith("..."));
  }

  @Test
  public void braceCodeSnippet_shortenedWithFormattingSound() {
    String code =
        "public static int computeValue(int a, int b) { if (a > b) { return a + b; } "
            + "else { int diff = b - a; return diff * 2; } } "
            + "public void helperMethod() { System.out.println(computeValue(3, 5)); }";

    CodeAndUrlSpeechShortener.Result result = CodeAndUrlSpeechShortener.shortenIfNeeded(code);

    assertTrue(result.truncated);
    assertEquals(R.raw.formatting, result.soundResId);
    assertTrue(result.text.length() < code.length());
    assertTrue(result.text.toString().endsWith("..."));
  }

  @Test
  public void normalLongProse_notShortened() {
    String prose =
        "Hôm nay thời tiết ở Hà Nội khá mát mẻ và dễ chịu, rất thích hợp để đi dạo quanh hồ Hoàn Kiếm "
            + "cùng gia đình và bạn bè vào buổi tối cuối tuần sau một tuần làm việc bận rộn.";

    CodeAndUrlSpeechShortener.Result result = CodeAndUrlSpeechShortener.shortenIfNeeded(prose);

    assertFalse(result.truncated);
    assertEquals(0, result.soundResId);
    assertEquals(prose, result.text.toString());
  }

  @Test
  public void veryLongTechnicalToken_shortenedWithFormattingSound() {
    String token =
        "Token: eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9."
            + "eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IlZpZXRUYWxrIiwiaWF0IjoxNTE2MjM5MDIyfQ."
            + "SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c";

    CodeAndUrlSpeechShortener.Result result = CodeAndUrlSpeechShortener.shortenIfNeeded(token);

    assertTrue(result.truncated);
    assertEquals(R.raw.formatting, result.soundResId);
    assertTrue(result.text.length() < token.length());
  }

  @Test
  public void longToken_doesNotSplitHighSurrogateEmoji() {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < 54; i++) {
      sb.append('a');
    }
    // Index 54 is high surrogate, 55 is low surrogate; preview length is 55 so cutEnd=55 would
    // split the surrogate pair unless avoidHighSurrogateSplit backs off to 54.
    sb.append("\uD83D\uDE00");
    for (int i = 0; i < 60; i++) {
      sb.append('b');
    }

    CodeAndUrlSpeechShortener.Result result = CodeAndUrlSpeechShortener.shortenIfNeeded(sb.toString());

    assertTrue(result.truncated);
    String out = result.text.toString();
    assertTrue(out.endsWith("..."));
    assertFalse(Character.isHighSurrogate(out.charAt(out.length() - 4)));
  }
}
