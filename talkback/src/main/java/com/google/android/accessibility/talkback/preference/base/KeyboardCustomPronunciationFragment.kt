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

package com.google.android.accessibility.talkback.preference.base

import android.os.Bundle
import android.text.InputFilter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.preference.Preference
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.keyboard.KeyboardKeyAliasHelper
import com.google.android.accessibility.utils.material.A11yAlertDialogWrapper

/**
 * Lets users manage custom single-character keyboard pronunciations (e.g. b -> bờ, c -> cờ).
 */
class KeyboardCustomPronunciationFragment : TalkbackBaseFragment() {

  override fun getTitle(): CharSequence = getText(R.string.title_pref_keyboard_custom_pronunciation_list)

  override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
    rebuild()
  }

  private fun rebuild() {
    val context = requireContext()
    preferenceManager.setStorageDeviceProtected()
    val screen = preferenceManager.createPreferenceScreen(context)

    screen.addPreference(
      Preference(context).apply {
        title = getString(R.string.keyboard_alias_add)
        summary = getString(R.string.keyboard_alias_add_summary)
        setOnPreferenceClickListener {
          showAddOrEditDialog(existingKey = null, existingPronunciation = null)
          true
        }
      }
    )

    val aliases = KeyboardKeyAliasHelper.getAliasMap(context)
    for ((key, pronunciation) in aliases) {
      screen.addPreference(
        Preference(context).apply {
          title = getString(R.string.keyboard_alias_item_title, key, key.uppercase(), pronunciation)
          summary = getString(R.string.keyboard_alias_item_summary)
          setOnPreferenceClickListener {
            showAddOrEditDialog(existingKey = key, existingPronunciation = pronunciation)
            true
          }
        }
      )
    }

    screen.addPreference(
      Preference(context).apply {
        title = getString(R.string.keyboard_alias_reset)
        setOnPreferenceClickListener {
          KeyboardKeyAliasHelper.resetDefaults(context)
          rebuild()
          true
        }
      }
    )

    preferenceScreen = screen
  }

  private fun showAddOrEditDialog(existingKey: String?, existingPronunciation: String?) {
    val context = requireContext()
    val pad = (16 * resources.displayMetrics.density).toInt()
    val container =
      LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad / 2, pad, pad / 2)
      }

    val keyInput =
      EditText(context).apply {
        hint = getString(R.string.keyboard_alias_key_hint)
        filters = arrayOf(InputFilter.LengthFilter(1))
        setSingleLine(true)
        if (existingKey != null) {
          setText(existingKey)
          isEnabled = false
        }
      }
    val pronunciationInput =
      EditText(context).apply {
        hint = getString(R.string.keyboard_alias_pronunciation_hint)
        setSingleLine(true)
        if (existingPronunciation != null) {
          setText(existingPronunciation)
        }
      }

    container.addView(keyInput)
    container.addView(pronunciationInput)

    val builder =
      A11yAlertDialogWrapper.materialDialogBuilder(context)
        .setTitle(
          if (existingKey == null) R.string.keyboard_alias_add else R.string.keyboard_alias_edit
        )
        .setView(container)
        .setPositiveButton(android.R.string.ok) { _, _ ->
          val keyChar = (existingKey ?: keyInput.text?.toString().orEmpty()).trim()
          val pronunciation = pronunciationInput.text?.toString().orEmpty().trim()
          if (keyChar.length != 1 || pronunciation.isEmpty()) {
            Toast.makeText(context, R.string.keyboard_alias_invalid, Toast.LENGTH_SHORT).show()
          } else {
            KeyboardKeyAliasHelper.putAlias(context, keyChar, pronunciation)
            rebuild()
          }
        }
        .setNegativeButton(android.R.string.cancel, null)

    if (existingKey != null) {
      builder.setNeutralButton(R.string.keyboard_alias_delete) { _, _ ->
        KeyboardKeyAliasHelper.removeAlias(context, existingKey)
        rebuild()
      }
    }

    builder.create().show()
  }
}
