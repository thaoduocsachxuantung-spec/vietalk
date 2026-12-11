package com.google.android.accessibility.talkback.actor.gemini

import android.text.InputType
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.utils.SharedPreferencesUtils
import com.google.android.accessibility.utils.widget.KeyboardSafeEditText

/** Dedicated OpenRouter key for translation, kept separate from the optional image/screen AI service. */
object OpenRouterTranslationKeyPreference {
  const val PREF_KEY = "pref_translate_openrouter_api_key"

  @JvmStatic
  fun setUp(fragment: PreferenceFragmentCompat) {
    val preference = fragment.findPreference<Preference>(PREF_KEY) ?: return
    updateSummary(preference)
    preference.setOnPreferenceClickListener {
      val context = fragment.requireContext()
      val prefs = SharedPreferencesUtils.getSharedPreferences(context)
      val field = KeyboardSafeEditText(context).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        isSingleLine = true
        setHint(R.string.ai_service_api_key_hint)
        setText(prefs.getString(PREF_KEY, "") ?: "")
      }
      AlertDialog.Builder(context)
        .setTitle(R.string.title_translate_openrouter_key)
        .setMessage(R.string.summary_translate_openrouter_key)
        .setView(field)
        .setPositiveButton(R.string.gemini_api_key_save) { _, _ ->
          val value = GeminiApiKey.clean(field.text.toString())
          if (value.isBlank()) prefs.edit().remove(PREF_KEY).apply()
          else prefs.edit().putString(PREF_KEY, value).apply()
          updateSummary(preference)
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
      true
    }
  }

  private fun updateSummary(preference: Preference) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(preference.context)
    preference.setSummary(
      if (prefs.getString(PREF_KEY, "").isNullOrBlank()) R.string.summary_translate_openrouter_key_missing
      else R.string.summary_translate_openrouter_key_set
    )
  }
}
