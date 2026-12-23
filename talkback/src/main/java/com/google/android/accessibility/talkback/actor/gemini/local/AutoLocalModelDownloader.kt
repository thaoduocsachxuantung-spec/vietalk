/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.google.android.accessibility.talkback.actor.gemini.local

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import com.google.android.accessibility.talkback.actor.gemini.local.LocalModelManager.State
import com.google.android.accessibility.talkback.updatetasks.LowEndDeviceProfile
import com.google.android.accessibility.utils.SharedPreferencesUtils
import com.google.android.libraries.accessibility.utils.log.LogUtils

/**
 * Automatically downloads the lightweight, proven local icon recognizer (`smolvlm2-500m`) in the
 * background on fresh installs when the device has compatible CPU/RAM, enough free storage,
 * Wi-Fi connectivity, and sufficient battery. Resumes automatically if interrupted by network loss
 * and sets it as the preferred local model once installed unless the user has chosen another.
 */
object AutoLocalModelDownloader {
  private const val TAG = "AutoLocalModelDownloader"
  private const val TARGET_MODEL_ID = "smolvlm2-500m"
  private const val PREF_AUTO_DOWNLOAD_DONE = "pref_auto_smolvlm500m_done"
  private const val MIN_BATTERY_PERCENT = 20
  private const val RETRY_DELAY_MS = 2_000L

  private val mainHandler = Handler(Looper.getMainLooper())
  private var appContext: Context? = null
  private var networkCallback: ConnectivityManager.NetworkCallback? = null
  private var stateListener: (() -> Unit)? = null
  private var startedByAuto = false
  private var stopped = false

  @JvmStatic
  fun start(context: Context) {
    val ctx = context.applicationContext
    appContext = ctx
    stopped = false

    val prefs = SharedPreferencesUtils.getSharedPreferences(ctx)
    if (prefs.getBoolean(PREF_AUTO_DOWNLOAD_DONE, false)) {
      return
    }
    val model = LocalModel.fromId(TARGET_MODEL_ID) ?: return
    val manager = LocalModelManager.get(ctx)

    // Respect existing setups: if the user already picked a model or has any model installed,
    // do not override their configuration.
    if (manager.store.isInstalled(model)) {
      markDone(ctx)
      return
    }
    if (manager.store.installedModels().isNotEmpty() ||
      !prefs.getString(OnDeviceAiSettings.PREF_MODEL, null).isNullOrBlank()
    ) {
      markDone(ctx)
      return
    }

    // Skip automatic background download on low-end devices; users can still download manually.
    if (!LowEndDeviceProfile.canAutoDownloadLocalIconModel(ctx)) {
      LogUtils.i(TAG, "Skipping auto-download of %s on low-end device.", model.id)
      markDone(ctx)
      return
    }

    // Device hardware (CPU + RAM >= 3 GiB) is static; if unsupported, don't retry.
    if (manager.support(model) != OnDeviceAiSettings.Support.OK) {
      return
    }

    attachStateListener(ctx, manager, model)
    registerWifiCallback(ctx)
    tryStartIfEligible(ctx, manager, model)
  }

  @JvmStatic
  fun stop() {
    stopped = true
    mainHandler.removeCallbacksAndMessages(null)
    val ctx = appContext
    if (ctx != null) {
      stateListener?.let { LocalModelManager.get(ctx).removeListener(it) }
      unregisterWifiCallback(ctx)
    }
    stateListener = null
    startedByAuto = false
  }

  private fun attachStateListener(context: Context, manager: LocalModelManager, model: LocalModel) {
    if (stateListener != null) return
    val listener: () -> Unit = {
      if (!stopped) {
        onManagerStateChanged(context, manager, model)
      }
    }
    stateListener = listener
    manager.addListener(listener)
  }

