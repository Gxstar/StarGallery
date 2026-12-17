package com.gxstar.stargallery.ui.albums

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.RequestManager
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions
import com.gxstar.stargallery.R
import com.gxstar.stargallery.data.model.Album
import com.gxstar.stargallery.data.model.Memory
import com.gxstar.stargallery.databinding.ItemAlbumBinding
import com.gxstar.stargallery.databinding.ItemAlbumExcludedEntryBinding
import com.gxstar.stargallery.databinding.ItemAlbumSectionHeaderBinding
import com.gxstar.stargallery.databinding.ItemAlbumsEmptyBinding
import com.gxstar.stargallery.databinding.ItemMemoryCardBinding
import com.gxstar.stargallery.databinding.ItemMemorySectionBinding
import java.text.DateFormat
import java.text.NumberFormat
import java.time.Year
import java.util.Date
import kotlin.math.min
import kotlin.math.roundToInt

private const val TYPE_MEMORY_SECTION = 0
private const val TYPE_SECTION_HEADER = 1
private const val TYPE_ALBUM_CARD = 2
private const val TYPE_EXCLUDED_ENTRY = 3
private const val TYPE_EMPTY = 4

sealed interface AlbumPageItem {
    data class MemorySection(val memories: List<Memory>) : AlbumPageItem
    data class SectionHeader(val sortMode: AlbumSortMode) : AlbumPageItem
    data class AlbumCard(val album: Album) : AlbumPageItem
    data class ExcludedEntry(val count: Int) : AlbumPageItem
    data object Empty : AlbumPageItem
}

class AlbumPageAdapter(
    private val requestManager: RequestManager,
    private val onAlbumClick: (Album) -> Unit,
    private val onMemoryClick: (Memory) -> Unit,
    private val onSortClick: (AlbumSortMode) -> Unit,
    private val onExcludedClick: () -> Unit
) : ListAdapter<AlbumPageItem, RecyclerView.ViewHolder>(AlbumPageDiffCallback()) {

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is AlbumPageItem.MemorySection -> TYPE_MEMORY_SECTION
        is AlbumPageItem.SectionHeader -> TYPE_SECTION_HEADER
        is AlbumPageItem.AlbumCard -> TYPE_ALBUM_CARD
        is AlbumPageItem.ExcludedEntry -> TYPE_EXCLUDED_ENTRY
        AlbumPageItem.Empty -> TYPE_EMPTY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_MEMORY_SECTION -> MemorySectionHolder(
                ItemMemorySectionBinding.inflate(inflater, parent, false),
                onMemoryClick,
                requestManager
            )
            TYPE_SECTION_HEADER -> SectionHeaderHolder(
                ItemAlbumSectionHeaderBinding.inflate(inflater, parent, false),
                onSortClick
            )
            TYPE_ALBUM_CARD -> AlbumCardHolder(
                ItemAlbumBinding.inflate(inflater, parent, false),
                onAlbumClick,
                requestManager
            )
            TYPE_EXCLUDED_ENTRY -> ExcludedEntryHolder(
                ItemAlbumExcludedEntryBinding.inflate(inflater, parent, false),
                onExcludedClick
            )
            else -> EmptyHolder(ItemAlbumsEmptyBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is AlbumPageItem.MemorySection -> (holder as MemorySectionHolder).bind(item.memories)
            is AlbumPageItem.SectionHeader -> (holder as SectionHeaderHolder).bind(item.sortMode)
            is AlbumPageItem.AlbumCard -> (holder as AlbumCardHolder).bind(item.album)
            is AlbumPageItem.ExcludedEntry -> (holder as ExcludedEntryHolder).bind(item.count)
            AlbumPageItem.Empty -> Unit
        }
    }
}

private class MemorySectionHolder(
    private val binding: ItemMemorySectionBinding,
    onMemoryClick: (Memory) -> Unit,
    requestManager: RequestManager
) : RecyclerView.ViewHolder(binding.root) {

    private val carouselAdapter = MemoryCarouselAdapter(onMemoryClick, requestManager)

    init {
        binding.rvMemories.apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
            adapter = carouselAdapter
            setHasFixedSize(true)
            isNestedScrollingEnabled = false
            addItemDecoration(HorizontalGapDecoration((resources.displayMetrics.density * 12f).roundToInt()))
        }
    }

    fun bind(memories: List<Memory>) {
        carouselAdapter.submitList(memories)
    }
}

