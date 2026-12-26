package com.gxstar.stargallery.ui.editor

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.gxstar.stargallery.R
import com.gxstar.stargallery.ui.editor.lut.LutEntry

/**
 * LUT 横向缩略图条：首项「无」（原图小样）→ 内置 → 自定义 → 末尾「导入」虚线瓷砖。
 * 自定义 LUT 长按触发删除确认。
 */
class PhotoEditorLutAdapter(
    private val originalThumbnail: () -> Bitmap?,
    private val onSelect: (LutEntry?) -> Unit,
    private val onImport: () -> Unit,
    private val onLongPressCustom: (LutEntry) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    sealed class Tile {
        data object None : Tile()
        data class Item(val entry: LutEntry) : Tile()
        data object Import : Tile()
    }

    private val tiles = ArrayList<Tile>()
    private var selectedId: String? = null
    private var thumbs: Map<String, Bitmap> = emptyMap()

    fun submit(entries: List<LutEntry>, selectedId: String?, thumbs: Map<String, Bitmap>) {
        this.selectedId = selectedId
        this.thumbs = thumbs
        tiles.clear()
        tiles.add(Tile.None)
        entries.forEach { tiles.add(Tile.Item(it)) }
        tiles.add(Tile.Import)
        notifyDataSetChanged()
    }

    fun updateSelection(selectedId: String?) {
        if (this.selectedId == selectedId) return
        this.selectedId = selectedId
        notifyDataSetChanged()
    }

    /** 视图销毁时释放列表项与缩略图引用（Fragment 字段仍持有 adapter 时不滞留 Bitmap） */
    fun release() {
        tiles.clear()
        thumbs = emptyMap()
        selectedId = null
    }

    override fun getItemCount(): Int = tiles.size

    override fun getItemViewType(position: Int): Int = when (tiles[position]) {
        is Tile.Import -> TYPE_IMPORT
        else -> TYPE_OPTION
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_IMPORT) {
            val view = inflater.inflate(R.layout.item_lut_import, parent, false)
            ImportHolder(view)
        } else {
            val view = inflater.inflate(R.layout.item_lut_option, parent, false)
            OptionHolder(view)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val tile = tiles[position]) {
            is Tile.Import -> (holder as ImportHolder).bind()
            is Tile.None -> (holder as OptionHolder).bindNone()
            is Tile.Item -> (holder as OptionHolder).bindEntry(tile.entry)
        }
    }

    private inner class OptionHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tileRoot: View = itemView.findViewById(R.id.lutTileRoot)
        private val thumb: ImageView = itemView.findViewById(R.id.ivLutThumb)
        private val selectedBadge: View = itemView.findViewById(R.id.ivLutSelected)
        private val name: TextView = itemView.findViewById(R.id.tvLutName)

        fun bindNone() {
            name.setText(R.string.editor_lut_none)
            thumb.setImageBitmap(originalThumbnail())
            val isSelected = selectedId == null
            tileRoot.isSelected = isSelected
            selectedBadge.visibility = if (isSelected) View.VISIBLE else View.GONE
            itemView.setOnClickListener { onSelect(null) }
            itemView.setOnLongClickListener(null)
        }

        fun bindEntry(entry: LutEntry) {
            name.text = entry.name
            thumbs[entry.id]?.let { thumb.setImageBitmap(it) } ?: thumb.setImageDrawable(null)
            val isSelected = selectedId == entry.id
            tileRoot.isSelected = isSelected
            selectedBadge.visibility = if (isSelected) View.VISIBLE else View.GONE
            itemView.setOnClickListener { onSelect(entry) }
            itemView.setOnLongClickListener {
                if (!entry.builtin) {
                    onLongPressCustom(entry)
                    true
                } else {
                    false
                }
            }
        }
    }

    private inner class ImportHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        fun bind() {
            itemView.setOnClickListener { onImport() }
        }
    }

    companion object {
        private const val TYPE_OPTION = 0
        private const val TYPE_IMPORT = 1
    }
}
