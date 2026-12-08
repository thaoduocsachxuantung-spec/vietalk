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

package com.google.android.accessibility.talkback.virtualscreen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import com.google.android.accessibility.utils.SharedPreferencesUtils
import org.json.JSONObject

/**
 * Caches AI-recognized icon labels keyed by (packageName + 64-bit perceptual average hash) so
 * icons with the same shape are recognized instantly in <1ms with 0 AI tokens even if they move.
 */
object IconLabelCache {
  private const val PREF_KEY = "pref_virtual_screen_icon_cache"
  private const val MAX_ENTRIES = 1000
  /** Allow up to 6 differing bits out of 64 (~90% visual similarity) for minor theme/shift changes. */
  private const val MAX_HAMMING_DISTANCE = 6

  @JvmStatic
  fun computeAverageHash(bitmap: Bitmap): String {
    val scaled = Bitmap.createScaledBitmap(bitmap, 8, 8, true)
    val lum = IntArray(64)
    var sum = 0L
    for (y in 0 until 8) {
      for (x in 0 until 8) {
        val px = scaled.getPixel(x, y)
        val gray = (Color.red(px) * 30 + Color.green(px) * 59 + Color.blue(px) * 11) / 100
        lum[y * 8 + x] = gray
        sum += gray
      }
    }
    if (scaled != bitmap) {
      scaled.recycle()
    }
    val avg = sum / 64L
    var hash = 0L
    for (i in 0 until 64) {
      if (lum[i] >= avg) {
        hash = hash or (1L shl i)
      }
    }
    return java.lang.Long.toHexString(hash)
  }

  @JvmStatic
  fun lookup(context: Context, packageName: String, iconBitmap: Bitmap): String? {
    if (packageName.isEmpty()) return null
    val targetHex = computeAverageHash(iconBitmap)
    val prefix = "$packageName:"
    val json = loadJson(context)

    // Exact match first
    val exact = json.optString(prefix + targetHex, "")
    if (exact.isNotEmpty()) return exact

    // Fuzzy match by Hamming distance (<= 6 bits out of 64)
    val targetBits = java.lang.Long.parseUnsignedLong(targetHex, 16)
    var bestDistance = MAX_HAMMING_DISTANCE + 1
    var bestLabel: String? = null
    val keys = json.keys()
    while (keys.hasNext()) {
      val k = keys.next()
      if (!k.startsWith(prefix)) continue
      val storedHex = k.substring(prefix.length)
      val storedBits = runCatching { java.lang.Long.parseUnsignedLong(storedHex, 16) }.getOrNull() ?: continue
      val dist = java.lang.Long.bitCount(targetBits xor storedBits)
      if (dist < bestDistance) {
        bestDistance = dist
        bestLabel = json.optString(k, "").ifEmpty { null }
      }
    }
    return bestLabel
  }

  @JvmStatic
  fun put(context: Context, packageName: String, iconBitmap: Bitmap, label: String) {
    if (packageName.isEmpty() || label.isBlank()) return
    val hash = computeAverageHash(iconBitmap)
    val key = "$packageName:$hash"
    val json = loadJson(context)
    json.put(key, label.trim())
    while (json.length() > MAX_ENTRIES) {
      val firstKey = json.keys().next()
      json.remove(firstKey)
    }
    SharedPreferencesUtils.getSharedPreferences(context)
      .edit()
      .putString(PREF_KEY, json.toString())
      .apply()
  }

  private fun loadJson(context: Context): JSONObject {
    val raw = SharedPreferencesUtils.getSharedPreferences(context).getString(PREF_KEY, null)
    return if (raw.isNullOrEmpty()) {
      JSONObject()
    } else {
      runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }
  }
}
