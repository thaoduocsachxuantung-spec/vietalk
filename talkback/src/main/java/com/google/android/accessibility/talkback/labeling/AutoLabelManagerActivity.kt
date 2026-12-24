/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License.
 */

package com.google.android.accessibility.talkback.labeling

import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.imagecaption.CaptionLabelMemory
import com.google.android.accessibility.talkback.virtualscreen.IconLabelCache
import com.google.android.accessibility.talkback.virtualscreen.VirtualScreenCache
import com.google.android.accessibility.utils.preference.BasePreferencesActivity

/**
 * Lists the labels that icon recognition saved on its own. Each one can be edited, which makes it
 * a label the user wrote and keeps recognition from replacing it, or deleted, which keeps
 * recognition from creating it again.
 */
class AutoLabelManagerActivity : BasePreferencesActivity() {

  private sealed class ManagedRow {
    data class IconEntry(val entry: IconLabelCache.ListedEntry) : ManagedRow()
    data class VirtualScreenEntry(val entry: VirtualScreenCache.ListedEntry) : ManagedRow()
  }

  private lateinit var listView: ListView
  private lateinit var emptyView: TextView
  private lateinit var deleteAllButton: Button
  private lateinit var deleteVirtualScreenButton: Button
  private lateinit var adapter: ArrayAdapter<String>
  private var rows: List<ManagedRow> = emptyList()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    emptyView =
      TextView(this).apply {
        setText(R.string.auto_label_manager_empty)
        textSize = 16f
        val padding = (24 * resources.displayMetrics.density).toInt()
        setPadding(padding, padding, padding, padding)
      }
    listView = ListView(this)
    adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, ArrayList<String>())
    listView.adapter = adapter
    listView.setOnItemClickListener { _, _, position, _ ->
      when (val row = rows.getOrNull(position)) {
        is ManagedRow.IconEntry -> showEditDialog(row.entry)
        is ManagedRow.VirtualScreenEntry -> showVirtualScreenDeleteDialog(row.entry)
        null -> Unit
      }
    }
    deleteAllButton =
      Button(this).apply {
        setText(R.string.auto_label_delete_all)
        setOnClickListener { confirmDeleteAllAutoLabels() }
      }
    deleteVirtualScreenButton =
      Button(this).apply {
        setText(R.string.virtual_screen_labels_delete_all)
        setOnClickListener { confirmDeleteAllVirtualScreenLabels() }
      }
    root.addView(
      deleteAllButton,
      LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
      ),
    )
    root.addView(
      deleteVirtualScreenButton,
      LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
      ),
    )
    root.addView(emptyView)
    root.addView(
      listView,
      LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
    )
    super.setContentView(root)
    prepareActionBar(null)
  }

  override fun onResume() {
    super.onResume()
    refresh()
  }

  override fun onOptionsItemSelected(item: MenuItem): Boolean {
    if (item.itemId == android.R.id.home) {
      finish()
      return true
    }
    return super.onOptionsItemSelected(item)
  }

  private fun refresh() {
    val iconEntries = IconLabelCache.listEntries(this)
    val vsEntries = VirtualScreenCache.listEntries(this)
    rows =
      iconEntries.map { ManagedRow.IconEntry(it) } +
        vsEntries.map { ManagedRow.VirtualScreenEntry(it) }
    adapter.clear()
    adapter.addAll(
      rows.map { row ->
        when (row) {
          is ManagedRow.IconEntry -> describe(row.entry)
          is ManagedRow.VirtualScreenEntry ->
            "${row.entry.label}, ${appName(row.entry.packageName)}, ${getString(R.string.virtual_screen_label_source)}"
        }
      }
    )
    adapter.notifyDataSetChanged()
    val hasAutoLabels = iconEntries.any { it.source != IconLabelCache.SOURCE_USER }
    deleteAllButton.visibility =
      if (hasAutoLabels) android.view.View.VISIBLE else android.view.View.GONE
    deleteVirtualScreenButton.visibility =
      if (vsEntries.isNotEmpty()) android.view.View.VISIBLE else android.view.View.GONE
    emptyView.visibility = if (rows.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
    listView.visibility = if (rows.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
  }

  private fun confirmDeleteAllVirtualScreenLabels() {
    AlertDialog.Builder(this)
      .setTitle(R.string.virtual_screen_labels_delete_all)
      .setMessage(R.string.virtual_screen_labels_delete_all_confirm)
      .setPositiveButton(R.string.virtual_screen_labels_delete_all) { _, _ ->
        val count = VirtualScreenCache.listEntries(this).size
        VirtualScreenCache.clearAll(this)
        val msg =
          if (count > 0) getString(R.string.virtual_screen_labels_deleted_all, count)
          else getString(R.string.auto_label_none_to_delete)
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        refresh()
      }
      .setNegativeButton(R.string.auto_label_cancel, null)
      .show()
  }

  private fun showVirtualScreenDeleteDialog(entry: VirtualScreenCache.ListedEntry) {
    AlertDialog.Builder(this)
      .setTitle(appName(entry.packageName))
      .setMessage(entry.label)
      .setPositiveButton(R.string.auto_label_delete) { _, _ ->
        VirtualScreenCache.deleteItem(this, entry.key, entry.itemIndex)
        Toast.makeText(this, R.string.auto_label_deleted, Toast.LENGTH_SHORT).show()
        refresh()
      }
      .setNegativeButton(R.string.auto_label_cancel, null)
      .show()
  }

  private fun confirmDeleteAllAutoLabels() {
    AlertDialog.Builder(this)
      .setTitle(R.string.auto_label_delete_all)
      .setMessage(R.string.auto_label_delete_all_confirm)
      .setPositiveButton(R.string.auto_label_delete_all) { _, _ ->
        val deletedCount = IconLabelCache.deleteAllAutoEntries(this)
        CaptionLabelMemory.clear()
        val msg =
          if (deletedCount > 0) getString(R.string.auto_label_deleted_all, deletedCount)
          else getString(R.string.auto_label_none_to_delete)
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        refresh()
      }
      .setNegativeButton(R.string.auto_label_cancel, null)
      .show()
  }

  /** One line for a screen reader: the label, the app, and where the label came from. */
  private fun describe(entry: IconLabelCache.ListedEntry): String {
    val source =
      getString(
        when {
          entry.source == IconLabelCache.SOURCE_USER -> R.string.auto_label_source_user
          entry.promoted -> R.string.auto_label_source_promoted
          else -> R.string.auto_label_source_auto
        }
      )
    return "${entry.label}, ${appName(entry.packageName)}, $source"
  }

  private fun appName(packageName: String): String =
    try {
      val info = packageManager.getApplicationInfo(packageName, 0)
      packageManager.getApplicationLabel(info).toString()
    } catch (e: PackageManager.NameNotFoundException) {
      packageName
    }

  private fun showEditDialog(entry: IconLabelCache.ListedEntry) {
    if (entry.promoted && entry.source != IconLabelCache.SOURCE_USER) {
      // The label now lives in the manual labels; edit it there.
      AlertDialog.Builder(this)
        .setTitle(appName(entry.packageName))
        .setMessage(getString(R.string.auto_label_promoted_hint, entry.label))
        .setPositiveButton(android.R.string.ok, null)
        .setNeutralButton(R.string.auto_label_delete) { _, _ ->
          IconLabelCache.deleteEntry(this, entry.key)
          CaptionLabelMemory.clear()
          Toast.makeText(this, R.string.auto_label_deleted, Toast.LENGTH_SHORT).show()
          refresh()
        }
        .show()
      return
    }
    val input = EditText(this).apply { setText(entry.label) }
    AlertDialog.Builder(this)
      .setTitle(getString(R.string.auto_label_edit_title) + ": " + appName(entry.packageName))
      .setView(input)
      .setPositiveButton(R.string.auto_label_save) { _, _ ->
        if (IconLabelCache.updateLabel(this, entry.key, input.text.toString())) {
          refresh()
        } else {
          Toast.makeText(this, R.string.auto_label_invalid, Toast.LENGTH_SHORT).show()
        }
      }
      .setNeutralButton(R.string.auto_label_delete) { _, _ ->
        IconLabelCache.deleteEntry(this, entry.key)
        CaptionLabelMemory.clear()
        Toast.makeText(this, R.string.auto_label_deleted, Toast.LENGTH_SHORT).show()
        refresh()
      }
      .setNegativeButton(R.string.auto_label_cancel, null)
      .show()
  }
}
