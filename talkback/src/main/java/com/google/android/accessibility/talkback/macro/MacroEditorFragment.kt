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
import android.text.InputType
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.CheckBoxPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.preference.base.TalkbackBaseFragment

/** Editor screen for a single [Macro]: name, app scope, and ordered numbered steps. */
class MacroEditorFragment : TalkbackBaseFragment() {

  private var macroId: String = ""

  override fun getTitle(): CharSequence {
    val macro = context?.let { MacroStore.getById(it, macroId) }
    return macro?.name ?: getText(R.string.title_pref_macros)
  }

  override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
    macroId = arguments?.getString(ARG_MACRO_ID).orEmpty()
    rebuild()
  }

  private fun currentMacro(): Macro? = context?.let { MacroStore.getById(it, macroId) }

  private fun rebuild() {
    val context = requireContext()
    val macro = currentMacro()
    if (macro == null) {
      parentFragmentManager.popBackStack()
      return
    }
    activity?.title = macro.name

    val screen = preferenceManager.createPreferenceScreen(context)

    screen.addPreference(
      Preference(context).apply {
        title = getString(R.string.macro_field_name)
        summary = macro.name
        setOnPreferenceClickListener {
          showEditNameDialog(macro)
          true
        }
      }
    )

    screen.addPreference(
      Preference(context).apply {
        title = getString(R.string.macro_field_packages)
        summary =
          if (macro.appPackages.isEmpty()) {
            getString(R.string.macro_scope_all_apps)
          } else {
            macro.appPackages.joinToString(", ")
          }
        setOnPreferenceClickListener {
          showEditPackagesDialog(macro)
          true
        }
      }
    )

    screen.addPreference(
      CheckBoxPreference(context).apply {
        title = getString(R.string.macro_field_show_in_main_menu)
        summary = getString(R.string.macro_field_show_in_main_menu_summary)
        isPersistent = false
        isChecked = macro.showInMainMenu
        setOnPreferenceChangeListener { _, newValue ->
          val checked = newValue as? Boolean ?: false
          MacroStore.save(context, macro.copy(showInMainMenu = checked))
          true
        }
      }
    )

    val stepsCategory =
      PreferenceCategory(context).apply {
        title = getString(R.string.macro_steps_category)
      }
    screen.addPreference(stepsCategory)

    if (macro.steps.isEmpty()) {
      stepsCategory.addPreference(
        Preference(context).apply {
          title = getString(R.string.macro_no_steps)
          isSelectable = false
        }
      )
    } else {
      macro.steps.forEachIndexed { index, step ->
        val stepTitle = getString(R.string.macro_step_numbered_title, index + 1, getString(step.type.labelRes))
        val detailParts = ArrayList<String>()
        if (step.type.needsTargetLabels() && step.targetLabels.isNotBlank()) {
          detailParts.add(step.targetLabels)
        }
        if (step.type.needsInputText() && step.inputText.isNotBlank()) {
          detailParts.add("\"${step.inputText}\"")
        }
        detailParts.add(getString(R.string.macro_step_delay_summary, step.delayAfterMs))
        if (step.onSuccess == MacroSuccessAction.STOP) {
          detailParts.add(getString(R.string.macro_on_success_stop))
        }
        if (step.onFailure == MacroFailureAction.CONTINUE) {
          detailParts.add(getString(R.string.macro_on_failure_continue))
        }
        stepsCategory.addPreference(
          Preference(context).apply {
            title = stepTitle
            summary = detailParts.joinToString(" • ")
            setOnPreferenceClickListener {
              showStepDialog(macro, index, step)
              true
            }
          }
        )
      }
    }

    stepsCategory.addPreference(
      Preference(context).apply {
        title = getString(R.string.macro_add_step)
        summary = getString(R.string.macro_add_step_summary, MacroStep.DEFAULT_DELAY_MS)
        setOnPreferenceClickListener {
          showStepDialog(
            macro,
            editIndex = null,
            initial = MacroStep(type = MacroStepType.CLICK_LABEL, delayAfterMs = MacroStep.DEFAULT_DELAY_MS),
          )
          true
        }
      }
    )

    screen.addPreference(
      Preference(context).apply {
        title = getString(R.string.macro_delete)
        setOnPreferenceClickListener {
          confirmDeleteMacro(macro)
          true
        }
      }
    )

    preferenceScreen = screen
  }

  private fun showEditNameDialog(macro: Macro) {
    val context = requireContext()
    val input = EditText(context).apply { setText(macro.name) }
    AlertDialog.Builder(context)
      .setTitle(R.string.macro_field_name)
      .setView(wrapDialogPadding(input))
      .setPositiveButton(android.R.string.ok) { _, _ ->
        val updated = input.text.toString().trim()
        if (updated.isNotEmpty()) {
          MacroStore.save(context, macro.copy(name = updated))
          rebuild()
        }
      }
      .setNegativeButton(android.R.string.cancel, null)
      .show()
  }

  private fun showEditPackagesDialog(macro: Macro) {
    val context = requireContext()
    val input =
      EditText(context).apply {
        hint = getString(R.string.macro_packages_hint)
        setText(macro.appPackages.joinToString(", "))
      }
    AlertDialog.Builder(context)
      .setTitle(R.string.macro_field_packages)
      .setView(wrapDialogPadding(input))
      .setPositiveButton(android.R.string.ok) { _, _ ->
        val pkgs =
          input.text
            .toString()
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        MacroStore.save(context, macro.copy(appPackages = pkgs))
        rebuild()
      }
      .setNegativeButton(android.R.string.cancel, null)
      .show()
  }

  private fun showStepDialog(macro: Macro, editIndex: Int?, initial: MacroStep) {
    val context = requireContext()
    val pad = (16 * resources.displayMetrics.density).toInt()
    val layout =
      LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad / 2, pad, 0)
      }

    val types = MacroStepType.entries
    val typeSpinner =
      Spinner(context).apply {
        adapter =
          ArrayAdapter(
            context,
            android.R.layout.simple_spinner_dropdown_item,
            types.map { getString(it.labelRes) },
          )
        setSelection(types.indexOf(initial.type).coerceAtLeast(0))
      }

    val labelsTitle = TextView(context).apply { text = getString(R.string.macro_step_labels_hint) }
    val labelsInput =
      EditText(context).apply {
        hint = "Gửi tin nhắn | Gửi | id:pkg:id/btn"
        setText(initial.targetLabels)
      }

    val textTitle = TextView(context).apply { text = getString(R.string.macro_step_input_text_hint) }
    val textInput = EditText(context).apply { setText(initial.inputText) }

    val delayTitle = TextView(context).apply { text = getString(R.string.macro_step_delay_hint) }
    val delayInput =
      EditText(context).apply {
        inputType = InputType.TYPE_CLASS_NUMBER
        setText(initial.delayAfterMs.toString())
      }

    val autoScrollCheck =
      CheckBox(context).apply {
        text = getString(R.string.macro_step_auto_scroll)
        isChecked = initial.autoScroll
      }

    val exactMatchCheck =
      CheckBox(context).apply {
        text = getString(R.string.macro_step_exact_match_only)
        isChecked = initial.exactMatchOnly
      }

    val stepPackagesTitle =
      TextView(context).apply { text = getString(R.string.macro_step_app_packages_hint) }
    val stepPackagesInput =
      EditText(context).apply {
        hint = "com.ss.android.ugc.trill, com.facebook.katana"
        setText(initial.appPackages.joinToString(", "))
      }

    val successTitle = TextView(context).apply { text = getString(R.string.macro_on_success_label) }
    val successOptions = MacroSuccessAction.entries
    val successSpinner =
      Spinner(context).apply {
        adapter =
          ArrayAdapter(
            context,
            android.R.layout.simple_spinner_dropdown_item,
            successOptions.map { getString(it.labelRes) },
          )
        setSelection(successOptions.indexOf(initial.onSuccess).coerceAtLeast(0))
      }

    val failureTitle = TextView(context).apply { text = getString(R.string.macro_on_failure_label) }
    val failureOptions = MacroFailureAction.entries
    val failureSpinner =
      Spinner(context).apply {
        adapter =
          ArrayAdapter(
            context,
            android.R.layout.simple_spinner_dropdown_item,
            failureOptions.map { getString(it.labelRes) },
          )
        setSelection(failureOptions.indexOf(initial.onFailure).coerceAtLeast(0))
      }

    fun updateVisibility(type: MacroStepType) {
      val showLabels = type.needsTargetLabels()
      labelsTitle.visibility = if (showLabels) View.VISIBLE else View.GONE
      labelsInput.visibility = if (showLabels) View.VISIBLE else View.GONE

      val showText = type.needsInputText()
      textTitle.visibility = if (showText) View.VISIBLE else View.GONE
      textInput.visibility = if (showText) View.VISIBLE else View.GONE

      autoScrollCheck.visibility = if (type.supportsAutoScroll()) View.VISIBLE else View.GONE
      exactMatchCheck.visibility = if (showLabels) View.VISIBLE else View.GONE

      val showBranch = type.supportsBranching()
      successTitle.visibility = if (showBranch) View.VISIBLE else View.GONE
      successSpinner.visibility = if (showBranch) View.VISIBLE else View.GONE
      failureTitle.visibility = if (showBranch) View.VISIBLE else View.GONE
      failureSpinner.visibility = if (showBranch) View.VISIBLE else View.GONE
    }

    typeSpinner.onItemSelectedListener =
      object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
          updateVisibility(types[pos])
        }

        override fun onNothingSelected(parent: AdapterView<*>?) {}
      }
    updateVisibility(initial.type)

    listOf(
        typeSpinner,
        labelsTitle,
        labelsInput,
        textTitle,
        textInput,
        delayTitle,
        delayInput,
        autoScrollCheck,
        exactMatchCheck,
        stepPackagesTitle,
        stepPackagesInput,
        successTitle,
        successSpinner,
        failureTitle,
        failureSpinner,
      )
      .forEach { layout.addView(it) }

    val scroll = ScrollView(context).apply { addView(layout) }

    val builder =
      AlertDialog.Builder(context)
        .setTitle(
          if (editIndex == null) getString(R.string.macro_add_step)
          else getString(R.string.macro_edit_step_title, editIndex + 1)
        )
        .setView(scroll)
        .setPositiveButton(R.string.macro_save_step) { _, _ ->
          val chosenType = types[typeSpinner.selectedItemPosition]
          val delay =
            delayInput.text.toString().trim().toLongOrNull()?.coerceAtLeast(0L)
              ?: MacroStep.DEFAULT_DELAY_MS
          val stepPackages =
            stepPackagesInput.text
              .toString()
              .split(",")
              .map { it.trim() }
              .filter { it.isNotEmpty() }
          val newStep =
            MacroStep(
              type = chosenType,
              targetLabels = labelsInput.text.toString().trim(),
              inputText = textInput.text.toString(),
              autoScroll = autoScrollCheck.isChecked,
              exactMatchOnly = exactMatchCheck.isChecked,
              delayAfterMs = delay,
              onSuccess = successOptions[successSpinner.selectedItemPosition],
              onFailure = failureOptions[failureSpinner.selectedItemPosition],
              appPackages = stepPackages,
            )
          val updatedSteps = macro.steps.toMutableList()
          if (editIndex == null) {
            updatedSteps.add(newStep)
          } else {
            updatedSteps[editIndex] = newStep
          }
          MacroStore.save(context, macro.copy(steps = updatedSteps))
          rebuild()
        }
        .setNegativeButton(android.R.string.cancel, null)

    if (editIndex != null) {
      builder.setNeutralButton(R.string.macro_step_actions_more) { _, _ ->
        showStepOrderAndDeleteDialog(macro, editIndex)
      }
    }
    builder.show()
  }

  private fun showStepOrderAndDeleteDialog(macro: Macro, index: Int) {
    val context = requireContext()
    val actions = ArrayList<String>()
    val handlers = ArrayList<() -> Unit>()

    if (index > 0) {
      actions.add(getString(R.string.macro_step_move_up))
      handlers.add {
        val list = macro.steps.toMutableList()
        val item = list.removeAt(index)
        list.add(index - 1, item)
        MacroStore.save(context, macro.copy(steps = list))
        rebuild()
      }
    }
    if (index < macro.steps.lastIndex) {
      actions.add(getString(R.string.macro_step_move_down))
      handlers.add {
        val list = macro.steps.toMutableList()
        val item = list.removeAt(index)
        list.add(index + 1, item)
        MacroStore.save(context, macro.copy(steps = list))
        rebuild()
      }
    }
    actions.add(getString(R.string.macro_step_delete))
    handlers.add {
      val list = macro.steps.toMutableList()
      list.removeAt(index)
      MacroStore.save(context, macro.copy(steps = list))
      rebuild()
    }

    AlertDialog.Builder(context)
      .setTitle(getString(R.string.macro_edit_step_title, index + 1))
      .setItems(actions.toTypedArray()) { _, which -> handlers[which]() }
      .show()
  }

  private fun confirmDeleteMacro(macro: Macro) {
    val context = requireContext()
    AlertDialog.Builder(context)
      .setTitle(R.string.macro_delete)
      .setMessage(getString(R.string.macro_delete_confirm, macro.name))
      .setPositiveButton(android.R.string.ok) { _, _ ->
        MacroStore.delete(context, macro.id)
        parentFragmentManager.popBackStack()
      }
      .setNegativeButton(android.R.string.cancel, null)
      .show()
  }

  private fun wrapDialogPadding(view: View): View {
    val context = requireContext()
    val pad = (20 * resources.displayMetrics.density).toInt()
    return LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(pad, pad / 2, pad, 0)
      addView(view)
    }
  }

  companion object {
    const val ARG_MACRO_ID = "macro_id"
  }
}
