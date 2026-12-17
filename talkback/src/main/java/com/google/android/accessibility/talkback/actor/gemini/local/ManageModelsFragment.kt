/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at http://www.apache.org/licenses/LICENSE-2.0
 */

package com.google.android.accessibility.talkback.actor.gemini.local

import android.content.Context
import android.net.ConnectivityManager
import android.os.Bundle
import android.text.format.Formatter
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.accessibility.AccessibilityViewCommand
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.actor.gemini.local.LocalModelManager.State
import com.google.android.accessibility.talkback.imagecaption.IconModelDownloadManager
import com.google.android.accessibility.talkback.preference.base.TalkbackBaseFragment
import com.google.android.accessibility.utils.SharedPreferencesUtils

/**
 * The first screen is deliberately an inventory: only installed models are listed here.
 * The catalogue of models that are not installed is opened only by the explicit Add model action.
 */
class ManageModelsFragment : TalkbackBaseFragment() {
  private lateinit var manager: LocalModelManager
  private var shown: List<String> = emptyList()

  private val listener: () -> Unit = { if (isAdded) refresh() }

  public override fun getTitle(): CharSequence = getText(R.string.title_pref_manage_models)

  override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
    manager = LocalModelManager.get(requireContext())
    preferenceScreen = preferenceManager.createPreferenceScreen(requireContext())
    refresh(force = true)
  }

  override fun onStart() {
    super.onStart()
    manager.addListener(listener)
    refresh(force = true)
  }

  override fun onStop() {
    manager.removeListener(listener)
    super.onStop()
  }

  private fun refresh(force: Boolean = false) {
    val context = requireContext()
    val installed = manager.store.installedModels()
    val downloading = manager.state as? State.Downloading
    val failure = manager.state as? State.Failed
    val unfinished =
      manager.store.unfinishedDownloads().filter { downloading?.model != it.first }
    val lightweightKey =
      "lw:${IconModelDownloadManager.isModelReady(context)}:${IconModelDownloadManager.isDownloading()}:${IconModelDownloadManager.isModelToggleEnabled(context)}"
    val snapshot =
      installed.map { "i:${it.id}:${it.id == manager.preferredModel().id}:${isModelEnabled(it)}" } +
        listOf(lightweightKey) +
        unfinished.map { "p:${it.first.id}:${it.second}" } +
        listOfNotNull(
          downloading?.let { "d:${it.model.id}:${it.bytes}" },
          failure?.let { "f:${it.failure.name}" },
        ) + if (manager.state == State.Importing) listOf("importing") else emptyList()
    if (!force && snapshot == shown) return
    shown = snapshot

    val screen = preferenceScreen
    screen.removeAll()
    screen.addPreference(
      info(
        context,
        getString(
          R.string.manage_models_storage_used,
          Formatter.formatShortFileSize(context, manager.store.usedBytes()),
        ),
      )
    )

    // Add is always visible, including on a clean install. It is the only route to the catalogue.
    screen.addPreference(
      action(context, R.string.manage_models_add, R.string.manage_models_add_summary) {
        showCatalogue()
      }.apply { isEnabled = downloading == null && manager.state != State.Importing }
    )

    if (unfinished.isNotEmpty() && downloading == null && manager.state != State.Importing) {
      screen.addPreference(info(context, getString(R.string.manage_models_unfinished_header)))
      unfinished.forEach { (model, bytes) ->
        screen.addPreference(
          action(
            context,
            getString(R.string.manage_models_unfinished, model.name),
            getString(
              R.string.on_device_ai_progress_sizes,
              Formatter.formatShortFileSize(context, bytes),
              Formatter.formatShortFileSize(context, model.sizeBytes),
            ),
          ) { showUnfinishedActions(model, bytes) }
        )
      }
    }

    if (downloading != null) {
      val percent = DownloadProgress.percent(downloading.bytes, downloading.model.sizeBytes)
      screen.addPreference(
        action(
          context,
          getString(R.string.manage_models_downloading, downloading.model.name, percent),
          getString(
            R.string.on_device_ai_progress_sizes,
            Formatter.formatShortFileSize(context, downloading.bytes),
            Formatter.formatShortFileSize(context, downloading.model.sizeBytes),
          ),
        ) { manager.cancelDownload() }
      )
    } else if (manager.state == State.Importing) {
      screen.addPreference(info(context, getString(R.string.pref_on_device_ai_importing)))
    } else if (failure != null) {
      // A failed transfer remains visible here; the catalogue can retry and resume any safe part.
      screen.addPreference(info(context, getString(errorText(failure.failure))))
    }

    screen.addPreference(
      ModelPreference(context) { showLightweightIconModelActions() }.apply {
        title = getString(R.string.icon_priority_lightweight_tflite)
        summary =
          when {
            IconModelDownloadManager.isDownloading() ->
              getString(R.string.summary_lightweight_icon_model_downloading)
            IconModelDownloadManager.isModelReady(context) -> {
              val sizeMb = IconModelDownloadManager.getModelFile(context).length() / (1024.0 * 1024.0)
              val stateSuffix =
                if (IconModelDownloadManager.isModelToggleEnabled(context)) ""
                else " • ${getString(R.string.manage_models_disabled)}"
              getString(R.string.summary_lightweight_icon_model_ready, sizeMb) + stateSuffix
            }
            else -> getString(R.string.summary_lightweight_icon_model_missing)
          }
      }
    )

    if (installed.isEmpty() && !IconModelDownloadManager.isModelReady(context)) {
      screen.addPreference(info(context, getString(R.string.manage_models_empty)))
      return
    }

    for (model in installed) {
      val selected = model.id == manager.preferredModel().id
      screen.addPreference(
        ModelPreference(context) { showInstalledActions(model) }.apply {
          title = model.name
          summary =
            getString(
              R.string.manage_models_installed_summary,
              Formatter.formatShortFileSize(context, model.sizeBytes),
              model.taskType,
              model.purpose,
              model.supportedTasksDescription,
              if (!isModelEnabled(model)) getString(R.string.manage_models_disabled) else if (selected) getString(R.string.manage_models_selected) else "",
            )
        }
      )
    }
  }

  private fun showLightweightIconModelActions() {
    val context = requireContext()
    val ready = IconModelDownloadManager.isModelReady(context)
    val enabled = IconModelDownloadManager.isModelToggleEnabled(context)
    val options = mutableListOf<Pair<String, () -> Unit>>()
    options.add(
      getString(if (enabled) R.string.manage_models_disable else R.string.manage_models_enable) to {
        IconModelDownloadManager.setModelToggleEnabled(context, !enabled)
        refresh(force = true)
      }
    )
    options.add(
      getString(
        if (ready) R.string.title_check_update_now else R.string.manage_models_download
      ) to {
        IconModelDownloadManager.ensureModelOrCheckUpdate(
          context,
          forceCheck = true,
          onStateChanged = {
            activity?.runOnUiThread { if (isAdded) refresh(force = true) }
          },
        )
        refresh(force = true)
      }
    )
    if (ready) {
      options.add(
        getString(R.string.manage_models_delete) to {
          IconModelDownloadManager.deleteModel(context)
          refresh(force = true)
        }
      )
    }
    AlertDialog.Builder(context)
      .setTitle(R.string.icon_priority_lightweight_tflite)
      .setItems(options.map { it.first }.toTypedArray()) { _, which -> options[which].second() }
      .setNegativeButton(R.string.on_device_ai_cancel, null)
      .show()
  }

  private fun showCatalogue() {
    // Keep every not-yet-installed model visible. Incompatible entries remain inspectable,
    // but their details screen deliberately has no download action.
    val candidates = manager.availableModels().filter { !manager.store.isInstalled(it) }
    if (candidates.isEmpty()) {
      AlertDialog.Builder(requireContext())
        .setTitle(R.string.manage_models_catalogue_title)
        .setMessage(R.string.manage_models_catalogue_empty)
        .setPositiveButton(R.string.on_device_ai_cancel, null)
        .show()
      return
    }
    val labels =
      candidates.map {
        val support = manager.support(it)
        val tag = if (it.experimental) "${getString(R.string.manage_models_experimental_tag)} " else ""
        "${it.name} — ${Formatter.formatShortFileSize(requireContext(), it.sizeBytes)}. ${it.taskType}: ${it.purpose} $tag${getString(compatibilityText(support))}"
      }.toTypedArray()
    AlertDialog.Builder(requireContext())
      .setTitle(R.string.manage_models_catalogue_title)
      .setItems(labels) { _, which -> showModelDetails(candidates[which]) }
      .setNegativeButton(R.string.on_device_ai_cancel, null)
      .show()
  }

  /** Present only facts known before download; runtime speed and actual memory use are unknown yet. */
  private fun showModelDetails(model: LocalModel, installed: Boolean = false) {
    val context = requireContext()
    val support = if (installed) manager.runtimeSupport(model) else manager.support(model)
    val message =
      getString(
        R.string.manage_models_model_details,
        model.purpose,
        model.taskType,
        model.note,
        Formatter.formatShortFileSize(context, model.sizeBytes),
        model.minTotalRamGib,
        "LiteRT-LM (.litertlm)",
        model.license,
        model.limitation,
        getString(compatibilityText(support)),
        model.supportedTasksDescription,
        model.runtimeRequirements,
        model.revision.take(8),
        getString(if (model.experimental) R.string.manage_models_experimental_tag else R.string.manage_models_tested_tag),
      )
    val builder =
      AlertDialog.Builder(context)
        .setTitle(model.name)
        .setMessage(message)
        .setNegativeButton(R.string.on_device_ai_cancel, null)
    if (!installed && support == OnDeviceAiSettings.Support.OK) {
      builder.setPositiveButton(R.string.manage_models_download) { _, _ ->
        if (isMetered()) confirmMeteredDownload(model) else manager.startDownload(model)
      }
    }
    builder.show()
  }

  private fun showUnfinishedActions(model: LocalModel, bytes: Long) {
    val actions =
      arrayOf(
        getString(R.string.manage_models_resume),
        getString(R.string.manage_models_discard_partial),
      )
    AlertDialog.Builder(requireContext())
      .setTitle(model.name)
      .setItems(actions) { _, which ->
        when (which) {
          0 -> if (isMetered()) confirmMeteredDownload(model) else manager.startDownload(model)
          1 -> confirmDiscardPartial(model, bytes)
        }
      }
      .setNegativeButton(R.string.on_device_ai_cancel, null)
      .show()
  }

  private fun confirmDiscardPartial(model: LocalModel, bytes: Long) {
    val context = requireContext()
    AlertDialog.Builder(context)
      .setTitle(R.string.manage_models_discard_partial_title)
      .setMessage(
        getString(
          R.string.manage_models_discard_partial_message,
          Formatter.formatShortFileSize(context, bytes),
        )
      )
      .setPositiveButton(R.string.manage_models_discard_partial) { _, _ ->
        manager.discardPartial(model) { deleted ->
          if (!isAdded) return@discardPartial
          Toast.makeText(
            requireContext(),
            getString(
              if (deleted) R.string.manage_models_partial_deleted
              else R.string.manage_models_partial_delete_failed
            ),
            Toast.LENGTH_LONG,
          ).show()
          refresh(force = true)
        }
      }
      .setNegativeButton(R.string.on_device_ai_cancel, null)
      .show()
  }

  private fun showInstalledActions(model: LocalModel) {
    val selected = model.id == manager.preferredModel().id
    val enabled = isModelEnabled(model)
    val actions = mutableListOf<Pair<Int, () -> Unit>>()
    actions.add(R.string.manage_models_details to { showModelDetails(model, installed = true) })
    if (enabled) {
      actions.add(
        R.string.manage_models_disable to {
          setModelEnabled(model, false)
          refresh(force = true)
        }
      )
    } else {
      actions.add(
        R.string.manage_models_enable to {
          setModelEnabled(model, true)
          refresh(force = true)
        }
      )
    }
    if (enabled && !selected) {
      actions.add(
        R.string.manage_models_use to {
          OnDeviceAiSettings.setPreferredModel(
            SharedPreferencesUtils.getSharedPreferences(requireContext()),
            model,
          )
          refresh(force = true)
        }
      )
    }
    actions.add(R.string.manage_models_update to { confirmUpdate(model) })
    actions.add(R.string.manage_models_delete to { confirmDelete(model) })

    AlertDialog.Builder(requireContext())
      .setTitle(model.name)
      .setItems(actions.map { getString(it.first) }.toTypedArray()) { _, which ->
        actions[which].second()
      }
      .setNegativeButton(R.string.on_device_ai_cancel, null)
      .show()
  }

  private fun confirmUpdate(model: LocalModel) {
    val support = manager.support(model)
    if (support != OnDeviceAiSettings.Support.OK) {
      AlertDialog.Builder(requireContext())
        .setTitle(model.name)
        .setMessage(compatibilityText(support))
        .setPositiveButton(R.string.on_device_ai_cancel, null)
        .show()
      return
    }
    AlertDialog.Builder(requireContext())
      .setTitle(getString(R.string.manage_models_update_title, model.name))
      .setMessage(R.string.manage_models_update_message)
      .setPositiveButton(R.string.manage_models_update) { _, _ ->
        if (isMetered()) confirmMeteredDownload(model) else manager.startDownload(model)
      }
      .setNegativeButton(R.string.on_device_ai_cancel, null)
      .show()
  }

  private fun isModelEnabled(model: LocalModel): Boolean =
    OnDeviceAiSettings.isModelEnabled(
      SharedPreferencesUtils.getSharedPreferences(requireContext()),
      model,
    )

  private fun setModelEnabled(model: LocalModel, enabled: Boolean) {
    OnDeviceAiSettings.setModelEnabled(
      SharedPreferencesUtils.getSharedPreferences(requireContext()),
      model,
      enabled,
    )
  }

  private fun confirmDelete(model: LocalModel) {
    val context = requireContext()
    AlertDialog.Builder(context)
      .setTitle(getString(R.string.manage_models_delete_title, model.name))
      .setMessage(
        getString(
          R.string.manage_models_delete_message,
          Formatter.formatShortFileSize(context, model.sizeBytes),
        )
      )
      .setPositiveButton(R.string.manage_models_delete) { _, _ ->
        manager.delete(model) { deleted ->
          if (!isAdded) return@delete
          val message =
            if (deleted) getString(R.string.manage_models_deleted, model.name)
            else getString(R.string.manage_models_delete_failed, model.name)
          Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
          refresh(force = true)
        }
      }
      .setNegativeButton(R.string.on_device_ai_cancel, null)
      .show()
  }

  private fun confirmMeteredDownload(model: LocalModel) {
    AlertDialog.Builder(requireContext())
      .setTitle(R.string.on_device_ai_metered_title)
      .setMessage(R.string.on_device_ai_metered_message)
      .setPositiveButton(R.string.on_device_ai_metered_download) { _, _ ->
        manager.startDownload(model)
      }
      .setNegativeButton(R.string.on_device_ai_cancel, null)
      .show()
  }

  private fun compatibilityText(support: OnDeviceAiSettings.Support): Int =
    when (support) {
      OnDeviceAiSettings.Support.OK -> R.string.manage_models_compat_ok
      OnDeviceAiSettings.Support.UNSUPPORTED_CPU -> R.string.manage_models_compat_cpu
      OnDeviceAiSettings.Support.NOT_ENOUGH_RAM -> R.string.manage_models_compat_ram
      OnDeviceAiSettings.Support.NOT_ENOUGH_STORAGE -> R.string.manage_models_compat_storage
      OnDeviceAiSettings.Support.UNSUPPORTED_ANDROID -> R.string.manage_models_compat_android
    }

  private fun errorText(failure: ModelFiles.Failure): Int =
    when (failure) {
      ModelFiles.Failure.NETWORK -> R.string.on_device_ai_error_network
      ModelFiles.Failure.HTTP -> R.string.on_device_ai_error_http
      ModelFiles.Failure.SIZE_MISMATCH,
      ModelFiles.Failure.HASH_MISMATCH -> R.string.on_device_ai_error_corrupt
      ModelFiles.Failure.STORAGE -> R.string.on_device_ai_error_storage
      ModelFiles.Failure.LOW_SPACE -> R.string.on_device_ai_error_low_space
      ModelFiles.Failure.TIME_LIMIT -> R.string.on_device_ai_error_time_limit
    }

  private fun isMetered(): Boolean =
    (requireContext().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
      .isActiveNetworkMetered

  private fun info(context: Context, text: String) =
    Preference(context).apply {
      isPersistent = false
      isSelectable = false
      layoutResource = R.layout.listitem_2texts
      title = text
    }

  private fun action(context: Context, title: Int, summary: Int, onClick: () -> Unit) =
    action(context, context.getString(title), context.getString(summary), onClick)

  private fun action(context: Context, title: String, summary: String, onClick: () -> Unit) =
    Preference(context).apply {
      isPersistent = false
      layoutResource = R.layout.listitem_2texts
      this.title = title
      this.summary = summary
      setOnPreferenceClickListener {
        onClick()
        true
      }
    }

  /** Give TalkBack an explicit action label rather than announcing a generic row click. */
  private class ModelPreference(context: Context, private val onOpen: () -> Unit) :
    Preference(context) {
    init {
      isPersistent = false
      layoutResource = R.layout.listitem_2texts
      setOnPreferenceClickListener {
        onOpen()
        true
      }
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
      super.onBindViewHolder(holder)
      ViewCompat.replaceAccessibilityAction(
        holder.itemView,
        AccessibilityActionCompat.ACTION_CLICK,
        context.getString(R.string.manage_models_options),
        AccessibilityViewCommand { _, _ ->
          onOpen()
          true
        },
      )
    }
  }
}
