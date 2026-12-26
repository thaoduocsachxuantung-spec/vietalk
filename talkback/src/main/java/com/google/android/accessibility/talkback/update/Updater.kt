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

package com.google.android.accessibility.talkback.update

import android.app.Activity
import android.app.ActivityOptions
import android.app.AlertDialog
import android.app.NotificationManager
import android.app.PendingIntent
import android.view.WindowManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.IntentCompat
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.accessibility.talkback.BuildConfig
import com.google.android.accessibility.talkback.TalkBackService
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.migration.AppIdMove
import com.google.android.accessibility.talkback.utils.NotificationUtils
import com.google.android.accessibility.utils.FormFactorUtils
import com.google.android.accessibility.utils.PreferenceSettingsUtils
import com.google.android.accessibility.utils.SharedPreferencesUtils
import com.google.android.accessibility.utils.material.A11yAlertDialogWrapper
import com.google.android.libraries.accessibility.utils.log.LogUtils
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Checks for new development builds, shows a notification when one is available, and installs it.
 *
 * Automatic checks run when the service starts, and then about once a day while it runs.
 *
 * While this app has the old app ID, a build under the app ID fyi.quin.backtalk installs next to
 * it. The accessibility settings for the new app then open, so the user can turn it on.
 */
object Updater {
  private const val TAG = "Updater"
  private const val NOTIFICATION_ID = 0x0BAC7A1C
  private const val DOWNLOAD_NOTIFICATION_ID = 0x0BAC7A1D
  private const val DOWNLOAD_READY_NOTIFICATION_ID = 0x0BAC7A1E
  internal const val PREF_LAST_CHECK_TIME = "update_last_check_time"
  internal const val PREF_LAST_NOTIFIED_BUILD = "update_last_notified_build"
  internal const val PREF_LAST_INSTALL_CHECK_BUILD = "update_last_install_check_build"
  internal const val DEFAULT_CHECK_INTERVAL_DAYS = 7
  private const val APK_FILE_NAME = "VieTalk.apk"
  private const val APK_PART_FILE_NAME = "VieTalk.apk.part"
  private const val APK_URL_FILE_NAME = "VieTalk.apk.url"
  private const val RETRY_DELAY_MS = 15_000L
  private const val MAX_RETRY_ATTEMPTS = 40
  private val POLL_INTERVAL_MS = TimeUnit.HOURS.toMillis(3)
  // Gives the network time to come up when the service starts at boot.
  private val STARTUP_DELAY_MS = TimeUnit.SECONDS.toMillis(30)
  // Lets the screen that opens be announced before the toast.
  private const val TOAST_AFTER_SCREEN_DELAY_MS = 1500L
  // Settings.ACTION_ACCESSIBILITY_DETAILS_SETTINGS and its permission, which the SDK hides.
  private const val ACTION_ACCESSIBILITY_DETAILS_SETTINGS =
    "android.settings.ACCESSIBILITY_DETAILS_SETTINGS"
  private const val PERMISSION_OPEN_DETAILS =
    "android.permission.OPEN_ACCESSIBILITY_DETAILS_SETTINGS"

  private val mainHandler = Handler(Looper.getMainLooper())
  private val executor = Executors.newSingleThreadExecutor()
  private var serviceContext: Context? = null

  /** Brings up Wi-Fi on a watch for the download. Created with the first download on a watch. */
  private var downloadNetwork: DownloadNetwork? = null

  /** Whether an update is being downloaded or installed. Only the main thread uses it. */
  private var installing = false
  private var activeUpdateOverlayDialog: AlertDialog? = null
  private var activeReadyOverlayDialog: AlertDialog? = null
  private var retryCount = 0
  private var lastProgressPercent = 0
  private var retryRunnable: Runnable? = null
  private var networkRetryCallback: ConnectivityManager.NetworkCallback? = null

  private val startupCheck = Runnable {
    val context = serviceContext ?: return@Runnable
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val lastCheckedBuild = prefs.getInt(PREF_LAST_INSTALL_CHECK_BUILD, -1)
    val isFirstCheckForThisBuild = lastCheckedBuild != BuildConfig.COMMIT_COUNT
    checkAutomatically(context, ignoreInterval = isFirstCheckForThisBuild, preferDialog = isFirstCheckForThisBuild)
  }

  private val periodicCheck =
    object : Runnable {
      override fun run() {
        val context = serviceContext ?: return
        checkAutomatically(context, false)
        mainHandler.postDelayed(this, POLL_INTERVAL_MS)
      }
    }

  /** Starts automatic checks. Called when the service starts. */
  @JvmStatic
  fun startAutomaticChecks(context: Context) {
    serviceContext = context.applicationContext
    mainHandler.removeCallbacks(startupCheck)
    mainHandler.removeCallbacks(periodicCheck)
    mainHandler.postDelayed(startupCheck, STARTUP_DELAY_MS)
    mainHandler.postDelayed(periodicCheck, POLL_INTERVAL_MS)
  }

