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

package com.google.android.accessibility.talkback.actor.gemini

import android.text.InputType
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.utils.SharedPreferencesUtils
import com.google.android.accessibility.utils.widget.KeyboardSafeEditText

/** Preference dialog for configuring a global AI System Instruction in Automatic descriptions settings. */
object AiSystemInstructionPreference {

  @JvmStatic
  fun setUp(fragment: PreferenceFragmentCompat) {
    val preference =
      fragment.findPreference<Preference>(ApiKeyRotator.PREF_SYSTEM_INSTRUCTION) ?: return
    updateSummary(preference)
    preference.setOnPreferenceClickListener {
      showDialog(fragment, preference)
      true
    }
  }

  private fun updateSummary(preference: Preference) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(preference.context)
    val current = ApiKeyRotator.getSystemInstruction(prefs)
    preference.summary =
      if (current.isEmpty()) {
        preference.context.getString(R.string.summary_pref_ai_system_instruction_empty)
      } else {
        current
      }
  }

  private fun showDialog(fragment: PreferenceFragmentCompat, preference: Preference) {
    val context = fragment.requireContext()
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val field =
      KeyboardSafeEditText(context).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        isSingleLine = false
        minLines = 3
        maxLines = 6
        setHint(R.string.ai_system_instruction_hint)
        setText(ApiKeyRotator.getSystemInstruction(prefs))
        post { requestFocus() }
      }
    val padding = (20 * context.resources.displayMetrics.density).toInt()
    val container =
      FrameLayout(context).apply {
        setPadding(padding, 0, padding, 0)
        addView(field)
      }
    AlertDialog.Builder(context)
      .setTitle(R.string.title_pref_ai_system_instruction)
      .setMessage(R.string.ai_system_instruction_dialog_message)
      .setView(container)
      .setPositiveButton(R.string.gemini_api_key_save) { _, _ ->
        ApiKeyRotator.setSystemInstruction(prefs, field.text.toString())
        updateSummary(preference)
      }
      .setNeutralButton(R.string.ai_system_instruction_clear) { _, _ ->
        ApiKeyRotator.setSystemInstruction(prefs, "")
        updateSummary(preference)
      }
      .setNegativeButton(android.R.string.cancel, null)
      .show()
  }
}
