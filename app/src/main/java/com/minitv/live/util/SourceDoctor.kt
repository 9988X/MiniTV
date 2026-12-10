package com.minitv.live.util

import com.minitv.live.data.Channel
import com.minitv.live.player.InputScope
import com.minitv.live.player.rtsp.RtspConnection
import com.minitv.live.player.rtsp.RtspException
import com.minitv.live.player.rtsp.RtspResponse
import com.minitv.live.player.rtsp.SdpParser
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 源体检。
 *
 * 「导入成功但一个台都播不了」是最常见的求助场景，原因五花八门：
 *   · 地址是运营商 IPTV 内网地址，公网根本到不了
 *   · 分享出来的 m3u 把鉴权参数抹成了 `xxx` 占位符
 *   · 端口不对 / 服务没起
 *   · 服务器活着但要鉴权（401）
 * 这些在黑屏面前长得一模一样。本类把区别找出来，输出人能看懂的一句话。
 *
 * 全部操作在后台线程，不阻塞界面。
 */
object SourceDoctor {

    /** 单次探测超时。内网源 1.5s 足够，公网源慢一点给到 2.5s。 */
    private const val CONNECT_TIMEOUT = 2500
    private const val READ_TIMEOUT = 2500

    /** 最多探测多少个不同主机，避免 200 个 host 的列表把体检拖成分钟级。 */
    private const val MAX_HOSTS = 8

    data class HostProbe(
        val host: String,
        val port: Int,
        val scheme: String,
        /** 连接结果：CONNECTED / TIMEOUT / REFUSED / DNS_FAIL */
        val reach: Reach,
        val rtspStatus: Int = 0,
        val costMs: Long = 0,
        /** RTSP：SDP 里的负载类型，例 MP2T/90000、H265/90000 */
        val payload: String? = null,
        /** RTSP：DESCRIBE 拿到了 200 与 SDP —— 说明建链这一环是通的 */
        val sdpOk: Boolean = false
    ) {
        val reachable: Boolean get() = reach == Reach.CONNECTED
    }

    enum class Reach { CONNECTED, TIMEOUT, REFUSED, DNS_FAIL, UNKNOWN }

    /** 一台主机 + 一个真实频道地址（RTSP 要用完整地址才能 DESCRIBE）。 */
    private class Endpoint(
        val host: String,
        val port: Int,
        val scheme: String,
        val sampleUrl: String
    )

    data class Report(
        val total: Int,
        val schemeCount: Map<String, Int>,
        val hosts: List<HostProbe>,
        val placeholderHits: List<String>,
        /** 已经排版好的多行文本，直接丢给 TextView / AlertDialog。 */
        val text: String,
        /** 一句话结论，用于列表页顶部的角标。 */
        val verdict: String,
        val playableLikely: Boolean
    )

    /**
     * 一次体检会话。持有探测线程与 Socket 取消域，页面退出、弹窗关闭时必须 cancel()。
     * 取消后不再回调 onDone。
     */
    class Inspection internal constructor() : Closeable {
        internal val input = InputScope()
        @Volatile internal var pool: ExecutorService? = null
        @Volatile internal var thread: Thread? = null
        private val cancelled = AtomicBoolean(false)

        val isCancelled: Boolean get() = cancelled.get()

        fun cancel() {
            if (!cancelled.compareAndSet(false, true)) return
            input.cancel()
            pool?.shutdownNow()
            thread?.interrupt()
        }

        override fun close() = cancel()
    }

    // ------------------------------------------------------------ 占位符

