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

package com.google.android.accessibility.talkback.backup

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import com.google.android.accessibility.utils.SharedPreferencesUtils
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Periodically creates local rotating backups (keeping at most 2 recent files) when battery >= 30%
 * and Wi-Fi is connected.
 */
object AutoBackupManager {
  const val PREF_ENABLED = "pref_auto_backup_enabled"
  const val PREF_INTERVAL_DAYS = "pref_auto_backup_interval_days"
  const val PREF_LAST_TIME = "pref_auto_backup_last_time"

  const val MIN_BATTERY_PERCENT = 30
  const val MAX_RETAINED_BACKUPS = 2
  private const val DEFAULT_INTERVAL_DAYS = 7
  private const val MILLIS_PER_DAY = 86_400_000L
  private const val DIR_NAME = "auto_backups"

  private val executor = Executors.newSingleThreadExecutor()

  @JvmStatic
  fun runIfDueAsync(context: Context) {
    val appContext = context.applicationContext
    executor.execute { runIfDue(appContext) }
  }

  @Synchronized
  fun runIfDue(context: Context): Boolean {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    if (!prefs.getBoolean(PREF_ENABLED, false)) return false

    val days =
      prefs.getString(PREF_INTERVAL_DAYS, DEFAULT_INTERVAL_DAYS.toString())?.toIntOrNull()
        ?: DEFAULT_INTERVAL_DAYS
    val lastTime = prefs.getLong(PREF_LAST_TIME, 0L)
    val now = System.currentTimeMillis()
    if (now - lastTime < days.coerceAtLeast(1) * MILLIS_PER_DAY) return false

    if (batteryPercent(context) < MIN_BATTERY_PERCENT) return false
    if (!isWifiConnected(context)) return false

    return createBackupNow(context)
  }

  @Synchronized
  fun createBackupNow(context: Context): Boolean {
    val dir = backupDir(context).apply { mkdirs() }
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    val file = File(dir, "vietalk_auto_$stamp.json")
    val json = SettingsBackup.export(SettingsBackup.stores(context))
    return try {
      file.writeText(json)
      pruneOldBackups(dir)
      SharedPreferencesUtils.getSharedPreferences(context)
        .edit()
        .putLong(PREF_LAST_TIME, System.currentTimeMillis())
        .apply()
      true
    } catch (_: Exception) {
      false
    }
  }

  fun listBackups(context: Context): List<File> {
    val dir = backupDir(context)
    if (!dir.exists()) return emptyList()
    return dir
      .listFiles { f -> f.isFile && f.name.endsWith(".json") }
      ?.sortedByDescending { it.lastModified() }
      ?: emptyList()
  }

  private fun pruneOldBackups(dir: File) {
    val files =
      dir
        .listFiles { f -> f.isFile && f.name.endsWith(".json") }
        ?.sortedByDescending { it.lastModified() }
        ?: return
    if (files.size > MAX_RETAINED_BACKUPS) {
      for (i in MAX_RETAINED_BACKUPS until files.size) {
        files[i].delete()
      }
    }
  }

  private fun backupDir(context: Context): File = File(context.filesDir, DIR_NAME)

  private fun batteryPercent(context: Context): Int {
    val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    val prop = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
    if (prop in 0..100) return prop
    val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
    return if (level >= 0 && scale > 0) (level * 100) / scale else 100
  }

  private fun isWifiConnected(context: Context): Boolean {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
      ?: return false
    val network = cm.activeNetwork ?: return false
    val caps = cm.getNetworkCapabilities(network) ?: return false
    return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
  }
}
