package com.google.android.accessibility.talkback.translate

import android.content.Context
import android.util.LruCache
import java.security.MessageDigest
import org.json.JSONObject

/** Bounded two-level cache: fast 64-entry memory LRU and at most 128 persisted entries. */
internal class TranslationCache(context: Context) {
  private val preferences = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
  private val memory = object : LruCache<String, String>(MEMORY_ENTRIES) {}
  private val entries = LinkedHashMap<String, Entry>(DISK_ENTRIES, 0.75f, true)

  init {
    synchronized(this) {
      val now = System.currentTimeMillis()
      val stored = try { JSONObject(preferences.getString(DATA, "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
      val keys = stored.keys()
      while (keys.hasNext()) {
        val key = keys.next()
        val item = stored.optJSONObject(key) ?: continue
        val value = item.optString("v")
        val used = item.optLong("t", 0L)
        if (value.isNotBlank() && now - used in 0..TTL_MS) {
          entries[key] = Entry(value, used)
          memory.put(key, value)
        }
      }
      trim()
      persist()
    }
  }

  fun get(source: String, target: String, text: String): String? {
    val key = key(source, target, text)
    memory.get(key)?.let { value ->
      synchronized(this) {
        entries[key] = Entry(value, System.currentTimeMillis())
        persist()
      }
      return value
    }
    synchronized(this) {
      val entry = entries[key] ?: return null
      if (System.currentTimeMillis() - entry.lastUsed > TTL_MS) {
        entries.remove(key)
        persist()
        return null
      }
      entries[key] = Entry(entry.value, System.currentTimeMillis())
      memory.put(key, entry.value)
      persist()
      return entry.value
    }
  }

  fun put(source: String, target: String, text: String, translation: String) {
    if (text.isBlank() || translation.isBlank()) return
    val key = key(source, target, text)
    synchronized(this) {
      entries[key] = Entry(translation, System.currentTimeMillis())
      memory.put(key, translation)
      trim()
      persist()
    }
  }

  private fun trim() {
    val now = System.currentTimeMillis()
    val iterator = entries.entries.iterator()
    while (iterator.hasNext()) {
      if (now - iterator.next().value.lastUsed > TTL_MS) iterator.remove()
    }
    while (entries.size > DISK_ENTRIES) {
      val oldest = entries.entries.iterator()
      if (oldest.hasNext()) { oldest.next(); oldest.remove() } else break
    }
  }

  private fun persist() {
    val json = JSONObject()
    for ((key, entry) in entries) {
      json.put(key, JSONObject().put("v", entry.value).put("t", entry.lastUsed))
    }
    preferences.edit().putString(DATA, json.toString()).apply()
  }

  private fun key(source: String, target: String, text: String): String {
    val bytes = "$source\u0000$target\u0000${text.trim()}".toByteArray(Charsets.UTF_8)
    return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
  }

  private data class Entry(val value: String, val lastUsed: Long)

  companion object {
    private const val PREFS = "vietalk_translation_cache"
    private const val DATA = "entries"
    private const val MEMORY_ENTRIES = 64
    private const val DISK_ENTRIES = 128
    private const val TTL_MS = 30L * 24 * 60 * 60 * 1000
  }
}
