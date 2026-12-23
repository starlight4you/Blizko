// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.ui

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import app.bystarlight.blizko.data.Computer
import app.bystarlight.blizko.databinding.ItemComputerBinding
import app.bystarlight.blizko.databinding.ItemComputerGridBinding

class ComputerAdapter(
    private val onOpen: (Computer) -> Unit,
    private val onEdit: (Computer) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    enum class ViewMode { LIST, GRID }

    private var items: List<Computer> = emptyList()
    private var onlineIds: Set<String> = emptySet()
    private var thumbnails: Map<String, Bitmap?> = emptyMap()
    private var viewMode: ViewMode = ViewMode.GRID

    fun setViewMode(mode: ViewMode) {
        if (viewMode == mode) return
        viewMode = mode
        notifyDataSetChanged()
    }

    fun submit(
        list: List<Computer>,
        online: Set<String> = onlineIds,
        thumbs: Map<String, Bitmap?> = thumbnails,
    ) {
        items = list
        onlineIds = online
        thumbnails = thumbs
        notifyDataSetChanged()
    }

    private class ListHolder(val binding: ItemComputerBinding) : RecyclerView.ViewHolder(binding.root)
    private class GridHolder(val binding: ItemComputerGridBinding) : RecyclerView.ViewHolder(binding.root)

    override fun getItemViewType(position: Int): Int = when (viewMode) {
        ViewMode.LIST -> TYPE_LIST
        ViewMode.GRID -> TYPE_GRID
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_GRID) {
            GridHolder(ItemComputerGridBinding.inflate(inflater, parent, false))
        } else {
            ListHolder(ItemComputerBinding.inflate(inflater, parent, false))
        }
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val c = items[position]
        val title = c.name.ifBlank { c.host }
        val subtitle = if (c.port == 5900) c.host else "${c.host}:${c.port}"
        when (holder) {
            is ListHolder -> {
                val b = holder.binding
                b.name.text = title
                b.detail.text = subtitle
                b.root.setOnClickListener { onOpen(c) }
                b.editButton.setOnClickListener { onEdit(c) }
            }
            is GridHolder -> {
                val b = holder.binding
                b.name.text = title
                b.detail.text = subtitle
                val thumb = thumbnails[c.id]
                if (thumb != null && !thumb.isRecycled) {
                    b.thumbnailImage.setImageBitmap(thumb)
                    b.thumbnailImage.visibility = View.VISIBLE
                    b.placeholderIcon.visibility = View.GONE
                } else {
                    b.thumbnailImage.setImageDrawable(null)
                    b.thumbnailImage.visibility = View.GONE
                    b.placeholderIcon.visibility = View.VISIBLE
                }
                b.onlineDot.visibility = if (c.id in onlineIds) View.VISIBLE else View.GONE
                b.root.setOnClickListener { onOpen(c) }
                b.root.setOnLongClickListener { onEdit(c); true }
                b.editButton.setOnClickListener { onEdit(c) }
            }
        }
    }

    companion object {
        private const val TYPE_LIST = 0
        private const val TYPE_GRID = 1
    }
}