  /** Stops automatic checks. Called when the service stops. */
  @JvmStatic
  fun stopAutomaticChecks() {
    mainHandler.removeCallbacks(startupCheck)
    mainHandler.removeCallbacks(periodicCheck)
    serviceContext?.let { clearRetryState(it) }
    serviceContext = null
    // A watch that still waits for Wi-Fi downloads over its phone, as it would without Wi-Fi.
    downloadNetwork?.stopWaiting()
  }

  /** Sets up the "Check for updates" preference summary in the main settings screen. */
  @JvmStatic
  fun setUpPreferences(fragment: PreferenceFragmentCompat) {
    val preference =
      fragment.findPreference<Preference>(fragment.getString(R.string.pref_check_for_updates_key))
        ?: return
    preference.summary =
      fragment.getString(R.string.summary_pref_check_for_updates, BuildConfig.COMMIT_COUNT)
  }

  private fun getCheckIntervalMs(context: Context): Long {
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val raw =
      prefs.getString(
        context.getString(R.string.pref_auto_update_interval_days_key),
        DEFAULT_CHECK_INTERVAL_DAYS.toString(),
      )
    val days = raw?.trim()?.toIntOrNull()?.coerceAtLeast(1) ?: DEFAULT_CHECK_INTERVAL_DAYS
    return TimeUnit.DAYS.toMillis(days.toLong())
  }

  private fun isAutomaticCheckEnabled(context: Context): Boolean =
    SharedPreferencesUtils.getBooleanPref(
      SharedPreferencesUtils.getSharedPreferences(context),
      context.resources,
      R.string.pref_auto_update_check_key,
      R.bool.pref_auto_update_check_default,
    )

  private fun checkAutomatically(
    context: Context,
    ignoreInterval: Boolean,
    preferDialog: Boolean = false,
  ) {
    if (!isAutomaticCheckEnabled(context)) {
      return
    }
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val now = System.currentTimeMillis()
    val lastCheck = prefs.getLong(PREF_LAST_CHECK_TIME, 0)
    // A clock that moved back also makes a check due.
    if (!ignoreInterval && now >= lastCheck && now - lastCheck < getCheckIntervalMs(context)) {
      return
    }
    executor.execute {
      val update =
        try {
          UpdateChecker.check(context)
        } catch (e: Exception) {
          LogUtils.w(TAG, "Automatic update check failed: %s", e)
          DiagnosticLogger.logError(context, "updater.auto_check", e)
          return@execute
        }
      prefs
        .edit()
        .putLong(PREF_LAST_CHECK_TIME, System.currentTimeMillis())
        .putInt(PREF_LAST_INSTALL_CHECK_BUILD, BuildConfig.COMMIT_COUNT)
        .apply()
      if (update != null && update.build > prefs.getInt(PREF_LAST_NOTIFIED_BUILD, 0)) {
        val notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        val service = TalkBackService.getInstance()
        if (preferDialog && service != null) {
          mainHandler.post {
            val shown = showUpdateOverlayDialog(context, update)
            if (shown) {
              prefs.edit().putInt(PREF_LAST_NOTIFIED_BUILD, update.build).apply()
            } else if (notificationsEnabled) {
              prefs.edit().putInt(PREF_LAST_NOTIFIED_BUILD, update.build).apply()
              showNotification(context, update)
            } else {
              LogUtils.w(TAG, "Build %d is available, overlay failed and notifications are off", update.build)
            }
          }
          return@execute
        }
        if (!notificationsEnabled && service == null) {
          LogUtils.w(TAG, "Build %d is available, but notifications are off", update.build)
          return@execute
        }
        prefs.edit().putInt(PREF_LAST_NOTIFIED_BUILD, update.build).apply()
        if (notificationsEnabled) {
          showNotification(context, update)
        }
        if (service != null) {
          showAutoUpdateOverlayDialog(service, update)
        }
      }
    }
  }

  /** Triggered from a notice dialog button when no Activity is open. */
  @JvmStatic
  fun checkFromNotice(context: Context) {
    val appContext = context.applicationContext
    toast(appContext, R.string.update_checking)
    executor.execute {
      val update =
        try {
          UpdateChecker.check(appContext)
        } catch (e: Exception) {
          LogUtils.w(TAG, "Notice update check failed: %s", e)
          DiagnosticLogger.logError(appContext, "updater.notice_check", e)
          mainHandler.post { toast(appContext, R.string.update_check_failed) }
          return@execute
        }
      SharedPreferencesUtils.getSharedPreferences(appContext)
        .edit()
        .putLong(PREF_LAST_CHECK_TIME, System.currentTimeMillis())
        .putInt(PREF_LAST_INSTALL_CHECK_BUILD, BuildConfig.COMMIT_COUNT)
        .apply()
      mainHandler.post {
        when {
          update == null -> toast(appContext, R.string.update_up_to_date)
          !showUpdateOverlayDialog(appContext, update) -> showNotification(appContext, update)
        }
      }
    }
  }

