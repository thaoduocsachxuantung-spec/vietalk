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

import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.Button
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.contextmenu.MenuOrderEntry
import com.google.android.accessibility.talkback.contextmenu.MenuOrderManager

/**
 * Reorders visible items in the Vietalk main menu using accessible Move Up / Move Down buttons on
 * each row.
 */
class MenuOrderFragment : TalkbackBaseFragment() {

  override fun getTitle(): CharSequence = getText(R.string.title_pref_menu_order)

  override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
    rebuild()
  }

  private fun rebuild() {
    val context = requireContext()
    val screen = preferenceManager.createPreferenceScreen(context)
    val allEntries = MenuOrderManager.getOrderedEntries(context).toMutableList()
    val visibleEntries = MenuOrderManager.getVisibleOrderedEntries(context)

    visibleEntries.forEachIndexed { visibleIndex, entry ->
      val itemTitle = getString(entry.titleRes)
      val numberedTitle = "${visibleIndex + 1}. $itemTitle"
      val pref =
        ReorderRowPreference(
          context = context,
          titleText = numberedTitle,
          itemName = itemTitle,
          canMoveUp = visibleIndex > 0,
          canMoveDown = visibleIndex < visibleEntries.lastIndex,
          onMoveUp = {
            swapVisible(allEntries, visibleEntries[visibleIndex], visibleEntries[visibleIndex - 1])
            MenuOrderManager.saveOrder(context, allEntries)
            rebuild()
          },
          onMoveDown = {
            swapVisible(allEntries, visibleEntries[visibleIndex], visibleEntries[visibleIndex + 1])
            MenuOrderManager.saveOrder(context, allEntries)
            rebuild()
          },
        )
      screen.addPreference(pref)
    }

    screen.addPreference(
      Preference(context).apply {
        title = getString(R.string.menu_order_reset)
        setOnPreferenceClickListener {
          MenuOrderManager.resetOrder(context)
          rebuild()
          true
        }
      }
    )

    preferenceScreen = screen
  }

  private fun swapVisible(
    all: MutableList<MenuOrderEntry>,
    first: MenuOrderEntry,
    second: MenuOrderEntry,
  ) {
    val idx1 = all.indexOfFirst { it.key == first.key }
    val idx2 = all.indexOfFirst { it.key == second.key }
    if (idx1 >= 0 && idx2 >= 0) {
      all[idx1] = second
      all[idx2] = first
    }
  }

  private class ReorderRowPreference(
    context: Context,
    private val titleText: String,
    private val itemName: String,
    private val canMoveUp: Boolean,
    private val canMoveDown: Boolean,
    private val onMoveUp: () -> Unit,
    private val onMoveDown: () -> Unit,
  ) : Preference(context) {

    init {
      layoutResource = R.layout.pref_menu_order_item
      title = titleText
      isSelectable = false
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
      super.onBindViewHolder(holder)
      val upButton = holder.findViewById(R.id.menu_order_up) as? Button
      val downButton = holder.findViewById(R.id.menu_order_down) as? Button

      upButton?.apply {
        visibility = if (canMoveUp) View.VISIBLE else View.INVISIBLE
        isEnabled = canMoveUp
        contentDescription = context.getString(R.string.menu_order_move_up_desc, itemName)
        setOnClickListener { onMoveUp() }
      }

      downButton?.apply {
        visibility = if (canMoveDown) View.VISIBLE else View.INVISIBLE
        isEnabled = canMoveDown
        contentDescription = context.getString(R.string.menu_order_move_down_desc, itemName)
        setOnClickListener { onMoveDown() }
      }
    }
  }
}
