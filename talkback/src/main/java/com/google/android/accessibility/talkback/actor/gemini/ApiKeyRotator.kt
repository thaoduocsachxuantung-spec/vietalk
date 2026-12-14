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

package com.google.android.accessibility.talkback.actor.gemini

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * Manages a pool of API keys with smart round-robin rotation, per-key requests-per-minute (RPM)
 * throttling, automatic cooldown on 429/quota errors, and optional global System Instruction.
 */
object ApiKeyRotator {
  const val PREF_RPM_LIMIT = "pref_api_key_rpm_limit"
  const val PREF_SYSTEM_INSTRUCTION = "pref_ai_system_instruction"
  const val DEFAULT_RPM_LIMIT = 12
  private const val COOLDOWN_MS = 60_000L
  private const val WINDOW_MS = 60_000L

  private val lock = Any()
  private var rrIndex = 0
  private val usageTimestamps = HashMap<String, ArrayDeque<Long>>()
  private val cooldownUntil = HashMap<String, Long>()
  private val lastCallTimeByKey = HashMap<String, Long>()

  @JvmStatic
  fun parseKeys(raw: String?): List<String> {
    if (raw.isNullOrBlank()) return emptyList()
    return raw
      .split('\n', '\r', ',', ';')
      .map { GeminiApiKey.clean(it) }
      .filter { it.isNotEmpty() }
      .distinct()
  }

  @JvmStatic
  fun getRpmLimit(prefs: SharedPreferences): Int =
    prefs.getInt(PREF_RPM_LIMIT, DEFAULT_RPM_LIMIT).coerceIn(1, 120)

  @JvmStatic
  fun setRpmLimit(prefs: SharedPreferences, rpm: Int) {
    prefs.edit().putInt(PREF_RPM_LIMIT, rpm.coerceIn(1, 120)).apply()
  }

  @JvmStatic
  fun getSystemInstruction(prefs: SharedPreferences): String =
    prefs.getString(PREF_SYSTEM_INSTRUCTION, "")?.trim().orEmpty()

  @JvmStatic
  fun setSystemInstruction(prefs: SharedPreferences, instruction: String) {
    val trimmed = instruction.trim()
    if (trimmed.isEmpty()) {
      prefs.edit().remove(PREF_SYSTEM_INSTRUCTION).apply()
    } else {
      prefs.edit().putString(PREF_SYSTEM_INSTRUCTION, trimmed).apply()
    }
  }

  @JvmStatic
  fun pickKey(rawKeys: String?, maxRpm: Int): String {
    val keys = parseKeys(rawKeys)
    if (keys.isEmpty()) return ""
    if (keys.size == 1) {
      recordUse(keys[0], System.currentTimeMillis())
      return keys[0]
    }
    synchronized(lock) {
      val now = System.currentTimeMillis()
      val n = keys.size
      // 1. Prefer a key not in cooldown and under RPM limit.
      for (offset in 0 until n) {
        val idx = (rrIndex + offset) % n
        val candidate = keys[idx]
        val cooled = (cooldownUntil[candidate] ?: 0L) > now
        if (!cooled && countRecentUses(candidate, now) < maxRpm) {
          rrIndex = (idx + 1) % n
          recordUseLocked(candidate, now)
          return candidate
        }
      }
      // 2. If every key is cooling down, choose the one that becomes available first.
      // The caller can inspect cooldownDelayMs() and wait before sending it.
      var best = keys[rrIndex % n]
      var earliestCooldown = Long.MAX_VALUE
      var bestCount = Int.MAX_VALUE
      for (offset in 0 until n) {
        val idx = (rrIndex + offset) % n
        val candidate = keys[idx]
        val cooldown = cooldownUntil[candidate] ?: 0L
        val count = countRecentUses(candidate, now)
        if (cooldown < earliestCooldown || (cooldown == earliestCooldown && count < bestCount)) {
          best = candidate
          earliestCooldown = cooldown
          bestCount = count
        }
      }
      rrIndex = (keys.indexOf(best) + 1) % n
      recordUseLocked(best, now)
      return best
    }
  }