  private fun onManagerStateChanged(
    context: Context,
    manager: LocalModelManager,
    model: LocalModel,
  ) {
    if (manager.store.isInstalled(model)) {
      val prefs = SharedPreferencesUtils.getSharedPreferences(context)
      if (prefs.getString(OnDeviceAiSettings.PREF_MODEL, null).isNullOrBlank()) {
        OnDeviceAiSettings.setPreferredModel(prefs, model)
        OnDeviceAiSettings.setOnDevice(prefs, true)
      }
      markDone(context)
      stop()
      return
    }

    val currentState = manager.state
    if (currentState is State.Failed && currentState.failure == ModelFiles.Failure.NETWORK) {
      // Wait for Wi-Fi callback (or retry shortly if Wi-Fi is still up).
      scheduleRetry(context, manager, model)
    } else if (currentState == State.Idle && startedByAuto) {
      // User cancelled or download stopped cleanly without installing; do not fight the user.
      startedByAuto = false
      markDone(context)
      stop()
    }
  }

  private fun scheduleRetry(context: Context, manager: LocalModelManager, model: LocalModel) {
    mainHandler.removeCallbacksAndMessages(null)
    mainHandler.postDelayed(
      {
        if (!stopped) {
          tryStartIfEligible(context, manager, model)
        }
      },
      RETRY_DELAY_MS,
    )
  }

  private fun tryStartIfEligible(
    context: Context,
    manager: LocalModelManager,
    model: LocalModel,
  ) {
    if (stopped || manager.store.isInstalled(model)) return
    if (manager.state is State.Downloading || manager.state == State.Importing) return

    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    if (prefs.getBoolean(PREF_AUTO_DOWNLOAD_DONE, false)) return

    if (!LowEndDeviceProfile.canAutoDownloadLocalIconModel(context)) return
    if (manager.support(model) != OnDeviceAiSettings.Support.OK) return
    if (!hasEnoughStorage(manager, model)) return
    if (!isOnWifi(context)) return
    if (!hasEnoughBattery(context)) return

    LogUtils.i(TAG, "Starting automatic background download for %s", model.id)
    startedByAuto = true
    manager.startDownload(model)
  }

  private fun hasEnoughStorage(manager: LocalModelManager, model: LocalModel): Boolean {
    return try {
      val dir = manager.store.file(model).parentFile ?: return false
      dir.mkdirs()
      val needed = (model.sizeBytes - manager.store.partialBytes(model)).coerceAtLeast(0L)
      val available = StatFs(dir.path).availableBytes
      available >= needed + needed / 10
    } catch (_: Exception) {
      false
    }
  }

  private fun isOnWifi(context: Context): Boolean {
    return try {
      val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
      val network = cm.activeNetwork ?: return false
      val caps = cm.getNetworkCapabilities(network) ?: return false
      caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } catch (_: Exception) {
      false
    }
  }

  private fun hasEnoughBattery(context: Context): Boolean {
    return try {
      val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
      if (bm != null && bm.isCharging) return true
      val cap = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
      if (cap in 0..100) return cap >= MIN_BATTERY_PERCENT
      val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
      val status = sticky?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
      if (status == BatteryManager.BATTERY_STATUS_CHARGING ||
        status == BatteryManager.BATTERY_STATUS_FULL
      ) {
        return true
      }
      val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
      val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
      if (level >= 0 && scale > 0) (level * 100 / scale) >= MIN_BATTERY_PERCENT else false
    } catch (_: Exception) {
      false
    }
  }

  private fun registerWifiCallback(context: Context) {
    if (networkCallback != null) return
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
    val cb =
      object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
          onNetworkChanged(context)
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
          if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            onNetworkChanged(context)
          }
        }
      }
    networkCallback = cb
    runCatching { cm.registerDefaultNetworkCallback(cb) }
  }

  private fun unregisterWifiCallback(context: Context) {
    val cb = networkCallback ?: return
    networkCallback = null
    runCatching { context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
  }

  private fun onNetworkChanged(context: Context) {
    if (stopped) return
    val model = LocalModel.fromId(TARGET_MODEL_ID) ?: return
    val manager = LocalModelManager.get(context)
    scheduleRetry(context, manager, model)
  }

  private fun markDone(context: Context) {
    SharedPreferencesUtils.getSharedPreferences(context)
      .edit()
      .putBoolean(PREF_AUTO_DOWNLOAD_DONE, true)
      .apply()
  }
}
