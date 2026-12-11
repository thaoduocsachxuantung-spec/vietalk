package com.google.android.accessibility.talkback.actor.gemini

import android.text.InputType
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.utils.SharedPreferencesUtils
import com.google.android.accessibility.utils.widget.KeyboardSafeEditText

/** Shared OpenRouter API-key pool for all VieTalk AI features. */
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
        inputType =
          InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        isSingleLine = false
        minLines = 3
        maxLines = 6
        setHint(R.string.openrouter_api_key_multi_hint)
        setText(ApiKeyRotator.parseKeys(prefs.getString(PREF_KEY, "")).joinToString("\\n"))
        post { requestFocus() }
      }
      AlertDialog.Builder(context)
        .setTitle(R.string.title_translate_openrouter_key)
        .setMessage(R.string.summary_translate_openrouter_key)
        .setView(field)
        .setPositiveButton(R.string.gemini_api_key_save) { _, _ ->
          val keys = ApiKeyRotator.parseKeys(field.text.toString())
          if (keys.isEmpty()) prefs.edit().remove(PREF_KEY).apply()
          else prefs.edit().putString(PREF_KEY, keys.joinToString("\\n")).apply()
          updateSummary(preference)
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
      true
    }
  }

  @JvmStatic
  fun refresh(fragment: PreferenceFragmentCompat) {
    fragment.findPreference<Preference>(PREF_KEY)?.let(::updateSummary)
  }

  private fun updateSummary(preference: Preference) {
    val prefs = SharedPreferencesUtils.getSharedPreferences(preference.context)
    val count = ApiKeyRotator.parseKeys(prefs.getString(PREF_KEY, "")).size
    if (count == 0) {
      preference.setSummary(R.string.summary_translate_openrouter_key_missing)
    } else {
      preference.summary = preference.context.getString(R.string.summary_translate_openrouter_key_set, count)
    }
  }
}
