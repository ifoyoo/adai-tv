package com.adai.tv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.adai.tv.R
import com.adai.tv.data.CategoryItem
import com.adai.tv.data.HistoryEntry
import com.adai.tv.data.SuggestItem
import com.adai.tv.data.VodItem
import com.adai.tv.net.PosterLoader

object PlaybackSession {
    @Volatile
    var currentVod: VodItem? = null
    @Volatile
    var siteKey: String = ""
    @Volatile
    var routeIndex: Int = 0
    @Volatile
    var epIndex: Int = 0
    @Volatile
    var startPositionMs: Long = 0L
}

object UiFmt {
    private val reDateNoise = Regex("""^20\d{6}""")

    fun formatMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    fun aspectLabel(mode: Int): String = when (mode) {
        1 -> "拉伸铺满"
        2 -> "裁切全屏"
        3 -> "等高缩放"
        else -> "自适应"
    }

    /** Keep poster badges short and clean so long variety dates never cover the artwork. */
    fun shortBadge(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty()) return ""
        val compact = s
            .replace("更新至第", "更新")
            .replace("更新至", "更新")
            .replace("更新第", "更新")
            .replace("高清国语", "HD")
            .replace("HD国语", "HD")
            .replace("HD中字", "HD")
            .trim()
        if (reDateNoise.containsMatchIn(compact) && compact.length > 9) {
            return compact.substring(4, 8) + "期"
        }
        return if (compact.length > 8) compact.substring(0, 8) else compact
    }

    fun resolutionLabel(height: Int): String = when {
        height >= 2000 -> "4K"
        height >= 1000 -> "1080P"
        height >= 680 -> "720P"
        height >= 440 -> "480P"
        height > 0 -> "${height}P"
        else -> ""
    }
}

data class CardEntry(
    val vodId: String,
    val title: String,
    val pic: String,
    val badge: String,
    val sub: String = "",
    val siteKey: String = ""
)

/** Compact one-line meta used under poster cards (year · region). */
fun vodMeta(v: VodItem): String {
    val parts = ArrayList<String>(2)
    if (v.year.isNotBlank()) parts.add(v.year)
    if (v.area.isNotBlank()) parts.add(v.area)
    if (parts.isEmpty() && v.typeName.isNotBlank()) parts.add(v.typeName)
    if (v.versions.size > 1) parts.add("${v.versions.size}个版本")
    return parts.joinToString(" · ")
}

class ScrollPauseListener : RecyclerView.OnScrollListener() {
    private var wasPaused = false

    override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
        if (newState == RecyclerView.SCROLL_STATE_SETTLING) {
            wasPaused = true
            PosterLoader.setPaused(true)
        } else if (newState == RecyclerView.SCROLL_STATE_IDLE && wasPaused) {
            wasPaused = false
            PosterLoader.setPaused(false)
            for (i in 0 until recyclerView.childCount) {
                val child = recyclerView.getChildAt(i)
                val vh = recyclerView.getChildViewHolder(child)
                if (vh is VodGridAdapter.VH) {
                    val url = vh.ivPoster.getTag(R.id.tag_poster_url) as? String
                    if (!url.isNullOrEmpty()) {
                        PosterLoader.resumeLoad(vh.ivPoster, url)
                    }
                }
            }
        }
    }
}

