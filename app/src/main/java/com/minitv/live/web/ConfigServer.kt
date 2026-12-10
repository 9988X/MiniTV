package com.minitv.live.web

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaLibraryInfo
import com.minitv.live.BuildConfig
import com.minitv.live.data.Channel
import com.minitv.live.data.M3uParser
import com.minitv.live.data.Net
import com.minitv.live.data.Repo
import com.minitv.live.data.ThemeColor
import com.minitv.live.ui.LogoLoader
import com.minitv.live.util.DeviceCaps
import com.minitv.live.util.ProblemFeedback
import com.minitv.live.util.SelfCheck
import com.minitv.live.util.SourceDoctor
import com.minitv.live.web.ConfigPage.DENIED_PAGE
import com.minitv.live.web.ConfigPage.PAGE
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 网页配置后台。
 *
 * 手机扫设置页左下角的二维码打开，在浏览器里管理播放源、查频道、改设置 ——
 * 电视遥控器敲 URL 太痛苦，这一页把「输入」交给手机。
 *
 * 资源约束：**只在设置页打开时运行**，设置页一关就停 ——
 * 停止时关闭监听 socket（accept 线程退出）并关掉工作线程池，不留任何后台线程。
 *
 * 安全：所有请求都要带配对码（二维码 URL 里的 k 参数，每台设备固定一个），
 * 同网段的陌生设备拿不到配对码就改不了配置。
 * 不引入 HTTP 框架：一个 ServerSocket + 手写 HTTP/1.1 解析就够了。
 */
