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

package com.google.android.accessibility.talkback.actor.gemini.local

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.preference.CheckBoxPreference
import androidx.preference.Preference
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.actor.gemini.AiProviderPreferences
import com.google.android.accessibility.talkback.actor.gemini.local.LocalModelManager.State
import com.google.android.accessibility.talkback.actor.gemini.local.OnDeviceAiSettings.Support
import com.google.android.accessibility.talkback.preference.base.TalkbackBaseFragment
import com.google.android.accessibility.talkback.translate.TranslateSettings
import com.google.android.accessibility.utils.SharedPreferencesUtils

/**
 * Settings for local inference. Model selection and downloads are centralized in the model inventory.
 */
class OnDeviceAiFragment : TalkbackBaseFragment() {
  private lateinit var prefs: SharedPreferences
  private lateinit var manager: LocalModelManager
  private lateinit var enablePref: CheckBoxPreference
  private lateinit var managePref: Preference
  private lateinit var importPref: Preference
  private lateinit var timeoutPref: Preference
  private lateinit var shortPromptsPref: CheckBoxPreference
  private lateinit var gpuPref: CheckBoxPreference
  private lateinit var translationPref: CheckBoxPreference
  private lateinit var imagePriorityPref: Preference
  private lateinit var iconPriorityPref: Preference
  private lateinit var translationPriorityPref: Preference


  private val listener: () -> Unit = { if (isAdded) refresh() }

