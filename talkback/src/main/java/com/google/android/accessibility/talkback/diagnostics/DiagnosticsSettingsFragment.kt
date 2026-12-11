/*
 * Copyright (C) 2026 VieTalk contributors
 * Licensed under the Apache License, Version 2.0.
 */
package com.google.android.accessibility.talkback.diagnostics

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.preference.Preference
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.preference.base.TalkbackBaseFragment
import com.google.android.accessibility.utils.material.A11yAlertDialogWrapper

/** Local viewer and controls for VieTalk's private diagnostic data. */
class DiagnosticsSettingsFragment : TalkbackBaseFragment() {
  override fun getTitle(): CharSequence = getText(R.string.diagnostics_title)

  override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
    val context = requireContext()
    val screen = preferenceManager.createPreferenceScreen(context)

    screen.addPreference(item(R.string.diagnostics_activity_title) {
      showLog(R.string.diagnostics_activity_title, "activity.log")
    })
    screen.addPreference(item(R.string.diagnostics_warning_title) {
      showLog(R.string.diagnostics_warning_title, "warning.log")
    })
    screen.addPreference(item(R.string.diagnostics_error_title) {
      showLog(R.string.diagnostics_error_title, "error.log")
    })
    screen.addPreference(item(R.string.diagnostics_crash_title) {
      showLog(R.string.diagnostics_crash_title, "crash.log")
    })
    screen.addPreference(item(R.string.diagnostics_usage_title) {
      val summary = DiagnosticLogger.getUsageSummary(context)
      showText(R.string.diagnostics_usage_title, summary.ifBlank { getString(R.string.diagnostics_usage_empty) })
    })
    screen.addPreference(item(R.string.diagnostics_export_title) { exportReport() })
    screen.addPreference(item(R.string.diagnostics_clear_logs_title) { confirmClearLogs() })
    screen.addPreference(item(R.string.diagnostics_clear_usage_title) { confirmClearUsage() })

    preferenceScreen = screen
  }

  private fun item(title: Int, action: () -> Unit) =
    Preference(requireContext()).apply {
      setTitle(title)
      setOnPreferenceClickListener {
        action()
        true
      }
    }

  private fun showLog(title: Int, fileName: String) {
    val text = DiagnosticLogger.readLogs(requireContext(), fileName)
    showText(title, text.takeLast(20000).ifBlank { getString(R.string.diagnostics_empty) })
  }

  private fun showText(title: Int, text: String) {
    A11yAlertDialogWrapper.materialDialogBuilder(requireContext())
      .setTitle(title)
      .setMessage(text)
      .setPositiveButton(android.R.string.ok, null)
      .create()
      .show()
  }

  private fun exportReport() {
    try {
      val file = DiagnosticLogger.exportReport(requireContext())
      val uri: Uri = FileProvider.getUriForFile(
        requireContext(),
        requireContext().packageName + ".providers.FileProvider",
        file,
      )
      val send = Intent(Intent.ACTION_SEND).apply {
        type = "application/zip"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = android.content.ClipData.newUri(
          requireContext().contentResolver, "VieTalk diagnostic report", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
      startActivity(Intent.createChooser(send, getString(R.string.diagnostics_export_title)))
    } catch (error: Exception) {
      Toast.makeText(requireContext(), R.string.diagnostics_export_failed, Toast.LENGTH_SHORT).show()
    }
  }

  private fun confirmClearLogs() {
    A11yAlertDialogWrapper.materialDialogBuilder(requireContext())
      .setTitle(R.string.diagnostics_clear_logs_title)
      .setMessage(R.string.diagnostics_confirm_clear)
      .setPositiveButton(android.R.string.ok) { _, _ ->
        DiagnosticLogger.clearLogs(requireContext())
        Toast.makeText(requireContext(), R.string.diagnostics_cleared, Toast.LENGTH_SHORT).show()
      }
      .setNegativeButton(android.R.string.cancel, null)
      .create()
      .show()
  }

  private fun confirmClearUsage() {
    A11yAlertDialogWrapper.materialDialogBuilder(requireContext())
      .setTitle(R.string.diagnostics_clear_usage_title)
      .setMessage(R.string.diagnostics_confirm_clear)
      .setPositiveButton(android.R.string.ok) { _, _ ->
        DiagnosticLogger.clearUsage(requireContext())
        Toast.makeText(requireContext(), R.string.diagnostics_cleared, Toast.LENGTH_SHORT).show()
      }
      .setNegativeButton(android.R.string.cancel, null)
      .create()
      .show()
  }
}