class ConfigServer(
    private val context: Context,
    private val repo: Repo,
    private val feedback: ProblemFeedback,
    private val onSourcesChanged: () -> Unit,
    private val onSettingsChanged: (playbackChanged: Boolean) -> Unit,
    private val onLogoCacheCleared: () -> Unit
) {
    private val prefs = context.getSharedPreferences("minitv", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())

    /** 配对码：第一次用到时生成并固定，之后每次都一样（二维码不用重新扫）。 */
    val key: String by lazy {
        prefs.getString("web_key", null) ?: run {
            val rnd = ByteArray(4)
            SecureRandom().nextBytes(rnd)
            val k = buildString { for (b in rnd) append("%02x".format(b.toInt() and 0xFF)) }
            prefs.edit().putString("web_key", k).apply()
            k
        }
    }

    @Volatile private var server: ServerSocket? = null
    @Volatile private var workers: ExecutorService? = null
    @Volatile private var acceptThread: Thread? = null

    /**
     * 所有已经 accept 的连接，包括还在等待工作线程的。stop() 必须逐个关闭，
     * 否则 shutdownNow() 丢弃排队任务时，这些 Socket 没有任何机会进入 serve() 的 finally。
     */
    private val clients: MutableSet<Socket> =
        Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Socket, Boolean>())

    @Volatile var port: Int = 0
        private set

    val running: Boolean get() = server != null

    /** 配置页地址（带配对码）；没在运行或拿不到局域网地址时为 null。 */
    fun url(): String? {
        val s = server ?: return null
        val ip = lanIp() ?: return null
        return "http://$ip:${s.localPort}/?k=$key"
    }

    /**
     * 启动，返回配置页地址。没联网（没有局域网地址）或端口全被占用时返回 null。
     * 重复调用安全：已经在跑就直接返回地址。
     */
    @Synchronized
    fun start(): String? {
        if (server != null) return url()
        if (lanIp() == null) return null
        val s = openSocket() ?: return null
        val pool = ThreadPoolExecutor(
            2,
            2,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(16),
            { r ->
                Thread(r, "minitv-web").apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY
                }
            }
        )
        synchronized(this) {
            server = s
            workers = pool
            port = s.localPort
            acceptThread = Thread({
                while (true) {
                    val client = try {
                        s.accept()
                    } catch (e: IOException) {
                        break // 监听 socket 被关闭：设置页关了
                    }
                    val registered = synchronized(this) {
                        if (server !== s) {
                            false
                        } else {
                            clients.add(client)
                            true
                        }
                    }
                    if (!registered) {
                        try { client.close() } catch (ignored: Exception) { }
                        break
                    }
                    try {
                        pool.execute { serve(client) }
                    } catch (e: RejectedExecutionException) {
                        clients.remove(client)
                        try { client.close() } catch (ignored: Exception) { }
                    } catch (e: Exception) {
                        clients.remove(client)
                        try { client.close() } catch (ignored: Exception) { }
                    }
                }
            }, "minitv-web-accept").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
                start()
            }
        }
        return url()
    }

    /** 停止：关监听、回收线程池。之后不留任何线程。 */
    fun stop() {
        var s: ServerSocket? = null
        var pool: ExecutorService? = null
        var accept: Thread? = null
        val sockets = synchronized(this) {
            s = server
            pool = workers
            accept = acceptThread
            server = null
            workers = null
            acceptThread = null
            port = 0
            clients.toList().also { clients.clear() }
        }
        try { s?.close() } catch (ignored: Exception) { }
        for (client in sockets) {
            try { client.close() } catch (ignored: Exception) { }
        }
        pool?.shutdownNow()
        val acceptToJoin = accept
        if (acceptToJoin != null && acceptToJoin !== Thread.currentThread()) {
            try { acceptToJoin.join(300) } catch (ignored: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    /** 固定端口优先（地址好记）；被占了换备用端口，再不行用系统分配的。 */
    private fun openSocket(): ServerSocket? {
        for (port in intArrayOf(PORT, PORT + 1, 0)) {
            var s: ServerSocket? = null
            try {
                s = ServerSocket()
                s.reuseAddress = true
                s.bind(InetSocketAddress(port), 8)
                return s
            } catch (e: IOException) {
                try { s?.close() } catch (ignored: Exception) { }
            }
        }
        return null
    }

    // ---------------------------------------------------------------- HTTP

    private class Res(val status: Int, val type: String, val body: ByteArray, val filename: String? = null) {
        companion object {
            fun json(status: Int, o: JSONObject) =
                Res(status, "application/json; charset=utf-8", o.toString().toByteArray(Charsets.UTF_8))

            fun html(s: String) = Res(200, "text/html; charset=utf-8", s.toByteArray(Charsets.UTF_8))
        }
    }

    private fun serve(sock: Socket) {
        try {
            sock.soTimeout = 8000
            sock.tcpNoDelay = true
            val input = BufferedInputStream(sock.getInputStream(), 8 * 1024)
            val output = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)

            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0]
            val target = parts[1]

            var contentLength = 0
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val i = line.indexOf(':')
                if (i > 0 && line.substring(0, i).trim().equals("Content-Length", ignoreCase = true)) {
                    contentLength = line.substring(i + 1).trim().toIntOrNull() ?: 0
                }
            }
            val q = target.indexOf('?')
            val path = (if (q >= 0) target.substring(0, q) else target).trimEnd('/').ifEmpty { "/" }
            val params = parseQuery(if (q >= 0) target.substring(q + 1) else "")
            val uploading = path == "/api/source-file" && method == "POST"
            val maxBody = if (uploading) Net.MAX_PLAYLIST_BYTES else MAX_BODY
            val res = when {
                uploading && params["k"] != key -> route(method, path, params, ByteArray(0))
                contentLength > maxBody -> Res.json(413, err(if (uploading) "文件过大" else "请求内容过大"))
                else -> {
                    val body = ByteArray(contentLength.coerceAtLeast(0))
                    var off = 0
                    while (off < body.size) {
                        val n = input.read(body, off, body.size - off)
                        if (n < 0) return
                        off += n
                    }
                    route(method, path, params, body)
                }
            }

            writeResponse(output, res)
            output.flush()
        } catch (ignored: Exception) {
        } finally {
            clients.remove(sock)
            try { sock.close() } catch (ignored: Exception) { }
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder(128)
        while (sb.length < MAX_LINE) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun parseQuery(q: String): Map<String, String> {
        val out = HashMap<String, String>()
        if (q.isEmpty()) return out
        for (pair in q.split('&')) {
            val i = pair.indexOf('=')
            if (i <= 0) continue
            try {
                out[URLDecoder.decode(pair.substring(0, i), "UTF-8")] =
                    URLDecoder.decode(pair.substring(i + 1), "UTF-8")
            } catch (ignored: Exception) { }
        }
        return out
    }

    private fun writeResponse(out: OutputStream, res: Res) {
        val attachment = res.filename?.let { "Content-Disposition: attachment; filename=\"$it\"\r\n" }.orEmpty()
        val head = "HTTP/1.1 ${res.status} ${reason(res.status)}\r\n" +
            "Content-Type: ${res.type}\r\n" +
            "Content-Length: ${res.body.size}\r\n" +
            attachment +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        if (res.body.isNotEmpty()) out.write(res.body)
    }

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        413 -> "Payload Too Large"
        else -> "Internal Server Error"
    }

    private fun ok(extra: JSONObject.() -> Unit = {}) = JSONObject().put("ok", true).apply(extra)
    private fun err(msg: String): JSONObject = JSONObject().put("ok", false).put("error", msg)
    private fun fail(msg: String, status: Int = 400): Pair<JSONObject, Int> = err(msg) to status

    private fun route(method: String, path: String, p: Map<String, String>, body: ByteArray): Res {
        // 配对码：URL 参数 k。页面把它存下来，之后每个请求都带上。
        if (p["k"] != key) {
            if (path == "/" && method == "GET") return Res.html(DENIED_PAGE)
            return Res.json(403, err("配对码不正确，请扫描电视上的二维码"))
        }
        try {
            when (path) {
                "/" -> if (method == "GET") return Res.html(PAGE.replace("__KEY__", key))
                "/favicon.ico" -> return Res(204, "image/x-icon", ByteArray(0))
                "/api/status" -> if (method == "GET") return Res.json(200, statusJson())
                "/api/feedback" -> if (method == "GET") {
                    val report = feedback.readReport() ?: return Res.json(404, err("暂无反馈报告"))
                    return Res(200, "text/plain; charset=utf-8", report.toByteArray(), "MiniTV-feedback.txt")
                }
                "/api/channels" -> if (method == "GET") return Res.json(200, channelsJson(p))
                "/api/source" -> if (method == "POST") {
                    val (o, s) = sourceAction(JSONObject(String(body, Charsets.UTF_8)))
                    return Res.json(s, o)
                }
                "/api/source-file" -> if (method == "POST") {
                    if (body.isEmpty()) return Res.json(400, err("文件为空"))
                    val name = p["name"]?.trim()?.take(255)?.ifEmpty { null } ?: "本地直播源"
                    val (o, s) = importPlaylist { repo.importUploadedPlaylist(name, body, it) }
                    return Res.json(s, o)
                }
                "/api/settings" -> if (method == "POST") {
                    val (o, s) = settingsAction(JSONObject(String(body, Charsets.UTF_8)))
                    return Res.json(s, o)
                }
                "/api/epg" -> if (method == "POST") {
                    val (o, s) = epgAction(JSONObject(String(body, Charsets.UTF_8)).optString("act"))
                    return Res.json(s, o)
                }
                "/api/device" -> if (method == "POST") {
                    val (o, s) = deviceAction(JSONObject(String(body, Charsets.UTF_8)).optString("act"))
                    return Res.json(s, o)
                }
            }
            return Res.json(404, err("not found"))
        } catch (e: Exception) {
            return Res.json(500, err(e.message ?: "内部错误"))
        }
    }

    // ---------------------------------------------------------------- 业务

    private fun deviceName(): String {
        val brand = Build.BRAND?.takeIf { it.isNotBlank() } ?: "Android"
        val model = Build.MODEL?.takeIf { it.isNotBlank() } ?: "TV"
        val b = brand.replaceFirstChar { it.uppercase() }
        return if (model.lowercase().startsWith(brand.lowercase())) model else "$b $model"
    }

    private fun settingsJson(): JSONObject = JSONObject().apply {
        put("themeColor", repo.themeColor.id)
        put("fpsMatch", repo.preferFrameRateMatch)
        put("deinterlace", repo.deinterlace)
        put("epgUrlOverride", repo.epgUrlOverride)
        put("preferEpgChannelName", repo.preferEpgChannelName)
        put("ua", repo.userAgent)
        put("referer", repo.referer)
    }

    private fun epgJson(): JSONObject {
        val url = repo.epgUrl
        val epg = repo.epg?.takeIf { it.url == url }
        return JSONObject().apply {
            put("url", url.orEmpty())
            put("updatedAt", epg?.let { maxOf(it.fetchedAt, repo.lastEpgCheck()) } ?: 0L)
            put("stale", epg != null && repo.epgStale())
            put("channelCount", epg?.channelCount ?: 0)
            put("programmeCount", epg?.programmeCount ?: 0)
            put("start", epg?.minStart ?: 0L)
            put("end", epg?.maxStop ?: 0L)
            put("cacheBytes", repo.epgCacheBytes())
        }
    }

    private fun statusJson(): JSONObject {
        val active = repo.activeSourceId
        val arr = JSONArray()
        for (s in repo.sources) {
            arr.put(JSONObject().apply {
                put("id", s.id)
                put("name", s.name)
                put("url", if (s.isLocalFile) "" else s.url)
                put("canRefresh", s.url.isNotEmpty())
                put("count", s.count)
                put("active", s.id == active)
                put("updatedAt", s.updatedAt)
            })
        }
        val cache = LogoLoader.cacheInfo(context)
        return ok {
            put("device", JSONObject().apply {
                put("version", BuildConfig.VERSION_NAME)
                put("model", deviceName())
                put("player", "Media3 ${MediaLibraryInfo.VERSION} · 硬件解码")
                put("caps", DeviceCaps.get().summary())
            })
            put("logoCache", JSONObject().put("count", cache.count).put("bytes", cache.bytes))
            put("hasFeedbackReport", feedback.hasReport)
            put("epg", epgJson())
            put("sources", arr)
            put("channels", JSONObject().apply {
                put("count", repo.channels.size)
                put("groups", JSONArray(repo.groups))
            })
            put("settings", settingsJson())
        }
    }

    private fun channelJson(c: Channel): JSONObject = JSONObject().apply {
        put("id", c.id)
        put("num", c.num)
        put("name", c.name)
        put("group", c.group)
        put("url", c.url)
        c.logo?.let { put("logo", it) }
    }

    private fun channelsJson(p: Map<String, String>): JSONObject {
        val g = p["g"]?.trim().orEmpty()
        val q = p["q"]?.trim().orEmpty()
        val start = p["start"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val limit = p["limit"]?.toIntOrNull()?.coerceIn(1, 2000) ?: 120
        val items = JSONArray()
        var total = 0
        for (c in repo.channels) {
            if (g.isNotEmpty() && g != M3uParser.ALL && c.group != g) continue
            if (q.isNotEmpty() && !c.name.contains(q, ignoreCase = true) && !c.group.contains(q, ignoreCase = true)) continue
            if (total in start until start + limit) items.put(channelJson(c))
            total++
        }
        return ok {
            put("total", total)
            put("start", start)
            put("items", items)
        }
    }

    private class Pending<T> {
        private val done = CountDownLatch(1)
        private var result: T? = null

        fun complete(value: T) {
            result = value
            done.countDown()
        }

        fun await(timeoutSeconds: Long = 40): T? =
            if (done.await(timeoutSeconds, TimeUnit.SECONDS)) result else null
    }

    private fun notifySources() {
        main.post { onSourcesChanged() }
    }

    private fun importPlaylist(start: (Repo.ImportCallback) -> Unit): Pair<JSONObject, Int> {
        val pending = Pending<Triple<Boolean, String, Int>>()
        start { success, message, count -> pending.complete(Triple(success, message, count)) }
        val (success, message, count) = pending.await() ?: return fail("导入超时，请稍后刷新页面查看")
        if (!success) return fail(message)
        notifySources()
        return ok { put("message", message); put("count", count) } to 200
    }

    private fun sourceAction(req: JSONObject): Pair<JSONObject, Int> {
        val act = req.optString("act", "")
        val id = req.optLong("id", 0L)
        when (act) {
            "add", "refresh" -> {
                val url = if (act == "add") {
                    req.optString("url", "").trim()
                } else {
                    repo.sources.firstOrNull { it.id == id }?.url ?: return fail("源不存在")
                }
                if (url.isEmpty()) return fail(if (act == "add") "地址不能为空" else "请重新选择文件导入")
                val name = req.optString("name", "").trim().ifEmpty { null }
                return importPlaylist { repo.import(url, name, force = true, cb = it) }
            }
            "activate" -> {
                val src = repo.sources.firstOrNull { it.id == id } ?: return fail("源不存在")
                repo.setActive(id)
                notifySources()
                return ok { put("message", "已切换到「${src.name}」") } to 200
            }
            "remove" -> {
                val src = repo.sources.firstOrNull { it.id == id } ?: return fail("源不存在")
                val pending = Pending<Unit>()
                repo.removeSource(id) { pending.complete(Unit) }
                if (pending.await() == null) return fail("删除超时，请稍后刷新页面查看")
                notifySources()
                return ok { put("message", "已删除「${src.name}」") } to 200
            }
            "clearLogos" -> {
                val pending = Pending<Unit>()
                main.post {
                    LogoLoader.clearCache(context)
                    onLogoCacheCleared()
                    pending.complete(Unit)
                }
                if (pending.await(10) == null) return fail("清理台标缓存超时")
                return ok { put("message", "已清理频道台标缓存") } to 200
            }
        }
        return fail("未知操作")
    }

    private fun settingsAction(req: JSONObject): Pair<JSONObject, Int> {
        for (key in listOf("fpsMatch", "deinterlace", "preferEpgChannelName")) {
            if (req.has(key) && req.opt(key) !is Boolean) return fail("设置项 $key 需要布尔值")
        }
        for (key in listOf("ua", "referer", "epgUrlOverride")) {
            if (req.has(key) && req.opt(key) !is String) return fail("设置项 $key 需要文本")
        }
        val theme = if (req.has("themeColor")) {
            ThemeColor.fromId(req.opt("themeColor") as? String) ?: return fail("请选择内置主题色")
        } else {
            null
        }
        val override = (req.opt("epgUrlOverride") as? String)?.trim()
        if (override != null) {
            if (override.isNotEmpty()) {
                val uri = runCatching { URI(override) }.getOrNull()
                val valid = when (uri?.scheme) {
                    "http", "https" -> !uri.rawAuthority.isNullOrBlank()
                    "file" -> uri.path?.startsWith('/') == true
                    else -> false
                }
                if (!valid) return fail("请填写有效的 HTTP、HTTPS 或 file:// 节目单地址")
            }
            val pending = Pending<Unit>()
            repo.setEpgUrlOverride(override) { pending.complete(Unit) }
            if (pending.await() == null) return fail("保存节目单地址超时，请稍后刷新页面查看")
        }
        if (req.has("preferEpgChannelName")) repo.preferEpgChannelName = req.getBoolean("preferEpgChannelName")
        if (req.has("fpsMatch")) repo.preferFrameRateMatch = req.getBoolean("fpsMatch")
        if (req.has("deinterlace")) repo.deinterlace = req.getBoolean("deinterlace")
        if (req.has("ua")) repo.userAgent = req.getString("ua").trim()
        if (req.has("referer")) repo.referer = req.getString("referer").trim()
        if (theme != null) repo.themeColor = theme
        val playbackChanged = listOf("fpsMatch", "deinterlace", "ua", "referer").any(req::has)
        if (playbackChanged || theme != null) {
            main.post { onSettingsChanged(playbackChanged) }
        }
        return ok {
            put("settings", settingsJson())
            if (override != null) put("epg", epgJson())
        } to 200
    }

    private fun epgAction(act: String): Pair<JSONObject, Int> {
        when (act) {
            "update" -> {
                val pending = Pending<Pair<Boolean, String>>()
                repo.ensureEpg(force = true) { success, message -> pending.complete(success to message) }
                val (success, message) = pending.await() ?: return fail("更新节目单超时，请稍后刷新页面查看")
                if (!success) return fail(message)
                return ok { put("message", message); put("epg", epgJson()) } to 200
            }
            "clear" -> {
                val pending = Pending<Unit>()
                repo.clearEpgCache { pending.complete(Unit) }
                if (pending.await() == null) return fail("清理节目单缓存超时，请稍后刷新页面查看")
                return ok { put("message", "已清理节目单缓存"); put("epg", epgJson()) } to 200
            }
        }
        return fail("未知操作")
    }

    private fun deviceAction(act: String): Pair<JSONObject, Int> {
        val report = when (act) {
            "selfCheck" -> SelfCheck.run(context, repo)
            "diagnose" -> {
                val channels = repo.channels
                if (channels.isEmpty()) return fail("还没有导入直播源")
                val pending = Pending<String>()
                val inspection = SourceDoctor.inspect(channels) { pending.complete(it.text) }
                try {
                    pending.await(15) ?: return fail("诊断超时")
                } finally {
                    inspection.cancel()
                }
            }
            else -> return fail("未知操作")
        }
        return ok { put("report", report) } to 200
    }

    // ---------------------------------------------------------------- 网络

    /** 局域网 IPv4：有线优先，其次 Wi-Fi；跳过蜂窝 / 虚拟网卡。 */
    private fun lanIp(): String? {
        val found = ArrayList<Pair<Int, String>>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (n in Collections.list(ifaces)) {
                if (!n.isUp || n.isLoopback) continue
                val name = n.name ?: continue
                if (SKIP_INTERFACES.any { name.startsWith(it) }) continue
                val prio = when {
                    name.startsWith("eth") -> 0
                    name.startsWith("wlan") -> 1
                    else -> 2
                }
                for (a in Collections.list(n.inetAddresses)) {
                    if (a is Inet4Address && a.isSiteLocalAddress) {
                        a.hostAddress?.let { found.add(prio to it) }
                    }
                }
            }
        } catch (e: Exception) {
            return null
        }
        return found.minByOrNull { it.first }?.second
    }

    private companion object {
        const val PORT = 18080
        const val MAX_BODY = 1 shl 20
        const val MAX_LINE = 16 * 1024
        val SKIP_INTERFACES = arrayOf("rmnet", "ccmni", "p2p", "dummy", "veth", "tun", "docker", "lo")
    }
}
