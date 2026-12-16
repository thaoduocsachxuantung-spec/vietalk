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

import android.app.AlertDialog
import android.content.Intent
import android.view.Menu
import android.view.WindowManager
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.Pipeline
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.TalkBackService
import com.google.android.accessibility.talkback.contextmenu.ContextMenuItem
import com.google.android.accessibility.talkback.contextmenu.ContextMenuItem.DeferredType
import com.google.android.accessibility.talkback.contextmenu.ListSubMenu
import com.google.android.accessibility.talkback.focusmanagement.AccessibilityFocusMonitor
import com.google.android.accessibility.talkback.preference.TalkBackPreferencesActivity
import com.google.android.accessibility.talkback.utils.BackgroundActivityLauncher
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED
import com.google.android.accessibility.utils.material.A11yAlertDialogWrapper
import com.google.android.accessibility.utils.preference.PreferencesActivity

/** Wires macros into the Backtalk menu and gesture-triggered macro picker dialog. */
object MacroMenuHelper {

  @JvmStatic
  fun getMacrosForCurrentApp(service: TalkBackService): List<Macro> {
    val pkg = service.rootInActiveWindow?.packageName
    return MacroStore.getForPackage(service, pkg)
  }

  @JvmStatic
  fun populateSubMenu(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    focusMonitor: AccessibilityFocusMonitor?,
    subMenu: ListSubMenu,
  ): Boolean {
    val pkg = service.rootInActiveWindow?.packageName
    val macros = MacroStore.getForPackage(service, pkg)
    for (macro in macros) {
      val item: ContextMenuItem =
        subMenu.add(0, Menu.NONE, Menu.NONE, macro.name)
      item.setOnMenuItemClickListener {
        MacroRunner.run(service, pipeline, focusMonitor, macro)
        true
      }
      item.setDeferredType(DeferredType.WINDOWS_STABLE)
      item.setSkipRefocusEvents(true)
      item.setSkipWindowEvents(true)
    }

    val recordItem: ContextMenuItem =
      subMenu.add(
        0,
        Menu.NONE,
        Menu.NONE,
        service.getString(
          if (MacroRecorder.isRecording()) R.string.macro_stop_recording
          else R.string.macro_start_recording
        ),
      )
    recordItem.setOnMenuItemClickListener {
      if (MacroRecorder.isRecording()) {
        MacroRecorder.stopAndOpenEditor(service, pipeline)
      } else {
        MacroRecorder.start(service, pipeline)
      }
      true
    }
    recordItem.setDeferredType(DeferredType.WINDOWS_STABLE)
    recordItem.setSkipRefocusEvents(true)
    recordItem.setSkipWindowEvents(true)

    val manageItem: ContextMenuItem =
      subMenu.add(0, Menu.NONE, Menu.NONE, service.getString(R.string.macro_manage_menu_item))
    manageItem.setOnMenuItemClickListener {
      openMacroSettings(service)
      true
    }
    return true
  }

  @JvmStatic
  fun showPickerDialog(
    service: TalkBackService,
    pipeline: Pipeline.FeedbackReturner,
    focusMonitor: AccessibilityFocusMonitor,
  ) {
    val pkg = service.rootInActiveWindow?.packageName
    val macros = MacroStore.getForPackage(service, pkg)
    if (macros.isEmpty()) {
      pipeline.returnFeedback(
        EVENT_ID_UNTRACKED,
        Feedback.requestedSpeech(service.getString(R.string.macro_none_for_app)),
      )
      return
    }
    val names = macros.map { it.name }.toTypedArray()
    val dialog =
      AlertDialog.Builder(service)
        .setTitle(R.string.title_pref_macros)
        .setItems(names) { _, which ->
          MacroRunner.run(service, pipeline, focusMonitor, macros[which])
        }
        .setNeutralButton(R.string.macro_manage_menu_item) { _, _ -> openMacroSettings(service) }
        .setNegativeButton(android.R.string.cancel, null)
        .create()
    dialog.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
    runCatching { dialog.show() }
  }

  private fun openMacroSettings(service: TalkBackService) {
    val intent =
      Intent(service, TalkBackPreferencesActivity::class.java).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        putExtra(PreferencesActivity.FRAGMENT_NAME, MacroFragment::class.java.name)
      }
    runCatching { BackgroundActivityLauncher.startActivity(service, intent) }
  }
}
