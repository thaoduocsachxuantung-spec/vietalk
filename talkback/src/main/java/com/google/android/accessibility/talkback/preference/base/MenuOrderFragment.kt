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
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.children
import androidx.preference.PreferenceScreen
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger
import com.google.android.accessibility.talkback.contextmenu.MenuOrderEntry
import com.google.android.accessibility.talkback.contextmenu.MenuOrderManager

/**
 * Reorders visible items in the VoicebackVN main menu using drag-and-drop with live position
 * announcements.
 */
class MenuOrderFragment : TalkbackBaseFragment() {

  private lateinit var allEntries: MutableList<MenuOrderEntry>
  private lateinit var visibleEntries: MutableList<MenuOrderEntry>
  private val adapter = MenuOrderAdapter()
  private lateinit var itemTouchHelper: ItemTouchHelper

  override fun getTitle(): CharSequence = getText(R.string.title_pref_menu_order)

  override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
    val context = requireContext()
    DiagnosticLogger.trackFeature(context, "menu_customization")
    preferenceManager.setStorageDeviceProtected()
    loadEntries(context)
    preferenceScreen = preferenceManager.createPreferenceScreen(context)
  }

  override fun onCreateAdapter(preferenceScreen: PreferenceScreen): RecyclerView.Adapter<*> =
    adapter

  override fun isAdapterPositionCounted(adapter: RecyclerView.Adapter<*>?, position: Int): Boolean =
    position > 0

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)
    itemTouchHelper = ItemTouchHelper(DragCallback())
    itemTouchHelper.attachToRecyclerView(listView)
  }

  private fun loadEntries(context: android.content.Context) {
    allEntries = MenuOrderManager.getOrderedEntries(context).toMutableList()
    visibleEntries = MenuOrderManager.getVisibleOrderedEntries(context).toMutableList()
  }

  private fun move(fromAdapterPos: Int, toAdapterPos: Int): Boolean {
    val fromIndex = fromAdapterPos - 1
    val toIndex = toAdapterPos - 1
    if (fromIndex !in visibleEntries.indices || toIndex !in visibleEntries.indices) {
      return false
    }
    if (fromIndex == toIndex) return false

    val first = visibleEntries[fromIndex]
    val second = visibleEntries[toIndex]
    visibleEntries.add(toIndex, visibleEntries.removeAt(fromIndex))

    val idx1 = allEntries.indexOfFirst { it.key == first.key }
    val idx2 = allEntries.indexOfFirst { it.key == second.key }
    if (idx1 >= 0 && idx2 >= 0) {
      allEntries.add(idx2, allEntries.removeAt(idx1))
    }

    adapter.notifyItemMoved(fromAdapterPos, toAdapterPos)
    val list = listView
    list?.children?.forEach {
      (list.getChildViewHolder(it) as? MenuItemViewHolder)?.updatePositionDisplay()
    }
    return true
  }

  private fun save() {
    DiagnosticLogger.logEvent(requireContext(), "menu_customization", "menu_order_saved")
    MenuOrderManager.saveOrder(requireContext(), allEntries)
  }

  private fun announcePosition(holder: RecyclerView.ViewHolder, @StringRes event: Int? = null) {
    val index = holder.bindingAdapterPosition - 1
    if (index !in visibleEntries.indices) {
      return
    }
    val position = positionText(holder.itemView, index, visibleEntries.size)
    val itemTitle = getString(visibleEntries[index].titleRes)
    announce(
      holder.itemView,
      if (event == null) "$itemTitle, $position" else getString(event, itemTitle, position),
    )
  }

  private inner class HeaderViewHolder(view: View) : RecyclerView.ViewHolder(view) {
    fun bind() {
      val tv = itemView as? TextView ?: return
      tv.setText(R.string.menu_order_drag_instruction)
      ViewCompat.setAccessibilityDelegate(
        tv,
        object : androidx.core.view.AccessibilityDelegateCompat() {
          override fun onInitializeAccessibilityNodeInfo(
            host: View,
            info: AccessibilityNodeInfoCompat,
          ) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.isHeading = true
            info.setCollectionItemInfo(null)
          }
        },
      )
    }
  }

  private inner class ResetViewHolder(view: View) : RecyclerView.ViewHolder(view) {
    fun bind() {
      val tv = itemView.findViewById<TextView>(android.R.id.text1)
      tv?.setText(R.string.menu_order_reset)
      itemView.setOnClickListener {
        val context = requireContext()
        MenuOrderManager.resetOrder(context)
        loadEntries(context)
        adapter.notifyDataSetChanged()
        announce(itemView, getString(R.string.menu_order_reset_done))
      }
    }
  }

  private inner class MenuItemViewHolder(view: View) : RecyclerView.ViewHolder(view) {
    fun bind(entry: MenuOrderEntry) {
      updatePositionDisplay()
    }

    fun updatePositionDisplay() {
      val index = bindingAdapterPosition - 1
      if (index !in visibleEntries.indices) return
      val itemTitle = getString(visibleEntries[index].titleRes)
      val position = positionText(itemView, index, visibleEntries.size)
      itemView.findViewById<TextView>(android.R.id.title)?.text = "$itemTitle, $position"
      itemView.contentDescription = "$itemTitle, $position"
      itemView.isFocusable = true
      itemView.isLongClickable = true
      itemView.setOnLongClickListener {
        if (bindingAdapterPosition != RecyclerView.NO_POSITION) {
          itemTouchHelper.startDrag(this)
          true
        } else {
          false
        }
      }
      setMoveActions(itemView, index, visibleEntries.size) { offset ->
        val from = bindingAdapterPosition
        val to = from + offset
        move(from, to).also { moved ->
          if (moved) {
            save()
            announcePosition(this)
          }
        }
      }
    }
  }

  private inner class MenuOrderAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    override fun getItemCount(): Int = visibleEntries.size + 2

    override fun getItemViewType(position: Int): Int =
      when (position) {
        0 -> VIEW_TYPE_HEADER
        visibleEntries.size + 1 -> VIEW_TYPE_RESET
        else -> VIEW_TYPE_ITEM
      }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
      val inflater = LayoutInflater.from(parent.context)
      return when (viewType) {
        VIEW_TYPE_HEADER ->
          HeaderViewHolder(inflater.inflate(R.layout.item_details_order_footer, parent, false))
        VIEW_TYPE_RESET ->
          ResetViewHolder(inflater.inflate(android.R.layout.simple_list_item_1, parent, false))
        else ->
          MenuItemViewHolder(inflater.inflate(R.layout.item_details_order_row, parent, false))
      }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
      when (holder) {
        is HeaderViewHolder -> holder.bind()
        is ResetViewHolder -> holder.bind()
        is MenuItemViewHolder -> holder.bind(visibleEntries[position - 1])
      }
    }
  }

  private inner class DragCallback : ItemTouchHelper.Callback() {
    override fun getMovementFlags(
      recyclerView: RecyclerView,
      viewHolder: RecyclerView.ViewHolder,
    ): Int =
      makeMovementFlags(
        if (viewHolder is MenuItemViewHolder) ItemTouchHelper.UP or ItemTouchHelper.DOWN else 0,
        0,
      )

    override fun canDropOver(
      recyclerView: RecyclerView,
      current: RecyclerView.ViewHolder,
      target: RecyclerView.ViewHolder,
    ): Boolean = target is MenuItemViewHolder

    override fun onMove(
      recyclerView: RecyclerView,
      viewHolder: RecyclerView.ViewHolder,
      target: RecyclerView.ViewHolder,
    ): Boolean =
      move(viewHolder.bindingAdapterPosition, target.bindingAdapterPosition).also { moved ->
        if (moved) {
          announcePosition(viewHolder)
        }
      }

    override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

    override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
      super.onSelectedChanged(viewHolder, actionState)
      if (viewHolder != null && actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
        viewHolder.itemView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        announcePosition(viewHolder, R.string.template_item_details_order_picked_up)
      }
    }

    override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
      super.clearView(recyclerView, viewHolder)
      save()
      announcePosition(viewHolder, R.string.template_item_details_order_dropped)
    }
  }

  companion object {
    private const val VIEW_TYPE_HEADER = 0
    private const val VIEW_TYPE_ITEM = 1
    private const val VIEW_TYPE_RESET = 2
  }
}
