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
import android.graphics.Rect
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.utils.SharedPreferencesUtils
import java.security.MessageDigest
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

/**
 * Independent memory store for elements recognized by Virtual Screen (Vietnamese labels + relative
 * bounds), stored separately from [IconLabelCache] so auto-label cleanup never wipes Virtual Screen
 * memory. Entries expire after 72 hours by default or when the target app version changes.
 */
object VirtualScreenCache {
  const val PREF_KEY = "pref_virtual_screen_memory_v1"
  const val DEFAULT_TTL_MS = 72L * 60L * 60L * 1000L
  private const val MAX_SCREENS = 120
  private const val MAX_ITEMS_PER_SCREEN = 150
  private const val MAX_SIGNATURE_TOKENS = 24

  @Volatile private var memoryJson: JSONObject? = null

  data class LookupResult(
    val items: List<VirtualScreenItem>,
    val expired: Boolean,
    val savedAt: Long,
  )

  data class ListedEntry(
    val key: String,
    val packageName: String,
    val label: String,
    val savedAt: Long,
    val itemIndex: Int,
  )

  /** Builds a screen fingerprint from dimensions and visible structural node tokens. */
  @JvmStatic
  fun computeScreenKey(
    rootNode: AccessibilityNodeInfoCompat?,
    screenWidth: Int,
    screenHeight: Int,
  ): String {
    val tokens = ArrayList<String>(MAX_SIGNATURE_TOKENS)
    if (rootNode != null) {
      val queue = ArrayDeque<AccessibilityNodeInfoCompat>()
      queue.add(rootNode)
      var visited = 0
      while (queue.isNotEmpty() && visited < 120 && tokens.size < MAX_SIGNATURE_TOKENS) {
        val node = queue.removeFirst()
        visited++
        if (!node.isVisibleToUser) continue
        val viewId = node.viewIdResourceName?.substringAfter('/')?.trim().orEmpty()
        val className = node.className?.toString()?.substringAfterLast('.')?.trim().orEmpty()
        if (viewId.isNotEmpty() || node.isClickable || node.isScrollable) {
          tokens.add("$className:$viewId")
        }
        for (i in 0 until node.childCount) {
          node.getChild(i)?.let(queue::addLast)
        }
      }
    }
    val raw = "${screenWidth}x${screenHeight}|${tokens.sorted().joinToString(",")}"
    val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
    return digest.take(8).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
  }

  @JvmStatic
  @Synchronized
  fun lookup(
    context: Context,
    packageName: String,
    screenKey: String,
    screenWidth: Int,
    screenHeight: Int,
    maxAgeMs: Long = DEFAULT_TTL_MS,
    nowMs: Long = System.currentTimeMillis(),
  ): LookupResult? {
    if (packageName.isEmpty() || screenKey.isEmpty() || screenWidth <= 0 || screenHeight <= 0) {
      return null
    }
    val json = loadJson(context)
    val record = json.optJSONObject("$packageName|$screenKey") ?: return null
    val savedVersion = record.optLong("appVersion", 0L)
    val currentVersion = appVersionOf(context, packageName)
    if (savedVersion != 0L && currentVersion != 0L && savedVersion != currentVersion) {
      // App updated: screen layout may have changed completely, discard stale entry.
      return null
    }
    val savedAt = record.optLong("savedAt", 0L)
    val arr = record.optJSONArray("items") ?: return null
    val items = ArrayList<VirtualScreenItem>(arr.length())
    for (i in 0 until arr.length()) {
      val obj = arr.optJSONObject(i) ?: continue
      val text = obj.optString("text", "").trim()
      if (text.isEmpty()) continue
      val left = (obj.optDouble("l", 0.0) * screenWidth).roundToInt().coerceIn(0, screenWidth - 1)
      val top = (obj.optDouble("t", 0.0) * screenHeight).roundToInt().coerceIn(0, screenHeight - 1)
      val right = (obj.optDouble("r", 0.0) * screenWidth).roundToInt().coerceIn(left + 1, screenWidth)
      val bottom = (obj.optDouble("b", 0.0) * screenHeight).roundToInt().coerceIn(top + 1, screenHeight)
      items.add(
        VirtualScreenItem(
          text = text,
          bounds = Rect(left, top, right, bottom),
          source = VirtualItemSource.VIRTUAL_SCREEN_CACHE,
        )
      )
    }
    if (items.isEmpty()) return null
    val expired = maxAgeMs > 0L && savedAt > 0L && nowMs - savedAt >= maxAgeMs
    return LookupResult(items = items, expired = expired, savedAt = savedAt)
  }