  /** Checks now, and offers to install a newer build. */
  @JvmStatic
  fun checkManually(activity: Activity) {
    val context = activity.applicationContext
    toast(context, R.string.update_checking)
    executor.execute {
      val update =
        try {
          UpdateChecker.check(context)
        } catch (e: Exception) {
          LogUtils.w(TAG, "Update check failed: %s", e)
          DiagnosticLogger.logError(context, "updater.manual_check", e)
          mainHandler.post { toast(context, R.string.update_check_failed) }
          return@execute
        }
      SharedPreferencesUtils.getSharedPreferences(context)
        .edit()
        .putLong(PREF_LAST_CHECK_TIME, System.currentTimeMillis())
        .apply()
      mainHandler.post {
        when {
          update == null -> toast(context, R.string.update_up_to_date)
          activity.isFinishing || activity.isDestroyed -> showNotification(context, update)
          else -> showUpdateDialog(activity, update)
        }
      }
    }
  }

  private fun notificationText(context: Context, update: UpdateInfo): String =
    if (update.move) {
      context.getString(R.string.update_move_notification_text)
    } else {
      context.getString(R.string.update_notification_text, update.build)
    }

  private fun describe(context: Context, update: UpdateInfo): String {
    if (update.move || isVietnameseLocale(context)) {
      return notificationText(context, update)
    }
    return (listOf(notificationText(context, update)) + update.changes).joinToString("\n")
  }

  private fun isVietnameseLocale(context: Context): Boolean {
    val locale = context.resources.configuration.locales[0]
    return locale.language.equals("vi", ignoreCase = true)
  }

  private fun showUpdateOverlayDialog(context: Context, update: UpdateInfo): Boolean {
    val overlayContext = TalkBackService.getInstance() ?: return false
    val title: String
    val message: String
    if (update.move) {
      title = overlayContext.getString(R.string.update_move_title)
      message = overlayContext.getString(R.string.update_move_dialog_message)
    } else {
      title = overlayContext.getString(R.string.update_dialog_title, update.build)
      message =
        if (isVietnameseLocale(overlayContext)) {
          overlayContext.getString(R.string.update_dialog_localized_message, update.build)
        } else {
          update.changes
            .joinToString("\n")
            .ifEmpty { overlayContext.getString(R.string.update_notification_text, update.build) }
        }
    }
    return try {
      val dialog =
        A11yAlertDialogWrapper.materialDialogBuilder(overlayContext)
          .setTitle(title)
          .setMessage(message)
          .setPositiveButton(R.string.update_dialog_install) { _, _ ->
            install(context, update.downloadUrl)
          }
          .setNegativeButton(android.R.string.cancel) { d, _ -> d.dismiss() }
          .setCancelable(true)
          .create()
      dialog.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
      dialog.show()
      true
    } catch (e: Exception) {
      LogUtils.w(TAG, "Could not show update overlay dialog: %s", e)
      false
    }
  }

  private fun showUpdateDialog(activity: Activity, update: UpdateInfo) {
    val title: String
    val message: String
    if (update.move) {
      title = activity.getString(R.string.update_move_title)
      message = activity.getString(R.string.update_move_dialog_message)
    } else {
      title = activity.getString(R.string.update_dialog_title, update.build)
      message =
        if (isVietnameseLocale(activity)) {
          activity.getString(R.string.update_dialog_localized_message, update.build)
        } else {
          update.changes
            .joinToString("\n")
            .ifEmpty { activity.getString(R.string.update_notification_text, update.build) }
        }
    }
    A11yAlertDialogWrapper.materialDialogBuilder(activity)
      .setTitle(title)
      .setMessage(message)
      .setPositiveButton(R.string.update_dialog_install) { _, _ ->
        install(activity, update.downloadUrl)
      }
      .setNegativeButton(android.R.string.cancel) { dialog, _ -> dialog.dismiss() }
      .setCancelable(true)
      .create()
      .show()
  }

