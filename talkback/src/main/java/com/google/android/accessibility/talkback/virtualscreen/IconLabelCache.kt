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
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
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
 * Stores short, verified labels for icons, scoped to the app package and a 64-bit perceptual hash.
 * A hit reuses a previously stored label instead of repeating icon-label inference for that icon.
 */
object IconLabelCache {
  private const val PREF_KEY = "pref_virtual_screen_icon_cache"
  /** Keep the cache bounded to avoid unbounded SharedPreferences growth. */
  const val MAX_ENTRIES = 500
  /** Only compact labels are cached; longer OCR passages remain ordinary OCR output. */
  const val MAX_LABEL_LENGTH = 20
  /** Allow small rendering differences while avoiding overly broad icon matches. */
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
    if (scaled !== bitmap) scaled.recycle()
    val avg = sum / 64L
    var hash = 0L
    for (i in 0 until 64) {
      if (lum[i] >= avg) hash = hash or (1L shl i)
    }
    return java.lang.Long.toHexString(hash)
  }

  @JvmStatic
  fun lookup(context: Context, packageName: String, iconBitmap: Bitmap): String? {
    if (packageName.isEmpty()) return null
    val targetHex = computeAverageHash(iconBitmap)
    val prefix = "$packageName:"
    val json = loadJson(context)

    val exact = json.optString(prefix + targetHex, "")
    if (isValidLabel(exact)) return exact

    val targetBits = java.lang.Long.parseUnsignedLong(targetHex, 16)
    var bestDistance = MAX_HAMMING_DISTANCE + 1
    var bestLabel: String? = null
    val keys = json.keys()
    while (keys.hasNext()) {
      val key = keys.next()
      if (!key.startsWith(prefix)) continue
      val storedHex = key.substring(prefix.length)
      val storedBits = runCatching { java.lang.Long.parseUnsignedLong(storedHex, 16) }.getOrNull() ?: continue
      val distance = java.lang.Long.bitCount(targetBits xor storedBits)
      if (distance < bestDistance) {
        val label = json.optString(key, "")
        if (isValidLabel(label)) {
          bestDistance = distance
          bestLabel = label
        }
      }
    }
    return bestLabel
  }

  @JvmStatic
  fun put(context: Context, packageName: String, iconBitmap: Bitmap, label: String) {
    val normalized = normalizeLabel(label) ?: return
    if (packageName.isEmpty()) return
    val key = "$packageName:${computeAverageHash(iconBitmap)}"
    val json = loadJson(context)
    json.put(key, normalized)
    while (json.length() > MAX_ENTRIES) {
      val keys = json.keys()
      if (!keys.hasNext()) break
      json.remove(keys.next())
    }
    SharedPreferencesUtils.getSharedPreferences(context)
      .edit()
      .putString(PREF_KEY, json.toString())
      .apply()
  }

  @JvmStatic
  fun normalizeLabel(label: String): String? {
    val normalized = label.trim().replace(Regex("\\s+"), " ")
    if (normalized.length !in 2..MAX_LABEL_LENGTH) return null
    if (!normalized.any { it.isLetterOrDigit() }) return null
    return normalized
  }

  private fun isValidLabel(label: String): Boolean = normalizeLabel(label) != null

  private fun loadJson(context: Context): JSONObject {
    val raw = SharedPreferencesUtils.getSharedPreferences(context).getString(PREF_KEY, null)
    return if (raw.isNullOrEmpty()) JSONObject() else runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
  }
}
