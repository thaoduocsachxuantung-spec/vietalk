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
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.talkback.actor.gemini.IconAiLabeler
import com.google.android.accessibility.utils.SharedPreferencesUtils
import java.security.MessageDigest
import org.json.JSONObject

/**
 * Stores short, verified labels scoped to app package, accessibility-node metadata, and a
 * 64-bit perceptual image hash. A hit reuses a label instead of repeating icon inference.
 */
object IconLabelCache {
  private const val PREF_KEY = "pref_virtual_screen_icon_cache"
  private const val PREF_ATTEMPTS_KEY = "pref_virtual_screen_icon_recognition_attempts"
  /** Keep the store bounded to avoid unbounded SharedPreferences growth (all apps together). */
  const val MAX_ENTRIES = 5000
  /** Automatic labels kept for one app; the oldest are dropped first. */
  const val MAX_ENTRIES_PER_APP = 500
  /** Same limit as labels accepted from recognition, so a saved label is never rejected. */
  const val MAX_LABEL_LENGTH = IconAiLabeler.MAX_LABEL_CHARS

  const val SOURCE_AUTO = "auto"
  const val SOURCE_USER = "user"

  /** Keys of labels the user deleted; recognition must not create them again. */
  private const val PREF_DELETED_KEY = "icon_label_deleted_v1"
  private const val MAX_DELETED = 2000

  /** The parsed store, kept in memory so a lookup does not parse all entries again. */
  @Volatile private var memoryJson: JSONObject? = null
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

  data class LookupResult(
    val label: String,
    /** True when the current crop differs from a near-match cached fingerprint. */
    val needsRefresh: Boolean,
    /**
     * True when the crop is unchanged but the label was last validated more than the refresh
     * interval ago. The label is still correct to read; the caller may re-recognize in the
     * background and replace it only if that succeeds.
     */
    val expired: Boolean = false,
    /** [SOURCE_AUTO] or [SOURCE_USER]; a label the user wrote is never refreshed by AI. */
    val source: String = SOURCE_AUTO,
  )

  /**
   * Builds a stable signature from properties that can change a control's meaning or state.
   * Bounds position is intentionally excluded: scrolling or moving a control must not trigger
   * another AI request when its role, state, size, and pixels remain the same.
   */
  @JvmStatic
  fun computeNodeSignature(
    node: AccessibilityNodeInfoCompat,
    screenWidth: Int,
    screenHeight: Int,
  ): String {
    val bounds = android.graphics.Rect()
    node.getBoundsInScreen(bounds)
    val widthRatio = if (screenWidth > 0) bounds.width().toFloat() / screenWidth else 0f
    val heightRatio = if (screenHeight > 0) bounds.height().toFloat() / screenHeight else 0f
    val metadata =
      listOf(
        node.viewIdResourceName.orEmpty(),
        node.className?.toString().orEmpty(),
        node.text?.toString().orEmpty(),
        node.contentDescription?.toString().orEmpty(),
        node.isEnabled,
        node.isClickable,
        node.isLongClickable,
        node.isCheckable,
        node.isChecked,
        node.isSelected,
        node.isScrollable,
        node.isEditable,
        node.isFocusable,
        String.format(java.util.Locale.ROOT, "%.4f", widthRatio),
        String.format(java.util.Locale.ROOT, "%.4f", heightRatio),
      ).joinToString("|")
    val digest = MessageDigest.getInstance("SHA-256").digest(metadata.toByteArray(Charsets.UTF_8))
    return digest.take(8).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
  }

  @JvmStatic
  fun lookup(context: Context, packageName: String, iconBitmap: Bitmap): String? =
    lookupEntry(context, packageName, iconBitmap, checkRefresh = false)?.label