  private fun showNotification(context: Context, update: UpdateInfo) {
    val intent =
      Intent(context, UpdateReceiver::class.java)
        .setAction(UpdateReceiver.ACTION_INSTALL)
        .putExtra(UpdateReceiver.EXTRA_DOWNLOAD_URL, update.downloadUrl)
    val pendingIntent =
      PendingIntent.getBroadcast(
        context,
        0,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val title =
      context.getString(
        if (update.move) R.string.update_move_title else R.string.update_notification_title
      )
    val text = notificationText(context, update)
    val notification =
      NotificationUtils.createDefaultNotificationBuilder(context)
        .setTicker(title)
        .setContentTitle(title)
        .setContentText(text)
        .setStyle(NotificationCompat.BigTextStyle().bigText(describe(context, update)))
        .setContentIntent(pendingIntent)
        .setAutoCancel(true)
        .build()
    context.getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
  }

  /**
   * Downloads the APK and opens the system install prompt. A build of this app updates it, and
   * Backtalk under its new app ID installs as a new app. Anything else is refused.
   *
   * A watch downloads over Wi-Fi when a saved network is in range, rather than through its phone
   * over Bluetooth.
   */
  @JvmStatic
  fun install(context: Context, downloadUrl: String) {
    val appContext = context.applicationContext
    if (!appContext.packageManager.canRequestPackageInstalls()) {
      val intent =
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:" + appContext.packageName),
          )
          .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      try {
        appContext.startActivity(intent)
      } catch (e: ActivityNotFoundException) {
        LogUtils.w(TAG, "Cannot open the install apps setting: %s", e)
      }
      mainHandler.postDelayed(
        { toast(appContext, R.string.update_allow_install, Toast.LENGTH_LONG) },
        TOAST_AFTER_SCREEN_DELAY_MS,
      )
      return
    }
    val cachedApk = File(File(appContext.cacheDir, "update"), APK_FILE_NAME)
    val cachedUrl = File(File(appContext.cacheDir, "update"), APK_URL_FILE_NAME)
    if (
      cachedApk.exists() &&
        cachedUrl.exists() &&
        runCatching { cachedUrl.readText().trim() == downloadUrl }.getOrDefault(false) &&
        readArchive(appContext, cachedApk) != null
    ) {
      installCachedApk(appContext)
      return
    }
    toast(appContext, R.string.update_downloading)
    if (installing) {
      if (retryRunnable != null) {
        clearRetryState(appContext)
        startDownloadAttempt(appContext, downloadUrl)
      }
      return
    }
    installing = true
    retryCount = 0
    lastProgressPercent = 0
    showDownloadProgress(appContext, -1)
    startDownloadAttempt(appContext, downloadUrl)
  }

  private fun startDownloadAttempt(appContext: Context, downloadUrl: String) {
    val wifi = if (FormFactorUtils.isAndroidWear()) downloadNetwork(appContext) else null
    if (wifi == null) {
      downloadAndInstall(appContext, downloadUrl, network = null)
    } else {
      wifi.acquire { network -> downloadAndInstall(appContext, downloadUrl, network) }
    }
  }