class VodGridAdapter(
    private val onItemFocused: ((position: Int, totalCount: Int) -> Unit)? = null,
    private val onClick: (CardEntry) -> Unit
) : RecyclerView.Adapter<VodGridAdapter.VH>() {

    private val items = ArrayList<CardEntry>()
    private val seenKeys = HashSet<String>()

    fun submit(list: List<CardEntry>) {
        val next = ArrayList<CardEntry>()
        val nextSeen = HashSet<String>()
        for (c in list) {
            if (nextSeen.add("${c.siteKey}:${c.vodId}")) {
                next.add(c)
            }
        }
        if (next == items) return
        items.clear()
        items.addAll(next)
        seenKeys.clear()
        seenKeys.addAll(nextSeen)
        notifyDataSetChanged()
    }

    fun itemAt(position: Int): CardEntry? = items.getOrNull(position)

    fun indexOfKey(siteKey: String, vodId: String): Int =
        items.indexOfFirst { it.siteKey == siteKey && it.vodId == vodId }

    /** Incrementally append next-page items without disturbing current D-pad focus. */
    fun append(more: List<CardEntry>): Int {
        val start = items.size
        var added = 0
        for (c in more) {
            if (seenKeys.add("${c.siteKey}:${c.vodId}")) {
                items.add(c)
                added += 1
            }
        }
        if (added > 0) {
            notifyItemRangeInserted(start, added)
        }
        return added
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_vod_card, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.tvTitle.text = item.title
        val cleanBadge = UiFmt.shortBadge(item.badge)
        if (cleanBadge.isNotEmpty()) {
            holder.tvBadge.visibility = View.VISIBLE
            holder.tvBadge.text = cleanBadge
        } else {
            holder.tvBadge.visibility = View.GONE
        }
        if (item.sub.isNotEmpty()) {
            holder.tvSub.visibility = View.VISIBLE
            holder.tvSub.text = item.sub
        } else {
            holder.tvSub.visibility = View.GONE
        }
        PosterLoader.load(holder.ivPoster, item.pic)
        holder.itemView.setOnClickListener { onClick(item) }
        if (onItemFocused != null) {
            holder.itemView.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    val pos = holder.bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        onItemFocused.invoke(pos, items.size)
                    }
                }
            }
        }
    }

    override fun onViewRecycled(holder: VH) {
        super.onViewRecycled(holder)
        holder.ivPoster.setTag(R.id.tag_poster_url, "")
        holder.ivPoster.setImageResource(R.drawable.bg_poster_placeholder)
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val ivPoster: ImageView = v.findViewById(R.id.ivPoster)
        val tvBadge: TextView = v.findViewById(R.id.tvBadge)
        val tvTitle: TextView = v.findViewById(R.id.tvTitle)
        val tvSub: TextView = v.findViewById(R.id.tvSub)
    }
}

/** Fixed-width poster card used by the horizontal home rows. */
class VodRowAdapter(
    private val onClick: (CardEntry) -> Unit
) : RecyclerView.Adapter<VodRowAdapter.VH>() {

    private val items = ArrayList<CardEntry>()
    private val seenKeys = HashSet<String>()

    fun submit(list: List<CardEntry>) {
        val next = ArrayList<CardEntry>()
        val nextSeen = HashSet<String>()
        for (c in list) {
            if (nextSeen.add("${c.siteKey}:${c.vodId}")) next.add(c)
        }
        if (next == items) return
        items.clear()
        items.addAll(next)
        seenKeys.clear()
        seenKeys.addAll(nextSeen)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_vod_card_row, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.tvTitle.text = item.title
        val cleanBadge = UiFmt.shortBadge(item.badge)
        if (cleanBadge.isNotEmpty()) {
            holder.tvBadge.visibility = View.VISIBLE
            holder.tvBadge.text = cleanBadge
        } else {
            holder.tvBadge.visibility = View.GONE
        }
        if (item.sub.isNotEmpty()) {
            holder.tvSub.visibility = View.VISIBLE
            holder.tvSub.text = item.sub
        } else {
            holder.tvSub.visibility = View.GONE
        }
        PosterLoader.load(holder.ivPoster, item.pic)
        holder.itemView.setOnClickListener { onClick(item) }
    }

    override fun onViewRecycled(holder: VH) {
        super.onViewRecycled(holder)
        holder.ivPoster.setTag(R.id.tag_poster_url, "")
        holder.ivPoster.setImageResource(R.drawable.bg_poster_placeholder)
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val ivPoster: ImageView = v.findViewById(R.id.ivPoster)
        val tvBadge: TextView = v.findViewById(R.id.tvBadge)
        val tvTitle: TextView = v.findViewById(R.id.tvTitle)
        val tvSub: TextView = v.findViewById(R.id.tvSub)
    }
}

