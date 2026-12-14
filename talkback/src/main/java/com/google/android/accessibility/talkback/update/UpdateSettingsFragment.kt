/*
 * Copyright 2026 VieTalk contributors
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

import android.os.Bundle
import android.text.InputType
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import com.google.android.accessibility.material.preference.AccessibilitySuitePreference
import com.google.android.accessibility.material.preference.AccessibilitySuiteSwitchPreference
import com.google.android.accessibility.talkback.BuildConfig
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger
import com.google.android.accessibility.talkback.preference.base.TalkbackBaseFragment

/** Settings screen for manual update checks and configurable automatic update interval. */
class UpdateSettingsFragment : TalkbackBaseFragment() {

  override fun getTitle(): CharSequence = getText(R.string.title_pref_check_for_updates)

  override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
    val context = requireContext()
    val screen = preferenceManager.createPreferenceScreen(context)

    screen.addPreference(
      AccessibilitySuitePreference(context).apply {
        key = getString(R.string.pref_check_for_updates_now_key)
        title = getString(R.string.title_pref_check_for_updates)
        summary = getString(R.string.summary_pref_check_for_updates, BuildConfig.COMMIT_COUNT)
        setOnPreferenceClickListener {
          DiagnosticLogger.logEvent(context, "update_settings", "manual_check_requested")
          activity?.let { Updater.checkManually(it) }
          true
        }
      }
    )

    val autoCheckKey = getString(R.string.pref_auto_update_check_key)
    screen.addPreference(
      AccessibilitySuiteSwitchPreference(context).apply {
        key = autoCheckKey
        setDefaultValue(resources.getBoolean(R.bool.pref_auto_update_check_default))
        title = getString(R.string.title_pref_auto_update_check)
        summary = getString(R.string.summary_pref_auto_update_check)
      }
    )

    val intervalPref =
      EditTextPreference(context).apply {
        key = getString(R.string.pref_auto_update_interval_days_key)
        setDefaultValue(Updater.DEFAULT_CHECK_INTERVAL_DAYS.toString())
        title = getString(R.string.title_pref_auto_update_interval_days)
        dialogTitle = getString(R.string.dialog_title_pref_auto_update_interval_days)
        setOnBindEditTextListener { editText ->
          editText.inputType = InputType.TYPE_CLASS_NUMBER
          editText.setSelection(editText.text?.length ?: 0)
        }
        summaryProvider =
          Preference.SummaryProvider<EditTextPreference> { pref ->
            val days =
              pref.text?.trim()?.toIntOrNull()?.takeIf { it >= 1 }
                ?: Updater.DEFAULT_CHECK_INTERVAL_DAYS
            getString(R.string.summary_pref_auto_update_interval_days, days)
          }
        setOnPreferenceChangeListener { _, newValue ->
          val days = (newValue as? String)?.trim()?.toIntOrNull()
          if (days == null || days < 1) {
            Toast.makeText(context, R.string.error_invalid_update_interval_days, Toast.LENGTH_SHORT)
              .show()
            false
          } else {
            true
          }
        }
      }
    screen.addPreference(intervalPref)

    val notePref = Preference(context).apply {
      key = "pref_update_install_note"
      title = getString(R.string.title_pref_update_install_note)
      summary = getString(R.string.summary_pref_update_install_note)
      isPersistent = false
      isSelectable = false
    }
    screen.addPreference(notePref)

    // Register the complete hierarchy before resolving the dependency key.
    preferenceScreen = screen
    intervalPref.dependency = autoCheckKey
  }
}