  /** Saves recognized Virtual Screen items (OCR, AI, cache) for this app screen. */
  @JvmStatic
  @Synchronized
  fun put(
    context: Context,
    packageName: String,
    screenKey: String,
    screenWidth: Int,
    screenHeight: Int,
    items: List<VirtualScreenItem>,
    nowMs: Long = System.currentTimeMillis(),
  ) {
    if (packageName.isEmpty() || screenKey.isEmpty() || screenWidth <= 0 || screenHeight <= 0) {
      return
    }
    val maxPersistWidth = (screenWidth * 0.45f).toInt().coerceAtLeast(180)
    val unlabeled = context.getString(R.string.value_unlabelled)
    val storable =
      items
        .filter { item ->
          item.source != VirtualItemSource.ACCESSIBILITY_NODE &&
            item.text.isNotBlank() &&
            item.text != unlabeled &&
            !item.bounds.isEmpty &&
            !VirtualScreenUnreachableFilter.isLikelyDynamicOcrText(item.text) &&
            item.bounds.width() <= maxPersistWidth &&
            item.bounds.height() <= 220 &&
            item.bounds.width() * item.bounds.height() <= VirtualScreenUnreachableFilter.MAX_AI_ICON_AREA_PX
        }
        .take(MAX_ITEMS_PER_SCREEN)
    if (storable.isEmpty()) return

    val arr = JSONArray()
    for (item in storable) {
      arr.put(
        JSONObject()
          .put("text", item.text.trim())
          .put("l", item.bounds.left.toDouble() / screenWidth)
          .put("t", item.bounds.top.toDouble() / screenHeight)
          .put("r", item.bounds.right.toDouble() / screenWidth)
          .put("b", item.bounds.bottom.toDouble() / screenHeight)
      )
    }
    val record =
      JSONObject()
        .put("savedAt", nowMs)
        .put("appVersion", appVersionOf(context, packageName))
        .put("items", arr)
    val key = "$packageName|$screenKey"
    val json = loadJson(context)
    json.remove(key)
    json.put(key, record)
    trimOldest(json)
    saveJson(context, json)
  }

  @JvmStatic
  @Synchronized
  fun listEntries(context: Context): List<ListedEntry> {
    val json = loadJson(context)
    val out = ArrayList<ListedEntry>()
    val keys = json.keys()
    while (keys.hasNext()) {
      val key = keys.next()
      val pkg = key.substringBefore('|')
      val record = json.optJSONObject(key) ?: continue
      val savedAt = record.optLong("savedAt", 0L)
      val arr = record.optJSONArray("items") ?: continue
      for (i in 0 until arr.length()) {
        val text = arr.optJSONObject(i)?.optString("text", "")?.trim().orEmpty()
        if (text.isNotEmpty()) {
          out.add(ListedEntry(key, pkg, text, savedAt, i))
        }
      }
    }
    return out.sortedByDescending { it.savedAt }
  }

  @JvmStatic
  @Synchronized
  fun deleteItem(context: Context, key: String, itemIndex: Int): Boolean {
    val json = loadJson(context)
    val record = json.optJSONObject(key) ?: return false
    val arr = record.optJSONArray("items") ?: return false
    if (itemIndex !in 0 until arr.length()) return false
    val updated = JSONArray()
    for (i in 0 until arr.length()) {
      if (i != itemIndex) updated.put(arr.get(i))
    }
    if (updated.length() == 0) {
      json.remove(key)
    } else {
      record.put("items", updated)
    }
    persistJson(context, json)
    return true
  }

  @JvmStatic
  @Synchronized
  fun remove(context: Context, packageName: String, screenKey: String) {
    if (packageName.isEmpty() || screenKey.isEmpty()) return
    val key = "$packageName|$screenKey"
    val json = loadJson(context)
    if (json.has(key)) {
      json.remove(key)
      saveJson(context, json)
    }
  }

  @JvmStatic
  @Synchronized
  fun clearAll(context: Context) {
    memoryJson = JSONObject()
    SharedPreferencesUtils.getSharedPreferences(context).edit().remove(PREF_KEY).apply()
  }

  @JvmStatic
  @Synchronized
  fun clearMemoryCache() {
    memoryJson = null
  }

  private fun trimOldest(json: JSONObject) {
    while (json.length() > MAX_SCREENS) {
      var oldestKey: String? = null
      var oldestTime = Long.MAX_VALUE
      val keys = json.keys()
      while (keys.hasNext()) {
        val candidate = keys.next()
        val time = json.optJSONObject(candidate)?.optLong("savedAt", Long.MAX_VALUE) ?: 0L
        if (time < oldestTime) {
          oldestTime = time
          oldestKey = candidate
        }
      }
      if (oldestKey == null) break
      json.remove(oldestKey)
    }
  }

  private fun appVersionOf(context: Context, packageName: String): Long =
    try {
      PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(packageName, 0))
    } catch (_: Exception) {
      0L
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

  private fun saveJson(context: Context, json: JSONObject) {
    memoryJson = json
    SharedPreferencesUtils.getSharedPreferences(context)
      .edit()
      .putString(PREF_KEY, json.toString())
      .apply()
  }
}