class ContinueAdapter(
    private val onClick: (HistoryEntry) -> Unit
) : RecyclerView.Adapter<ContinueAdapter.VH>() {

    private var items: List<HistoryEntry> = emptyList()

    fun submit(list: List<HistoryEntry>) {
        if (items == list) return
        items = list
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_continue_card, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val h = items[position]
        holder.tvTitle.text = h.vodName
        holder.tvSub.text = if (h.positionMs > 5000L) {
            "${h.epName} · ${UiFmt.formatMs(h.positionMs)}"
        } else {
            h.epName.ifBlank { "继续观看" }
        }
        val pct = if (h.durationMs > 0L) {
            ((h.positionMs * 100L) / h.durationMs).toInt().coerceIn(2, 100)
        } else {
            0
        }
        holder.pb.progress = pct
        PosterLoader.load(holder.ivPoster, h.vodPic)
        holder.itemView.setOnClickListener { onClick(h) }
    }

    override fun onViewRecycled(holder: VH) {
        super.onViewRecycled(holder)
        holder.ivPoster.setTag(R.id.tag_poster_url, "")
        holder.ivPoster.setImageResource(R.drawable.bg_poster_placeholder)
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val ivPoster: ImageView = v.findViewById(R.id.ivContPoster)
        val tvTitle: TextView = v.findViewById(R.id.tvContTitle)
        val tvSub: TextView = v.findViewById(R.id.tvContSub)
        val pb: ProgressBar = v.findViewById(R.id.pbContProgress)
    }
}

class ChannelTabAdapter(
    private val layoutRes: Int = R.layout.item_channel_tab,
    private val onSelect: (Int, CategoryItem) -> Unit
) : RecyclerView.Adapter<ChannelTabAdapter.VH>() {

    private var items: List<CategoryItem> = emptyList()
    var selectedPos: Int = 0
        private set

    fun submit(list: List<CategoryItem>, selected: Int = 0) {
        val sel = selected.coerceIn(0, (list.size - 1).coerceAtLeast(0))
        if (items == list && selectedPos == sel) return
        items = list
        selectedPos = sel
        notifyDataSetChanged()
    }

    fun setSelected(pos: Int) {
        if (pos == selectedPos || pos !in items.indices) return
        val old = selectedPos
        selectedPos = pos
        notifyItemChanged(old)
        notifyItemChanged(pos)
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(layoutRes, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.tv.text = item.name
        holder.tv.isSelected = (position == selectedPos)
        holder.tv.setOnClickListener {
            setSelected(position)
            onSelect(position, item)
        }
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val tv: TextView = v.findViewById(R.id.tvTab)
    }
}

class ChipAdapter(
    private val onClick: (Int, String) -> Unit
) : RecyclerView.Adapter<ChipAdapter.VH>() {

    private var items: List<String> = emptyList()
    var selectedPos: Int = -1
        private set
    var focusedPos: Int = -1
        private set

    fun submit(list: List<String>, selected: Int = -1) {
        if (items == list) {
            if (selectedPos != selected) {
                val old = selectedPos
                selectedPos = selected
                if (old in items.indices) notifyItemChanged(old)
                if (selected in items.indices) notifyItemChanged(selected)
            }
            return
        }
        items = list
        selectedPos = selected
        focusedPos = -1
        notifyDataSetChanged()
    }

    fun setSelected(pos: Int) {
        val old = selectedPos
        selectedPos = pos
        if (old in items.indices) notifyItemChanged(old)
        if (pos in items.indices) notifyItemChanged(pos)
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_chip, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val label = items[position]
        holder.tv.text = label
        holder.tv.isSelected = (position == selectedPos)
        holder.tv.setOnClickListener { onClick(position, label) }
        holder.tv.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                val p = holder.bindingAdapterPosition
                if (p != RecyclerView.NO_POSITION) focusedPos = p
            }
        }
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val tv: TextView = v.findViewById(R.id.tvChip)
    }
}

/** Rich suggestion chip: title + optional year/type metadata from the aggregator. */
class SuggestAdapter(
    private val onClick: (Int, SuggestItem) -> Unit
) : RecyclerView.Adapter<SuggestAdapter.VH>() {

    private var items: List<SuggestItem> = emptyList()

    fun submit(list: List<SuggestItem>) {
        if (items == list) return
        items = list
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_suggest_chip, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.tvTitle.text = item.title
        val meta = listOf(item.year, item.area, item.typeName)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" · ")
        holder.tvMeta.text = meta
        holder.tvMeta.visibility = if (meta.isEmpty()) View.GONE else View.VISIBLE
        holder.itemView.setOnClickListener { onClick(position, item) }
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val tvTitle: TextView = v.findViewById(R.id.tvSuggestTitle)
        val tvMeta: TextView = v.findViewById(R.id.tvSuggestMeta)
    }
}
