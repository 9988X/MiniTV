package com.minitv.live.ui

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.doOnNextLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.minitv.live.R
import com.minitv.live.data.Channel
import com.minitv.live.data.M3uParser
import com.minitv.live.data.Programme
import com.minitv.live.data.Repo

/** 显示频道分组和节目单。电视通过方向键浏览，确认后切台。 */
class ChannelDrawer(
    private val activity: Activity,
    private val repo: Repo,
    private val root: View,
    private val listener: Listener,
    private val landscape: Boolean,
    private val isTv: Boolean
) {

    interface Listener {
        fun onPickChannel(channel: Channel)
        fun onAddSource()
    }

    private val rvGroups: ChannelDrawerList = root.findViewById(R.id.rvGroups)
    private val rvChannels: ChannelDrawerList = root.findViewById(R.id.rvChannels)
    private val listEmpty: View = root.findViewById(R.id.listEmpty)
    private val tvListEmpty: TextView = root.findViewById(R.id.tvListEmpty)
    private val btnAdd: TextView = root.findViewById(R.id.btnDrawerAdd)
    private var accent = repo.themeColor.accent(activity, portrait = !landscape)
    private var itemColors = landscapeItemColors(activity, accent)
    private val groupsLayout = LinearLayoutManager(activity)
    private val channelsLayout = LinearLayoutManager(activity)

    private val rows = ArrayList<Row>()

    private var filtered: List<Channel> = emptyList()

    private var anchor = 0
    private var selected = 0
    private var currentId = -1L
    private var opened = false

    private var focusChannelAfterLayout = false

    private val groupAdapter = GroupAdapter()
    private val channelAdapter = ChannelAdapter()

    /** 展开块的进度条每秒走一格；跨档时把整块重排一次 */
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (!opened) return
            tickProgrammeRows()
            handler.postDelayed(this, 1000)
        }
    }

    private class Row(val label: String, val kind: Int)

    init {
        rvGroups.layoutManager = groupsLayout
        rvGroups.adapter = groupAdapter
        rvChannels.layoutManager = channelsLayout
        rvChannels.adapter = channelAdapter
        rvChannels.itemAnimator = null
        if (isTv) rvGroups.itemAnimator = null
        rvGroups.keepVerticalFocus = isTv
        rvChannels.keepVerticalFocus = isTv
        rvGroups.isFocusable = false
        rvChannels.isFocusable = false
        btnAdd.setOnClickListener { listener.onAddSource() }
        btnAdd.isFocusable = isTv
        if (isTv && landscape) btnAdd.isFocusableInTouchMode = true
    }

    fun applyThemeColor() {
        accent = repo.themeColor.accent(activity, portrait = !landscape)
        itemColors = landscapeItemColors(activity, accent)
        when {
            landscape -> btnAdd.setTextColor(itemColors)
            isTv -> btnAdd.enableTvPrimaryFocus(accent)
            else -> btnAdd.backgroundTintList = ColorStateList.valueOf(accent)
        }
        groupAdapter.notifyDataSetChanged()
        channelAdapter.notifyDataSetChanged()
    }

    fun isOpen(): Boolean = opened

    val selectedGroup: String? get() = rows.getOrNull(selected)?.label

    fun setNowChannel(channel: Channel?) {
        val previousId = currentId
        currentId = channel?.id ?: -1L
        if (opened && previousId != currentId) {
            for (id in listOf(previousId, currentId)) {
                val position = filtered.indexOfFirst { it.id == id }
                if (position >= 0) channelAdapter.notifyItemChanged(position)
            }
        }
    }

    /** 收藏 / 历史 / 节目单变化后刷新，不改变当前选中的分组，也不丢选中的那一台 */
    fun refresh() {
        val first = if (opened) channelsLayout.findFirstVisibleItemPosition() else RecyclerView.NO_POSITION
        val offset = channelsLayout.findViewByPosition(first)?.top ?: 0
        val keepId = filtered.getOrNull(if (first == RecyclerView.NO_POSITION) anchor else first)?.id ?: currentId
        val keep = selectedGroup
        buildRows(keep)
        applyFilter(keepId)
        if (first != RecyclerView.NO_POSITION && filtered.isNotEmpty()) {
            channelsLayout.scrollToPositionWithOffset(anchor, offset)
        }
    }

    fun open(group: String? = null) {
        if (opened) return
        opened = true
        buildRows(group ?: selectedGroup)
        if (selected !in rows.indices) selected = 0
        applyFilter(currentId)

        // 当前频道不在所选分组里，就退回「全部」或当前频道所属分组
        val currentGroup = repo.channels.firstOrNull { it.id == currentId }?.group
        val fallback = rows.indexOfFirst { it.kind == KIND_ALL }.takeIf { it >= 0 }
            ?: rows.indexOfFirst { it.kind == KIND_NORMAL && it.label == currentGroup }.takeIf { it >= 0 }
            ?: rows.indexOfFirst { it.kind == KIND_NORMAL }.takeIf { it >= 0 }
            ?: 0
        if (group == null && currentId > 0 && filtered.none { it.id == currentId }) {
            selected = fallback
            applyFilter(currentId)
        }

        root.translationX = 0f
        root.visibility = View.VISIBLE
        if (isTv) focusList()

        handler.removeCallbacks(tick)
        handler.postDelayed(tick, 1000)
    }

    fun close() {
        if (!opened) return
        opened = false
        focusChannelAfterLayout = false
        handler.removeCallbacks(tick)
        root.translationX = 0f
        root.visibility = View.GONE
        activity.findViewById<View>(R.id.root).requestFocus()
    }

    /** 退到后台：停掉 1 秒的进度刷新（抽屉状态保留，回来接着刷） */
    fun pause() = handler.removeCallbacks(tick)

    fun resume() {
        if (!opened) return
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    fun focusList() {
        if (!opened || !isTv || focusChannelAfterLayout || rvChannels.hasFocus()) return
        if (filtered.isEmpty()) {
            if (btnAdd.isShown) btnAdd.requestFocus() else focusRail()
            return
        }
        val target = channelsLayout.findViewByPosition(anchor)
        if (target != null && !rvChannels.hasPendingAdapterUpdates() && target.requestFocus()) return

        channelsLayout.scrollToPositionWithOffset(anchor, 0)
        focusChannelAfterLayout = true
        rvChannels.doOnNextLayout {
            if (!opened || !focusChannelAfterLayout) return@doOnNextLayout
            focusChannelAfterLayout = false
            if (channelsLayout.findViewByPosition(anchor)?.requestFocus() != true) focusRail()
        }
    }

    fun movePendingChannelFocus(delta: Int): Boolean {
        if (!focusChannelAfterLayout || filtered.isEmpty()) return false
        val next = (anchor + delta).coerceIn(filtered.indices)
        if (next != anchor) {
            anchor = next
            channelsLayout.scrollToPositionWithOffset(anchor, 0)
        }
        return true
    }

    fun focusRail() {
        if (!opened || !isTv) return
        focusChannelAfterLayout = false
        if (groupsLayout.findViewByPosition(selected)?.requestFocus() == true) return
        groupsLayout.scrollToPosition(selected)
        rvGroups.doOnNextLayout {
            if (opened && !focusChannelAfterLayout && !rvChannels.hasFocus()) {
                groupsLayout.findViewByPosition(selected)?.requestFocus()
            }
        }
    }

    /** 展开块：正在播的时间 / 进度 / 剩余，加接下来几档 */
    private fun populateExpanded(holder: ChannelAdapter.VH, channel: Channel) {
        val epg = repo.epg
        val now = System.currentTimeMillis()
        val all = epg?.forChannel(channel).orEmpty()
        val current = epg?.now(channel, now)
        holder.expStart = current?.start ?: -1L
        holder.now.text = current?.title.orEmpty()
        holder.now.visibility = if (current == null) View.GONE else View.VISIBLE

        if (current != null) {
            val stop = stopOf(current)
            holder.epgNowTime.visibility = View.VISIBLE
            holder.epgNowTime.text = "${hhmm(current.start)}–${hhmm(stop)}"
            holder.epgTrack.visibility = View.VISIBLE
            applyProgress(holder, current)
        } else {
            val next = all.firstOrNull { it.start > now }
            val status = when {
                next != null && !landscape -> "${hhmm(next.start)} 起"
                next == null -> "暂无在播节目"
                else -> ""
            }
            holder.epgNowTime.text = status
            holder.epgNowTime.visibility = if (status.isNotEmpty()) View.VISIBLE else View.GONE
            holder.epgTrack.visibility = View.GONE
        }

        // 接下来几档：从正在播的下一档开始
        holder.epgNext.removeAllViews()
        var shown = 0
        var next = epg?.next(channel, now)
        repeat(if (landscape && current == null) 3 else 2) {
            val p = next ?: return@repeat
            holder.epgNext.addView(TextView(activity).apply {
                text = "${hhmm(p.start)} ${p.title}"
                setTextColor(ContextCompat.getColor(activity, if (landscape) R.color.landscape_secondary else R.color.text_dim))
                textSize = if (landscape) 11f else 12f
                includeFontPadding = false
                if (landscape && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isFallbackLineSpacing = false
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            shown++
            next = epg?.next(channel, p.start)
        }
        holder.epgNext.visibility = if (shown > 0) View.VISIBLE else View.GONE
    }

    private fun tickProgrammeRows() {
        val epg = repo.epg ?: return
        val now = System.currentTimeMillis()
        for (i in 0 until rvChannels.childCount) {
            val holder = rvChannels.getChildViewHolder(rvChannels.getChildAt(i)) as ChannelAdapter.VH
            if (holder.epgBox.visibility != View.VISIBLE) continue
            val position = holder.bindingAdapterPosition
            if (position == RecyclerView.NO_POSITION) continue
            val channel = filtered.getOrNull(position) ?: continue
            val current = epg.now(channel, now)
            if ((current?.start ?: -1L) != holder.expStart) populateExpanded(holder, channel)
            else if (current != null) applyProgress(holder, current)
        }
    }

    private fun applyProgress(holder: ChannelAdapter.VH, p: Programme) {
        val now = System.currentTimeMillis()
        val stop = stopOf(p)
        val total = (stop - p.start).coerceAtLeast(1L)
        val pct = ((now - p.start).toFloat() / total).coerceIn(0f, 1f)
        holder.epgBar.pivotX = 0f
        holder.epgBar.scaleX = pct
    }

    private fun stopOf(p: Programme): Long = if (p.stop > p.start) p.stop else p.start + 60_000L

    // ------------------------------------------------------------ 数据

    private fun buildRows(keepGroup: String? = selectedGroup) {
        rows.clear()
        if (repo.showAllChannels) rows.add(Row("全部", KIND_ALL))
        if (repo.showFavoriteChannels) rows.add(Row("收藏", KIND_FAV))
        if (repo.showRecentChannels) rows.add(Row("最近", KIND_HISTORY))
        for (group in repo.groups) {
            if (group != M3uParser.ALL) rows.add(Row(group, KIND_NORMAL))
        }
        selected = rows.indexOfFirst { it.label == keepGroup }
            .takeIf { it >= 0 }
            ?: rows.indexOfFirst { it.kind == KIND_ALL }.takeIf { it >= 0 }
            ?: 0
        groupAdapter.notifyDataSetChanged()
    }

    private fun applyFilter(keepId: Long = -1L, notifyGroups: Boolean = true) {
        val row = rows.getOrNull(selected)
        filtered = when {
            row == null || row.kind == KIND_ALL -> repo.channels
            row.kind == KIND_FAV -> {
                val fav = repo.favorites()
                if (fav.isEmpty()) emptyList() else repo.channels.filter { fav.contains(it.id) }
            }
            row.kind == KIND_HISTORY -> {
                val byId = HashMap<Long, Channel>(repo.channels.size * 2)
                for (c in repo.channels) byId[c.id] = c
                repo.history().mapNotNull { byId[it] }
            }
            else -> repo.channels.filter { it.group == row.label }
        }

        anchor = filtered.indexOfFirst { it.id == keepId }.coerceAtLeast(0)

        channelAdapter.notifyDataSetChanged()
        if (notifyGroups) groupAdapter.notifyDataSetChanged()

        val empty = filtered.isEmpty()
        rvChannels.visibility = if (empty) View.GONE else View.VISIBLE
        listEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        if (empty) {
            val noSource = repo.channels.isEmpty()
            tvListEmpty.text = if (noSource) "还没有导入播放源" else "这个分组没有频道"
            btnAdd.visibility = if (noSource) View.VISIBLE else View.GONE
        } else if (opened) {
            channelsLayout.scrollToPositionWithOffset(anchor, 0)
        }
    }

    private fun selectGroup(position: Int) {
        if (position == selected || position !in rows.indices) return
        val old = selected
        selected = position
        // 只刷新变化的两行：整表 notify 会把正在聚焦的分组行一起重绑，焦点容易丢
        groupAdapter.notifyItemChanged(old)
        groupAdapter.notifyItemChanged(position)
        applyFilter(notifyGroups = false)
    }

    private fun dp(v: Int): Int = (activity.resources.displayMetrics.density * v).toInt()

    // ------------------------------------------------------------ Adapter

    private inner class GroupAdapter : RecyclerView.Adapter<GroupAdapter.VH>() {

        inner class VH(val label: TextView) : RecyclerView.ViewHolder(label)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val layout = if (landscape) R.layout.item_drawer_group_landscape else R.layout.item_drawer_group_portrait
            val label = LayoutInflater.from(parent.context).inflate(layout, parent, false) as TextView
            label.isFocusable = isTv
            if (isTv) label.isFocusableInTouchMode = true
            return VH(label)
        }

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val row = rows[position]
            holder.label.text = row.label
            holder.itemView.isSelected = position == selected
            if (landscape) {
                holder.label.setTextColor(itemColors)
                holder.label.typeface = if (position == selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            } else if (holder.label.isSelected) {
                val background = holder.label.background.mutate().current as? LayerDrawable
                background?.findDrawableByLayerId(R.id.portraitRailAccent)?.setTint(accent)
            }
            if (isTv) holder.itemView.setOnFocusChangeListener { _, has ->
                if (has) selectGroup(holder.bindingAdapterPosition)
            }
            holder.itemView.setOnClickListener {
                val p = holder.bindingAdapterPosition
                if (p != RecyclerView.NO_POSITION) selectGroup(p)
            }
        }
    }

    private inner class ChannelAdapter : RecyclerView.Adapter<ChannelAdapter.VH>() {

        inner class VH(
            root: View,
            val bar: View?,
            val num: TextView,
            val name: TextView,
            val now: TextView,
            val epgBox: View,
            val epgNowTime: TextView,
            val epgTrack: FrameLayout,
            val epgBar: View,
            val epgNext: LinearLayout
        ) : RecyclerView.ViewHolder(root) {
            val header: View? = root.findViewById(R.id.portraitChannelHeader)
            private val logoFallback: TextView? = root.findViewById(R.id.tvDrawerLogo)
            private val logoImage: ImageView? = root.findViewById(R.id.ivDrawerLogo)
            lateinit var channel: Channel
            /** 展开块里正在显示的是哪一档（start 时间戳）；-1 表示没在播任何一档 */
            var expStart: Long = -1L

            fun bindLogo() {
                logoFallback?.let {
                    applyChannelLogo(it, logoImage, channel.name, channel.logo, maxTextSizeSp = if (landscape) 18 else 64)
                }
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val layout = if (landscape) R.layout.item_drawer_channel_landscape else R.layout.item_drawer_channel_portrait
            val v = LayoutInflater.from(parent.context).inflate(layout, parent, false)
            v.isFocusable = isTv
            if (isTv) v.isFocusableInTouchMode = true
            return VH(
                v,
                v.findViewById(R.id.onairBar),
                v.findViewById(R.id.tvNum),
                v.findViewById(R.id.tvName),
                v.findViewById(R.id.tvNow),
                v.findViewById(R.id.epgBox),
                v.findViewById(R.id.epgNowTime),
                v.findViewById(R.id.epgTrack),
                v.findViewById(R.id.epgBar),
                v.findViewById(R.id.epgNext)
            )
        }

        override fun getItemCount(): Int = filtered.size

        // 预取的行等到上屏再加载，滚动时优先服务可见台标。
        override fun onViewAttachedToWindow(holder: VH) = holder.bindLogo()

        override fun onBindViewHolder(holder: VH, position: Int) {
            val c = filtered[position]
            holder.channel = c
            if (holder.itemView.isAttachedToWindow) holder.bindLogo()
            val onAir = c.id == currentId
            holder.num.text = if (landscape) c.num.toString().padStart(3, '0') else c.num.toString()
            holder.num.textSize = when {
                landscape -> if (c.num > 999) 13f else 16f
                else -> if (c.num > 999) 17f else 22f
            }
            holder.name.text = c.name
            holder.bar?.visibility = if (onAir) View.VISIBLE else View.GONE
            holder.itemView.isActivated = onAir
            holder.epgBar.setBackgroundColor(accent)
            holder.bar?.setBackgroundColor(accent)
            if (landscape) {
                holder.num.setTextColor(itemColors)
                holder.name.setTextColor(itemColors)
            } else {
                holder.itemView.backgroundTintList = ColorStateList.valueOf(accent)
            }

            val expanded = repo.epg?.forChannel(c).orEmpty().isNotEmpty()
            holder.header?.let { header ->
                val height = dp(when {
                    landscape -> if (expanded) 40 else 50
                    expanded -> 42
                    else -> 52
                })
                if (landscape) {
                    header.minimumHeight = height
                } else if (header.layoutParams.height != height) {
                    header.layoutParams = header.layoutParams.apply { this.height = height }
                }
            }
            holder.epgBox.visibility = if (expanded) View.VISIBLE else View.GONE
            if (expanded) {
                populateExpanded(holder, c)
            } else {
                holder.expStart = -1L
            }

            if (isTv) holder.itemView.setOnFocusChangeListener { _, has ->
                val p = holder.bindingAdapterPosition
                if (has && p != RecyclerView.NO_POSITION) anchor = p
            }
            holder.itemView.setOnClickListener {
                val p = holder.bindingAdapterPosition
                filtered.getOrNull(p)?.let(listener::onPickChannel)
            }
        }
    }

    private companion object {
        const val KIND_ALL = 0
        const val KIND_FAV = 1
        const val KIND_HISTORY = 2
        const val KIND_NORMAL = 3

    }
}

internal class ChannelDrawerList(context: Context, attrs: AttributeSet) : RecyclerView(context, attrs) {
    var keepVerticalFocus = false

    override fun focusSearch(focused: View, direction: Int): View? {
        val next = super.focusSearch(focused, direction)
        if (keepVerticalFocus && (direction == View.FOCUS_UP || direction == View.FOCUS_DOWN)) {
            // RecyclerView 找不到同列的下一项时会向父容器搜索，换列由左右键处理。
            if (next != null && findContainingItemView(next) == null) return focused
        }
        return next
    }
}