private class SectionHeaderHolder(
    private val binding: ItemAlbumSectionHeaderBinding,
    private val onSortClick: (AlbumSortMode) -> Unit
) : RecyclerView.ViewHolder(binding.root) {

    fun bind(sortMode: AlbumSortMode) {
        val context = binding.root.context
        val currentLabel = context.getString(
            if (sortMode == AlbumSortMode.COUNT) R.string.albums_sort_count else R.string.albums_sort_recent
        )
        binding.tvSort.text = context.getString(R.string.albums_sort_label, currentLabel)
        binding.tvSort.setOnClickListener { anchor ->
            val popup = PopupMenu(context, anchor)
            popup.menu.add(0, MENU_SORT_COUNT, 0, R.string.albums_sort_count)
            popup.menu.add(0, MENU_SORT_RECENT, 1, R.string.albums_sort_recent)
            popup.setOnMenuItemClickListener { item ->
                onSortClick(if (item.itemId == MENU_SORT_RECENT) AlbumSortMode.RECENT else AlbumSortMode.COUNT)
                true
            }
            popup.show()
        }
    }

    private companion object {
        const val MENU_SORT_COUNT = 1
        const val MENU_SORT_RECENT = 2
    }
}

private class AlbumCardHolder(
    private val binding: ItemAlbumBinding,
    private val onAlbumClick: (Album) -> Unit,
    private val requestManager: RequestManager
) : RecyclerView.ViewHolder(binding.root) {

    fun bind(album: Album) {
        val context = binding.root.context
        binding.tvName.text = album.name
        binding.tvMeta.text = albumMetaText(context, album)
        binding.ivCover.contentDescription = album.name

        // 绑定发生在 itemView 加入 RecyclerView 之前，Glide.with(view) 找不到所属 Fragment
        // 会落到 Activity 级 RequestManager，页面销毁时在途请求不会取消 → 持有 itemView → 点击回调 → Fragment 泄漏。
        // 统一使用相册页 Fragment 作用域的 RequestManager，随 Fragment 生命周期自动清理。
        requestManager
            .load(album.coverUri)
            .centerCrop()
            .override(520, 520)
            .placeholder(R.color.background_card)
            .error(R.color.background_card)
            .transition(DrawableTransitionOptions.withCrossFade(180))
            .into(binding.ivCover)

        binding.root.setOnClickListener { onAlbumClick(album) }
    }
}

private class ExcludedEntryHolder(
    private val binding: ItemAlbumExcludedEntryBinding,
    private val onExcludedClick: () -> Unit
) : RecyclerView.ViewHolder(binding.root) {

    fun bind(count: Int) {
        val context = binding.root.context
        binding.tvExcludedTitle.text = context.getString(R.string.albums_excluded_entry)
        binding.tvExcludedCount.text = context.getString(R.string.albums_excluded_count, count)
        binding.root.setOnClickListener { onExcludedClick() }
    }
}

private class EmptyHolder(binding: ItemAlbumsEmptyBinding) : RecyclerView.ViewHolder(binding.root)

private class MemoryCarouselAdapter(
    private val onMemoryClick: (Memory) -> Unit,
    private val requestManager: RequestManager
) : ListAdapter<Memory, MemoryCarouselAdapter.Holder>(MemoryDiffCallback()) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        return Holder(
            ItemMemoryCardBinding.inflate(LayoutInflater.from(parent.context), parent, false),
            onMemoryClick,
            requestManager
        )
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(getItem(position))
    }

    class Holder(
        private val binding: ItemMemoryCardBinding,
        private val onMemoryClick: (Memory) -> Unit,
        private val requestManager: RequestManager
    ) : RecyclerView.ViewHolder(binding.root) {

        private val covers = listOf(
            binding.ivCover1,
            binding.ivCover2,
            binding.ivCover3,
            binding.ivCover4
        )

        fun bind(memory: Memory) {
            val resources = binding.root.resources
            val density = resources.displayMetrics.density
            val screenWidth = resources.displayMetrics.widthPixels
            // 左侧 16dp 页边距 + 右侧约 28dp 露边，提示可横滑；平板封顶 360dp 避免大图过宽
            val cardWidth = min(screenWidth - dp(72, density), dp(360, density)).coerceAtLeast(dp(220, density))
            val cardHeight = (cardWidth * 0.64f).toInt()
            val lp = binding.root.layoutParams
            if (lp.width != cardWidth || lp.height != cardHeight) {
                lp.width = cardWidth
                lp.height = cardHeight
                binding.root.layoutParams = lp
            }

            val context = binding.root.context
            binding.tvTag.text = context.getString(
                if (memory.kind == Memory.Kind.ON_THIS_DAY) R.string.memory_tag_on_this_day
                else R.string.memory_tag_month
            )
            binding.tvTitle.text = memoryTitle(context, memory)
            binding.tvSubtitle.text = memorySubtitle(context, memory)

            val uris = memory.coverUris.take(4)
            covers.forEachIndexed { index, imageView ->
                if (index < uris.size) {
                    imageView.visibility = View.VISIBLE
                    requestManager
                        .load(uris[index])
                        .centerCrop()
                        .override(480, 480)
                        .placeholder(R.color.background_card)
                        .error(R.color.background_card)
                        .transition(DrawableTransitionOptions.withCrossFade(180))
                        .into(imageView)
                } else {
                    requestManager.clear(imageView)
                    imageView.visibility = View.GONE
                }
            }
            binding.collage.requestLayout()
            binding.root.setOnClickListener { onMemoryClick(memory) }
        }

        private fun dp(value: Int, density: Float): Int = (value * density).toInt()
    }
}

