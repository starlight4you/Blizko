// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import app.bystarlight.blizko.data.DiscoveredMac
import app.bystarlight.blizko.databinding.ItemDiscoveredBinding
import app.bystarlight.blizko.databinding.ItemDiscoveredGridBinding

/** The nearby Macs found with Bonjour; tapping one adds it to the editor, prefilled. */
class DiscoveredAdapter(private val onAdd: (DiscoveredMac) -> Unit) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private var items: List<DiscoveredMac> = emptyList()
    private var viewMode: ComputerAdapter.ViewMode = ComputerAdapter.ViewMode.GRID

    fun setViewMode(mode: ComputerAdapter.ViewMode) {
        if (viewMode == mode) return
        viewMode = mode
        notifyDataSetChanged()
    }

    fun submit(list: List<DiscoveredMac>) {
        items = list
        notifyDataSetChanged()
    }

    private class ListHolder(val binding: ItemDiscoveredBinding) : RecyclerView.ViewHolder(binding.root)
    private class GridHolder(val binding: ItemDiscoveredGridBinding) : RecyclerView.ViewHolder(binding.root)

    override fun getItemViewType(position: Int): Int = when (viewMode) {
        ComputerAdapter.ViewMode.LIST -> TYPE_LIST
        ComputerAdapter.ViewMode.GRID -> TYPE_GRID
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_GRID) {
            GridHolder(ItemDiscoveredGridBinding.inflate(inflater, parent, false))
        } else {
            ListHolder(ItemDiscoveredBinding.inflate(inflater, parent, false))
        }
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val mac = items[position]
        val detail = if (mac.port == 5900) mac.host else "${mac.host}:${mac.port}"
        when (holder) {
            is ListHolder -> {
                val b = holder.binding
                b.discoveredName.text = mac.name
                b.discoveredDetail.text = detail
                b.root.setOnClickListener { onAdd(mac) }
                b.discoveredAdd.setOnClickListener { onAdd(mac) }
            }
            is GridHolder -> {
                val b = holder.binding
                b.discoveredName.text = mac.name
                b.discoveredDetail.text = detail
                b.root.setOnClickListener { onAdd(mac) }
            }
        }
    }

    companion object {
        private const val TYPE_LIST = 0
        private const val TYPE_GRID = 1
    }
}
