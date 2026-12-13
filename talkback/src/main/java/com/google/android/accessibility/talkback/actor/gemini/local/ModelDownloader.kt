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

package com.google.android.accessibility.talkback.actor.gemini.local

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Downloads a model file, resuming a partial download and checking the result. */
class ModelDownloader(
  private val connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }
) {
  sealed interface Result {
    data object Done : Result

    data object Cancelled : Result

    data class Failed(val failure: ModelFiles.Failure) : Result
  }

  /**
   * Downloads [url] to [target]. [onProgress] gets the bytes on disk so far, including a resumed
   * part. Returns [Result.Cancelled] when [isCancelled] turns true, and keeps the partial file so a
   * later call resumes it.
   */
  fun download(
    url: String,
    target: File,
    expectedSize: Long,
    expectedSha256: String,
    onProgress: (Long) -> Unit,
    isCancelled: () -> Boolean,
  ): Result {
    if (expectedSize <= 0L) return Result.Failed(ModelFiles.Failure.SIZE_MISMATCH)
    target.parentFile?.mkdirs()
    val part = ModelFiles.partFile(target)
    var have = if (part.isFile) part.length() else 0L
    if (have > expectedSize) {
      part.delete()
      have = 0L
    }
    if (have < expectedSize) {
      // Opening a connection can fail before a connection object exists (including provider or
      // platform SecurityException). Convert that into a download result so the manager can leave
      // Downloading state and stop its foreground notification cleanly.
      val connection =
        try {
          connect(URL(url))
        } catch (_: Exception) {
          return Result.Failed(ModelFiles.Failure.NETWORK)
        }
      try {
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        if (have > 0) connection.setRequestProperty("Range", "bytes=$have-")
        val responseCode = connection.responseCode
        val append =
          when (responseCode) {
            HttpURLConnection.HTTP_PARTIAL -> {
              if (!hasValidContentRange(connection.getHeaderField("Content-Range"), have, expectedSize)) {
                // A bad range cannot safely be appended. Start clean on the next user retry.
                part.delete()
                return Result.Failed(ModelFiles.Failure.HTTP)
              }
              true
            }
            HttpURLConnection.HTTP_OK -> false
            else -> return Result.Failed(ModelFiles.Failure.HTTP)
          }
        if (!append) have = 0L
        val expectedResponseBytes = expectedSize - have
        val responseLength = connection.contentLengthLong
        if (responseLength >= 0L && responseLength != expectedResponseBytes) {
          if (append) part.delete()
          return Result.Failed(ModelFiles.Failure.SIZE_MISMATCH)
        }
        try {
          if (!copy(connection, part, append, have, expectedSize, onProgress, isCancelled)) {
            return Result.Cancelled
          }
        } catch (_: SizeLimitExceededException) {
          // Never keep bytes beyond the registered model size or let them be resumed later.
          part.delete()
          return Result.Failed(ModelFiles.Failure.SIZE_MISMATCH)
        }
      } catch (_: Exception) {
        return Result.Failed(ModelFiles.Failure.NETWORK)
      } finally {
        connection.disconnect()
      }
    }
    val failure =
      try {
        ModelFiles.verifyAndInstall(part, target, expectedSize, expectedSha256)
      } catch (_: Exception) {
        // Storage providers can fail during hashing or installation after the network transfer.
        part.delete()
        ModelFiles.Failure.STORAGE
      }
    return if (failure == null) Result.Done else Result.Failed(failure)
  }

  /**
   * HTTP 206 is only safe to append when the server confirms the exact requested offset and
   * expected complete object size. A syntactically valid but shifted range would corrupt the file.
   */
  private fun hasValidContentRange(header: String?, requestedStart: Long, expectedSize: Long): Boolean {
    val match = CONTENT_RANGE_REGEX.matchEntire(header?.trim() ?: "") ?: return false
    val start = match.groupValues[1].toLongOrNull() ?: return false
    val end = match.groupValues[2].toLongOrNull() ?: return false
    val total = match.groupValues[3].toLongOrNull() ?: return false
    return start == requestedStart && end == expectedSize - 1L && total == expectedSize
  }

  /** Returns false when cancelled. Rejects a response before writing bytes beyond [expectedSize]. */
  private fun copy(
    connection: HttpURLConnection,
    part: File,
    append: Boolean,
    startAt: Long,
    expectedSize: Long,
    onProgress: (Long) -> Unit,
    isCancelled: () -> Boolean,
  ): Boolean {
    var total = startAt
    connection.inputStream.use { input ->
      FileOutputStream(part, append).use { output ->
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
          if (isCancelled()) return false
          val read = input.read(buffer)
          if (read < 0) break
          if (read.toLong() > expectedSize - total) throw SizeLimitExceededException()
          output.write(buffer, 0, read)
          total += read
          onProgress(total)
        }
      }
    }
    return true
  }

  private class SizeLimitExceededException : IOException()

  private companion object {
    const val TIMEOUT_MS = 30_000
    const val BUFFER_SIZE = 64 * 1024
    val CONTENT_RANGE_REGEX = Regex("bytes (\\d+)-(\\d+)/(\\d+)", RegexOption.IGNORE_CASE)
  }
}