  /**
   * Looks up an exact or near-identical crop. An expired entry is revalidated only when its
   * fingerprint has changed; an unchanged crop simply refreshes its validation timestamp.
   */
  @JvmStatic
  @Synchronized
  fun lookupEntry(
    context: Context,
    packageName: String,
    iconBitmap: Bitmap,
    checkRefresh: Boolean = true,
    nodeSignature: String = "",
  ): LookupResult? {
    if (packageName.isEmpty()) return null
    val targetHex = computeAverageHash(iconBitmap)
    val prefix = if (nodeSignature.isEmpty()) "$packageName:" else "$packageName:$nodeSignature:"
    val json = loadJson(context)
    val now = System.currentTimeMillis()
    var migratedLegacyEntry = false

    fun readEntry(key: String): StoredEntry? {
      val raw = json.opt(key)
      return when (raw) {
        is JSONObject -> {
          val label = raw.optString("label", "")
          val validatedAt = raw.optLong("validatedAt", now)
          val lastAttemptHash = raw.optString("lastAttemptHash", "").ifEmpty { null }
          val source = raw.optString("source", SOURCE_AUTO)
          if (!isValidLabel(label)) null else StoredEntry(label, validatedAt, lastAttemptHash, source)
        }
        is String -> {
          if (!isValidLabel(raw)) {
            null
          } else {
            // Older cache entries had no timestamp. Give them a fresh validation window on upgrade.
            json.put(key, entryJson(raw, now))
            migratedLegacyEntry = true
            StoredEntry(raw, now, null)
          }
        }
        else -> null
      }
    }

    val exactKey = prefix + targetHex
    var matchedKey: String? = null
    var matchedEntry = readEntry(exactKey)
    if (matchedEntry != null) {
      matchedKey = exactKey
    } else {
      val targetBits = java.lang.Long.parseUnsignedLong(targetHex, 16)
      var bestDistance = MAX_HAMMING_DISTANCE + 1
      val keys = json.keys()
      while (keys.hasNext()) {
        val key = keys.next()
        if (!key.startsWith(prefix) || key == exactKey) continue
        val storedHex = key.substring(prefix.length)
        val storedBits =
          runCatching { java.lang.Long.parseUnsignedLong(storedHex, 16) }.getOrNull() ?: continue
        val distance = java.lang.Long.bitCount(targetBits xor storedBits)
        if (distance < bestDistance && distance <= MAX_HAMMING_DISTANCE) {
          val entry = readEntry(key) ?: continue
          bestDistance = distance
          matchedKey = key
          matchedEntry = entry
        }
      }
    }

    if (migratedLegacyEntry) {
      saveJson(context, json)
    }
    val entry = matchedEntry ?: return null
    val key = matchedKey ?: return null
    val autoRefresh =
      checkRefresh && VirtualScreenSettings.isAutoRefreshRecognitionEnabled(context)
    val expired =
      autoRefresh &&
        now - entry.validatedAt >= VirtualScreenSettings.getAutoRefreshIntervalMs(context)
    val fingerprintChanged = key != exactKey

    // A near-match label is stale whenever the current pixels differ, even if a previous
    // recognition attempt for this fingerprint failed. The caller must never speak that label.
    val needsRefresh = fingerprintChanged

    if (checkRefresh && fingerprintChanged && entry.lastAttemptHash != targetHex) {
      // Preserve near-match cooldown metadata; the separate attempt registry also covers
      // complete cache misses caused by changed node metadata.
      json.put(key, entryJson(entry.label, now, targetHex, entry.source))
      saveJson(context, json)
    } else if (expired && !fingerprintChanged) {
      // An unchanged image needs no new AI request; renew its validation timestamp.
      json.put(key, entryJson(entry.label, now, entry.lastAttemptHash, entry.source))
      saveJson(context, json)
    }
    return LookupResult(
      entry.label,
      needsRefresh,
      expired = expired && !fingerprintChanged,
      source = entry.source,
    )
  }

