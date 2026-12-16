package com.minitv.live.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.Executors

data class Source(
    val id: Long,
    val name: String,
    val url: String,
    val etag: String? = null,
    val lastModified: String? = null,
    val updatedAt: Long = 0L,
    val count: Int = 0,
    /** 列表头里的 x-tvg-url / url-tvg：节目单地址跟着列表走，换源不会串 */
    val tvgUrl: String? = null
) {
    val isDocument: Boolean get() = url.startsWith("content://")
    val isLocalFile: Boolean get() = isDocument || url.isEmpty()
}

/**
 * 本地存储。频道表用 TSV 文件而不是 JSON / 数据库：
 * - 比 JSON 快 3–5 倍，2 万条 ~70ms 读完，解析期临时对象少；
 * - 比 SQLite 省掉一个 ~1MB 的 native 依赖与常驻连接；
 * - 顺序写一次、顺序读一次，正好匹配「整表替换」的访问模式。
 */
class Repo(private val context: Context) {

    private val prefs = context.getSharedPreferences("minitv", Context.MODE_PRIVATE)
    private val dir = File(context.filesDir, "lists").apply { mkdirs() }
    private val epgDir = File(context.filesDir, "epg").apply { mkdirs() }
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "minitv-io").apply { priority = Thread.MIN_PRIORITY } }
    private val main = Handler(Looper.getMainLooper())

    @Volatile var sources: List<Source> = emptyList()
        private set

    @Volatile var channels: List<Channel> = emptyList()
        private set

    @Volatile private var channelAliases: Map<Long, Long> = emptyMap()

    @Volatile var groups: List<String> = listOf(M3uParser.ALL)
        private set

    @Volatile var activeSourceId: Long = 0L
        private set

    @Volatile var tvgUrl: String? = null
        private set

    val activeSource: Source? get() = sources.firstOrNull { it.id == activeSourceId }

    // ---------------------------------------------------------------- 启动加载

    @Synchronized
    fun loadFromDisk(): Boolean {
        val previousEpgUrl = epgUrl
        sources = readSources()
        val active = sources.firstOrNull { it.id == activeSourceId } ?: sources.firstOrNull()
        if (active == null) {
            clearListState()
            return false
        }
        activeSourceId = active.id
        // 节目单跟着列表走：优先用这个列表头里的地址，老版本没存过就退回全局值
        if (!active.isLocalFile) tvgUrl = active.tvgUrl ?: tvgUrl
        val nextEpgUrl = epgUrl
        if (epg?.url != nextEpgUrl) epg = null
        if (previousEpgUrl != nextEpgUrl) lastEpgAttempt = 0L
        val file = listFile(active.id)
        if (!file.exists()) {
            clearChannels()
            return false
        }
        val list = readChannels(file)
        if (list.isEmpty()) {
            clearChannels()
            return false
        }
        replaceChannels(list)
        groups = buildGroups(list)
        return true
    }

    @Synchronized
    fun setActive(id: Long) {
        prefs.edit().putLong("active_source", id).apply()
        loadFromDisk()
    }

    fun loadWithSourceRefresh(onLoaded: () -> Unit) {
        io.execute {
            val source = synchronized(this) {
                loadFromDisk()
                activeSource
            }
            if (source != null && source.url.isNotEmpty()) {
                importSource(source, force = channels.isEmpty(), cb = null, onlyIfActive = true)
            }
            loadEpgFromDisk()
            post(onLoaded)
        }
    }

    // ---------------------------------------------------------------- 导入

    fun interface ImportCallback {
        fun onDone(ok: Boolean, msg: String, count: Int)
    }

    /**
     * 导入 / 刷新一个源。
     * force=false 时带 ETag 做条件请求，服务端返回 304 就完全不下载、不解析。
     */
    fun import(url: String, name: String? = null, force: Boolean = false, cb: ImportCallback) {
        io.execute {
            val source = sources.firstOrNull { it.url == url }
                ?: Source(id = 0L, name = name ?: deriveName(url), url = url)
            importSource(source, force, cb, name = name)
        }
    }

    private fun importSource(
        source: Source,
        force: Boolean,
        cb: ImportCallback?,
        name: String? = null,
        onlyIfActive: Boolean = false
    ) {
        val expectedActiveSource = source.takeIf { onlyIfActive }
        if (source.id != 0L && source.isDocument) {
            importDocument(Uri.parse(source.url), source, persistAccess = false, cb, expectedActiveSource)
            return
        }
        val etag = if (force) null else source.etag
        val lm = if (force) null else source.lastModified
        val res = Net.fetchText(source.url, etag, lm)
        if (res.error != null) {
            // 启动刷新前已读好当前源的缓存，失败时直接沿用。
            if (!onlyIfActive && source.id != 0L && listFile(source.id).exists()) {
                postImportResult(cb, true, "网络不可用，使用上次缓存", source.count)
                reloadInternal(source.id)
            } else {
                postImportResult(cb, false, "拉取失败：${res.error}", 0)
            }
            return
        }
        if (res.notModified && source.id != 0L) {
            postImportResult(cb, true, "已是最新（未下载）", source.count)
            return
        }
        val text = res.body ?: run {
            postImportResult(cb, false, "内容为空", 0)
            return
        }
        val updated = source.copy(name = name ?: source.name, etag = res.etag, lastModified = res.lastModified)
        savePlaylist(text, updated, cb, expectedActiveSource)
    }

    fun importDocument(uri: Uri, cb: ImportCallback) {
        io.execute {
            val existing = sources.firstOrNull { it.url == uri.toString() }
            importDocument(uri, existing, persistAccess = true, cb)
        }
    }

    fun importUploadedPlaylist(name: String, bytes: ByteArray, cb: ImportCallback) {
        io.execute {
            savePlaylist(Net.decode(bytes), Source(id = 0L, name = name, url = ""), cb)
        }
    }

    private fun importDocument(
        uri: Uri,
        existing: Source?,
        persistAccess: Boolean,
        cb: ImportCallback?,
        expectedActiveSource: Source? = null
    ) {
        val resolver = context.contentResolver
        val text = try {
            resolver.openInputStream(uri)?.let { Net.readPlaylistText(it) }
                ?: throw FileNotFoundException()
        } catch (_: FileNotFoundException) {
            postImportResult(cb, false, "找不到原文件，请重新选择文件导入", 0)
            return
        } catch (e: SecurityException) {
            postImportResult(cb, false, "无法访问原文件，请重新选择文件导入", 0)
            return
        } catch (e: Exception) {
            postImportResult(cb, false, "读取文件失败：${e.message ?: "文件不可用"}", 0)
            return
        }
        val source = Source(existing?.id ?: 0L, existing?.name ?: documentName(uri), uri.toString())
        if (savePlaylist(text, source, cb, expectedActiveSource) && persistAccess) {
            try {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {
                // 仅授予临时权限的文件也可以导入，已解析的频道表保存在应用内。
            }
        }
    }

    private fun documentName(uri: Uri): String {
        val name = try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
        return name?.takeIf { it.isNotBlank() } ?: "本地直播源"
    }

    @Synchronized
    private fun savePlaylist(
        text: String,
        source: Source,
        cb: ImportCallback?,
        expectedActiveSource: Source? = null
    ): Boolean {
        // 手动切源会重新从磁盘读取源列表，丢弃切源之前发出的启动刷新。
        if (expectedActiveSource != null && activeSource !== expectedActiveSource) return false
        val remoteUrl = source.url.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        val parsed = try { M3uParser.parse(text, sourceUrl = remoteUrl) } catch (e: Exception) {
            postImportResult(cb, false, "解析失败：${e.message}", 0)
            return false
        }
        val count = parsed.channels.size
        if (count == 0) {
            postImportResult(cb, false, "没有解析到频道，请确认是 M3U、M3U8 或 TXT 播放列表", 0)
            return false
        }

        val now = System.currentTimeMillis()
        val id = if (source.id != 0L) source.id else maxOf(now, (sources.maxOfOrNull { it.id } ?: 0L) + 1)
        if (!writeChannels(listFile(id), parsed.channels)) {
            postImportResult(cb, false, "无法保存播放列表，请检查剩余存储空间", 0)
            return false
        }

        val previousEpgUrl = epgUrl
        val src = source.copy(id = id, updatedAt = now, count = count, tvgUrl = parsed.tvgUrl ?: source.tvgUrl)
        sources = if (expectedActiveSource != null) {
            sources.map { if (it.id == id) src else it }
        } else {
            sources.filterNot { it.id == id } + src
        }
        activeSourceId = id
        val edit = prefs.edit().putString("sources", encodeSources(sources)).putLong("active_source", id)
        if (!src.isLocalFile && parsed.tvgUrl != null) {
            tvgUrl = parsed.tvgUrl
            edit.putString("tvg_url", tvgUrl)
        }
        val nextEpgUrl = epgUrl
        if (nextEpgUrl != previousEpgUrl) {
            if (epg?.url != nextEpgUrl) epg = null
            lastEpgAttempt = 0L
            edit.remove("epg_checked")
        }
        edit.apply()

        replaceChannels(parsed.channels)
        groups = parsed.groups
        postImportResult(cb, true, "导入 $count 个频道", count)
        return true
    }

    private fun postImportResult(cb: ImportCallback?, ok: Boolean, msg: String, count: Int) {
        if (cb != null) post { cb.onDone(ok, msg, count) }
    }

    fun removeSource(id: Long, cb: () -> Unit = {}) {
        io.execute {
            val removed = removeSourceFromDisk(id)
            if (removed?.isDocument == true) {
                try {
                    context.contentResolver.releasePersistableUriPermission(Uri.parse(removed.url), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: SecurityException) {
                    // 原文件或权限可能已经被撤销。
                }
            }
            post(cb)
        }
    }

    @Synchronized
    private fun removeSourceFromDisk(id: Long): Source? {
        val removed = sources.firstOrNull { it.id == id } ?: return null
        val wasActive = activeSourceId == id
        val remaining = sources.filterNot { it.id == id }
        val edit = prefs.edit().putString("sources", encodeSources(remaining))
        if (wasActive) {
            val next = remaining.firstOrNull()
            edit.putLong("active_source", next?.id ?: 0L).putString("tvg_url", next?.tvgUrl)
        }
        edit.apply()
        listFile(id).delete()
        if (wasActive) loadFromDisk() else sources = remaining
        return removed
    }

    private fun reloadInternal(id: Long) {
        val list = readChannels(listFile(id))
        if (list.isNotEmpty()) {
            replaceChannels(list)
            groups = buildGroups(list)
        }
    }

    // ---------------------------------------------------------------- 收藏 / 历史

    private fun storedFavorites(): MutableSet<Long> {
        val raw = prefs.getStringSet("fav", null) ?: return HashSet()
        return HashSet(raw.mapNotNull { it.toLongOrNull() })
    }

    fun favorites(): Set<Long> = storedFavorites().mapTo(HashSet(), ::canonicalChannelId)

    fun isFavorite(id: Long): Boolean = id in favorites()

    fun toggleFavorite(id: Long): Boolean {
        val cur = storedFavorites()
        val added = !cur.removeAll { canonicalChannelId(it) == id }
        if (added) cur.add(id)
        prefs.edit().putStringSet("fav", cur.map { it.toString() }.toHashSet()).apply()
        return added
    }

    private fun storedHistory(): List<Long> {
        val raw = prefs.getString("history", "") ?: ""
        if (raw.isEmpty()) return emptyList()
        return raw.split(',').mapNotNull { it.toLongOrNull() }
    }

    fun history(): List<Long> = storedHistory().map(::canonicalChannelId).distinct()

    fun pushHistory(id: Long) {
        val list = ArrayList<Long>(32)
        list.add(id)
        for (i in storedHistory()) { if (canonicalChannelId(i) != id && list.size < 30) list.add(i) }
        prefs.edit().putString("history", list.joinToString(",")).apply()
    }

    fun channelById(id: Long): Channel? {
        val channelId = canonicalChannelId(id)
        return channels.firstOrNull { it.id == channelId }
    }

    private fun canonicalChannelId(id: Long): Long = channelAliases[id] ?: id

    // ---------------------------------------------------------------- 节目单（EPG）

    /** 解析好的节目单；空表示还没有（没地址 / 没拉到 / 正在拉） */
    @Volatile var epg: Epg? = null
        private set

    /** 节目单数据或匹配优先级变化（主线程），播放页据此刷新节目显示 */
    @Volatile var onEpgChanged: (() -> Unit)? = null

    private val epgCacheLock = Any()
    private var epgBusy = false

    /** 上一次真正发起请求的时间：节目单到期但服务器还没发新的一天时，别每 10 分钟重下一遍 */
    private var lastEpgAttempt = 0L

    var preferEpgChannelName: Boolean
        get() = prefs.getBoolean("epg_prefer_channel_name", false)
        set(value) {
            if (preferEpgChannelName == value) return
            prefs.edit().putBoolean("epg_prefer_channel_name", value).apply()
            notifyEpg()
        }

    /** 手动指定的节目单地址，优先于列表头里的 x-tvg-url / url-tvg */
    val epgUrlOverride: String
        get() = prefs.getString("epg_url_override", "").orEmpty()

    fun setEpgUrlOverride(value: String, onDone: () -> Unit) {
        io.execute {
            val override = value.trim()
            synchronized(epgCacheLock) {
                if (override != epgUrlOverride) {
                    val previousUrl = epgUrl
                    prefs.edit().putString("epg_url_override", override).apply()
                    if (epgUrl != previousUrl) resetEpgState()
                    notifyEpg()
                }
            }
            post(onDone)
        }
    }

    val epgUrl: String?
        get() {
            val o = epgUrlOverride
            if (o.isNotBlank()) return o
            val source = activeSource
            return (source?.tvgUrl ?: tvgUrl.takeUnless { source?.isLocalFile == true })?.ifBlank { null }
        }

    /** 节目单缓存过期时间：6 小时；另外数据覆盖不到「现在 +30 分钟」也算过期 */
    private val EPG_TTL_MS = 6 * 60 * 60 * 1000L

    fun lastEpgCheck(): Long = prefs.getLong("epg_checked", 0L)

    fun epgCacheBytes(): Long = if (epgFile.exists()) epgFile.length() else 0L

    fun epgStale(now: Long = System.currentTimeMillis()): Boolean {
        val url = epgUrl ?: return true
        val e = epg ?: return true
        if (e.url != url || e.isEmpty) return true
        val checked = prefs.getLong("epg_checked", 0L).coerceAtLeast(e.fetchedAt)
        if (now - checked > EPG_TTL_MS) return true
        // 节目单是「当天」的：跑完了就得重新拉，不能拿昨天的节目单骗人
        return e.maxStop in 1..(now + 30 * 60_000L)
    }

    /**
     * 读本地节目单缓存。在 [loadFromDisk] 之后调用，和频道一起就位，
     * 这样首帧出来时 OSD 上的「正在播」就有内容，不用等一次网络往返。
     */
    fun loadEpgFromDisk() {
        synchronized(epgCacheLock) {
            val url = epgUrl ?: return
            if (epg?.url == url) return
            val f = epgFile
            if (!f.exists() || f.length() == 0L) return
            val loaded = try { readEpg(f) } catch (e: Exception) { null } ?: return
            if (loaded.url != epgUrl) return
            epg = loaded
            notifyEpg()
        }
    }

    /**
     * 需要时更新节目单。
     *
     * force=false 会先看缓存：没过期就一次网络请求都不发（连 304 都不问）。
     * 过期了带 ETag 做条件请求，服务端没改就只更新「检查时间」。
     */
    fun ensureEpg(force: Boolean = false, cb: ((ok: Boolean, msg: String) -> Unit)? = null) {
        io.execute {
            val url = epgUrl
            if (url.isNullOrBlank()) {
                postCb(cb, false, "当前列表没有节目单地址")
                return@execute
            }
            if (epgBusy) {
                postCb(cb, false, "正在更新节目单…")
                return@execute
            }
            epgBusy = true
            try {
                val now = System.currentTimeMillis()
                if (!force) {
                    if (epg == null || epg?.url != url) loadEpgFromDisk()
                    if (!epgStale(now)) { postCb(cb, true, "节目单已是最新"); return@execute }
                    if (now - lastEpgAttempt < 15 * 60_000L) {
                        postCb(cb, epg != null, "节目单刚刚检查过")
                        return@execute
                    }
                }
                lastEpgAttempt = now
                val etagUrl = prefs.getString("epg_etag_url", null)
                val etag = if (!force && etagUrl == url) prefs.getString("epg_etag", null)?.ifEmpty { null } else null
                val lm = if (!force && etagUrl == url) prefs.getString("epg_lm", null)?.ifEmpty { null } else null

                val res = Net.fetchBytes(
                    url, etag, lm,
                    connectTimeout = 8000,
                    readTimeout = 25000,
                    maxBytes = 32 * 1024 * 1024
                )
                if (res.error != null) {
                    // 有缓存就继续用，只是不更新；没缓存才算失败
                    val msg = if (epg != null) "更新失败：${res.error}，继续用上次缓存"
                    else "节目单获取失败：${res.error}"
                    postCb(cb, epg != null, msg)
                    return@execute
                }
                if (res.notModified) {
                    prefs.edit().putLong("epg_checked", now).apply()
                    if (epg == null) loadEpgFromDisk()
                    notifyEpg()
                    postCb(cb, true, "节目单已是最新")
                    return@execute
                }
                val bytes = res.body
                if (bytes == null || bytes.isEmpty()) {
                    postCb(cb, false, "节目单内容为空")
                    return@execute
                }
                val t0 = System.currentTimeMillis()
                val parsed = try {
                    XmltvParser.parse(java.io.ByteArrayInputStream(bytes))
                } catch (e: Exception) {
                    postCb(cb, false, "节目单解析失败：${e.message}")
                    return@execute
                }
                if (parsed.programmes.isEmpty()) {
                    postCb(cb, false, "节目单里没有解析到节目")
                    return@execute
                }
                val e = Epg(parsed.names, parsed.programmes, now, url) { preferEpgChannelName }
                epg = e
                val t1 = System.currentTimeMillis()
                writeEpg(e)
                Log.i(
                    "MinitvEpg",
                    "parsed %d channels / %d programmes in %dms (%dKB, file %dKB, write %dms)".format(
                        e.channelCount, e.programmeCount, t1 - t0,
                        bytes.size / 1024, epgFile.length() / 1024, System.currentTimeMillis() - t1
                    )
                )
                prefs.edit()
                    .putLong("epg_checked", now)
                    .putString("epg_etag", res.etag ?: "")
                    .putString("epg_etag_url", url)
                    .putString("epg_lm", res.lastModified ?: "")
                    .apply()
                notifyEpg()
                postCb(cb, true, "节目单已更新：${e.channelCount} 个频道 / ${e.programmeCount} 档节目")
            } finally {
                epgBusy = false
            }
        }
    }

    fun clearEpgCache(onDone: () -> Unit) {
        // 和下载使用同一个队列，避免正在写回的节目单覆盖清理结果。
        io.execute {
            clearEpgCacheNow()
            post(onDone)
        }
    }

    private fun clearEpgCacheNow() {
        synchronized(epgCacheLock) {
            epgFile.delete()
            resetEpgState()
        }
        notifyEpg()
    }

    private fun resetEpgState() {
        epg = null
        lastEpgAttempt = 0L
        prefs.edit().remove("epg_checked").remove("epg_etag").remove("epg_etag_url").remove("epg_lm").apply()
    }

    private val epgFile: File get() = File(epgDir, "epg.tsv")

    private fun writeEpg(e: Epg) {
        val tmp = File(epgDir, "epg.tsv.tmp")
        try {
            BufferedWriter(tmp.writer(Charsets.UTF_8), 128 * 1024).use { w ->
                w.write(EPG_CACHE_VERSION)
                w.write('\t'.code)
                w.write(e.fetchedAt.toString())
                w.write('\t'.code)
                w.write(e.url ?: "")
                w.write('\n'.code)
                for ((id, n) in e.names) {
                    w.write("C\t$id\t${clean(n)}\n")
                }
                for ((id, list) in e.programmes) {
                    for (p in list) {
                        w.write("P\t$id\t${p.start}\t${p.stop}\t${clean(p.title)}\t${clean(p.desc ?: "")}\n")
                    }
                }
            }
            if (!tmp.renameTo(epgFile)) {
                // 某些机型上 rename 到已存在文件会失败，退回「先删再改名」
                epgFile.delete()
                tmp.renameTo(epgFile)
            }
        } catch (e2: Exception) {
            tmp.delete()
        }
    }

    private fun readEpg(file: File): Epg? {
        var fetchedAt = 0L
        var url: String? = null
        val names = HashMap<String, String>(256)
        val map = HashMap<String, MutableList<Programme>>(256)
        BufferedReader(file.reader(Charsets.UTF_8), 128 * 1024).use { r ->
            val head = r.readLine() ?: return null
            val h = head.split('\t')
            if (h.size < 3 || h[0] != EPG_CACHE_VERSION) return null
            fetchedAt = h[1].toLongOrNull() ?: 0L
            url = h[2].ifEmpty { null }
            while (true) {
                val line = r.readLine() ?: break
                if (line.isEmpty()) continue
                val f = line.split('\t')
                when (f[0]) {
                    "C" -> if (f.size >= 3) names[f[1]] = f[2]
                    "P" -> if (f.size >= 6) {
                        val st = f[2].toLongOrNull() ?: continue
                        val sp = f[3].toLongOrNull() ?: 0L
                        map.getOrPut(f[1]) { ArrayList(48) }.add(Programme(st, sp, f[4], f[5].ifEmpty { null }))
                    }
                }
            }
        }
        if (map.isEmpty()) return null
        return Epg(names, map, fetchedAt, url) { preferEpgChannelName }
    }

    private fun notifyEpg() {
        post { onEpgChanged?.invoke() }
    }

    private fun postCb(cb: ((Boolean, String) -> Unit)?, ok: Boolean, msg: String) {
        if (cb != null) post { cb(ok, msg) }
    }

    // ---------------------------------------------------------------- 设置项

    var autoRefreshSource: Boolean
        get() = prefs.getBoolean("auto_refresh_source", false)
        set(v) = prefs.edit().putBoolean("auto_refresh_source", v).apply()

    var showAllChannels: Boolean
        get() = prefs.getBoolean("show_all_channels", true)
        set(v) = prefs.edit().putBoolean("show_all_channels", v).apply()

    var showFavoriteChannels: Boolean
        get() = prefs.getBoolean("show_favorite_channels", true)
        set(v) = prefs.edit().putBoolean("show_favorite_channels", v).apply()

    var showRecentChannels: Boolean
        get() = prefs.getBoolean("show_recent_channels", true)
        set(v) = prefs.edit().putBoolean("show_recent_channels", v).apply()

    var channelRetryCount: Int
        get() = prefs.getInt("channel_retry_count", DEFAULT_CHANNEL_RETRY_COUNT)
            .takeIf { it in CHANNEL_RETRY_COUNTS } ?: DEFAULT_CHANNEL_RETRY_COUNT
        set(value) {
            if (value in CHANNEL_RETRY_COUNTS) {
                prefs.edit().putInt("channel_retry_count", value).apply()
            }
        }

    var themeColor: ThemeColor
        get() = ThemeColor.fromId(prefs.getString("theme_color", null)) ?: ThemeColor.DEFAULT
        set(v) = prefs.edit().putString("theme_color", v.id).apply()

    var preferFrameRateMatch: Boolean
        get() = prefs.getBoolean("fps_match", true)
        set(v) = prefs.edit().putBoolean("fps_match", v).apply()

    /**
     * 隔行 H.264 硬解后由 GPU 去隔行。
     *
     * 部分 SoC 的硬解对隔行输出只提交第一帧，画面停住而播放位置照走。
     * 关掉这个开关就完全按硬解播（省 CPU，但隔行台可能定格）。
     */
    var deinterlace: Boolean
        get() = prefs.getBoolean("deinterlace", true)
        set(v) = prefs.edit().putBoolean("deinterlace", v).apply()

    var userAgent: String
        get() = prefs.getString("ua", null) ?: Net.userAgent
        set(v) {
            prefs.edit().putString("ua", v).apply()
            Net.userAgent = v.ifBlank { "MiniTV/1.0 (Linux; Android TV)" }
        }

    var referer: String
        get() = prefs.getString("referer", "") ?: ""
        set(v) {
            prefs.edit().putString("referer", v).apply()
            Net.referer = v.ifBlank { null }
        }

    /**
     * 直播缓冲秒数 = 起播前先攒够多少秒，也就是画面落后实况多少秒。
     *
     * 1.3.7 起不再暴露成设置项：能缓多少由运营商源推送的前瞻决定，1.5 秒和 3 秒
     * 在真机上几乎看不出区别，干脆固定成 [BUFFER_SEC]。
     * 老版本留下的 `buffer_sec` / `buffer_sec_f` 直接忽略，不再迁移。
     */
    val bufferSec: Float get() = BUFFER_SEC

    // ---------------------------------------------------------------- 内部

    private fun listFile(id: Long) = File(dir, "$id.tsv")

    private fun buildGroups(list: List<Channel>): List<String> {
        val set = LinkedHashSet<String>(64)
        for (c in list) set.add(c.group)
        val out = ArrayList<String>(set.size + 1)
        out.add(M3uParser.ALL)
        out.addAll(set)
        return out
    }

    /** 没有活动源时的统一清理：频道、节目单地址和本地节目单都不能残留上一个列表的内容。 */
    private fun clearListState() {
        clearChannels()
        activeSourceId = 0L
        tvgUrl = null
        prefs.edit().putLong("active_source", 0L).remove("tvg_url").apply()
        clearEpgCacheNow()
    }

    private fun clearChannels() {
        replaceChannels(emptyList())
        groups = listOf(M3uParser.ALL)
    }

    private fun replaceChannels(list: List<Channel>) {
        // 合并前每个 URL 都有自己的频道 ID，旧收藏和历史仍可通过这些 ID 找回。
        val aliases = HashMap<Long, Long>()
        for (channel in list) {
            for (i in 1 until channel.lines.size) {
                val id = M3uParser.stableId(channel.lines[i].url)
                aliases.getOrPut(id) { channel.id }
            }
        }
        if (aliases.isNotEmpty()) for (channel in list) aliases.remove(channel.id)
        channelAliases = aliases
        channels = list
    }

    private fun writeChannels(file: File, list: List<Channel>): Boolean {
        val tmp = File(dir, "${file.name}.tmp")
        return try {
            BufferedWriter(tmp.writer(Charsets.UTF_8), 128 * 1024).use { w ->
                val sb = StringBuilder(256)
                for (c in list) {
                    sb.setLength(0)
                    sb.append(c.id).append('\t')
                        .append(c.num).append('\t')
                        .append(clean(c.name)).append('\t')
                        .append(clean(c.url)).append('\t')
                        .append(clean(c.group)).append('\t')
                        .append(clean(c.logo ?: "")).append('\t')
                        .append(clean(c.tvgId ?: ""))
                    // 空 URL 列让旧版跳过线路附加信息。
                    for ((i, line) in c.lines.withIndex()) {
                        if (i > 0) sb.append('\t').append(clean(line.url))
                        sb.append('\t').append(line.responseTimeMs?.toString().orEmpty())
                        line.userAgent?.let { sb.append("\t\tUser-Agent:").append(clean(it)) }
                        line.referer?.let { sb.append("\t\tReferer:").append(clean(it)) }
                        if (line.isHls) sb.append("\t\tHLS")
                    }
                    sb.append('\n')
                    w.write(sb.toString())
                }
            }
            tmp.renameTo(file)
        } catch (_: Exception) {
            false
        } finally {
            tmp.delete()
        }
    }

    private fun readChannels(file: File): List<Channel> {
        val out = ArrayList<Channel>(1024)
        try {
            BufferedReader(file.reader(Charsets.UTF_8), 128 * 1024).use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    if (line.isEmpty()) continue
                    val f = line.split('\t')
                    if (f.size < 7) continue
                    val id = f[0].toLongOrNull() ?: continue
                    val lines = buildList<ChannelLine> {
                        add(ChannelLine(f[3], f.getOrNull(7)?.toIntOrNull()))
                        for (i in 8 until f.size step 2) {
                            val url = f[i]
                            val value = f.getOrNull(i + 1)
                            when {
                                url.isNotEmpty() -> add(ChannelLine(url, value?.toIntOrNull()))
                                value?.startsWith("User-Agent:") == true ->
                                    this[lastIndex] = last().copy(userAgent = value.substringAfter(':').ifEmpty { null })
                                value?.startsWith("Referer:") == true ->
                                    this[lastIndex] = last().copy(referer = value.substringAfter(':').ifEmpty { null })
                                value == "HLS" -> this[lastIndex] = last().copy(isHls = true)
                            }
                        }
                    }
                    out.add(
                        Channel(
                            id = id,
                            num = f[1].toIntOrNull() ?: (out.size + 1),
                            name = f[2],
                            lines = lines,
                            group = f[4],
                            logo = f[5].ifEmpty { null },
                            tvgId = f[6].ifEmpty { null }
                        )
                    )
                }
            }
        } catch (e: Exception) {
            return emptyList()
        }
        return out
    }

    private fun clean(s: String): String =
        if (s.indexOf('\t') < 0 && s.indexOf('\n') < 0 && s.indexOf('\r') < 0) s
        else s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

    private fun encodeSources(list: List<Source>): String {
        val arr = JSONArray()
        for (s in list) {
            arr.put(JSONObject().apply {
                put("id", s.id); put("name", s.name); put("url", s.url)
                put("etag", s.etag ?: ""); put("lm", s.lastModified ?: "")
                put("at", s.updatedAt); put("count", s.count)
                put("tvg", s.tvgUrl ?: "")
            })
        }
        return arr.toString()
    }

    private fun readSources(): List<Source> {
        activeSourceId = prefs.getLong("active_source", 0L)
        tvgUrl = M3uParser.firstGuideUrl(prefs.getString("tvg_url", null))
        val raw = prefs.getString("sources", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<Source>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    Source(
                        id = o.getLong("id"),
                        name = o.optString("name", "播放源"),
                        url = o.optString("url", ""),
                        etag = o.optString("etag", "").ifEmpty { null },
                        lastModified = o.optString("lm", "").ifEmpty { null },
                        updatedAt = o.optLong("at", 0L),
                        count = o.optInt("count", 0),
                        tvgUrl = M3uParser.firstGuideUrl(o.optString("tvg", ""))
                    )
                )
            }
            out
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun deriveName(url: String): String {
        val host = try { java.net.URI(url).host ?: url } catch (e: Exception) { url }
        return host.removePrefix("www.")
    }

    private fun post(block: () -> Unit) {
        main.post(block)
    }

    fun shutdown() {
        io.shutdown()
    }

    companion object {
        /** 节目单磁盘缓存格式版本；改字段时递增，老缓存直接丢弃重下 */
        const val EPG_CACHE_VERSION = "v1"

        /** 直播缓冲固定值（秒）：起播前先攒够这么多，画面即落后实况这么久 */
        const val BUFFER_SEC = 2f

        private val CHANNEL_RETRY_COUNTS = setOf(3, 6, 9)
        private const val DEFAULT_CHANNEL_RETRY_COUNT = 3
    }
}