  private val pickModelFile =
    registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri != null) {
        manager.importFrom(uri) { model ->
          if (isAdded) {
            toast(if (model != null) R.string.on_device_ai_import_done else R.string.on_device_ai_import_failed)
          }
        }
      }
    }

  public override fun getTitle(): CharSequence = getText(R.string.title_pref_on_device_ai)

  override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
    val context = requireContext()
    prefs = SharedPreferencesUtils.getSharedPreferences(context)
    manager = LocalModelManager.get(context)
    val screen = preferenceManager.createPreferenceScreen(context)

    enablePref =
      checkBox(context, OnDeviceAiSettings.PREF_PROVIDER, R.string.pref_on_device_ai_enable) {
        enabled ->
        if (enabled && !manager.isReady()) {
          toast(R.string.pref_on_device_ai_enable_needs_model)
          false
        } else {
          OnDeviceAiSettings.setOnDevice(prefs, enabled)
          true
        }
      }
    // No click listener: one that returns true would stop the preference from opening its fragment.
    managePref =
      Preference(context).apply {
        isPersistent = false
        layoutResource = R.layout.listitem_2texts
        setTitle(R.string.pref_on_device_ai_manage)
        fragment = ManageModelsFragment::class.java.name
      }
    importPref =
      action(context, R.string.pref_on_device_ai_import) {
        pickModelFile.launch(arrayOf("application/octet-stream", "*/*"))
      }
    importPref.setSummary(R.string.pref_on_device_ai_import_summary)
    timeoutPref = action(context, R.string.pref_on_device_ai_timeout) { chooseTimeout() }
    shortPromptsPref =
      checkBox(
        context,
        OnDeviceAiSettings.PREF_SHORT_PROMPTS,
        R.string.pref_on_device_ai_short_prompts,
      ) { short ->
        OnDeviceAiSettings.setShortPrompts(prefs, short)
        true
      }
    shortPromptsPref.setSummary(R.string.pref_on_device_ai_short_prompts_summary)
    translationPref =
      checkBox(context, TranslateSettings.PREF_LOCAL_AI_ENABLED, R.string.pref_on_device_ai_translation_enable) { enabled ->
        prefs.edit().putBoolean(TranslateSettings.PREF_LOCAL_AI_ENABLED, enabled).apply()
        true
      }.apply { setSummary(R.string.pref_on_device_ai_translation_enable_summary) }
    gpuPref =
      checkBox(context, OnDeviceAiSettings.PREF_GPU, R.string.pref_on_device_ai_gpu) { useGpu ->
        OnDeviceAiSettings.setUseGpu(prefs, useGpu)
        true
      }
    gpuPref.setSummary(R.string.pref_on_device_ai_gpu_summary)
    imagePriorityPref = priorityPreference(context, AiProviderPreferences.PREF_IMAGE_DESCRIPTION_PRIORITY, R.string.pref_ai_priority_image)
    iconPriorityPref = priorityPreference(context, AiProviderPreferences.PREF_ICON_DESCRIPTION_PRIORITY, R.string.pref_ai_priority_icon)
    translationPriorityPref = priorityPreference(context, AiProviderPreferences.PREF_TRANSLATION_PRIORITY, R.string.pref_ai_priority_translation)

    listOf(enablePref, translationPref, imagePriorityPref, iconPriorityPref, translationPriorityPref, managePref, importPref, timeoutPref, shortPromptsPref, gpuPref).forEach {
      screen.addPreference(it)
    }
    preferenceScreen = screen
  }

  override fun onStart() {
    super.onStart()
    manager.addListener(listener)
    refresh()
  }

  override fun onStop() {
    manager.removeListener(listener)
    super.onStop()
  }

  private fun refresh() {
    val context = requireContext()
    val model = manager.preferredModel()
    val state = manager.state
    val busy = state is State.Downloading || state == State.Importing

    val support = support(model)
    enablePref.isChecked = OnDeviceAiSettings.isOnDevice(prefs) && manager.isReady()
    translationPref.isChecked = prefs.getBoolean(TranslateSettings.PREF_LOCAL_AI_ENABLED, false)
    translationPref.isEnabled = manager.modelForTask(LocalModelTask.TRANSLATION) != null && manager.isReady()
    updatePrioritySummary(imagePriorityPref, AiProviderPreferences.PREF_IMAGE_DESCRIPTION_PRIORITY)
    updatePrioritySummary(iconPriorityPref, AiProviderPreferences.PREF_ICON_DESCRIPTION_PRIORITY)
    updatePrioritySummary(translationPriorityPref, AiProviderPreferences.PREF_TRANSLATION_PRIORITY)
    // Without a model there is nothing to turn on, so the summary says to get one first.
    enablePref.isEnabled = support == Support.OK && !busy && manager.isReady()
    enablePref.setSummary(
      when {
        support == Support.UNSUPPORTED_CPU -> R.string.pref_on_device_ai_unsupported_cpu
        support == Support.NOT_ENOUGH_RAM -> R.string.pref_on_device_ai_not_enough_ram
        !manager.isReady() -> R.string.pref_on_device_ai_enable_needs_model
        else -> R.string.pref_on_device_ai_enable_summary
      }
    )

    importPref.isEnabled = !busy

    val installedCount = manager.store.installedModels().size
    managePref.summary =
      if (installedCount == 0) {
        context.getString(R.string.pref_on_device_ai_manage_none)
      } else {
        resources.getQuantityString(
          R.plurals.on_device_ai_models_downloaded,
          installedCount,
          installedCount,
        )
      }

  }

  private fun priorityPreference(context: Context, key: String, title: Int): Preference =
    Preference(context).apply {
      isPersistent = false
      layoutResource = R.layout.listitem_2texts
      setTitle(title)
      setOnPreferenceClickListener {
        choosePriority(key)
        true
      }
    }

  private fun updatePrioritySummary(preference: Preference, key: String) {
    val localFirst = AiProviderPreferences.isLocalFirst(prefs, key)
    preference.summary =
      getString(
        R.string.pref_ai_priority_current,
        getString(if (localFirst) R.string.pref_ai_priority_local_first else R.string.pref_ai_priority_api_first),
      )
  }

  private fun choosePriority(key: String) {
    val localFirst = AiProviderPreferences.isLocalFirst(prefs, key)
    val choices = arrayOf(
      getString(R.string.pref_ai_priority_local_first),
      getString(R.string.pref_ai_priority_api_first),
    )
    AlertDialog.Builder(requireContext())
      .setTitle(
        when (key) {
          AiProviderPreferences.PREF_IMAGE_DESCRIPTION_PRIORITY -> R.string.pref_ai_priority_image
          AiProviderPreferences.PREF_ICON_DESCRIPTION_PRIORITY -> R.string.pref_ai_priority_icon
          else -> R.string.pref_ai_priority_translation
        }
      )
      .setSingleChoiceItems(choices, if (localFirst) 0 else 1) { dialog, which ->
        prefs.edit()
          .putString(
            key,
            if (which == 0) AiProviderPreferences.PRIORITY_LOCAL_FIRST
            else AiProviderPreferences.PRIORITY_API_FIRST,
          )
          .apply()
        refresh()
        dialog.dismiss()
      }
      .setNegativeButton(R.string.on_device_ai_cancel, null)
      .show()
  }

  private fun chooseTimeout() {
    val choices = OnDeviceAiSettings.TIMEOUT_CHOICES_SECONDS
    val labels = choices.map { timeoutLabel(it) }.toTypedArray()
    AlertDialog.Builder(requireContext())
      .setTitle(R.string.on_device_ai_choose_timeout)
      .setSingleChoiceItems(labels, choices.indexOf(OnDeviceAiSettings.timeoutSeconds(prefs))) {
        dialog,
        which ->
        OnDeviceAiSettings.setTimeoutSeconds(prefs, choices[which])
        refresh()
        dialog.dismiss()
      }
      .setNegativeButton(R.string.on_device_ai_cancel, null)
      .show()
  }

  private fun timeoutLabel(seconds: Int): String {
    val minutes = seconds / 60
    return resources.getQuantityString(R.plurals.on_device_ai_timeout_minutes, minutes, minutes)
  }

  private fun checkBox(
    context: Context,
    key: String,
    title: Int,
    onChange: (Boolean) -> Boolean,
  ) =
    CheckBoxPreference(context).apply {
      this.key = key
      isPersistent = false
      layoutResource = R.layout.listitem_2texts
      setTitle(title)
      setOnPreferenceChangeListener { _, newValue -> onChange(newValue as Boolean) }
    }

  private fun action(context: Context, title: Int, onClick: () -> Unit) =
    Preference(context).apply {
      isPersistent = false
      layoutResource = R.layout.listitem_2texts
      setTitle(title)
      setOnPreferenceClickListener {
        onClick()
        true
      }
    }

  /**
   * Whether this phone can run [model]. The developer setting to ignore memory limits lets any
   * model be chosen, to test what happens when Android stops it.
   */
  private fun support(model: LocalModel): Support =
    manager.support(model).let {
      if (it == Support.NOT_ENOUGH_RAM && OnDeviceAiSettings.ignoreMemoryLimits(prefs)) {
        Support.OK
      } else {
        it
      }
    }

  private fun toast(message: Int) {
    Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
  }
}
