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
import androidx.core.content.pm.PackageInfoCompat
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
          val appVersion = raw.optLong("appVersion", 0L)
          val promoted = raw.optBoolean("promoted", false)
          if (!isValidLabel(label)) null
          else StoredEntry(label, validatedAt, lastAttemptHash, source, appVersion, promoted)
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
    val currentVersion = appVersionOf(context, packageName)
    // The app was updated since the label was saved: its buttons may do something else now.
    val versionChanged =
      checkRefresh &&
        entry.appVersion != 0L &&
        currentVersion != 0L &&
        entry.appVersion != currentVersion
    val expired =
      versionChanged ||
        (autoRefresh &&
          now - entry.validatedAt >= VirtualScreenSettings.getAutoRefreshIntervalMs(context))
    val fingerprintChanged = key != exactKey

    // A near-match label is stale whenever the current pixels differ, even if a previous
    // recognition attempt for this fingerprint failed. The caller must never speak that label.
    val needsRefresh = fingerprintChanged

    if (checkRefresh && fingerprintChanged && entry.lastAttemptHash != targetHex) {
      // Preserve near-match cooldown metadata; the separate attempt registry also covers
      // complete cache misses caused by changed node metadata.
      json.put(
        key,
        entryJson(entry.label, now, targetHex, entry.source, entry.appVersion, entry.promoted),
      )
      saveJson(context, json)
    } else if (expired && !fingerprintChanged) {
      // An unchanged image needs no new AI request; renew its validation timestamp.
      json.put(
        key,
        entryJson(
          entry.label,
          now,
          entry.lastAttemptHash,
          entry.source,
          if (currentVersion != 0L) currentVersion else entry.appVersion,
          entry.promoted,
        ),
      )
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
    /** Version code of the app when the label was saved; 0 when unknown. */
    val appVersion: Long = 0L,
    /** True once the label was copied into the user's manual labels. */
    val promoted: Boolean = false,
  )

  private fun entryJson(
    label: String,
    validatedAt: Long,
    lastAttemptHash: String? = null,
    source: String = SOURCE_AUTO,
    appVersion: Long = 0L,
    promoted: Boolean = false,
  ): JSONObject =
    JSONObject()
      .put("label", label)
      .put("validatedAt", validatedAt)
      .put("lastAttemptHash", lastAttemptHash.orEmpty())
      .put("source", source)
      .put("appVersion", appVersion)
      .put("promoted", promoted)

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
    val wasPromoted = (json.opt(key) as? JSONObject)?.optBoolean("promoted", false) ?: false
    json.remove(key)
    json.put(
      key,
      entryJson(
        normalized,
        System.currentTimeMillis(),
        null,
        SOURCE_AUTO,
        appVersionOf(context, packageName),
        wasPromoted,
      ),
    )
    recentFailures.remove("$packageName:$imageHash")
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

  private val versionCache = HashMap<String, Pair<Long, Long>>()
  private const val VERSION_CACHE_MS = 10 * 60 * 1000L

  /** The installed version code of an app, or 0 when it cannot be read. Cached for a while. */
  private fun appVersionOf(context: Context, packageName: String): Long {
    val now = System.currentTimeMillis()
    synchronized(versionCache) {
      val cached = versionCache[packageName]
      if (cached != null && now - cached.second < VERSION_CACHE_MS) return cached.first
    }
    val version =
      try {
        PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(packageName, 0))
      } catch (e: Exception) {
        0L
      }
    synchronized(versionCache) {
      if (versionCache.size > 64) versionCache.clear()
      versionCache[packageName] = Pair(version, now)
    }
    return version
  }

  private const val FAILURE_MEMORY_MS = 60 * 60 * 1000L
  private const val MAX_FAILURES = 500

  /** Images whose recognition failed recently, so a failing icon is not sent to AI at every focus. */
  private val recentFailures =
    object : LinkedHashMap<String, Long>(16, 0.75f, true) {
      override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
        size > MAX_FAILURES
    }

  /** Remembers, in memory only, that recognition of this image just failed. */
  @JvmStatic
  @Synchronized
  fun markFailed(packageName: String, imageHash: String) {
    if (packageName.isEmpty() || imageHash.isEmpty()) return
    recentFailures["$packageName:$imageHash"] = System.currentTimeMillis()
  }

  /** Whether recognition of this image failed within the last hour. */
  @JvmStatic
  @Synchronized
  fun recentlyFailed(packageName: String, imageHash: String): Boolean {
    val at = recentFailures["$packageName:$imageHash"] ?: return false
    if (System.currentTimeMillis() - at >= FAILURE_MEMORY_MS) {
      recentFailures.remove("$packageName:$imageHash")
      return false
    }
    return true
  }

  /** Whether the label for this image was already copied into the manual labels. */
  @JvmStatic
  @Synchronized
  fun isPromoted(context: Context, packageName: String, imageHash: String): Boolean =
    (loadJson(context).opt("$packageName:$imageHash") as? JSONObject)
      ?.optBoolean("promoted", false) ?: false

  /** Records that the label was copied into the manual labels. */
  @JvmStatic
  @Synchronized
  fun markPromoted(context: Context, packageName: String, imageHash: String) {
    val key = "$packageName:$imageHash"
    val json = loadJson(context)
    val raw = json.opt(key) as? JSONObject ?: return
    raw.put("promoted", true)
    saveJson(context, json)
  }

  /**
   * Once, deletes the labels that recognition saved on its own before this version (some were
   * long descriptions of large images). Labels the user edited are kept.
   */
  @JvmStatic
  @Synchronized
  fun purgeAutoEntriesOnce(context: Context) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    if (prefs.getBoolean(PREF_PURGE_DONE, false)) return
    val json = loadJson(context)
    val remove = ArrayList<String>()
    val keys = json.keys()
    while (keys.hasNext()) {
      val key = keys.next()
      val raw = json.opt(key)
      val source = if (raw is JSONObject) raw.optString("source", SOURCE_AUTO) else SOURCE_AUTO
      if (source != SOURCE_USER) remove.add(key)
    }
    for (key in remove) json.remove(key)
    memoryJson = json
    prefs
      .edit()
      .putString(PREF_KEY, json.toString())
      .putBoolean(PREF_PURGE_DONE, true)
      .apply()
  }

  private const val PREF_PURGE_DONE = "icon_label_purge_v5_done"

  /** One saved label as shown in the label manager. */
  data class ListedEntry(
    val key: String,
    val packageName: String,
    val label: String,
    val source: String,
    val validatedAt: Long,
    val promoted: Boolean = false,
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
      var promoted = false
      if (raw is JSONObject) {
        promoted = raw.optBoolean("promoted", false)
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
      result.add(ListedEntry(key, key.substringBefore(':'), label, source, validatedAt, promoted))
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
    val previous = json.opt(key) as? JSONObject
    json.put(
      key,
      entryJson(
        normalized,
        System.currentTimeMillis(),
        null,
        SOURCE_USER,
        previous?.optLong("appVersion", 0L) ?: 0L,
        previous?.optBoolean("promoted", false) ?: false,
      ),
    )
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

  /**
   * Deletes all automatically generated labels while preserving user-edited ([SOURCE_USER])
   * manual labels. Returns the number of deleted auto entries.
   */
  @JvmStatic
  @Synchronized
  fun deleteAllAutoEntries(context: Context): Int {
    val json = loadJson(context)
    val toRemove = ArrayList<String>()
    val iter = json.keys()
    while (iter.hasNext()) {
      val key = iter.next()
      val source = (json.opt(key) as? JSONObject)?.optString("source", SOURCE_AUTO) ?: SOURCE_AUTO
      if (source != SOURCE_USER) {
        toRemove.add(key)
      }
    }
    if (toRemove.isEmpty()) return 0
    for (key in toRemove) {
      json.remove(key)
    }
    saveJson(context, json)
    return toRemove.size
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