  /**
   * Reserves one AI attempt for this exact app + node metadata + image fingerprint.
   * Failed attempts are suppressed until the configured refresh interval elapses. When
   * periodic refresh is disabled, the same unchanged identity is attempted only once.
   */
  @JvmStatic
  @Synchronized
  fun shouldAttemptRecognition(
    context: Context,
    packageName: String,
    iconBitmap: Bitmap,
    nodeSignature: String,
  ): Boolean {
    if (packageName.isEmpty() || nodeSignature.isEmpty()) return false
    val imageHash = computeAverageHash(iconBitmap)
    val identity = "${packageName}|${nodeSignature}|${imageHash}"
    val attemptKey =
      MessageDigest.getInstance("SHA-256")
        .digest(identity.toByteArray(Charsets.UTF_8))
        .take(16)
        .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val raw = prefs.getString(PREF_ATTEMPTS_KEY, null)
    val attempts =
      if (raw.isNullOrEmpty()) JSONObject()
      else runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    val now = System.currentTimeMillis()
    if (attempts.has(attemptKey)) {
      if (!VirtualScreenSettings.isAutoRefreshRecognitionEnabled(context)) return false
      val interval = VirtualScreenSettings.getAutoRefreshIntervalMs(context)
      if (interval <= 0L || now - attempts.optLong(attemptKey, now) < interval) return false
    }
    attempts.put(attemptKey, now)
    while (attempts.length() > MAX_ENTRIES) {
      val keys = attempts.keys()
      var oldestKey: String? = null
      var oldestTime = Long.MAX_VALUE
      while (keys.hasNext()) {
        val candidate = keys.next()
        val timestamp = attempts.optLong(candidate, Long.MAX_VALUE)
        if (timestamp < oldestTime) {
          oldestTime = timestamp
          oldestKey = candidate
        }
      }
      if (oldestKey == null) break
      attempts.remove(oldestKey)
    }
    prefs.edit().putString(PREF_ATTEMPTS_KEY, attempts.toString()).apply()
    return true
  }

  private data class StoredEntry(
    val label: String,
    val validatedAt: Long,
    val lastAttemptHash: String?,
    /** [SOURCE_AUTO] for a recognized label, [SOURCE_USER] when the user edited it. */
    val source: String = SOURCE_AUTO,
  )

  private fun entryJson(
    label: String,
    validatedAt: Long,
    lastAttemptHash: String? = null,
    source: String = SOURCE_AUTO,
  ): JSONObject =
    JSONObject()
      .put("label", label)
      .put("validatedAt", validatedAt)
      .put("lastAttemptHash", lastAttemptHash.orEmpty())
      .put("source", source)

  @JvmStatic
  @Synchronized
  fun put(
    context: Context,
    packageName: String,
    iconBitmap: Bitmap,
    label: String,
    nodeSignature: String = "",
  ) {
    putWithHash(context, packageName, computeAverageHash(iconBitmap), label, nodeSignature)
  }

  /**
   * Saves a label for an image whose hash was computed earlier (the bitmap may be recycled by
   * now). Replaces any label already saved for the same app and image.
   */
  @JvmStatic
  @Synchronized
  fun putWithHash(
    context: Context,
    packageName: String,
    imageHash: String,
    label: String,
    nodeSignature: String = "",
  ) {
    val normalized = normalizeLabel(label) ?: return
    if (packageName.isEmpty() || imageHash.isEmpty()) return
    val keyPrefix = if (nodeSignature.isEmpty()) "$packageName:" else "$packageName:$nodeSignature:"
    val key = keyPrefix + imageHash
    if (isDeleted(context, key)) return
    val json = loadJson(context)
    if ((json.opt(key) as? JSONObject)?.optString("source", SOURCE_AUTO) == SOURCE_USER) {
      // A label the user wrote is never replaced by a recognized one.
      return
    }
    json.remove(key)
    json.put(key, entryJson(normalized, System.currentTimeMillis()))
    trimPackage(json, packageName)
    if (nodeSignature.isNotEmpty()) {
      val identity = "${packageName}|${nodeSignature}|${imageHash}"
      val attemptKey =
        MessageDigest.getInstance("SHA-256")
          .digest(identity.toByteArray(Charsets.UTF_8))
          .take(16)
          .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
      val prefs = SharedPreferencesUtils.getSharedPreferences(context)
      val attempts =
        prefs.getString(PREF_ATTEMPTS_KEY, null)
          ?.takeIf { it.isNotEmpty() }
          ?.let { runCatching { JSONObject(it) }.getOrNull() }
          ?: JSONObject()
      attempts.remove(attemptKey)
      prefs.edit().putString(PREF_ATTEMPTS_KEY, attempts.toString()).apply()
    }
    while (json.length() > MAX_ENTRIES) {
      val keys = json.keys()
      if (!keys.hasNext()) break
      json.remove(keys.next())
    }
    memoryJson = json
    SharedPreferencesUtils.getSharedPreferences(context)
      .edit()
      .putString(PREF_KEY, json.toString())
      .apply()
  }

