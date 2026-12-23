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

package com.google.android.accessibility.talkback.contextmenu

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.Spanned
import android.text.style.URLSpan
import android.util.Patterns
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import java.util.LinkedHashSet
import java.util.regex.Pattern

/**
 * Extracts web URLs and phone numbers from focused node text / URLSpans using lightweight
 * regex/pattern matching (no AI, ~0ms) and provides copy/open/dial helpers.
 */
object TextLinkMenuHelper {

  private val PHONE_PATTERN =
    Pattern.compile("(?<![\\d+])(?:\\(?\\+?84\\)?|0)(?:[\\s.\\-]*\\d){9,10}(?!\\d)")
  private val VN_PHONE_REGEX = Regex("^0[235789]\\d{8}$")

  @JvmStatic
  fun extractLinks(node: AccessibilityNodeInfoCompat?): List<String> {
    if (node == null) return emptyList()
    val found = LinkedHashSet<String>()

    val candidates = listOfNotNull(
      AccessibilityNodeInfoUtils.getNodeText(node),
      node.text,
      node.contentDescription,
    )

    for (cs in candidates) {
      if (cs is Spanned) {
        val spans = cs.getSpans(0, cs.length, URLSpan::class.java)
        for (span in spans) {
          val url = span.url ?: continue
          if (!url.startsWith("tel:", ignoreCase = true)) {
            normalizeUrl(url)?.let { found.add(it) }
          }
        }
      }
      val raw = cs.toString()
      val matcher = Patterns.WEB_URL.matcher(raw)
      while (matcher.find()) {
        val match = matcher.group()
        if (!match.isNullOrBlank()) {
          normalizeUrl(match)?.let { found.add(it) }
        }
      }
    }

    return found.toList()
  }

  @JvmStatic
  fun extractPhoneNumbers(node: AccessibilityNodeInfoCompat?): List<String> {
    if (node == null) return emptyList()
    val found = LinkedHashSet<String>()

    val candidates = listOfNotNull(
      AccessibilityNodeInfoUtils.getNodeText(node),
      node.text,
      node.contentDescription,
    )

    for (cs in candidates) {
      if (cs is Spanned) {
        val spans = cs.getSpans(0, cs.length, URLSpan::class.java)
        for (span in spans) {
          val url = span.url ?: continue
          if (url.startsWith("tel:", ignoreCase = true)) {
            normalizePhone(url.substring(4))?.let { found.add(it) }
          }
        }
      }
      val raw = cs.toString()
      val matcher = PHONE_PATTERN.matcher(raw)
      while (matcher.find()) {
        val match = matcher.group()?.trim().orEmpty()
        // Filter out timestamps, dates, or overly short/long numbers
        if (!match.contains(':')) {
          normalizePhone(match)?.let { found.add(it) }
        }
      }
    }

    return found.toList()
  }

  private fun normalizePhone(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    val cleaned = raw.trim().replace(Regex("[\\s.\\-()]"), "")
    val normalized =
      when {
        cleaned.startsWith("+84") -> {
          val rest = cleaned.substring(3)
          if (rest.startsWith("0") && rest.length == 10) rest else "0$rest"
        }
        cleaned.startsWith("84") && cleaned.length == 11 -> "0" + cleaned.substring(2)
        else -> cleaned
      }
    return if (normalized.length == 10 && VN_PHONE_REGEX.matches(normalized)) normalized else null
  }

  private fun normalizeUrl(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    val trimmed = raw.trim().trimEnd('.', ',', ';', ')', ']', '!', '?')
    if (trimmed.length < 4 || !trimmed.contains('.')) return null
    if (trimmed.contains("@") && !trimmed.startsWith("http")) return null
    return if (trimmed.startsWith("http://", ignoreCase = true) ||
      trimmed.startsWith("https://", ignoreCase = true)
    ) {
      trimmed
    } else {
      "https://$trimmed"
    }
  }

  @JvmStatic
  fun copyLink(context: Context, pipeline: Pipeline.FeedbackReturner, url: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText("VieTalk Link", url))
    pipeline.returnFeedback(
      EVENT_ID_UNTRACKED,
      Feedback.requestedSpeech(context.getString(R.string.link_copied_announcement)),
    )
  }

  @JvmStatic
  fun openLink(context: Context, pipeline: Pipeline.FeedbackReturner, url: String) {
    runCatching {
      val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      context.startActivity(intent)
    }.onFailure {
      pipeline.returnFeedback(
        EVENT_ID_UNTRACKED,
        Feedback.requestedSpeech(context.getString(R.string.link_open_failed)),
      )
    }
  }

  @JvmStatic
  fun copyPhone(context: Context, pipeline: Pipeline.FeedbackReturner, phone: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText("VieTalk Phone", phone))
    pipeline.returnFeedback(
      EVENT_ID_UNTRACKED,
      Feedback.requestedSpeech(context.getString(R.string.phone_copied_announcement)),
    )
  }

  @JvmStatic
  fun dialPhone(context: Context, pipeline: Pipeline.FeedbackReturner, phone: String) {
    val dialable = phone.filter { it.isDigit() || it == '+' }
    runCatching {
      val intent =
        Intent(Intent.ACTION_DIAL, Uri.parse("tel:$dialable"))
          .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      context.startActivity(intent)
    }.onFailure {
      pipeline.returnFeedback(
        EVENT_ID_UNTRACKED,
        Feedback.requestedSpeech(context.getString(R.string.phone_dial_failed)),
      )
    }
  }
}