  /**
   * Returns how many milliseconds to wait before sending a request with [key] so a single-key
   * setup spaces out requests smoothly within [maxRpm] instead of bursting into 429 errors.
   */
  @JvmStatic
  fun computeDelayMs(rawKeys: String?, key: String, maxRpm: Int): Long {
    val keys = parseKeys(rawKeys)
    if (keys.size > 1 || key.isEmpty()) return 0L
    synchronized(lock) {
      val now = System.currentTimeMillis()
      val minSpacing = (60_000L / maxRpm.coerceIn(1, 120)).coerceAtLeast(1000L)
      val last = lastCallTimeByKey[key] ?: 0L
      val elapsed = now - last
      val wait = if (elapsed < minSpacing) minSpacing - elapsed else 0L
      lastCallTimeByKey[key] = now + wait
      return wait
    }
  }

  /** Milliseconds remaining in this key's quota cooldown, or zero when it is available. */
  @JvmStatic
  fun cooldownDelayMs(key: String?): Long {
    if (key.isNullOrBlank()) return 0L
    synchronized(lock) {
      return ((cooldownUntil[key] ?: 0L) - System.currentTimeMillis()).coerceAtLeast(0L)
    }
  }

  @JvmStatic
  fun markRateLimited(key: String?) {
    if (key.isNullOrBlank()) return
    synchronized(lock) {
      cooldownUntil[key] = System.currentTimeMillis() + COOLDOWN_MS
    }
  }

  @JvmStatic
  fun injectSystemInstruction(postData: JSONObject, instruction: String): JSONObject {
    if (instruction.isBlank()) return postData
    val copy = JSONObject(postData.toString())
    val existingSystem = copy.optJSONObject("systemInstruction")
    val existingParts = existingSystem?.optJSONArray("parts")
    val mergedParts = JSONArray()
    var instructionMerged = false

    if (existingParts != null) {
      for (index in 0 until existingParts.length()) {
        val part = existingParts.optJSONObject(index)
        if (!instructionMerged && part?.has("text") == true) {
          val copiedPart = JSONObject(part.toString())
          val existingText = copiedPart.optString("text", "")
          // Provider fallbacks may pass an already-prepared payload through this method again.
          // Keep the system instruction idempotent instead of prepending it repeatedly.
          val alreadyInjected =
            existingText == instruction || existingText.startsWith("$instruction\n\n")
          if (!alreadyInjected) {
            copiedPart.put(
              "text",
              if (existingText.isBlank()) instruction else "$instruction\n\n$existingText",
            )
          }
          mergedParts.put(copiedPart)
          instructionMerged = true
        } else {
          mergedParts.put(existingParts.get(index))
        }
      }
    }

    if (!instructionMerged) {
      val withInstruction = JSONArray().put(JSONObject().put("text", instruction))
      if (existingParts != null) {
        for (index in 0 until existingParts.length()) {
          withInstruction.put(existingParts.get(index))
        }
      }
      existingSystem?.put("parts", withInstruction)
        ?: copy.put("systemInstruction", JSONObject().put("parts", withInstruction))
    } else {
      existingSystem?.put("parts", mergedParts)
        ?: copy.put("systemInstruction", JSONObject().put("parts", mergedParts))
    }
    if (existingSystem != null) copy.put("systemInstruction", existingSystem)
    return copy
  }

  private fun countRecentUses(key: String, now: Long): Int {
    val q = usageTimestamps[key] ?: return 0
    while (q.isNotEmpty() && now - q.first() > WINDOW_MS) {
      q.removeFirst()
    }
    return q.size
  }

  private fun recordUse(key: String, now: Long) {
    synchronized(lock) { recordUseLocked(key, now) }
  }

  private fun recordUseLocked(key: String, now: Long) {
    val q = usageTimestamps.getOrPut(key) { ArrayDeque() }
    while (q.isNotEmpty() && now - q.first() > WINDOW_MS) {
      q.removeFirst()
    }
    q.addLast(now)
  }
}