    /**
     * 公开分享的 m3u 常把鉴权串抹掉。这里只认高置信度的模式，
     * 宁可漏报也不要把正常地址误判成占位符 —— 误报比不报更伤信任。
     */
    // 正则配对一句人话。这里给用户看的是人话，不是正则原文 —— 之前直接把
    // pattern 打进弹窗，屏幕上出现一串 (?i)[?&](authinfo|...)，没法看。
    private val PLACEHOLDER_PATTERNS = listOf(
        Regex("""(?i)[?&](authinfo|auth|token|key|sign|pwd|password)=(\*{2,}|x{3,}|0{6,}|your\w*|<[^>]*>|\{+)""")
            to "AuthInfo / token 一类的鉴权参数被抹成了 xxx",
        Regex("""(?i)[?&](userid|uid|user|username|account)=(&|$)""")
            to "userid 之类的参数留空",
        // 注意：结尾的 } 必须转义。JVM 上 `\$\{[^}]*}` 能编译，
        // 但 Android 走的是 ICU 正则，裸 } 会抛 PatternSyntaxException，
        // 而这段在 object 静态初始化里 —— 直接 ExceptionInInitializerError（真机必崩）。
        Regex("""\$\{[^}]*\}""")
            to "地址里还有没替换的 \${...} 变量",
        Regex("""(?i)(your[_-]?(token|key|password)|请替换|替换成|在这里填)""")
            to "地址里还留着「请替换」之类的说明文字"
    )

    fun findPlaceholders(channels: List<Channel>): List<String> {
        val hits = LinkedHashMap<String, Int>()
        for (c in channels) {
            for ((pattern, label) in PLACEHOLDER_PATTERNS) {
                if (c.lines.any { pattern.containsMatchIn(it.url) }) {
                    hits[label] = (hits[label] ?: 0) + 1
                    break
                }
            }
        }
        return hits.map { (label, n) -> "$n 个频道的地址里含占位符：$label" }
    }

    // ------------------------------------------------------------ 主机归并

    /** 拆出 host / port / scheme。UDP 组播返回 null（探测无意义）。 */
    internal fun endpointOf(url: String): Triple<String, Int, String>? {
        val scheme = url.substringBefore("://", "").lowercase()
        if (scheme.isEmpty()) return null
        if (scheme == "udp" || scheme == "rtp") return null // 组播地址探测无意义
        var host = ""
        var port = 0
        try {
            val u = URI(url)
            host = u.host ?: ""
            port = if (u.port > 0) u.port else defaultPort(scheme)
        } catch (e: Exception) {
            // URI 对某些带空格的源会抛异常，退回手工解析
            val rest = url.substringAfter("://")
            val hp = rest.substringBefore('/').substringBefore('?')
            host = hp.substringBeforeLast(':', hp)
            port = hp.substringAfterLast(':', "").toIntOrNull() ?: defaultPort(scheme)
        }
        if (host.isEmpty()) return null
        return Triple(host, port, scheme)
    }

    private fun defaultPort(scheme: String): Int = when (scheme) {
        "http" -> 80
        "https" -> 443
        "rtsp" -> 554
        "rtsps" -> 322
        "rtmp" -> 1935
        else -> 0
    }

    // ------------------------------------------------------------ 探测

    /**
     * 体检主入口。回调在后台线程，调用方自己切回主线程。
     * 返回值用于页面生命周期结束时取消探测，避免慢连接和线程池留在后台。
     */
    fun inspect(channels: List<Channel>, onDone: (Report) -> Unit): Inspection {
        val inspection = Inspection()
        val thread = Thread({
            try {
                val report = runInspect(channels, inspection)
                if (report != null && !inspection.isCancelled) onDone(report)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: Throwable) {
                if (!inspection.isCancelled) {
                    onDone(
                        Report(
                            channels.size, emptyMap(), emptyList(), emptyList(),
                            "体检过程出错：${e.message}", "体检未完成", true
                        )
                    )
                }
            }
        }, "minitv-doctor")
        thread.isDaemon = true
        thread.priority = Thread.NORM_PRIORITY
        inspection.thread = thread
        thread.start()
        return inspection
    }

