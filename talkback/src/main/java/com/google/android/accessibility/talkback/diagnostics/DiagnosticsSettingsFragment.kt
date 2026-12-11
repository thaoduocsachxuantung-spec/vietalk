/*
 * Copyright (C) 2026 VieTalk contributors
 * Licensed under the Apache License, Version 2.0.
 */
package com.google.android.accessibility.talkback.diagnostics

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.preference.Preference
import com.google.android.accessibility.talkback.HelpAndFeedbackUtils
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.preference.base.TalkbackBaseFragment
import com.google.android.accessibility.utils.material.A11yAlertDialogWrapper

/** Compact diagnostic screen with two viewers and two report actions. */
class DiagnosticsSettingsFragment : TalkbackBaseFragment() {
  private var pendingExportJson: String? = null

  override fun getTitle(): CharSequence = getText(R.string.diagnostics_title)

  override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
    val context = requireContext()
    val screen = preferenceManager.createPreferenceScreen(context)

    screen.addPreference(item(R.string.diagnostics_activity_title) {
      val activity = DiagnosticLogger.readLogs(context, "activity.log")
      val usage = DiagnosticLogger.getUsageSummary(context)
      val content = buildString {
        appendLine("=== NHẬT KÝ HOẠT ĐỘNG ===")
        appendLine(activity.ifBlank { getString(R.string.diagnostics_empty) })
        appendLine()
        appendLine("=== THỐNG KÊ SỬ DỤNG TÍNH NĂNG · 30 NGÀY ===")
        append(usage.ifBlank { getString(R.string.diagnostics_usage_empty) })
      }
      showText(R.string.diagnostics_activity_title, content, true)
    })
    screen.addPreference(item(R.string.diagnostics_incident_title) {
      val incidents = DiagnosticLogger.readIncidentLogs(context)
      showText(
        R.string.diagnostics_incident_title,
        incidents.ifBlank { getString(R.string.diagnostics_empty) },
        false
      )
    })
    screen.addPreference(item(R.string.diagnostics_download_title) { saveReport() })
    screen.addPreference(item(R.string.diagnostics_send_title) {
      HelpAndFeedbackUtils.launchDiagnosticEmail(requireContext())
    })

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

  private fun showText(title: Int, text: String, isActivity: Boolean) {
    A11yAlertDialogWrapper.materialDialogBuilder(requireContext())
      .setTitle(title)
      .setMessage(text)
      .setPositiveButton(R.string.diagnostics_copy) { _, _ -> copyText(text) }
      .setNegativeButton(R.string.diagnostics_delete) { _, _ -> confirmDelete(isActivity) }
      .setNeutralButton(R.string.diagnostics_close, null)
      .create()
      .show()
  }

  private fun copyText(text: String) {
    val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("VieTalk diagnostic log", text))
    Toast.makeText(requireContext(), R.string.diagnostics_copied, Toast.LENGTH_SHORT).show()
  }

  private fun confirmDelete(isActivity: Boolean) {
    A11yAlertDialogWrapper.materialDialogBuilder(requireContext())
      .setTitle(R.string.diagnostics_delete)
      .setMessage(R.string.diagnostics_confirm_clear)
      .setPositiveButton(android.R.string.ok) { _, _ ->
        if (isActivity) {
          DiagnosticLogger.clearActivityAndUsage(requireContext())
        } else {
          DiagnosticLogger.clearIncidentLogs(requireContext())
        }
        Toast.makeText(requireContext(), R.string.diagnostics_cleared, Toast.LENGTH_SHORT).show()
      }
      .setNegativeButton(android.R.string.cancel, null)
      .create()
      .show()
  }

  private fun saveReport() {
    try {
      pendingExportJson = DiagnosticLogger.buildReportJson(requireContext())
      val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "application/json"
        putExtra(Intent.EXTRA_TITLE, "vietalk-diagnostic-report.json")
      }
      startActivityForResult(intent, REQUEST_SAVE_JSON)
    } catch (_: Exception) {
      pendingExportJson = null
      Toast.makeText(requireContext(), R.string.diagnostics_export_failed, Toast.LENGTH_SHORT).show()
    }
  }

  @Deprecated("Deprecated in Android, retained for compatibility with the fragment base class.")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    super.onActivityResult(requestCode, resultCode, data)
    if (requestCode != REQUEST_SAVE_JSON || resultCode != Activity.RESULT_OK) return
    val json = pendingExportJson
    pendingExportJson = null
    val uri: Uri = data?.data ?: return
    if (json == null) return
    try {
      requireContext().contentResolver.openOutputStream(uri)?.use {
        it.write(json.toByteArray(Charsets.UTF_8))
      } ?: throw IllegalStateException("Cannot open destination")
      Toast.makeText(requireContext(), R.string.diagnostics_saved, Toast.LENGTH_SHORT).show()
    } catch (_: Exception) {
      Toast.makeText(requireContext(), R.string.diagnostics_export_failed, Toast.LENGTH_SHORT).show()
    }
  }

  companion object {
    private const val REQUEST_SAVE_JSON = 7314
  }
}