  private fun showAutoUpdateOverlayDialog(service: TalkBackService, update: UpdateInfo) {
    mainHandler.post {
      runCatching {
        activeUpdateOverlayDialog?.dismiss()
        val title: String
        val message: String
        if (update.move) {
          title = service.getString(R.string.update_move_title)
          message = service.getString(R.string.update_move_dialog_message)
        } else {
          title = service.getString(R.string.update_dialog_title, update.build)
          message =
            if (isVietnameseLocale(service)) {
              service.getString(R.string.update_dialog_localized_message, update.build)
            } else {
              update.changes
                .joinToString("\n")
                .ifEmpty { service.getString(R.string.update_notification_text, update.build) }
            }
        }
        val dialog =
          AlertDialog.Builder(service)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.update_dialog_install) { d, _ ->
              d.dismiss()
              activeUpdateOverlayDialog = null
              install(service, update.downloadUrl)
            }
            .setNegativeButton(R.string.update_later) { d, _ ->
              d.dismiss()
              activeUpdateOverlayDialog = null
            }
            .setOnCancelListener { activeUpdateOverlayDialog = null }
            .setCancelable(true)
            .create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        activeUpdateOverlayDialog = dialog
        dialog.show()
      }.onFailure { e ->
        LogUtils.w(TAG, "Cannot show auto-update overlay dialog: %s", e.message)
      }
    }
  }

  private fun showInstallReadyOverlayDialog(service: TalkBackService, confirmIntent: Intent): Boolean {
    return try {
      mainHandler.post {
        runCatching {
          activeReadyOverlayDialog?.dismiss()
          val dialog =
            AlertDialog.Builder(service)
              .setTitle(R.string.update_ready_title)
              .setMessage(R.string.update_ready_text)
              .setPositiveButton(R.string.update_install_now) { d, _ ->
                d.dismiss()
                activeReadyOverlayDialog = null
                launchConfirmIntent(service, confirmIntent)
              }
              .setNegativeButton(R.string.update_later) { d, _ ->
                d.dismiss()
                activeReadyOverlayDialog = null
              }
              .setOnCancelListener { activeReadyOverlayDialog = null }
              .setCancelable(true)
              .create()
          dialog.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
          activeReadyOverlayDialog = dialog
          dialog.show()
        }.onFailure { e ->
          LogUtils.w(TAG, "Cannot show install-ready overlay dialog: %s", e.message)
        }
      }
      true
    } catch (e: RuntimeException) {
      LogUtils.w(TAG, "Cannot schedule install-ready overlay dialog: %s", e.message)
      false
    }
  }

  private fun launchConfirmIntent(context: Context, confirmIntent: Intent) {
    val launchIntent = confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val launchContext: Context = TalkBackService.getInstance() ?: context.applicationContext
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        val options =
          ActivityOptions.makeBasic()
            .setPendingIntentBackgroundActivityStartMode(
              ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
            )
        launchContext.startActivity(launchIntent, options.toBundle())
      } else {
        launchContext.startActivity(launchIntent)
      }
    } catch (e: RuntimeException) {
      LogUtils.w(TAG, "Cannot open the install prompt via %s: %s", launchContext.javaClass.simpleName, e)
      try {
        context.applicationContext.startActivity(launchIntent)
      } catch (fallbackEx: RuntimeException) {
        LogUtils.e(TAG, "Cannot open the install prompt: %s", fallbackEx)
        toast(context.applicationContext, R.string.update_install_failed)
      }
    }
  }

  /** Returns true when a downloaded update APK is cached and waiting to be installed. */
  @JvmStatic
  fun hasPendingUpdate(context: Context): Boolean {
    val apk = File(File(context.applicationContext.cacheDir, "update"), APK_FILE_NAME)
    return apk.exists() && apk.length() > 0L
  }

  /** Installs an already-downloaded APK from cache (called when tapping the ready notification). */
  @JvmStatic
  fun installCachedApk(context: Context) {
    val appContext = context.applicationContext
    val apk = File(File(appContext.cacheDir, "update"), APK_FILE_NAME)
    if (!apk.exists()) {
      toast(appContext, R.string.update_install_failed)
      return
    }
    appContext.getSystemService(NotificationManager::class.java)?.cancel(DOWNLOAD_READY_NOTIFICATION_ID)
    executor.execute {
      try {
        installApk(appContext, apk)
      } catch (e: WrongPackageException) {
        LogUtils.e(TAG, "Refused the update: %s", e.message)
        DiagnosticLogger.logError(appContext, "updater.package_validation", e)
        mainHandler.post { toast(appContext, R.string.update_wrong_package, Toast.LENGTH_LONG) }
      } catch (e: Exception) {
        LogUtils.e(TAG, "Cannot install the cached update: %s", e)
        DiagnosticLogger.logError(appContext, "updater.install_cached", e)
        mainHandler.post { toast(appContext, R.string.update_install_failed) }
      }
    }
  }

  private fun downloadNetwork(context: Context): DownloadNetwork? =
    downloadNetwork
      ?: context.getSystemService(ConnectivityManager::class.java)?.let {
        DownloadNetwork(it, mainHandler).also { created -> downloadNetwork = created }
      }

  /** Downloads the APK over [network], resuming partial bytes, and installs it when complete. */
  private fun downloadAndInstall(context: Context, downloadUrl: String, network: Network?) {
    executor.execute {
      var downloaded = false
      try {
        val apk =
          try {
            download(context, downloadUrl, network)
          } finally {
            // Installing needs no network, so the watch can go back to its phone now.
            if (network != null) {
              mainHandler.post { downloadNetwork?.release() }
            }
          }
        downloaded = true
        mainHandler.post {
          clearRetryState(context)
          installing = false
        }
        cancelDownloadProgress(context)
        showDownloadReadyNotification(context)
        installApk(context, apk)
      } catch (e: WrongPackageException) {
        mainHandler.post {
          clearRetryState(context)
          installing = false
        }
        cancelDownloadProgress(context)
        LogUtils.e(TAG, "Refused the update: %s", e.message)
        DiagnosticLogger.logError(context, "updater.package_validation", e)
        mainHandler.post { toast(context, R.string.update_wrong_package, Toast.LENGTH_LONG) }
      } catch (e: IOException) {
        LogUtils.w(TAG, "Update download interrupted (%s); keeping partial file for resume", e.message)
        DiagnosticLogger.logError(context, "updater.download_interrupted", e)
        mainHandler.post {
          if (network == null && retryCount < MAX_RETRY_ATTEMPTS) {
            retryCount++
            showWaitingForNetwork(context, lastProgressPercent)
            scheduleNetworkRetry(context, downloadUrl)
          } else {
            clearRetryState(context)
            installing = false
            cancelDownloadProgress(context)
            toast(
              context,
              if (network != null) R.string.update_wifi_download_failed else R.string.update_install_failed,
            )
          }
        }
      } catch (e: Exception) {
        mainHandler.post {
          clearRetryState(context)
          installing = false
        }
        cancelDownloadProgress(context)
        LogUtils.e(TAG, "Cannot install the update: %s", e)
        DiagnosticLogger.logError(context, "updater.download_install", e)
        val message =
          if (network != null && !downloaded) {
            R.string.update_wifi_download_failed
          } else {
            R.string.update_install_failed
          }
        mainHandler.post { toast(context, message) }
      }
    }
  }

  private fun scheduleNetworkRetry(context: Context, downloadUrl: String) {
    clearRetryState(context)
    val retry = Runnable {
      if (!installing) return@Runnable
      clearRetryState(context)
      showDownloadProgress(context, lastProgressPercent.takeIf { it > 0 } ?: -1)
      startDownloadAttempt(context, downloadUrl)
    }
    retryRunnable = retry
    mainHandler.postDelayed(retry, RETRY_DELAY_MS)

    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
    val callback =
      object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
          mainHandler.post {
            if (!installing || retryRunnable == null) return@post
            clearRetryState(context)
            showDownloadProgress(context, lastProgressPercent.takeIf { it > 0 } ?: -1)
            startDownloadAttempt(context, downloadUrl)
          }
        }
      }
    networkRetryCallback = callback
    runCatching { cm.registerDefaultNetworkCallback(callback) }
  }

  private fun clearRetryState(context: Context) {
    retryRunnable?.let { mainHandler.removeCallbacks(it) }
    retryRunnable = null
    networkRetryCallback?.let { cb ->
      runCatching { context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
    }
    networkRetryCallback = null
  }

  private fun download(context: Context, url: String, network: Network?): File {
    val directory = File(context.cacheDir, "update")
    directory.mkdirs()
    val partFile = File(directory, APK_PART_FILE_NAME)
    val urlFile = File(directory, APK_URL_FILE_NAME)
    val apkFile = File(directory, APK_FILE_NAME)
    val previousUrl = runCatching { if (urlFile.exists()) urlFile.readText().trim() else "" }.getOrDefault("")
    if (previousUrl != url) {
      partFile.delete()
      apkFile.delete()
      urlFile.writeText(url)
    }
    var have = if (partFile.exists()) partFile.length() else 0L
    val connection = UpdateChecker.openConnection(context, url, network)
    if (have > 0L) {
      connection.setRequestProperty("Range", "bytes=$have-")
    }
    try {
      val code = connection.responseCode
      if (code == 416) {
        partFile.delete()
        throw IOException("Range not satisfiable; reset partial file")
      }
      val append: Boolean
      val totalBytes: Long
      when (code) {
        HttpURLConnection.HTTP_PARTIAL -> {
          val contentRange = connection.getHeaderField("Content-Range").orEmpty()
          if (!contentRange.startsWith("bytes $have-")) {
            partFile.delete()
            throw IOException("Unexpected Content-Range: $contentRange")
          }
          append = true
          totalBytes = parseTotalFromContentRange(contentRange) ?: run {
            val remaining =
              if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                connection.contentLengthLong
              } else {
                connection.contentLength.toLong()
              }
            if (remaining > 0L) have + remaining else -1L
          }
        }
        HttpURLConnection.HTTP_OK -> {
          have = 0L
          append = false
          totalBytes =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
              connection.contentLengthLong
            } else {
              connection.contentLength.toLong()
            }
        }
        else -> throw IOException("Download returned HTTP $code")
      }

      connection.inputStream.use { input ->
        FileOutputStream(partFile, append).use { output ->
          val buffer = ByteArray(16 * 1024)
          var copied = have
          var lastNotifiedPercent = -1
          var lastNotifiedMs = 0L
          var lastMilestoneToast = 0
          while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
            copied += read
            if (totalBytes > 0L) {
              val percent = ((copied * 100L) / totalBytes).toInt().coerceIn(0, 100)
              lastProgressPercent = percent
              val now = android.os.SystemClock.elapsedRealtime()
              if (percent != lastNotifiedPercent &&
                (percent - lastNotifiedPercent >= 5 || now - lastNotifiedMs >= 1000L || percent == 100)
              ) {
                lastNotifiedPercent = percent
                lastNotifiedMs = now
                showDownloadProgress(context, percent)
                val milestone = (percent / 25) * 25
                if (milestone in 25..75 && milestone > lastMilestoneToast) {
                  lastMilestoneToast = milestone
                  val nm = context.getSystemService(NotificationManager::class.java)
                  if (nm == null || !nm.areNotificationsEnabled()) {
                    mainHandler.post {
                      Toast.makeText(
                          context,
                          "${context.getString(R.string.update_downloading)}: $percent%",
                          Toast.LENGTH_SHORT,
                        )
                        .show()
                    }
                  }
                }
              }
            }
          }
        }
      }
      if (totalBytes > 0L && partFile.length() != totalBytes) {
        throw IOException("Incomplete download (${partFile.length()} / $totalBytes)")
      }
      if (apkFile.exists()) {
        apkFile.delete()
      }
      if (!partFile.renameTo(apkFile)) {
        partFile.copyTo(apkFile, overwrite = true)
        partFile.delete()
      }
    } finally {
      connection.disconnect()
    }
    return apkFile
  }

  private fun parseTotalFromContentRange(header: String): Long? {
    val slash = header.lastIndexOf('/')
    if (slash < 0 || slash + 1 >= header.length) return null
    return header.substring(slash + 1).trim().toLongOrNull()
  }

  private fun showDownloadProgress(context: Context, percent: Int) {
    val nm = context.getSystemService(NotificationManager::class.java) ?: return
    val title = context.getString(R.string.update_downloading)
    val content = if (percent >= 0) "$title: $percent%" else title
    val notification =
      NotificationUtils.createDefaultNotificationBuilder(context)
        .setContentTitle(title)
        .setContentText(content)
        .setProgress(100, percent.coerceAtLeast(0), percent < 0)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .build()
    nm.notify(DOWNLOAD_NOTIFICATION_ID, notification)
  }

  private fun showWaitingForNetwork(context: Context, percent: Int) {
    val nm = context.getSystemService(NotificationManager::class.java) ?: return
    val title = context.getString(R.string.update_downloading)
    val content = context.getString(R.string.update_download_waiting_network, percent.coerceIn(0, 99))
    val notification =
      NotificationUtils.createDefaultNotificationBuilder(context)
        .setContentTitle(title)
        .setContentText(content)
        .setProgress(100, percent.coerceIn(0, 99), true)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .build()
    nm.notify(DOWNLOAD_NOTIFICATION_ID, notification)
  }

  private fun showDownloadReadyNotification(context: Context) {
    val nm = context.getSystemService(NotificationManager::class.java) ?: return
    val intent =
      Intent(context, UpdateReceiver::class.java).setAction(UpdateReceiver.ACTION_INSTALL_READY)
    val pending =
      PendingIntent.getBroadcast(
        context,
        DOWNLOAD_READY_NOTIFICATION_ID,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    val title = context.getString(R.string.update_ready_title)
    val text = context.getString(R.string.update_ready_text)
    nm.notify(
      DOWNLOAD_READY_NOTIFICATION_ID,
      NotificationUtils.createNotification(context, title, title, text, pending, true),
    )
  }

  private fun cancelDownloadProgress(context: Context) {
    context.getSystemService(NotificationManager::class.java)?.cancel(DOWNLOAD_NOTIFICATION_ID)
  }

  private class WrongPackageException(message: String) : Exception(message)

  private fun installApk(context: Context, apk: File) {
    val info = readArchive(context, apk)
    val apkPackage = info?.packageName
    val kind = AppIdMove.installKind(apkPackage, context.packageName, isSameSigner(context, info))
    when (kind) {
      AppIdMove.InstallKind.REFUSE ->
        throw WrongPackageException("The APK is $apkPackage, and this app is ${context.packageName}")
      AppIdMove.InstallKind.MOVE -> {
        LogUtils.i(TAG, "Installing Backtalk under its new app ID %s", apkPackage)
        mainHandler.post { toast(context, R.string.update_move_installing, Toast.LENGTH_LONG) }
      }
      AppIdMove.InstallKind.UPDATE -> {}
    }
    val installer = context.packageManager.packageInstaller
    // The session names the APK's app ID: this app's for an update, and the new one for a move,
    // which installs as a new app next to this one.
    val params =
      PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
        setAppPackageName(apkPackage)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && apkPackage == context.packageName) {
          // Safe official API for self-updates on Android 12+; if the device/ROM still requires
          // confirmation, Android returns STATUS_PENDING_USER_ACTION and the existing dialog runs.
          setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
      }
    val sessionId = installer.createSession(params)
    try {
      installer.openSession(sessionId).use { session ->
        session.openWrite(APK_FILE_NAME, 0, apk.length()).use { output ->
          apk.inputStream().use { it.copyTo(output) }
          session.fsync(output)
        }
        val intent =
          Intent(context, UpdateReceiver::class.java)
            .setAction(UpdateReceiver.ACTION_INSTALL_STATUS)
            .putExtra(UpdateReceiver.EXTRA_INSTALLED_PACKAGE, apkPackage)
        // The installer fills in the status, so the intent must be mutable.
        val flags =
          PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val statusIntent = PendingIntent.getBroadcast(context, sessionId, intent, flags)
        session.commit(statusIntent.intentSender)
      }
    } catch (e: Exception) {
      installer.abandonSession(sessionId)
      throw e
    }
  }

  /** Reads the app ID and, where Android can, the signing certificates of a downloaded APK. */
  private fun readArchive(context: Context, apk: File): PackageInfo? {
    val flags =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        PackageManager.GET_SIGNING_CERTIFICATES
      } else {
        0
      }
    return context.packageManager.getPackageArchiveInfo(apk.path, flags)
  }

  /**
   * Returns false only if the APK is known to be signed with a different key than this app. When
   * Android cannot read the APK's certificates, the system still checks the key of an update, and
   * the new app checks the old one's key before it takes any settings.
   */
  private fun isSameSigner(context: Context, info: PackageInfo?): Boolean {
    if (info == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
      return true
    }
    val signers = info.signingInfo?.apkContentsSigners
    if (signers.isNullOrEmpty()) {
      return true
    }
    return signers.all {
      context.packageManager.hasSigningCertificate(
        context.packageName,
        it.toByteArray(),
        PackageManager.CERT_INPUT_RAW_X509,
      )
    }
  }

  /** Handles a status update from the install session. */
  fun onInstallStatus(context: Context, intent: Intent) {
    val appContext = context.applicationContext
    val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
    when (status) {
      PackageInstaller.STATUS_PENDING_USER_ACTION -> {
        val confirmIntent =
          IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
        if (confirmIntent == null) {
          toast(appContext, R.string.update_install_failed)
          return
        }
        val service = TalkBackService.getInstance()
        if (service != null) {
          // Present an accessibility overlay dialog so the user taps "Install now" directly
          // (avoids Android 14 / Xiaomi background activity launch blocks). If the user taps
          // "Later" or the dialog cannot be shown, "Install update" remains at top of main menu.
          showInstallReadyOverlayDialog(service, confirmIntent)
          return
        }
        launchConfirmIntent(appContext, confirmIntent)
      }
      // For an update, the system stops Backtalk to replace it, and restarts the service if it
      // was on. A move installs a new app, and this one keeps running until that one is on.
      PackageInstaller.STATUS_SUCCESS -> {
        File(appContext.cacheDir, "update").deleteRecursively()
        appContext
          .getSystemService(NotificationManager::class.java)
          ?.cancel(DOWNLOAD_READY_NOTIFICATION_ID)
        val installed = intent.getStringExtra(UpdateReceiver.EXTRA_INSTALLED_PACKAGE)
        if (installed != null && installed != appContext.packageName) {
          onMoved(appContext, installed)
        }
      }
      PackageInstaller.STATUS_FAILURE_ABORTED -> toast(appContext, R.string.update_install_canceled)
      else -> {
        LogUtils.e(
          TAG,
          "Install failed with status %d: %s",
          status,
          intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
        )
        toast(appContext, R.string.update_install_failed)
      }
    }
  }

  /** Opens the accessibility settings for the newly installed Backtalk, so the user turns it on. */
  private fun onMoved(context: Context, packageName: String) {
    LogUtils.i(TAG, "Installed Backtalk under its new app ID %s", packageName)
    val component = ComponentName(packageName, AppIdMove.SERVICE_CLASS)
    val intents = buildList {
      // The screen for a single service is on Android 12 and later, but Android lets only the
      // system installer open it. Some phones may grant it, so try it when it is granted.
      if (
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
          context.checkSelfPermission(PERMISSION_OPEN_DETAILS) == PackageManager.PERMISSION_GRANTED
      ) {
        add(
          Intent(ACTION_ACCESSIBILITY_DETAILS_SETTINGS)
            .putExtra(Intent.EXTRA_COMPONENT_NAME, component.flattenToString())
        )
      }
      // Otherwise the accessibility settings open, and Pixel phones highlight the new app.
      add(
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).also {
          PreferenceSettingsUtils.attachSettingsHighlightBundle(it, component)
        }
      )
    }
    for (intent in intents) {
      try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        break
      } catch (e: ActivityNotFoundException) {
        LogUtils.w(TAG, "Cannot open %s: %s", intent.action, e)
      } catch (e: SecurityException) {
        LogUtils.w(TAG, "Cannot open %s: %s", intent.action, e)
      }
    }
    mainHandler.postDelayed(
      { toast(context, R.string.update_move_turn_on, Toast.LENGTH_LONG) },
      TOAST_AFTER_SCREEN_DELAY_MS,
    )
  }

  private fun toast(context: Context, @StringRes message: Int, duration: Int = Toast.LENGTH_SHORT) {
    Toast.makeText(context, message, duration).show()
  }
}