private class AlbumPageDiffCallback : DiffUtil.ItemCallback<AlbumPageItem>() {
    override fun areItemsTheSame(oldItem: AlbumPageItem, newItem: AlbumPageItem): Boolean = when {
        oldItem is AlbumPageItem.MemorySection && newItem is AlbumPageItem.MemorySection -> true
        oldItem is AlbumPageItem.SectionHeader && newItem is AlbumPageItem.SectionHeader -> true
        oldItem is AlbumPageItem.AlbumCard && newItem is AlbumPageItem.AlbumCard -> oldItem.album.id == newItem.album.id
        oldItem is AlbumPageItem.ExcludedEntry && newItem is AlbumPageItem.ExcludedEntry -> true
        oldItem is AlbumPageItem.Empty && newItem is AlbumPageItem.Empty -> true
        else -> false
    }

    override fun areContentsTheSame(oldItem: AlbumPageItem, newItem: AlbumPageItem): Boolean = oldItem == newItem
}

private class MemoryDiffCallback : DiffUtil.ItemCallback<Memory>() {
    override fun areItemsTheSame(oldItem: Memory, newItem: Memory): Boolean = oldItem.key == newItem.key
    override fun areContentsTheSame(oldItem: Memory, newItem: Memory): Boolean = oldItem == newItem
}

private class HorizontalGapDecoration(private val gapPx: Int) : RecyclerView.ItemDecoration() {
    override fun getItemOffsets(
        outRect: android.graphics.Rect,
        view: View,
        parent: RecyclerView,
        state: RecyclerView.State
    ) {
        val position = parent.getChildAdapterPosition(view)
        if (position == RecyclerView.NO_POSITION) return
        outRect.right = if (position < state.itemCount - 1) gapPx else 0
    }
}

private fun memoryTitle(context: Context, memory: Memory): String = when (memory.kind) {
    Memory.Kind.ON_THIS_DAY -> {
        val years = (Year.now().value - memory.year).coerceAtLeast(1)
        context.resources.getQuantityString(R.plurals.memory_years_ago, years, years)
    }
    Memory.Kind.MONTH -> context.getString(R.string.memory_month_title, memory.month)
}

private fun memorySubtitle(context: Context, memory: Memory): String {
    val dateText = when (memory.kind) {
        Memory.Kind.ON_THIS_DAY -> context.getString(
            R.string.memory_date_full, memory.year, memory.month, memory.day
        )
        Memory.Kind.MONTH -> context.getString(R.string.memory_month_date, memory.year, memory.month)
    }
    val countText = context.getString(
        R.string.album_meta_count,
        NumberFormat.getIntegerInstance().format(memory.photoCount)
    )
    return context.getString(R.string.memory_subtitle, dateText, countText)
}

private fun albumMetaText(context: Context, album: Album): String {
    val countText = context.getString(
        R.string.album_meta_count,
        NumberFormat.getIntegerInstance().format(album.photoCount)
    )
    if (album.lastTakenAt <= 0L) return countText
    val dateText = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(album.lastTakenAt))
    return context.getString(R.string.album_meta_count_date, countText, dateText)
}
