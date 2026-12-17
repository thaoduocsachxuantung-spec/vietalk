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

package com.google.android.accessibility.talkback.imagecaption

import android.content.Context
import android.graphics.Bitmap
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter

/**
 * Runs lightweight on-device TFLite icon classification using the downloaded model in
 * [IconModelDownloadManager].
 */
object LightweightIconClassifier {
  private const val MIN_CONFIDENCE = 0.38f
  private val executor = Executors.newSingleThreadExecutor()
  private val lock = Any()

  private var interpreter: Interpreter? = null
  private var loadedLength: Long = -1L
  private var labels: List<String> = emptyList()

  private val viLabels =
    mapOf(
      "add" to "Thêm",
      "plus" to "Thêm",
      "alarm" to "Báo thức",
      "arrow_back" to "Quay lại",
      "back" to "Quay lại",
      "arrow_forward" to "Tiếp theo",
      "bookmark" to "Lưu",
      "calendar" to "Lịch",
      "call" to "Gọi điện",
      "phone" to "Điện thoại",
      "camera" to "Máy ảnh",
      "cart" to "Giỏ hàng",
      "shopping_cart" to "Giỏ hàng",
      "chat" to "Trò chuyện",
      "check" to "Xác nhận",
      "close" to "Đóng",
      "delete" to "Xóa",
      "trash" to "Xóa",
      "download" to "Tải xuống",
      "edit" to "Chỉnh sửa",
      "favorite" to "Yêu thích",
      "heart" to "Yêu thích",
      "filter" to "Bộ lọc",
      "home" to "Trang chủ",
      "info" to "Thông tin",
      "lock" to "Khóa",
      "mail" to "Thư",
      "menu" to "Trình đơn",
      "mic" to "Micrô",
      "more" to "Thêm tùy chọn",
      "more_vert" to "Thêm tùy chọn",
      "notifications" to "Thông báo",
      "bell" to "Thông báo",
      "pause" to "Tạm dừng",
      "person" to "Tài khoản",
      "profile" to "Hồ sơ",
      "play" to "Phát",
      "refresh" to "Làm mới",
      "search" to "Tìm kiếm",
      "send" to "Gửi",
      "settings" to "Cài đặt",
      "share" to "Chia sẻ",
      "star" to "Đánh dấu sao",
      "upload" to "Tải lên",
      "volume" to "Âm lượng",
      "warning" to "Cảnh báo",
    )

