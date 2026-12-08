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

package com.google.android.accessibility.talkback.speech

import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import com.google.android.accessibility.utils.output.FeedbackItem
import com.google.android.accessibility.utils.output.SpeechController
import com.google.android.accessibility.utils.output.SpeechController.SpeakOptions

/**
 * Reads the most recent text from the clipboard, splitting long text into safe chunks so TTS and
 * the main thread never freeze on huge passages.
 */
object ClipboardReader {
  private const val MAX_CHUNK_CHARS = 400
  private const val MAX_CLIPBOARD_CHARS = 100_000
  private const val BATCH_SIZE = 10
  private const val BATCH_DELAY_MS = 50L

  private val mainHandler = Handler(Looper.getMainLooper())
  private var activeReadId = 0

  @JvmStatic
  fun readLatest(context: Context, pipeline: Pipeline.FeedbackReturner) {
    activeReadId++
    val readId = activeReadId
    mainHandler.removeCallbacksAndMessages(null)

    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    val clip = clipboard?.primaryClip
    val rawText =
      if (clip != null && clip.itemCount > 0) {
        clip.getItemAt(0).coerceToText(context)?.toString()?.trim().orEmpty()
      } else {
        ""
      }

    if (rawText.isEmpty()) {
      pipeline.returnFeedback(
        EVENT_ID_UNTRACKED,
        Feedback.requestedSpeech(context.getString(R.string.clipboard_empty)),
      )
      return
    }

    val safeText =
      if (rawText.length > MAX_CLIPBOARD_CHARS) {
        rawText.substring(0, MAX_CLIPBOARD_CHARS)
      } else {
        rawText
      }

    val chunks = splitIntoChunks(safeText, MAX_CHUNK_CHARS)
    if (chunks.isEmpty()) return

    // Speak first chunk immediately (interrupts current speech), queue the rest in small batches.
    // Use FLAG_NO_HISTORY so 400-char playback chunks never overwrite "copy last spoken phrase".
    val firstOptions =
      SpeakOptions.create()
        .setQueueMode(SpeechController.QUEUE_MODE_INTERRUPT)
        .setFlags(FeedbackItem.FLAG_FORCE_FEEDBACK_ALL or FeedbackItem.FLAG_NO_HISTORY)
    pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.speech(chunks[0], firstOptions))
    if (chunks.size > 1) {
      enqueueBatch(pipeline, chunks, startIndex = 1, readId = readId)
    }
  }

  private fun enqueueBatch(
    pipeline: Pipeline.FeedbackReturner,
    chunks: List<String>,
    startIndex: Int,
    readId: Int,
  ) {
    if (readId != activeReadId || startIndex >= chunks.size) return
    val end = minOf(startIndex + BATCH_SIZE, chunks.size)
    for (i in startIndex until end) {
      val options =
        SpeakOptions.create()
          .setQueueMode(SpeechController.QUEUE_MODE_QUEUE)
          .setFlags(FeedbackItem.FLAG_FORCE_FEEDBACK_ALL or FeedbackItem.FLAG_NO_HISTORY)
      pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.speech(chunks[i], options))
    }
    if (end < chunks.size) {
      mainHandler.postDelayed(
        { enqueueBatch(pipeline, chunks, end, readId) },
        BATCH_DELAY_MS,
      )
    }
  }

  internal fun splitIntoChunks(text: String, maxLen: Int): List<String> {
    if (text.length <= maxLen) return listOf(text)
    val result = ArrayList<String>()
    var start = 0
    while (start < text.length) {
      val limit = minOf(start + maxLen, text.length)
      if (limit == text.length) {
        val tail = text.substring(start).trim()
        if (tail.isNotEmpty()) result.add(tail)
        break
      }
      val breakPos = findBreakPosition(text, start, limit)
      val piece = text.substring(start, breakPos).trim()
      if (piece.isNotEmpty()) result.add(piece)
      start = breakPos
      while (start < text.length && text[start].isWhitespace()) {
        start++
      }
    }
    return result
  }

  private fun findBreakPosition(text: String, start: Int, limit: Int): Int {
    val minBreak = start + (limit - start) / 2
    for (i in limit - 1 downTo minBreak) {
      val ch = text[i]
      if (ch == '\n' || ch == '.' || ch == '!' || ch == '?' || ch == ';') {
        return i + 1
      }
    }
    for (i in limit - 1 downTo minBreak) {
      if (text[i].isWhitespace()) {
        return i + 1
      }
    }
    return limit
  }
}
