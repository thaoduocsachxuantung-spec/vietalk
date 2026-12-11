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
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.SwitchPreferenceCompat
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger
import com.google.android.accessibility.talkback.preference.base.TalkbackBaseFragment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Saves all settings to a file, and restores them from one. */
class BackupRestoreFragment : TalkbackBaseFragment() {
  private val createBackup =
    registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
      if (uri != null) {
        writeBackup(uri)
      }
    }

  private val openBackup =
    registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri != null) {
        readBackup(uri)
      }
    }

  public override fun getTitle(): CharSequence = getText(R.string.settings_backup_title)

  override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
    val context = requireContext()
    DiagnosticLogger.trackFeature(context, "backup_restore")
    // Keep auto-backup preferences in the same device-protected store as the service settings.
    preferenceManager.setStorageDeviceProtected()
    val screen = preferenceManager.createPreferenceScreen(context)
    screen.addPreference(
      actionPreference(context, R.string.settings_backup_export, R.string.settings_backup_export_summary) {
        createBackup.launch(SettingsBackup.FILE_NAME)
      }
    )
    screen.addPreference(
      actionPreference(context, R.string.settings_backup_import, R.string.settings_backup_import_summary) {
        openBackup.launch(arrayOf("application/json", "text/plain"))
      }
    )
    screen.addPreference(
      actionPreference(
        context,
        R.string.settings_backup_share_drive,
        R.string.settings_backup_share_drive_summary,
      ) {
        shareBackupToDrive()
      }
    )

    screen.addPreference(
      SwitchPreferenceCompat(context).apply {
        key = AutoBackupManager.PREF_ENABLED
        setDefaultValue(false)
        title = getString(R.string.title_pref_auto_backup)
        summary = getString(R.string.summary_pref_auto_backup)
      }
    )

    screen.addPreference(
      ListPreference(context).apply {
        key = AutoBackupManager.PREF_INTERVAL_DAYS
        setDefaultValue("7")
        title = getString(R.string.title_pref_auto_backup_interval)
        dialogTitle = getString(R.string.title_pref_auto_backup_interval)
        entries = resources.getStringArray(R.array.pref_auto_backup_interval_entries)
        entryValues = resources.getStringArray(R.array.pref_auto_backup_interval_values)
        summary = "%s"
      }
    )

    screen.addPreference(
      actionPreference(
        context,
        R.string.settings_backup_auto_restore,
        R.string.settings_backup_auto_restore_summary,
      ) {
        showAutoBackupRestoreDialog()
      }
    )

    screen.addPreference(
      Preference(context).apply {
        isPersistent = false
        isSelectable = false
        title = getString(R.string.settings_backup_policy_title)
        summary = getString(R.string.settings_backup_policy_summary)
      }
    )
    preferenceScreen = screen
  }

  private fun actionPreference(context: Context, title: Int, summary: Int, onClick: () -> Unit) =
    Preference(context).apply {
      isPersistent = false
      layoutResource = R.layout.listitem_2texts
      setTitle(title)
      setSummary(summary)
      setOnPreferenceClickListener {
        onClick()
        true
      }
    }

  private fun showAutoBackupRestoreDialog() {
    val context = requireContext()
    val backups = AutoBackupManager.listBackups(context)
    if (backups.isEmpty()) {
      toast(R.string.settings_backup_auto_none)
      return
    }
    val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
    val labels = backups.map { fmt.format(Date(it.lastModified())) }.toTypedArray()
    AlertDialog.Builder(context)
      .setTitle(R.string.settings_backup_auto_restore)
      .setItems(labels) { _, which ->
        val json = runCatching { backups[which].readText() }.getOrNull()
        val result =
          if (json == null) SettingsBackup.ImportResult.FAILED
          else SettingsBackup.import(SettingsBackup.stores(context), json)
        when (result) {
          SettingsBackup.ImportResult.FAILED -> toast(R.string.settings_backup_import_failed)
          SettingsBackup.ImportResult.RESTORED -> toast(R.string.settings_backup_import_done)
          SettingsBackup.ImportResult.RESTORED_NEEDS_RESTART -> {
            AlertDialog.Builder(context)
              .setMessage(R.string.settings_backup_import_restart)
              .setPositiveButton(android.R.string.ok, null)
              .show()
          }
        }
      }
      .setNegativeButton(android.R.string.cancel, null)
      .show()
  }

  private fun shareBackupToDrive() {
    val context = requireContext()
    val file = File(context.cacheDir, SettingsBackup.FILE_NAME)
    val ok =
      try {
        file.writeText(SettingsBackup.export(SettingsBackup.stores(context)))
        true
      } catch (_: Exception) {
        false
      }
    if (!ok) {
      toast(R.string.settings_backup_export_failed)
      return
    }
    val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
    val shareIntent =
      Intent(Intent.ACTION_SEND).apply {
        type = "application/json"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, SettingsBackup.FILE_NAME)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
    startActivity(Intent.createChooser(shareIntent, getString(R.string.settings_backup_share_drive)))
  }

  private fun writeBackup(uri: Uri) {
    val context = requireContext()
    val written =
      try {
        context.contentResolver.openOutputStream(uri)?.use {
          it.write(SettingsBackup.export(SettingsBackup.stores(context)).toByteArray())
        } != null
      } catch (_: java.io.IOException) {
        false
      }
    toast(if (written) R.string.settings_backup_export_done else R.string.settings_backup_export_failed)
  }

  private fun readBackup(uri: Uri) {
    val context = requireContext()
    val json =
      try {
        context.contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() }
      } catch (_: java.io.IOException) {
        null
      }
    val result =
      if (json == null) SettingsBackup.ImportResult.FAILED
      else SettingsBackup.import(SettingsBackup.stores(context), json)
    when (result) {
      SettingsBackup.ImportResult.FAILED -> toast(R.string.settings_backup_import_failed)
      SettingsBackup.ImportResult.RESTORED -> toast(R.string.settings_backup_import_done)
      // A dialog, because a toast is gone before a screen reader user has heard all of it.
      SettingsBackup.ImportResult.RESTORED_NEEDS_RESTART ->
        AlertDialog.Builder(context)
          .setTitle(R.string.settings_backup_import_done)
          .setMessage(R.string.settings_backup_import_restart)
          .setPositiveButton(android.R.string.ok, null)
          .show()
    }
  }

  private fun toast(message: Int) {
    Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
  }
}