    private fun runInspect(channels: List<Channel>, inspection: Inspection): Report? {
        val schemeCount = LinkedHashMap<String, Int>()
        val endpoints = LinkedHashMap<String, Endpoint>()

        for (c in channels) {
            for (line in c.lines) {
                val scheme = line.url.substringBefore("://", "unknown").lowercase()
                schemeCount[scheme] = (schemeCount[scheme] ?: 0) + 1
                val ep = endpointOf(line.url) ?: continue
                val key = "${ep.first}:${ep.second}/${ep.third}"
                if (!endpoints.containsKey(key) && endpoints.size < MAX_HOSTS) {
                    endpoints[key] = Endpoint(ep.first, ep.second, ep.third, line.url)
                }
            }
        }

        val probes = ArrayList<HostProbe>(endpoints.size)
        if (endpoints.isNotEmpty()) {
            val pool = Executors.newFixedThreadPool(endpoints.size.coerceAtMost(6))
            inspection.pool = pool
            val latch = CountDownLatch(endpoints.size)
            val arr = arrayOfNulls<HostProbe>(endpoints.size)
            endpoints.values.forEachIndexed { i, ep ->
                try {
                    pool.execute {
                        try {
                            if (!inspection.isCancelled) arr[i] = probe(ep, inspection.input)
                        } catch (e: Throwable) {
                        } finally {
                            latch.countDown()
                        }
                    }
                } catch (e: RejectedExecutionException) {
                    latch.countDown()
                }
            }
            try {
                // RTSP 要跟 2–3 次 302 才能拿到 SDP，比单纯测 TCP 慢，超时放宽
                latch.await(CONNECT_TIMEOUT.toLong() * 4, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            } finally {
                pool.shutdownNow()
                if (inspection.pool === pool) inspection.pool = null
            }
            arr.filterNotNull().forEach { probes.add(it) }
        }

        if (inspection.isCancelled) return null
        val placeholders = findPlaceholders(channels)
        return build(channels.size, schemeCount, probes, placeholders)
    }

    private fun probe(ep: Endpoint, input: InputScope): HostProbe {
        val t0 = System.currentTimeMillis()
        // RTSP 做完整的 DESCRIBE：只有这样才能把「服务器活着但要鉴权（401）」
        // 「服务器活着但 SDP 里的负载类型不支持」和「服务器根本不在」分开。
        if (ep.scheme == "rtsp" || ep.scheme == "rtsps") {
            return probeRtsp(ep, t0, input)
        }
        // HTTP 类只测 TCP：HTTP 源常有防盗链，握手失败反而说明不了问题。
        val sock = Socket()
        input.track(sock, sock::close)
        return try {
            input.checkOpen()
            sock.connect(InetSocketAddress(ep.host, ep.port), CONNECT_TIMEOUT)
            HostProbe(ep.host, ep.port, ep.scheme, Reach.CONNECTED, 0, System.currentTimeMillis() - t0)
        } catch (e: java.net.SocketTimeoutException) {
            HostProbe(ep.host, ep.port, ep.scheme, Reach.TIMEOUT, 0, System.currentTimeMillis() - t0)
        } catch (e: java.net.UnknownHostException) {
            HostProbe(ep.host, ep.port, ep.scheme, Reach.DNS_FAIL, 0, System.currentTimeMillis() - t0)
        } catch (e: java.net.ConnectException) {
            HostProbe(ep.host, ep.port, ep.scheme, Reach.REFUSED, 0, System.currentTimeMillis() - t0)
        } catch (e: Throwable) {
            HostProbe(ep.host, ep.port, ep.scheme, Reach.UNKNOWN, 0, System.currentTimeMillis() - t0)
        } finally {
            input.forget(sock)
            try { sock.close() } catch (e: Throwable) { }
        }
    }

    /**
     * RTSP 体检：用真实频道地址 DESCRIBE（跟随 302），解析 SDP 看清负载类型。
     *
     * 这一步的价值在上一版验收里体现得很清楚：源其实是活的、125 个台都能拿到 200，
     * 真正的问题是 SDP 写的是 `m=video 0 RTP/AVP 33`（MP2T）。只测 TCP 通不通
     * 会把这种源判成「可用」，却解释不了为什么一个台都播不出来。
     */
    private fun probeRtsp(ep: Endpoint, t0: Long, input: InputScope): HostProbe {
        val conn = RtspConnection(ep.sampleUrl, CONNECT_TIMEOUT, READ_TIMEOUT, input)
        fun done(
            reach: Reach,
            status: Int = 0,
            payload: String? = null,
            sdpOk: Boolean = false
        ) = HostProbe(ep.host, ep.port, ep.scheme, reach, status, System.currentTimeMillis() - t0, payload, sdpOk)

        return try {
            input.checkOpen()
            conn.open()
            var url = ep.sampleUrl
            var resp: RtspResponse? = null
            for (hop in 0 until 3) {
                val r = conn.request("DESCRIBE", url, listOf("Accept" to "application/sdp"))
                val loc = r.header("location")
                if ((r.status == 301 || r.status == 302) && !loc.isNullOrBlank()) {
                    url = loc
                    conn.reconnect(url)
                    continue
                }
                resp = r
                break
            }
            val r = resp ?: return done(Reach.CONNECTED)
            if (!r.ok) return done(Reach.CONNECTED, r.status)
            val base = r.header("content-base")?.takeIf { it.isNotBlank() } ?: url
            val sdp = SdpParser.parse(String(r.body, Charsets.UTF_8), base)
            done(Reach.CONNECTED, r.status, sdp.mpegTsTrack?.codecLabel ?: sdp.codecSummary, true)
        } catch (e: RtspException) {
            when (e.kind) {
                RtspException.Kind.CONNECT -> {
                    val msg = e.cause?.message ?: ""
                    when {
                        msg.contains("timed out", true) || msg.contains("ETIMEDOUT", true) ->
                            done(Reach.TIMEOUT)
                        msg.contains("refused", true) -> done(Reach.REFUSED)
                        msg.contains("unreachable", true) -> done(Reach.UNKNOWN)
                        else -> done(Reach.UNKNOWN)
                    }
                }
                else -> done(Reach.CONNECTED)
            }
        } catch (e: Throwable) {
            done(Reach.UNKNOWN)
        } finally {
            try { conn.close() } catch (e: Throwable) { }
        }
    }

    // ------------------------------------------------------------ 出结论

    private fun build(
        total: Int,
        schemeCount: Map<String, Int>,
        hosts: List<HostProbe>,
        placeholders: List<String>
    ): Report {
        val sb = StringBuilder(512)
        sb.append("共 ").append(total).append(" 个频道\n")

        val protoDesc = schemeCount.entries
            .sortedByDescending { it.value }
            .joinToString(" / ") { "${it.key.uppercase()} ${it.value}" }
        sb.append("协议：").append(protoDesc).append('\n')

        val alive = hosts.count { it.reachable }
        val tcpAlive = hosts.count { it.reachable && it.port > 0 }
        sb.append("主机：").append(hosts.size).append(" 个，可达 ")
            .append(alive).append(" 个\n")

        if (hosts.isNotEmpty()) {
            sb.append('\n')
            for (h in hosts) {
                val mark = when {
                    h.reach == Reach.CONNECTED && h.rtspStatus in 200..299 -> "✓"
                    h.reach == Reach.CONNECTED && h.rtspStatus == 401 -> "🔒"
                    h.reach == Reach.CONNECTED && h.rtspStatus > 0 -> "?"
                    h.reach == Reach.CONNECTED -> "✓"
                    else -> "✗"
                }
                sb.append(mark).append(' ')
                    .append(h.host).append(':').append(h.port)
                sb.append("  ")
                sb.append(
                    when (h.reach) {
                        Reach.CONNECTED ->
                            when {
                                h.rtspStatus == 401 || h.rtspStatus == 403 -> "RTSP ${h.rtspStatus} 需鉴权"
                                h.sdpOk -> "RTSP 200 · ${h.payload ?: "SDP 正常"}"
                                h.rtspStatus > 0 -> "RTSP ${h.rtspStatus}"
                                else -> "连通 ${h.costMs}ms"
                            }
                        Reach.TIMEOUT -> "连接超时"
                        Reach.REFUSED -> "端口拒绝"
                        Reach.DNS_FAIL -> "域名解析失败"
                        Reach.UNKNOWN -> "无法确定"
                    }
                )
                sb.append('\n')
            }
        }

        if (placeholders.isNotEmpty()) {
            sb.append('\n')
            for (p in placeholders) sb.append("⚠ ").append(p).append('\n')
        }

        // ---- 结论
        val sdpHosts = hosts.filter { it.sdpOk }
        val blocked = hosts.filter { it.rtspStatus == 401 || it.rtspStatus == 403 }
        val mp2t = sdpHosts.filter { it.payload?.contains("MPEG-TS") == true }

        val verdict: String
        var likely = true
        if (total == 0) {
            verdict = "列表里没有可用频道"
            likely = false
        } else if (hosts.isNotEmpty() && alive == 0) {
            verdict = "源服务器全部不可达"
            likely = false
        } else if (blocked.isNotEmpty() && sdpHosts.isEmpty()) {
            verdict = "服务器要求鉴权（RTSP ${blocked.first().rtspStatus}）"
            likely = false
        } else if (mp2t.isNotEmpty()) {
            // 这是运营商 IPTV 最典型的形态：RTP 里装 TS。能建链就说明源是好的。
            verdict = "服务器可用，RTP/TS 直播流（MP2T）"
        } else if (sdpHosts.isNotEmpty()) {
            verdict = "服务器可用（${sdpHosts.first().payload ?: "SDP 正常"}）"
        } else if (placeholders.isNotEmpty() && alive > 0) {
            verdict = "服务器在，但鉴权参数是占位符"
            likely = false
        } else if (placeholders.isNotEmpty()) {
            verdict = "鉴权参数是占位符，且服务器不可达"
            likely = false
        } else if (alive == hosts.size && hosts.isNotEmpty()) {
            verdict = "连通性正常，可以播"
        } else if (alive > 0) {
            verdict = "部分主机可达，换台时可能有个别台播不了"
        } else {
            verdict = "未做网络探测"
        }

        sb.append('\n').append("结论：").append(verdict)

        if (hosts.isNotEmpty() && alive == 0) {
            sb.append('\n')
            sb.append("\n可能原因，按概率排序：\n")
            sb.append("1. 这是运营商 IPTV 内网地址，只有该运营商的宽带内网能访问；\n")
            sb.append("   手机 / 其他网络 / 公网一律连不上。\n")
            sb.append("2. 服务器已下线或换了地址。\n")
            sb.append("3. 需要连该运营商的专网（有些光猫要单独开 IPTV 口）。")
        } else if (placeholders.isNotEmpty() && sdpHosts.isNotEmpty()) {
            // 实测过的反例：AuthInfo=xxx 照样能建链。这种时候再把锅甩给占位符就是误导。
            sb.append('\n')
            sb.append("\n说明：列表里确实有 AuthInfo=xxx 这类占位符，\n")
            sb.append("但实测服务器并没有因此拒绝（DESCRIBE 返回 200），不影响播放。")
        } else if (placeholders.isNotEmpty()) {
            sb.append('\n')
            sb.append("\n说明：公开分享的列表常把 AuthInfo / token 抹成 xxx，\n")
            sb.append("这是作者的脱敏处理，不是你的设置问题。\n")
            sb.append("要播需要向源提供者要完整地址，或自己从光猫/路由器里抓。")
        } else if (mp2t.isNotEmpty()) {
            sb.append('\n')
            sb.append("\n说明：这类源是「RTP 里装 MPEG-TS」，运营商 IPTV 的主流形态。\n")
            sb.append("本机用 TS 通道播放（自建 RTSP 会话 + TS 解封装），硬解与帧率匹配照常生效。")
        }

        return Report(total, schemeCount, hosts, placeholders, sb.toString(), verdict, likely)
    }

    // ------------------------------------------------------------ 播放前快检

    /**
     * 起播前的快速连通性检查：只做 TCP，1.2s 超时。
     * 目的不是替代播放器，而是把「黑屏等待」压成「1 秒说明白」。
     * 返回 null 表示不拦截（HTTP/UDP 或地址无法解析）。
     */
    fun quickCheck(url: String): String? {
        val scheme = url.substringBefore("://", "").lowercase()
        if (scheme != "rtsp" && scheme != "rtsps") return null
        val ep = endpointOf(url) ?: return null
        val (host, port, _) = ep
        val sock = Socket()
        return try {
            sock.connect(InetSocketAddress(host, port), 1200)
            null
        } catch (e: java.net.SocketTimeoutException) {
            "$host:$port 1.2 秒内没有响应。\n请确认电视的网络能到这台服务器（运营商内网源需要接在同一家宽带里）。"
        } catch (e: java.net.UnknownHostException) {
            "$host 域名解析失败，检查设备 DNS。"
        } catch (e: java.net.ConnectException) {
            "$host:$port 拒绝连接，服务器没起或端口不对。"
        } catch (e: Throwable) {
            null
        } finally {
            try { sock.close() } catch (e: Throwable) { }
        }
    }
}