  /** Drops the oldest entries of one app beyond [MAX_ENTRIES_PER_APP]. */
  private fun trimPackage(json: JSONObject, packageName: String) {
    val prefix = "$packageName:"
    val mine = ArrayList<String>()
    val keys = json.keys()
    while (keys.hasNext()) {
      val key = keys.next()
      if (key.startsWith(prefix)) mine.add(key)
    }
    var excess = mine.size - MAX_ENTRIES_PER_APP
    var index = 0
    while (excess > 0 && index < mine.size) {
      json.remove(mine[index])
      index++
      excess--
    }
  }

  /** Forgets the in-memory copy so the next call reads saved data again (used by tests). */
  @JvmStatic
  @Synchronized
  fun clearMemoryCache() {
    memoryJson = null
  }

  /** One saved label as shown in the label manager. */
  data class ListedEntry(
    val key: String,
    val packageName: String,
    val label: String,
    val source: String,
    val validatedAt: Long,
  )

  /** All saved labels, newest first. */
  @JvmStatic
  @Synchronized
  fun listEntries(context: Context): List<ListedEntry> {
    val json = loadJson(context)
    val result = ArrayList<ListedEntry>()
    val keys = json.keys()
    while (keys.hasNext()) {
      val key = keys.next()
      val raw = json.opt(key)
      val label: String
      val source: String
      val validatedAt: Long
      if (raw is JSONObject) {
        label = raw.optString("label", "")
        source = raw.optString("source", SOURCE_AUTO)
        validatedAt = raw.optLong("validatedAt", 0L)
      } else if (raw is String) {
        label = raw
        source = SOURCE_AUTO
        validatedAt = 0L
      } else {
        continue
      }
      if (!isValidLabel(label)) continue
      result.add(ListedEntry(key, key.substringBefore(':'), label, source, validatedAt))
    }
    result.sortByDescending { it.validatedAt }
    return result
  }

  /** Replaces a label with text the user wrote. It is kept and never overwritten by recognition. */
  @JvmStatic
  @Synchronized
  fun updateLabel(context: Context, key: String, newLabel: String): Boolean {
    val normalized = normalizeLabel(newLabel) ?: return false
    val json = loadJson(context)
    if (!json.has(key)) return false
    json.put(key, entryJson(normalized, System.currentTimeMillis(), null, SOURCE_USER))
    saveJson(context, json)
    return true
  }

  /** Deletes a label and remembers it, so recognition does not create it again. */
  @JvmStatic
  @Synchronized
  fun deleteEntry(context: Context, key: String) {
    val json = loadJson(context)
    if (json.has(key)) {
      json.remove(key)
      saveJson(context, json)
    }
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val deleted = loadDeleted(context)
    deleted.remove(key)
    deleted.put(key, System.currentTimeMillis())
    while (deleted.length() > MAX_DELETED) {
      val first = deleted.keys()
      if (!first.hasNext()) break
      deleted.remove(first.next())
    }
    prefs.edit().putString(PREF_DELETED_KEY, deleted.toString()).apply()
  }

  private fun loadDeleted(context: Context): JSONObject {
    val raw = SharedPreferencesUtils.getSharedPreferences(context).getString(PREF_DELETED_KEY, null)
    return if (raw.isNullOrEmpty()) JSONObject()
    else runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
  }

  private fun isDeleted(context: Context, key: String): Boolean = loadDeleted(context).has(key)

  @JvmStatic
  fun normalizeLabel(label: String): String? {
    val normalized = label.trim().replace(Regex("\\s+"), " ")
    if (normalized.length !in 2..MAX_LABEL_LENGTH) return null
    if (!normalized.any { it.isLetterOrDigit() }) return null
    return normalized
  }

  private fun isValidLabel(label: String): Boolean = normalizeLabel(label) != null

  private fun saveJson(context: Context, json: JSONObject) {
    memoryJson = json
    SharedPreferencesUtils.getSharedPreferences(context)
      .edit()
      .putString(PREF_KEY, json.toString())
      .apply()
  }

  private fun loadJson(context: Context): JSONObject {
    memoryJson?.let { return it }
    val raw = SharedPreferencesUtils.getSharedPreferences(context).getString(PREF_KEY, null)
    val parsed =
      if (raw.isNullOrEmpty()) JSONObject()
      else runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    memoryJson = parsed
    return parsed
  }
}
