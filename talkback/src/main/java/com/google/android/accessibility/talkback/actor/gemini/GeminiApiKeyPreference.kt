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

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.accessibility.talkback.BuildConfig
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.utils.SharedPreferencesUtils
import com.google.android.accessibility.utils.widget.KeyboardSafeEditText

/** The "Gemini API key" preference in Automatic descriptions settings (supports multiple rotating keys + RPM limit). */
object GeminiApiKeyPreference {

  @JvmStatic
  fun setUp(fragment: PreferenceFragmentCompat) {
    val preference = fragment.findPreference<Preference>(GeminiApiKey.PREF_KEY) ?: return
    updateSummary(preference)
    preference.setOnPreferenceClickListener {
      showDialog(fragment, preference)
      true
    }
  }

  fun refresh(fragment: PreferenceFragmentCompat) {
    fragment.findPreference<Preference>(GeminiApiKey.PREF_KEY)?.let(::updateSummary)
  }

  private fun updateSummary(preference: Preference) {
    val context = preference.context
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val keys = ApiKeyRotator.parseKeys(prefs.getString(GeminiApiKey.PREF_KEY, null))
    val rpm = ApiKeyRotator.getRpmLimit(prefs)
    when {
      AiService.isSetUp(prefs) ->
        preference.setSummary(R.string.summary_pref_gemini_api_key_other_service)
      keys.size > 1 ->
        preference.summary = context.getString(R.string.summary_pref_gemini_multi_keys, keys.size, rpm)
      keys.size == 1 ->
        preference.summary = context.getString(R.string.summary_pref_gemini_single_key_rpm, rpm)
      BuildConfig.GEMINI_API_KEY.isNotBlank() ->
        preference.setSummary(R.string.summary_pref_gemini_api_key_built_in)
      else ->
        preference.setSummary(R.string.summary_pref_gemini_api_key_not_set)
    }
  }

  private fun showDialog(fragment: PreferenceFragmentCompat, preference: Preference) {
    val context = fragment.requireContext()
    val prefs = SharedPreferencesUtils.getSharedPreferences(context)
    val field =
      KeyboardSafeEditText(context).apply {
        inputType =
          InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        isSingleLine = false
        minLines = 3
        maxLines = 6
        setHint(R.string.gemini_api_key_multi_hint)
        setText(GeminiApiKey.rawUserKeys(prefs))
        post { requestFocus() }
      }
    val rpmLabel =
      TextView(context).apply {
        setText(R.string.gemini_api_key_rpm_label)
      }
    val rpmField =
      EditText(context).apply {
        inputType = InputType.TYPE_CLASS_NUMBER
        isSingleLine = true
        setText(ApiKeyRotator.getRpmLimit(prefs).toString())
      }
    val padding = (20 * context.resources.displayMetrics.density).toInt()
    val container =
      LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(padding, 0, padding, 0)
        addView(field)
        addView(rpmLabel)
        addView(rpmField)
      }
    AlertDialog.Builder(context)
      .setTitle(R.string.title_pref_gemini_api_key)
      .setMessage(R.string.gemini_api_key_multi_dialog_message)
      .setView(container)
      .setPositiveButton(R.string.gemini_api_key_save) { _, _ ->
        GeminiApiKey.setUserKey(prefs, field.text.toString())
        val rpm = rpmField.text.toString().toIntOrNull() ?: ApiKeyRotator.DEFAULT_RPM_LIMIT
        ApiKeyRotator.setRpmLimit(prefs, rpm)
        updateSummary(preference)
      }
      .setNeutralButton(R.string.gemini_api_key_get) { _, _ ->
        try {
          fragment.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(GeminiApiKey.GET_KEY_URL))
              .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          )
        } catch (e: ActivityNotFoundException) {
          // No browser.
        }
      }
      .setNegativeButton(android.R.string.cancel, null)
      .show()
  }
}