  @JvmStatic
  fun classifyAsync(context: Context, bitmap: Bitmap, callback: (String?) -> Unit) {
    val appContext = context.applicationContext
    val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false)
    if (copy == null) {
      callback(null)
      return
    }
    executor.execute {
      val result =
        try {
          classifySync(appContext, copy)
        } catch (e: Throwable) {
          DiagnosticLogger.logWarning(appContext, "lightweight_icon", "error=${e.message}")
          null
        } finally {
          if (!copy.isRecycled) copy.recycle()
        }
      callback(result)
    }
  }

  private fun classifySync(context: Context, bitmap: Bitmap): String? {
    val modelFile = IconModelDownloadManager.getModelFile(context)
    if (!modelFile.exists() || modelFile.length() <= 100_000L) {
      return null
    }

    val activeInterpreter: Interpreter
    val activeLabels: List<String>
    synchronized(lock) {
      if (interpreter == null || loadedLength != modelFile.length()) {
        interpreter?.close()
        interpreter = Interpreter(modelFile, Interpreter.Options().setNumThreads(2))
        loadedLength = modelFile.length()
        labels = extractEmbeddedLabels(modelFile)
      }
      activeInterpreter = interpreter ?: return null
      activeLabels = labels
    }

    val inputTensor = activeInterpreter.getInputTensor(0)
    val shape = inputTensor.shape() // [1, height, width, 3]
    if (shape.size < 4) return null
    val height = shape[1]
    val width = shape[2]
    val isFloat = inputTensor.dataType() == DataType.FLOAT32

    val cropped = cropInnerFocusBorder(bitmap)
    val scaled = Bitmap.createScaledBitmap(cropped, width, height, true)
    val inputBuffer = bitmapToBuffer(scaled, width, height, isFloat)
    if (scaled != cropped && !scaled.isRecycled) {
      scaled.recycle()
    }
    if (cropped != bitmap && !cropped.isRecycled) {
      cropped.recycle()
    }

    val outputTensor = activeInterpreter.getOutputTensor(0)
    val numClasses = outputTensor.shape().lastOrNull() ?: return null
    if (numClasses <= 0) return null

    var bestIdx = -1
    var bestScore = 0f
    if (outputTensor.dataType() == DataType.FLOAT32) {
      val out = Array(1) { FloatArray(numClasses) }
      activeInterpreter.run(inputBuffer, out)
      for (i in 0 until numClasses) {
        if (out[0][i] > bestScore) {
          bestScore = out[0][i]
          bestIdx = i
        }
      }
    } else {
      val out = Array(1) { ByteArray(numClasses) }
      activeInterpreter.run(inputBuffer, out)
      val scale = outputTensor.quantizationParams().scale.takeIf { it > 0f } ?: (1f / 255f)
      val zeroPoint = outputTensor.quantizationParams().zeroPoint
      for (i in 0 until numClasses) {
        val score = ((out[0][i].toInt() and 0xFF) - zeroPoint) * scale
        if (score > bestScore) {
          bestScore = score
          bestIdx = i
        }
      }
    }

    if (bestIdx < 0 || bestScore < MIN_CONFIDENCE) {
      DiagnosticLogger.logEvent(
        context,
        "lightweight_icon",
        "low_conf idx=$bestIdx score=$bestScore",
      )
      return null
    }

    val rawLabel = activeLabels.getOrNull(bestIdx)?.trim().orEmpty()
    if (rawLabel.isEmpty()) return null
    val mapped = mapToVietnamese(rawLabel)
    DiagnosticLogger.logEvent(
      context,
      "lightweight_icon",
      "matched raw=$rawLabel score=$bestScore",
    )
    return mapped
  }

  private fun cropInnerFocusBorder(bitmap: Bitmap): Bitmap {
    // Trim 10% on each edge to remove TalkBack focus frame and outer padding around the icon.
    val w = bitmap.width
    val h = bitmap.height
    if (w < 24 || h < 24) return bitmap
    val dx = (w * 0.10f).toInt()
    val dy = (h * 0.10f).toInt()
    val nw = w - 2 * dx
    val nh = h - 2 * dy
    if (nw <= 8 || nh <= 8) return bitmap
    return Bitmap.createBitmap(bitmap, dx, dy, nw, nh)
  }

  private fun bitmapToBuffer(
    bitmap: Bitmap,
    width: Int,
    height: Int,
    isFloat: Boolean,
  ): ByteBuffer {
    val bytesPerChannel = if (isFloat) 4 else 1
    val buffer = ByteBuffer.allocateDirect(width * height * 3 * bytesPerChannel)
    buffer.order(ByteOrder.nativeOrder())
    val pixels = IntArray(width * height)
    bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
    for (pixel in pixels) {
      val r = (pixel shr 16) and 0xFF
      val g = (pixel shr 8) and 0xFF
      val b = pixel and 0xFF
      if (isFloat) {
        buffer.putFloat(r / 255f)
        buffer.putFloat(g / 255f)
        buffer.putFloat(b / 255f)
      } else {
        buffer.put(r.toByte())
        buffer.put(g.toByte())
        buffer.put(b.toByte())
      }
    }
    buffer.rewind()
    return buffer
  }

  private fun extractEmbeddedLabels(modelFile: File): List<String> {
    // TFLite Model Maker appends a ZIP archive containing labels.txt at the end of the .tflite file.
    return runCatching {
        modelFile.inputStream().use { fis ->
          ZipInputStream(fis).use { zis ->
            while (true) {
              val entry = zis.nextEntry ?: break
              if (entry.name.endsWith("labels.txt", ignoreCase = true)) {
                return@runCatching zis
                  .bufferedReader()
                  .readLines()
                  .map { it.trim() }
                  .filter { it.isNotEmpty() }
              }
            }
          }
        }
        emptyList<String>()
      }
      .getOrDefault(emptyList())
  }

  private fun mapToVietnamese(raw: String): String {
    val key = raw.lowercase(Locale.ROOT).replace('-', '_').replace(' ', '_')
    return viLabels[key] ?: raw.replace(Regex("[_@\\-]+"), " ").replace(Regex("\\s+"), " ").trim()
  }
}
