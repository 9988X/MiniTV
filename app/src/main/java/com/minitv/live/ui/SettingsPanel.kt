package com.minitv.live.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckedTextView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.doOnNextLayout
import com.minitv.live.BuildConfig
import com.minitv.live.R
import com.minitv.live.data.Repo
import com.minitv.live.data.Source
import com.minitv.live.data.ThemeColor
import com.minitv.live.util.DeviceCaps
import com.minitv.live.util.ProblemFeedback
import com.minitv.live.util.SourceDoctor
import com.minitv.live.web.ConfigServer

/**
 * 全屏设置。移动端竖屏按分类连续滚动，其余布局通过左侧导航切换分类。
 */
class SettingsPanel(
    private val activity: Activity,
    private val repo: Repo,
    private val layer: View,
    private val feedback: ProblemFeedback,
    private val onStartFeedback: () -> Unit,
    private val onChanged: () -> Unit,
    private val onThemeColorChanged: () -> Unit,
    private val onAddSource: () -> Unit,
    private val onToast: (String) -> Unit,
    private val onSourcesChanged: () -> Unit = {},
    private val onCacheCleared: () -> Unit = {},
    private val portrait: Boolean,
    private val isTv: Boolean
) {

    private val landscape = !portrait
    private var accent = repo.themeColor.accent(activity, portrait)
    private val pane: LinearLayout = layer.findViewById(R.id.setPane)
    private val scroll: ScrollView = layer.findViewById(R.id.setScroll)
    private val tvVersion: TextView = layer.findViewById(R.id.tvVersion)

    private val navLabels = arrayOf("直播", "节目", "播放", "网络", "设备", "关于")
    private val navViews = ArrayList<TextView>()

    private var selected = 0
    private val updateDialog = UpdateDialog(activity)
    private var doctorTask: SourceDoctor.Inspection? = null
    private var doctorDialog: AlertDialog? = null
    private var doctorGeneration = 0
    private var sourceRefreshing = false
    private var epgUpdating = false

    // 左下角二维码区（移动端可空）
    private val qrBox: View?
    private val qrFrame: View?
    private val ivQr: ImageView?
    private val tvQrState: TextView?
    private val tvQrUrl: TextView?

    init {
        val navBox = layer.findViewById<LinearLayout>(R.id.navBox)
        if (!isTv) {
            scroll.isFocusable = false
            (navBox?.parent as? ScrollView)?.isFocusable = false
        }
        if (navBox != null) {
            val icons = intArrayOf(R.drawable.ic_s_list, R.drawable.ic_s_history, R.drawable.ic_s_play,
                R.drawable.ic_s_wifi, R.drawable.ic_s_phone, R.drawable.ic_s_info)
            navLabels.forEachIndexed { i, label ->
                val v = LayoutInflater.from(activity)
                    .inflate(R.layout.item_setting_nav_landscape, navBox, false) as TextView
                v.text = label
                val icon = ContextCompat.getDrawable(activity, icons[i])?.mutate()
                icon?.setBounds(0, 0, dp(20), dp(20))
                v.setCompoundDrawablesRelative(icon, null, null, null)
                selectNav(v, i == selected)
                v.setOnClickListener { setActive(i) }
                v.isFocusable = isTv
                if (isTv) {
                    v.isFocusableInTouchMode = true
                    v.setOnFocusChangeListener { _, has -> if (has) setActive(i) }
                }
                navBox.addView(v)
                navViews.add(v)
            }
            navBox.addView(Space(activity), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ))
        }

        if (isTv && navBox != null) {
            val box = LayoutInflater.from(activity).inflate(R.layout.view_qr_box, navBox, false)
            qrFrame = box.findViewById<View>(R.id.qrFrame)
            ivQr = box.findViewById<ImageView>(R.id.ivQr)
            tvQrState = box.findViewById<TextView>(R.id.tvQrState)
            tvQrUrl = box.findViewById<TextView>(R.id.tvQrUrl)
            // 方向键移到底部时，左侧导航可滚动到完整的二维码。
            box.setBackgroundResource(R.drawable.bg_landscape_item)
            box.isFocusableInTouchMode = true
            box.visibility = View.GONE
            navBox.addView(box, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            qrBox = box
        } else {
            qrBox = null
            qrFrame = null
            ivQr = null
            tvQrState = null
            tvQrUrl = null
        }

        applyNavigationColors()
        tvVersion.text = BuildConfig.VERSION_NAME
    }

    /**
     * 网页配置后台：只在设置页打开期间运行，设置页一关就停，不留后台线程。
     * 手机扫码 → 浏览器里管理播放源 / 查频道 / 改设置。
     */
    private val web = ConfigServer(activity, repo,
        feedback = feedback,
        onSourcesChanged = { onSourcesChanged() },
        onSettingsChanged = { playbackChanged ->
            if (playbackChanged) onChanged()
            refresh()
        },
        onLogoCacheCleared = { refresh(); onCacheCleared() }
    )

    val visible: Boolean get() = layer.visibility == View.VISIBLE
    val scrollY: Int get() = scroll.scrollY

    fun open(scrollY: Int = 0, device: Boolean = false) {
        layer.visibility = View.VISIBLE
        if (device && selected != 4) setActive(4) else buildPane(selected, keepScroll = false)
        if (portrait && scrollY != 0) scroll.doOnNextLayout { scroll.scrollTo(0, scrollY) }
        if (isTv) focusSelectedNav()
        startWeb()
    }

    fun close() {
        layer.visibility = View.GONE
        updateDialog.close()
        cancelDoctor()
        stopWeb()
    }

    /** 应用退到后台时关闭设置页发起的弹窗并暂停网页配置。 */
    fun pause() {
        updateDialog.close()
        cancelDoctor()
        stopWeb()
    }

    fun resumeWeb() {
        if (visible) startWeb()
    }

    private fun startWeb() {
        // 手机和平板也启动网页配置服务，电视在导航栏底部额外显示入口。
        val box = qrBox ?: run { if (!web.running) web.start(); return }
        box.visibility = View.VISIBLE
        if (!web.running) {
            val url = web.start()
            if (url == null) {
                qrFrame?.visibility = View.GONE
                tvQrUrl?.text = ""
                tvQrState?.text = "未连接网络，网页配置不可用"
                tvQrState?.visibility = View.VISIBLE
                return
            }
            val bmp = Qr.bitmap(url)
            if (bmp == null) {
                qrFrame?.visibility = View.GONE
                tvQrUrl?.text = url
            } else {
                ivQr?.setImageBitmap(bmp)
                qrFrame?.visibility = View.VISIBLE
                tvQrUrl?.text = url.replace("/?", "/\n")
            }
        }
        tvQrState?.visibility = View.GONE
    }

    private fun stopWeb() {
        qrBox?.visibility = View.GONE
        web.stop()
    }

    fun focusSelectedNav() {
        navViews.getOrNull(selected)?.requestFocus()
    }

    fun focusFirstSetting() {
        if (!pane.hasFocus()) pane.getFocusables(View.FOCUS_FORWARD).firstOrNull()?.requestFocus()
    }

    /** 设置页正开着时，外部数据变了（比如刚导入了新源）就重画一次 */
    fun refresh() {
        val nextAccent = repo.themeColor.accent(activity, portrait)
        if (accent != nextAccent) {
            accent = nextAccent
            applyNavigationColors()
            onThemeColorChanged()
        }
        if (visible) buildPane(selected, keepScroll = true)
    }

    private fun applyNavigationColors() {
        val colors = landscapeItemColors(activity, accent)
        navViews.forEach { nav ->
            nav.setTextColor(colors)
            nav.compoundDrawablesRelative[0]?.setTintList(colors)
        }
        listOfNotNull(qrBox?.findViewById<TextView>(R.id.tvQrTitle), tvQrState, tvQrUrl).forEach { label ->
            label.setTextColor(label.tvFocusColors(label.textColors.defaultColor, focused = accent))
        }
    }

    private fun setActive(index: Int) {
        if (index !in navLabels.indices) return
        val changed = index != selected
        selected = index
        navViews.forEachIndexed { i, v -> selectNav(v, i == index) }
        if (changed) buildPane(index, keepScroll = false)
    }

    private fun selectNav(view: TextView, selected: Boolean) {
        view.isSelected = selected
        view.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    // ------------------------------------------------------------ 内容

    /**
     * 重画内容区。
     *
     * keepScroll = true 用于「改了一个值」的重画：设置行嵌在卡片里，
     * 焦点恢复必须递归找 tag（只在 pane 的直接子层找是找不到的，这就是以前
     * 一操作完焦点就掉回导航栏的原因），滚动位置也要按原样还原。
     */
    private fun buildPane(index: Int, keepScroll: Boolean) {
        val keepFocus = if (isTv && keepScroll) pane.findFocus()?.tag as? String else null
        val keepY = if (keepScroll) scroll.scrollY else 0
        pane.removeAllViews()
        if (!keepScroll) scroll.scrollTo(0, 0)

        if (portrait) {
            buildSource()
            buildEpg()
            buildPlay()
            buildNetwork()
            buildDevice()
            buildAbout()
        } else {
            when (index) {
                0 -> buildSource()
                1 -> buildEpg()
                2 -> buildPlay()
                3 -> buildNetwork()
                4 -> buildDevice()
                else -> buildAbout()
            }
        }

        scroll.doOnNextLayout {
            if (keepScroll || landscape) scroll.scrollTo(0, keepY)
            if (visible && keepFocus != null) pane.findViewWithTag<View>(keepFocus)?.requestFocus()
        }
    }

    private fun buildSource() {
        title("直播")
        val cache = LogoLoader.cacheInfo(activity)
        card {
            val src = repo.activeSource
            row("切换直播源", null, src?.let { "${it.name} · ${it.count} 个" } ?: "未导入") { pickSource() }
            if (src == null || src.url.isNotEmpty()) {
                val detail = if (src?.isDocument == true) "重新读取原文件" else "重新拉取并解析播放列表"
                row("刷新直播源", detail, if (sourceRefreshing) "正在更新…" else "立即刷新") { refreshSource() }
            }
            toggle("自动刷新直播源", "启动时刷新当前源，失败时沿用已保存的频道", repo.autoRefreshSource) {
                repo.autoRefreshSource = !repo.autoRefreshSource
                buildPane(selected, keepScroll = true)
            }
            row("导入直播源", "支持播放列表、单频道 HLS 地址及本地列表文件", "＋ 添加") { onAddSource() }
            row("删除直播源", null, if (repo.sources.isEmpty()) "暂无播放源" else "选择") {
                pickSource(forDeletion = true)
            }
            row(
                "清理频道台标缓存",
                "台标会缓存在本机，重启 App 后仍然有效；清理后下次显示重新联网加载",
                if (cache.count == 0) "无缓存" else "${cache.count} 张 · ${formatSize(cache.bytes)}"
            ) { clearLogoCache() }
        }
    }

    private fun buildEpg() {
        title("节目")
        val e = repo.epg
        val url = repo.epgUrl
        card {
            row(
                "节目单地址",
                "留空则使用列表自带的地址；列表没写时可以在这里手动指定",
                when {
                    url == null -> "未提供"
                    repo.epgUrlOverride.isNotBlank() -> "手动 · " + hostOf(url)
                    else -> "列表自带 · " + hostOf(url)
                }
            ) { editEpgUrl() }
            toggle(
                "优先按频道名称匹配",
                "先按名称模糊匹配，找不到时使用节目单频道 ID",
                repo.preferEpgChannelName
            ) {
                repo.preferEpgChannelName = !repo.preferEpgChannelName
            }
            row(
                "立即更新",
                epgStatusDesc(e),
                if (epgUpdating) "正在更新…" else if (e == null) "获取节目单" else "重新获取"
            ) { updateEpg(force = true) }
            row(
                "清理节目单缓存",
                "本地缓存 ${formatSize(repo.epgCacheBytes())}；清理后下次更新会重新下载",
                if (repo.epgCacheBytes() == 0L) "无缓存" else "清理"
            ) { clearEpg() }
            row("覆盖范围", null, e?.let { "${it.channelCount} 个频道 · ${it.programmeCount} 档节目" } ?: "—")
            row("数据时间", null, if (e != null && e.minStart > 0) "${stamp(e.minStart)} — ${stamp(e.maxStop)}" else "—")
        }
    }

    private fun epgStatusDesc(e: com.minitv.live.data.Epg?): String {
        if (e == null) {
            return if (repo.epgUrl == null) "当前列表没有节目单地址，需要手动指定"
            else "还没有节目单数据，点右侧获取"
        }
        val checked = repo.lastEpgCheck().coerceAtLeast(e.fetchedAt)
        val at = if (checked > 0) "上次更新 ${stamp(checked)}" else "更新时间未知"
        return if (repo.epgStale()) "$at · 数据已过期" else at
    }

    private fun hostOf(u: String): String {
        val h = try { java.net.URI(u).host } catch (ex: Exception) { null }
        return (h ?: u).removePrefix("www.")
    }

    private fun stamp(ms: Long): String {
        val c = java.util.Calendar.getInstance()
        c.timeInMillis = ms
        return "%02d-%02d %02d:%02d".format(
            c.get(java.util.Calendar.MONTH) + 1,
            c.get(java.util.Calendar.DAY_OF_MONTH),
            c.get(java.util.Calendar.HOUR_OF_DAY),
            c.get(java.util.Calendar.MINUTE)
        )
    }

    private fun editEpgUrl() {
        val initial = repo.epgUrlOverride.ifBlank { repo.epgUrl ?: "" }
        editText("节目单地址（XMLTV）", initial, "留空时使用列表自带的地址") { v ->
            repo.setEpgUrlOverride(v) {
                if (!visible) return@setEpgUrlOverride
                onToast(if (v.isBlank()) "已恢复为列表自带地址" else "已保存节目单地址")
                refresh()
                if (v.isNotBlank()) updateEpg(force = true)
            }
        }
    }

    private fun updateEpg(force: Boolean) {
        if (epgUpdating) return
        if (repo.epgUrl == null) {
            onToast("请先填写节目单地址")
            return
        }
        epgUpdating = true
        refresh()
        repo.ensureEpg(force = force) { _, msg ->
            epgUpdating = false
            onToast(msg)
            refresh()
        }
    }

    private fun clearEpg() {
        if (repo.epgCacheBytes() == 0L && repo.epg == null) {
            onToast("节目单缓存已经是空的")
            return
        }
        activity.settingsDialog()
            .setTitle("清理节目单缓存")
            .setMessage("只删除本机的节目单数据，频道列表与收藏不受影响。\n下次更新会重新下载（约 1–2 MB）。")
            .setPositiveButton("清理") { _, _ ->
                repo.clearEpgCache {
                    if (!visible) return@clearEpgCache
                    onToast("已清理节目单缓存")
                    refresh()
                }
            }
            .setNegativeButton("取消", null)
            .showSettingsDialog(activity)
    }

    private fun pickSource(forDeletion: Boolean = false) {
        val list = repo.sources
        if (list.isEmpty()) {
            onToast("还没有导入播放源")
            return
        }
        val active = repo.activeSourceId
        val activeIndex = list.indexOfFirst { it.id == active }
        val labels = list.mapIndexed { index, source ->
            (if (index == activeIndex) "● " else "") + sourceLabel(source)
        }
        val builder = activity.settingsDialog()
            .setTitle(if (forDeletion) "选择要删除的直播源" else "切换直播源")
            .setNegativeButton(R.string.cancel, null)
        val pick = DialogInterface.OnClickListener { _, which ->
            val source = list[which]
            if (forDeletion) {
                confirmSourceDeletion(source)
            } else if (source.id != active) {
                repo.setActive(source.id)
                onSourcesChanged()
                onToast("已切换到 ${source.name}")
            }
        }
        val adapter = object : ArrayAdapter<String>(builder.context, R.layout.item_mobile_dialog_source, labels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = super.getView(position, convertView, parent) as TextView
                row.isActivated = position == activeIndex
                val dialogAccent = repo.themeColor.accent(activity, portrait = true)
                val idle = if (row.isActivated) dialogAccent else color(R.color.text)
                if (isTv) {
                    if (convertView == null) row.setTvFocusBackground(dialogAccent, state = tvSelectedState)
                    row.setTextColor(row.tvFocusColors(idle, state = tvSelectedState))
                } else {
                    row.backgroundTintList = ColorStateList.valueOf(dialogAccent)
                    row.setTextColor(idle)
                }
                return row
            }
        }
        builder.setAdapter(adapter, pick).showSettingsDialog(activity)
    }

    private fun sourceLabel(source: Source): String {
        val name = if (source.name == source.url && source.url.startsWith("file:")) {
            Uri.parse(source.url).lastPathSegment ?: source.name
        } else source.name
        return "$name · ${source.count} 个频道"
    }

    private fun confirmSourceDeletion(source: Source) {
        activity.settingsDialog()
            .setTitle("删除直播源")
            .setMessage("确定删除「${sourceLabel(source)}」？" + if (source.isLocalFile) "" else "\n${source.url}")
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                val active = repo.activeSourceId
                repo.removeSource(source.id) {
                    if (activity.isDestroyed || activity.isFinishing) return@removeSource
                    if (repo.activeSourceId != active) onSourcesChanged() else refresh()
                    onToast("已删除「${source.name}」")
                }
            }
            .showSettingsDialog(activity)
    }

    private fun buildPlay() {
        title("播放")
        card {
            val theme = repo.themeColor
            row("主题色", null, theme.label) { pickThemeColor() }.findViewById<TextView>(R.id.tvValue).apply {
                setTextColor(accent)
                setCompoundDrawablesRelative(swatch(theme), null, null, null)
                compoundDrawablePadding = dp(6)
            }
            toggle(
                "帧率匹配",
                "4K50 内容在 60Hz 面板上必须切帧率，否则每 6 帧丢 1 帧",
                repo.preferFrameRateMatch
            ) {
                repo.preferFrameRateMatch = !repo.preferFrameRateMatch
                onChanged()
                buildPane(selected, keepScroll = true)
            }
            toggle(
                "去隔行",
                "硬解后由 GPU 补齐扫描线，失败时恢复普通硬解",
                repo.deinterlace
            ) {
                repo.deinterlace = !repo.deinterlace
                onChanged()
                buildPane(selected, keepScroll = true)
            }
            row("频道重试", "当前频道的所有线路失败后自动重试", "${repo.channelRetryCount} 次") {
                pickChannelRetryCount()
            }
            // 直播缓冲不再暴露成设置项：源能推多少前瞻基本是固定的，实测调到 1.5–3 秒
            // 用户也几乎分辨不出差别，统一按 Repo.BUFFER_SEC 走。
        }
        title("频道列表")
        card {
            toggle("显示全部", null, repo.showAllChannels) {
                repo.showAllChannels = !repo.showAllChannels
                buildPane(selected, keepScroll = true)
            }
            toggle("显示收藏", null, repo.showFavoriteChannels) {
                repo.showFavoriteChannels = !repo.showFavoriteChannels
                buildPane(selected, keepScroll = true)
            }
            toggle("显示最近", null, repo.showRecentChannels) {
                repo.showRecentChannels = !repo.showRecentChannels
                buildPane(selected, keepScroll = true)
            }
        }
    }

    private fun pickChannelRetryCount() {
        val choices = listOf(3, 6, 9)
        val builder = activity.settingsDialog()
        val adapter = object : ArrayAdapter<String>(
            builder.context, android.R.layout.simple_list_item_single_choice, choices.map { "$it 次" }
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = super.getView(position, convertView, parent) as CheckedTextView
                if (isTv) {
                    if (convertView == null) item.setTvFocusBackground(accent, state = tvSelectedState)
                    item.setTextColor(item.tvFocusColors(color(R.color.text), state = tvSelectedState))
                    item.checkMarkTintList = item.tvFocusColors(accent, state = tvSelectedState)
                } else {
                    item.checkMarkTintList = ColorStateList.valueOf(accent)
                }
                return item
            }
        }
        builder.setTitle("频道重试次数")
            .setSingleChoiceItems(adapter, choices.indexOf(repo.channelRetryCount)) { dialog, which ->
                repo.channelRetryCount = choices[which]
                dialog.dismiss()
                buildPane(selected, keepScroll = true)
            }
            .setNegativeButton(R.string.cancel, null)
            .showSettingsDialog(activity)
    }

    private fun pickThemeColor() {
        val choices = ThemeColor.entries
        val builder = activity.settingsDialog()
        val adapter = object : ArrayAdapter<String>(builder.context, android.R.layout.simple_list_item_single_choice,
            choices.map { it.label }) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = super.getView(position, convertView, parent) as CheckedTextView
                item.setCompoundDrawablesRelative(swatch(choices[position]), null, null, null)
                item.compoundDrawablePadding = dp(12)
                if (isTv) {
                    if (convertView == null) item.setTvFocusBackground(accent, state = tvSelectedState)
                    item.setTextColor(item.tvFocusColors(color(R.color.text), state = tvSelectedState))
                    item.checkMarkTintList = item.tvFocusColors(accent, state = tvSelectedState)
                } else {
                    item.checkMarkTintList = ColorStateList.valueOf(accent)
                }
                return item
            }
        }
        builder.setTitle("主题色")
            .setSingleChoiceItems(adapter, repo.themeColor.ordinal) { dialog, which ->
                dialog.dismiss()
                val theme = choices[which]
                if (repo.themeColor != theme) {
                    repo.themeColor = theme
                    refresh()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .showSettingsDialog(activity)
    }

    private fun swatch(theme: ThemeColor) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(theme.accent(activity, portrait))
        setStroke(dp(1), color(R.color.portrait_page))
        setBounds(0, 0, dp(14), dp(14))
    }

    private fun buildNetwork() {
        title("网络")
        card {
            row("User-Agent", "运营商源常按 UA 下发不同清晰度", shortUa(repo.userAgent)) {
                editText("User-Agent", repo.userAgent, "留空时使用默认 User-Agent", isUrl = false) {
                    repo.userAgent = it
                    onChanged()
                    buildPane(selected, keepScroll = true)
                }
            }
            row("Referer", "部分源要求带 Referer 才放行", repo.referer.ifBlank { "未设置" }) {
                editText("Referer", repo.referer, "留空时不发送 Referer") {
                    repo.referer = it
                    onChanged()
                    buildPane(selected, keepScroll = true)
                }
            }
        }
    }

    private fun buildDevice() {
        title("设备")
        val caps = DeviceCaps.get()
        capsCard(caps)
        card {
            row("运行设备自检", "4K 解码 / 输出分辨率 / 内存 / 网络", "运行") { runSelfCheck() }
            row("诊断当前源", "服务器连通性 / 鉴权占位符 / 协议", "检查") { runDoctor() }
            row("问题反馈", "开启记录后手动复现问题", if (feedback.recording) "记录中" else "打开") { showFeedback() }
        }
    }

    private fun buildAbout() {
        title("关于")
        card {
            row("版本", null, BuildConfig.VERSION_NAME)
            row("版本更新", null, "检查更新") { updateDialog.show() }
            row("机型", null, deviceLabel())
            row("播放内核", "media3 1.4.1 · 只使用硬件解码", "硬解")
            row("源数量", null, "${repo.sources.size} 个列表 / ${repo.channels.size} 个频道")
        }
    }

    // ------------------------------------------------------------ 组件

    /** 本机机型名：Build.MODEL 已含品牌时直接显示，否则「品牌 + model」 */
    private fun deviceLabel(): String {
        val brand = android.os.Build.BRAND?.takeIf { it.isNotBlank() } ?: "Android"
        val model = android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: "TV"
        val b = brand.lowercase().replaceFirstChar { it.uppercase() }
        return if (model.lowercase().startsWith(brand.lowercase())) model else "$b $model"
    }

    private fun title(text: String) {
        pane.addView(TextView(activity).apply {
            this.text = text
            setTextColor(if (landscape) accent else color(R.color.portrait_secondary))
            textSize = 14f
            setPadding(0, dp(if (landscape) 12 else 16), 0, dp(if (landscape) 6 else 8))
            ViewCompat.setAccessibilityHeading(this, true)
        })
    }

    private fun card(content: LinearLayout.() -> Unit) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            if (portrait) {
                setBackgroundResource(R.drawable.bg_portrait_card)
                val pad = dp(4)
                setPadding(pad, pad, pad, pad)
            }
            dividerDrawable = ContextCompat.getDrawable(activity, R.drawable.bg_portrait_divider)
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
        }
        pane.addView(box, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(if (landscape) 12 else 8) })
        box.content()
    }

    private fun bindRowIcon(v: View, key: String) {
        val icon = v.findViewById<ImageView>(R.id.ivSetIcon) ?: return
        val res = when {
            key.contains("语言") -> R.drawable.ic_s_globe
            key.contains("个性化") || key.contains("主题") -> R.drawable.ic_s_palette
            key.contains("缓存") -> R.drawable.ic_s_storage
            key.contains("标签") -> R.drawable.ic_s_tag
            key.contains("评价") -> R.drawable.ic_s_star
            key.contains("播放器") -> R.drawable.ic_s_play
            key.contains("后台") -> R.drawable.ic_s_playcircle
            key.contains("画中画") -> R.drawable.ic_s_pip
            key.contains("下一频道") -> R.drawable.ic_s_next
            key.contains("进度") -> R.drawable.ic_s_history
            key.contains("换台") -> R.drawable.ic_s_shuffle
            key.contains("分辨率") || key.contains("布局") -> R.drawable.ic_s_tune
            key.contains("节目单") || key.contains("EPG") -> R.drawable.ic_s_list
            key.contains("播放源") || key.contains("直播源") -> R.drawable.ic_s_list
            key.contains("User-Agent") || key.contains("Referer") || key.contains("网络") -> R.drawable.ic_s_wifi
            key.contains("自检") || key.contains("诊断") || key.contains("设备") || key.contains("机型") ||
                key == "问题反馈" -> R.drawable.ic_s_phone
            key.contains("帧率") || key.contains("隔行") -> R.drawable.ic_s_tune
            key.contains("版本") || key.contains("内核") || key.contains("源数量") || key.contains("关于") -> R.drawable.ic_s_info
            else -> R.drawable.ic_s_settings
        }
        icon.setImageResource(res)
        if (portrait) {
            icon.setBackgroundResource(R.drawable.bg_portrait_setting_icon)
            icon.backgroundTintList = ColorStateList.valueOf(accent)
        }
        val tint = if (landscape) color(R.color.landscape_secondary) else accent
        icon.imageTintList = if (isTv) icon.tvFocusColors(tint, focused = accent) else ColorStateList.valueOf(tint)
        val pad = dp(if (landscape) 2 else 4)
        icon.setPadding(pad, pad, pad, pad)
        icon.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun inflateRow(parent: ViewGroup): View = LayoutInflater.from(activity)
        .inflate(R.layout.item_setting_mobile, parent, false)
        .apply {
            if (landscape) {
                minimumHeight = dp(56)
                setPaddingRelative(dp(16), dp(4), dp(16), dp(4))
            }
        }

    private fun LinearLayout.row(
        key: String,
        desc: String?,
        value: String?,
        onClick: (() -> Unit)? = null
    ): View {
        val v = inflateRow(this)
        v.tag = key
        bindRowIcon(v, key)
        v.findViewById<TextView>(R.id.tvKey).apply {
            text = key
            if (isTv) setTextColor(tvFocusColors(Color.WHITE, focused = accent)) else setTextColor(Color.WHITE)
        }
        v.findViewById<TextView>(R.id.tvDesc).apply {
            text = desc
            visibility = if (desc.isNullOrBlank()) View.GONE else View.VISIBLE
            textSize = 12f
            val idle = color(if (landscape) R.color.landscape_secondary else R.color.portrait_secondary)
            if (isTv) setTextColor(tvFocusColors(idle, focused = accent)) else setTextColor(idle)
        }
        v.findViewById<TextView>(R.id.tvValue).apply {
            text = value
            if (isTv) setTextColor(tvFocusColors(currentTextColor, focused = accent))
            if (portrait) maxWidth = dp(100)
        }
        v.findViewById<FrameLayout>(R.id.swBox).visibility = View.GONE
        bindFocusable(v, onClick)
        addView(v)
        return v
    }

    private fun LinearLayout.toggle(
        key: String,
        desc: String?,
        on: Boolean,
        onClick: () -> Unit
    ) {
        val v = row(key, desc, if (on) "已开启" else "已关闭", onClick)
        val tvValue = v.findViewById<TextView>(R.id.tvValue)
        val box = v.findViewById<FrameLayout>(R.id.swBox)
        tvValue.maxWidth = dp(if (landscape) 60 else 52)
        val valueColor = if (on) accent else color(R.color.text_dim)
        if (isTv) tvValue.setTextColor(tvValue.tvFocusColors(valueColor, focused = accent))
        else tvValue.setTextColor(valueColor)
        box.setBackgroundResource(R.drawable.bg_portrait_switch)
        box.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        ViewCompat.setAccessibilityDelegate(v, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.Switch"
                info.isCheckable = true
                info.isChecked = on
            }
        })
        box.visibility = View.VISIBLE
        box.isSelected = on
        if (on) box.backgroundTintList = ColorStateList.valueOf(accent)
        v.findViewById<View>(R.id.swKnob).translationX = if (on) dp(20).toFloat() else 0f
    }

    private fun bindFocusable(v: View, onClick: (() -> Unit)?) {
        if (onClick != null) {
            v.setOnClickListener { onClick() }
            if (landscape) v.setBackgroundResource(R.drawable.bg_landscape_item)
        }
        v.isFocusable = isTv && onClick != null
        if (v.isFocusable) v.isFocusableInTouchMode = true
    }

    private fun capsCard(caps: DeviceCaps.Caps) {
        val gap = dp(if (landscape) 8 else 6)
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            if (portrait) setBackgroundResource(R.drawable.bg_portrait_card)
            val horizontal = dp(if (landscape) 12 else 8)
            val vertical = dp(if (portrait) 8 else 12)
            setPadding(horizontal, vertical, horizontal, vertical)
        }
        pane.addView(box, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(if (landscape) 12 else 10) })

        if (!landscape) {
            box.addView(TextView(activity).apply {
                text = "本机解码能力"
                setTextColor(color(R.color.text_dim))
                textSize = 12f
                letterSpacing = 0.08f
            })
        }

        val grid = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            if (!landscape) setPadding(0, dp(9), 0, 0)
        }
        box.addView(grid)

        grid.addView(capCell(
            "HEVC 硬解",
            if (caps.hevcHw) "${caps.hevcMaxW}×${caps.hevcMaxH}" else "无硬解",
            caps.hevcHw
        ), weightParams(0))
        grid.addView(capCell(
            "AVC 硬解",
            if (caps.avcHw) "支持" else "无硬解",
            caps.avcHw
        ), weightParams(gap))

        box.addView(TextView(activity).apply {
            text = caps.soc + (caps.hevcDecoderName?.let { " · $it" } ?: "")
            setTextColor(color(R.color.portrait_secondary))
            textSize = 12f
            setPadding(2, dp(9), 2, 0)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
    }

    private fun capCell(label: String, value: String, ok: Boolean): LinearLayout {
        val cell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            if (portrait) setBackgroundResource(R.drawable.bg_portrait_cell)
            val pad = dp(if (portrait) 6 else 10)
            setPadding(pad, dp(7), pad, dp(8))
            minimumHeight = dp(if (landscape) 52 else 56)
        }
        cell.addView(TextView(activity).apply {
            text = label
            setTextColor(color(R.color.portrait_secondary))
            textSize = 12f
        })
        cell.addView(TextView(activity).apply {
            text = (if (ok) "● " else "○ ") + value
            setTextColor(color(if (ok) R.color.text else R.color.portrait_secondary))
            textSize = 12f
            setPadding(0, dp(4), 0, 0)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        return cell
    }

    private fun weightParams(marginStart: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            this.marginStart = marginStart
        }

    private fun color(id: Int) = ContextCompat.getColor(activity, id)

    // ------------------------------------------------------------ 动作

    private fun clearLogoCache() {
        val info = LogoLoader.cacheInfo(activity)
        if (info.count == 0) {
            onToast("台标缓存已经是空的")
            return
        }
        activity.settingsDialog()
            .setTitle("清理频道台标缓存")
            .setMessage("将删除 ${info.count} 张台标缓存，下次显示时重新联网加载。\n播放列表与收藏不受影响。")
            .setPositiveButton("清理") { _, _ ->
                val n = LogoLoader.clearCache(activity).count
                onToast("已清理 $n 张台标缓存")
                buildPane(selected, keepScroll = true)
                onCacheCleared()
            }
            .setNegativeButton("取消", null)
            .showSettingsDialog(activity)
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> "%.1f MB".format(java.util.Locale.US, bytes / 1048576f)
        bytes >= 1024 -> "%.0f KB".format(java.util.Locale.US, bytes / 1024f)
        else -> "$bytes B"
    }

    private fun refreshSource() {
        if (sourceRefreshing) return
        val url = repo.activeSource?.url?.takeIf { it.isNotEmpty() } ?: run {
            onToast("还没有导入播放源")
            return
        }
        sourceRefreshing = true
        refresh()
        repo.import(url, null, force = true) { ok, msg, _ ->
            sourceRefreshing = false
            if (ok) onSourcesChanged() else refresh()
            onToast(msg)
        }
    }

    private fun runSelfCheck() {
        val text = com.minitv.live.util.SelfCheck.run(activity, repo)
        activity.settingsDialog()
            .setTitle("设备自检")
            .setMessage(text)
            .setPositiveButton("知道了", null)
            .showSettingsDialog(activity)
    }

    fun showFeedback(interrupted: Boolean = false) {
        val instructions = when {
            interrupted -> "上次记录已中断。可以先查看报告，关闭设置后继续播放。"
            feedback.recording -> "正在记录。复现后连按两次返回键退出应用，结束记录。"
            else -> "开启后回到播放画面，请按平时的方式复现问题。复现后连按两次返回键退出应用。"
        }
        val builder = activity.settingsDialog().setTitle("问题反馈")
            .setMessage("$instructions\n\n报告保存在本机。重新打开设置后，可扫码进入网页配置，在「设备 → 问题反馈」下载最近报告。")
        if (interrupted) {
            builder.setPositiveButton("知道了", null)
        } else {
            builder.setPositiveButton(if (feedback.recording) "返回播放" else "开启记录") { _, _ -> onStartFeedback() }
                .setNegativeButton("取消", null)
        }
        if (feedback.hasReport) builder.setNeutralButton("查看报告") { _, _ -> showFeedbackReport() }
        builder.showSettingsDialog(activity)
    }

    private fun showFeedbackReport() {
        feedback.readReport { report ->
            if (!visible || activity.isFinishing || activity.isDestroyed) return@readReport
            val recent = report?.trimEnd()?.lines()?.takeLast(16)?.joinToString("\n")
            activity.settingsDialog()
                .setTitle("最近的问题反馈")
                .setMessage(recent ?: "无法读取最近报告。")
                .setPositiveButton("知道了", null)
                .showSettingsDialog(activity)
        }
    }

    private fun runDoctor() {
        val chs = repo.channels
        if (chs.isEmpty()) {
            onToast("还没有导入播放源")
            return
        }
        cancelDoctor()
        val dlg = activity.settingsDialog()
            .setTitle("源诊断")
            .setMessage("正在检查 ${chs.size} 个频道的服务器连通性…\n（约 3 秒）")
            .setPositiveButton("知道了", null)
            .create()
        doctorDialog = dlg
        dlg.setOnDismissListener { cancelDoctor(dismissDialog = false) }
        dlg.showSettingsDialog(activity)
        val generation = ++doctorGeneration
        val task = SourceDoctor.inspect(chs) { report ->
            activity.runOnUiThread {
                if (generation != doctorGeneration || !dlg.isShowing || !visible) return@runOnUiThread
                dlg.findViewById<TextView>(android.R.id.message)?.text = report.text
            }
        }
        doctorTask = task
    }

    private fun cancelDoctor(dismissDialog: Boolean = true) {
        doctorGeneration++
        doctorTask?.cancel()
        doctorTask = null
        val dlg = doctorDialog
        doctorDialog = null
        if (dismissDialog && dlg?.isShowing == true) dlg.dismiss()
    }

    private fun editText(title: String, initial: String, hint: String, isUrl: Boolean = true, onOk: (String) -> Unit) {
        val builder = activity.settingsDialog()
        val inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or (if (isUrl) InputType.TYPE_TEXT_VARIATION_URI else 0)
        val box = LayoutInflater.from(builder.context).inflate(R.layout.dialog_mobile_input, null)
        val et = box.findViewById<EditText>(R.id.etUrl)
        et.inputType = inputType
        et.hint = hint
        et.setText(initial)
        builder
            .setTitle(title)
            .setView(box)
            .setPositiveButton("保存") { _, _ -> onOk(et.text.toString().trim()) }
            .setNegativeButton("取消", null)
            .showSettingsDialog(activity)
    }

    private fun shortUa(ua: String): String {
        if (ua.isBlank()) return "默认"
        return ua.take(26) + if (ua.length > 26) "…" else ""
    }

    private fun dp(v: Int): Int = (activity.resources.displayMetrics.density * v).toInt()
}
