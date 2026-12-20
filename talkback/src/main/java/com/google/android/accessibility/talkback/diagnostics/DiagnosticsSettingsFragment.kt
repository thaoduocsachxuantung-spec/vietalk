/*
 * Copyright (C) 2026 VieTalk contributors
 * Licensed under the Apache License, Version 2.0.
 */
package com.google.android.accessibility.talkback.diagnostics

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.preference.Preference
import com.google.android.accessibility.talkback.HelpAndFeedbackUtils
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.preference.base.TalkbackBaseFragment
import com.google.android.accessibility.utils.material.A11yAlertDialogWrapper

/** Compact diagnostic screen with bounded viewers and background report generation. */
class DiagnosticsSettingsFragment : TalkbackBaseFragment() {
  private var pendingExportJson: String? = null
  private val mainHandler = Handler(Looper.getMainLooper())

  private val createReport =
    registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
      val json = pendingExportJson
      pendingExportJson = null
      if (uri != null && json != null) {
        writeReport(uri, json)
      }
    }

  override fun getTitle(): CharSequence = getText(R.string.diagnostics_title)

  override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
    val context = requireContext()
    val screen = preferenceManager.createPreferenceScreen(context)

    screen.addPreference(item(R.string.diagnostics_activity_title) {
      loadActivityLogs()
    })
    screen.addPreference(item(R.string.diagnostics_incident_title) {
      loadIncidentLogs()
    })
    screen.addPreference(item(R.string.diagnostics_download_title) { saveReport() })
    screen.addPreference(item(R.string.diagnostics_send_title) { showSendOptions() })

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

  private fun loadActivityLogs() {
    val app = requireContext().applicationContext
    Thread({
      val activity = DiagnosticLogger.readLogs(app, "activity.log", MAX_VIEWER_CHARS + 1)
      val usage = DiagnosticLogger.getUsageSummary(app)
      val content = buildString {
        appendLine("=== NHẬT KÝ HOẠT ĐỘNG ===")
        appendLine(activity.ifBlank { app.getString(R.string.diagnostics_empty) })
        appendLine()
        appendLine("=== THỐNG KÊ SỬ DỤNG TÍNH NĂNG · 30 NGÀY ===")
        append(usage.ifBlank { app.getString(R.string.diagnostics_usage_empty) })
      }.let { boundedViewer(it, app.getString(R.string.diagnostics_viewer_truncated)) }
      mainHandler.post {
        if (isAdded) showText(R.string.diagnostics_activity_title, content, true)
      }
    }, "VieTalk-ActivityLogViewer").start()
  }

  private fun loadIncidentLogs() {
    val app = requireContext().applicationContext
    Thread({
      val content = boundedViewer(
        DiagnosticLogger.readIncidentLogs(app)
          .ifBlank { app.getString(R.string.diagnostics_empty) },
        app.getString(R.string.diagnostics_viewer_truncated)
      )
      mainHandler.post {
        if (isAdded) showText(R.string.diagnostics_incident_title, content, false)
      }
    }, "VieTalk-IncidentLogViewer").start()
  }

  private fun boundedViewer(value: String, truncatedLabel: String): String =
    if (value.length > MAX_VIEWER_CHARS) {
      value.take(MAX_VIEWER_CHARS) + "\n\n" + truncatedLabel
    } else {
      value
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

  private fun showSendOptions() {
    A11yAlertDialogWrapper.materialDialogBuilder(requireContext())
      .setTitle(R.string.diagnostics_send_title)
      .setMessage(R.string.diagnostics_send_options_message)
      .setPositiveButton(R.string.diagnostics_send_recent) { _, _ ->
        HelpAndFeedbackUtils.launchDiagnosticEmailRecent12h(requireContext())
      }
      .setNeutralButton(R.string.diagnostics_send_full_attachment) { _, _ ->
        HelpAndFeedbackUtils.launchDiagnosticEmailFullAttachment(requireContext())
      }
      .setNegativeButton(android.R.string.cancel, null)
      .create()
      .show()
  }

  private fun saveReport() {
    val app = requireContext().applicationContext
    Thread({
      val json = runCatching { DiagnosticLogger.buildReportJson(app) }.getOrNull()
      mainHandler.post {
        if (!isAdded) return@post
        if (json == null) {
          Toast.makeText(requireContext(), R.string.diagnostics_export_failed, Toast.LENGTH_SHORT).show()
        } else {
          pendingExportJson = json
          createReport.launch("vietalk-diagnostic-report.json")
        }
      }
    }, "VieTalk-DiagnosticExport").start()
  }

  private fun writeReport(uri: Uri, json: String) {
    val app = requireContext().applicationContext
    Thread({
      val saved = runCatching {
        app.contentResolver.openOutputStream(uri)?.use {
          it.write(json.toByteArray(Charsets.UTF_8))
        } ?: throw IllegalStateException("Cannot open destination")
      }.isSuccess
      mainHandler.post {
        if (isAdded) {
          Toast.makeText(
            requireContext(),
            if (saved) R.string.diagnostics_saved else R.string.diagnostics_export_failed,
            Toast.LENGTH_SHORT
          ).show()
        }
      }
    }, "VieTalk-DiagnosticFileWriter").start()
  }

  companion object {
    private const val MAX_VIEWER_CHARS = 100_000
  }
}
