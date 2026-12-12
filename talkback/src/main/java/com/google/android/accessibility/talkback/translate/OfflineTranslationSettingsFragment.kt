/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at http://www.apache.org/licenses/LICENSE-2.0
 */

package com.google.android.accessibility.talkback.translate

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.preference.base.TalkbackBaseFragment

/** Lets users install the two requested source-to-Vietnamese offline translation pairs. */
class OfflineTranslationSettingsFragment : TalkbackBaseFragment() {
  private lateinit var manager: OfflineTranslationManager
  private lateinit var chinese: Preference
  private lateinit var english: Preference

  override fun getTitle(): CharSequence = getText(R.string.offline_translate_title)

  override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
    manager = OfflineTranslationManager(requireContext())
    preferenceScreen = preferenceManager.createPreferenceScreen(requireContext())
    chinese = pairPreference(OfflineTranslationManager.Pair.CHINESE_TO_VIETNAMESE)
    english = pairPreference(OfflineTranslationManager.Pair.ENGLISH_TO_VIETNAMESE)
    preferenceScreen.addPreference(chinese)
    preferenceScreen.addPreference(english)
    refreshPair(OfflineTranslationManager.Pair.CHINESE_TO_VIETNAMESE)
    refreshPair(OfflineTranslationManager.Pair.ENGLISH_TO_VIETNAMESE)
  }

  private fun pairPreference(pair: OfflineTranslationManager.Pair) =
    Preference(requireContext()).apply {
      isPersistent = false
      layoutResource = R.layout.listitem_2texts
      setTitle(pair.label)
      summary = getString(R.string.offline_translate_checking)
      setOnPreferenceClickListener {
        manager.isPairReady(pair) { ready ->
          if (!isAdded) return@isPairReady
          if (ready) confirmDelete(pair) else confirmDownload(pair)
        }
        true
      }
    }

  private fun refreshPair(pair: OfflineTranslationManager.Pair) {
    manager.isPairReady(pair) { ready ->
      if (!isAdded) return@isPairReady
      val preference = if (pair == OfflineTranslationManager.Pair.CHINESE_TO_VIETNAMESE) chinese else english
      preference.summary =
        getString(if (ready) R.string.offline_translate_installed_summary else R.string.offline_translate_not_installed_summary)
    }
  }

  private fun confirmDownload(pair: OfflineTranslationManager.Pair) {
    AlertDialog.Builder(requireContext())
      .setTitle(pair.label)
      .setMessage(R.string.offline_translate_download_message)
      .setPositiveButton(R.string.offline_translate_download) { _, _ ->
        manager.downloadPair(pair) { success ->
          if (!isAdded) return@downloadPair
          Toast.makeText(
            requireContext(),
            if (success) R.string.offline_translate_downloaded else R.string.offline_translate_download_failed,
            Toast.LENGTH_LONG,
          ).show()
          refreshPair(pair)
        }
      }
      .setNegativeButton(R.string.on_device_ai_cancel, null)
      .show()
  }

  private fun confirmDelete(pair: OfflineTranslationManager.Pair) {
    AlertDialog.Builder(requireContext())
      .setTitle(R.string.offline_translate_delete_title)
      .setMessage(R.string.offline_translate_delete_message)
      .setPositiveButton(R.string.manage_models_delete) { _, _ ->
        manager.deletePair(pair) { success ->
          if (!isAdded) return@deletePair
          Toast.makeText(
            requireContext(),
            if (success) R.string.offline_translate_deleted else R.string.offline_translate_delete_failed,
            Toast.LENGTH_LONG,
          ).show()
          refreshPair(pair)
        }
      }
      .setNegativeButton(R.string.on_device_ai_cancel, null)
      .show()
  }
}
