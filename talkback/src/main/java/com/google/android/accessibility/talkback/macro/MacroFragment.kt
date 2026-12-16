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

package com.google.android.accessibility.talkback.macro

import android.os.Bundle
import android.widget.EditText
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.SwitchPreferenceCompat
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.preference.base.TalkbackBaseFragment

/** Settings screen listing all user-defined and built-in macros. */
class MacroFragment : TalkbackBaseFragment() {

  override fun getTitle(): CharSequence = getText(R.string.title_pref_macros)

  override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
    rebuild()
  }

  override fun onResume() {
    super.onResume()
    rebuild()
  }

  private fun rebuild() {
    val context = requireContext()
    val screen = preferenceManager.createPreferenceScreen(context)

    val createPref =
      Preference(context).apply {
        title = getString(R.string.macro_create_new)
        summary = getString(R.string.macro_create_new_summary)
        setOnPreferenceClickListener {
          showCreateMacroDialog()
          true
        }
      }
    screen.addPreference(createPref)

    val recordPref =
      Preference(context).apply {
        val isRecording = MacroRecorder.isRecording()
        title =
          getString(
            if (isRecording) R.string.macro_stop_recording else R.string.macro_start_recording
          )
        summary = getString(R.string.macro_start_recording_summary)
        setOnPreferenceClickListener {
          if (MacroRecorder.isRecording()) {
            MacroRecorder.stopAndOpenEditor(context)
          } else {
            MacroRecorder.start(context)
            activity?.finish()
          }
          true
        }
      }
    screen.addPreference(recordPref)

    val listCategory =
      PreferenceCategory(context).apply {
        title = getString(R.string.macro_list_category)
      }
    screen.addPreference(listCategory)

    val macros = MacroStore.getAll(context)
    if (macros.isEmpty()) {
      listCategory.addPreference(
        Preference(context).apply {
          title = getString(R.string.macro_empty_list)
          isSelectable = false
        }
      )
    } else {
      for (macro in macros) {
        val scopeLabel =
          if (macro.appPackages.isEmpty()) {
            getString(R.string.macro_scope_all_apps)
          } else {
            macro.appPackages.joinToString(", ")
          }
        val pref =
          Preference(context).apply {
            title = macro.name
            summary = getString(R.string.macro_item_summary, macro.steps.size, scopeLabel)
            fragment = MacroEditorFragment::class.java.name
            extras.putString(MacroEditorFragment.ARG_MACRO_ID, macro.id)
          }
        listCategory.addPreference(pref)
      }
    }

    preferenceScreen = screen
  }

  private fun showCreateMacroDialog() {
    val context = requireContext()
    val container =
      LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val pad = (20 * resources.displayMetrics.density).toInt()
        setPadding(pad, pad / 2, pad, 0)
      }
    val nameInput =
      EditText(context).apply {
        hint = getString(R.string.macro_name_hint)
      }
    val pkgInput =
      EditText(context).apply {
        hint = getString(R.string.macro_packages_hint)
      }
    container.addView(nameInput)
    container.addView(pkgInput)

    AlertDialog.Builder(context)
      .setTitle(R.string.macro_create_new)
      .setView(container)
      .setPositiveButton(android.R.string.ok) { _, _ ->
        val name = nameInput.text.toString().trim()
        if (name.isEmpty()) return@setPositiveButton
        val packages =
          pkgInput.text
            .toString()
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val macro = Macro(name = name, appPackages = packages, steps = emptyList())
        MacroStore.save(context, macro)
        rebuild()
      }
      .setNegativeButton(android.R.string.cancel, null)
      .show()
  }
}
