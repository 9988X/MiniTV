package com.minitv.live.player.rtsp

import com.minitv.live.player.InputScope
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * RTSP 失败点。
 *
 * 文案必须按这个分类：把「负载类型不支持」说成「内网地址 / AuthInfo 被抹掉」，
 * 会把人带到完全错误的方向 —— 上一版验收就是被它带偏的。
 */
class RtspException(
    val kind: Kind,
    message: String,
    cause: Throwable? = null
) : IOException(message, cause) {
    enum class Kind { CONNECT, DESCRIBE, AUTH, NATIVE, SETUP, PLAY, DATA }
}

class RtspResponse(
    val status: Int,
    val reason: String,
    private val headers: Map<String, String>,
    val body: ByteArray
) {
    fun header(name: String): String? = headers[name.lowercase()]
    val ok: Boolean get() = status in 200..299
    fun describe(): String = if (reason.isEmpty()) "$status" else "$status $reason"
}

/**
 * RTP 头的长度（含 CSRC 与扩展头）。
 *
 * MPEG-TS over RTP 的裸包是「12 字节头 + 整数个 188 字节 TS 包」，
 * 但服务器如果开了 CSRC / 扩展头，多出来的字节也必须剥掉，否则 TS 会错位 ——
 * 错位后 TsExtractor 要重新搜索 0x47，起播会明显变慢甚至判定为坏流。
 */
internal fun rtpHeaderLength(packet: ByteArray, off: Int, len: Int): Int {
    if (len < 12) return len
    val b0 = packet[off].toInt() and 0xFF
    // 版本号不是 2：不是 RTP，整包原样吐出去，交给上层按字节流处理
    if ((b0 ushr 6) != 2) return 0
    var hdr = 12 + (b0 and 0x0F) * 4
    if ((b0 and 0x10) != 0 && len > hdr + 4) {
        val extLen = ((packet[off + hdr + 2].toInt() and 0xFF) shl 8) or
            (packet[off + hdr + 3].toInt() and 0xFF)
        hdr += 4 + extLen * 4
    }
    return if (hdr in 1..len) hdr else len
}

/**
 * 一条 RTSP 连接：发请求、读响应、**从交错字节流里剥出 RTP 负载**。
 *
 * 关键点：PLAY 之后同一条 TCP 连接上混着两种东西 ——
 *   `$<信道><2字节长度><RTP 包>`   媒体数据
 *   `RTSP/1.0 ...`                 保活 / TEARDOWN 的响应
 * 所以不能直接 read() 到缓冲区，必须先看首字节是不是 `$`。
 */
internal class RtspConnection(
    url: String,
    private val connectTimeoutMs: Int,
    private val readTimeoutMs: Int,
    private val inputScope: InputScope? = null
) : Closeable {

    companion object {
        const val USER_AGENT = "MiniTV/1.1 (Android TV)"
        private const val BUF_SIZE = 70000 // 交错帧长度上限 65535，留出 4 字节帧头
        private const val MAX_LINE = 8192
    }

    private var currentUrl: String = url
    private var host = ""
    private var port = 554
    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private var cseq = 0

    private val buf = ByteArray(BUF_SIZE)
    private var pos = 0
    private var lim = 0
    private var frameRemaining = 0

    /** SETUP 拿到的会话号，后续 PLAY / 保活 / TEARDOWN 都要带 */
    var sessionId: String? = null

    /** 视频轨用的交错信道号（SETUP 里申请的 interleaved=0-1 的 0） */
    var videoChannel = 0

    fun open() {
        val (h, p) = parseTarget(currentUrl)
        host = h
        port = p
        try {
            val s = Socket()
            socket = s
            inputScope?.track(s, s::close)
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), connectTimeoutMs)
            s.soTimeout = readTimeoutMs
            try {
                s.receiveBufferSize = 512 * 1024
            } catch (e: Exception) {
            }
            input = s.getInputStream()
            output = s.getOutputStream()
            pos = 0
            lim = 0
            frameRemaining = 0
        } catch (e: SocketTimeoutException) {
            closeSocket()
            throw RtspException(
                RtspException.Kind.CONNECT,
                "连接 RTSP 服务器 $host:$port 超时（${connectTimeoutMs}ms）",
                e
            )
        } catch (e: Exception) {
            closeSocket()
            throw RtspException(
                RtspException.Kind.CONNECT,
                "连不上 RTSP 服务器 $host:$port，请检查网络或频道地址。",
                e
            )
        }
    }

    /** 换地址重连（302 跳转 / SETUP 地址重试都用得到）。 */
    fun reconnect(url: String) {
        closeSocket()
        currentUrl = url
        open()
    }

    /** 进数据态：把读超时改短，卡住时能尽快触发保活或重连。 */
    fun setDataTimeout(ms: Int) {
        try {
            socket?.soTimeout = ms
        } catch (e: Exception) {
        }
    }

    fun request(method: String, url: String, headers: List<Pair<String, String>> = emptyList()): RtspResponse {
        val sb = StringBuilder(256)
        sb.append(method).append(' ').append(url).append(" RTSP/1.0\r\n")
        sb.append("CSeq: ").append(++cseq).append("\r\n")
        sb.append("User-Agent: ").append(USER_AGENT).append("\r\n")
        if (method != "DESCRIBE" && method != "SETUP") {
            sessionId?.let { sb.append("Session: ").append(it).append("\r\n") }
        }
        for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        val out = output ?: throw RtspException(RtspException.Kind.DATA, "RTSP 连接已关闭")
        try {
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            out.flush()
        } catch (e: IOException) {
            throw RtspException(RtspException.Kind.DATA, "写入 RTSP 请求失败：${e.message}", e)
        }
        return readResponse()
    }

    // ------------------------------------------------------------ 读响应

    private fun readResponse(): RtspResponse {
        // PLAY 之后响应会夹在 RTP 帧中间，先把在途的交错帧吃掉
        while (true) {
            if (!ensure(1)) throw RtspException(RtspException.Kind.DESCRIBE, "RTSP 连接被服务器关闭")
            if (buf[pos] != 0x24.toByte()) break
            skipInterleaved()
        }
        val statusLine = readLine()
        if (!statusLine.startsWith("RTSP/")) {
            throw RtspException(RtspException.Kind.DESCRIBE, "RTSP 响应格式异常：${statusLine.take(60)}")
        }
        val rest = statusLine.substringAfter("RTSP/1.0 ", "")
        val status = rest.substringBefore(' ').toIntOrNull() ?: -1
        val reason = rest.substringAfter(' ', "").trim()

        val headers = LinkedHashMap<String, String>(8)
        while (true) {
            val line = readLine()
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len !in 0..buf.size) throw RtspException(RtspException.Kind.DESCRIBE, "RTSP 响应体长度异常")
        val body: ByteArray
        if (len > 0) {
            if (!ensure(len)) throw RtspException(RtspException.Kind.DESCRIBE, "RTSP 响应体不完整")
            body = buf.copyOfRange(pos, pos + len)
            pos += len
        } else {
            body = ByteArray(0)
        }
        return RtspResponse(status, reason, headers, body)
    }

    private fun readLine(): String {
        val sb = StringBuilder(64)
        while (true) {
            if (!ensure(1)) return sb.toString()
            val b = buf[pos].toInt() and 0xFF
            pos++
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (sb.length >= MAX_LINE) throw RtspException(RtspException.Kind.DESCRIBE, "RTSP 响应头过长")
                sb.append(b.toChar())
            }
        }
        return sb.toString()
    }

    // ------------------------------------------------------------ 读媒体数据

    /**
     * 读一段纯 TS 字节（已剥掉交错帧头与 RTP 头）。
     * 返回 -1 表示流结束，0 表示本次没有可用数据。
     */
    fun readPayload(dst: ByteArray, off: Int, len: Int): Int {
        if (len <= 0) return 0
        var written = 0
        while (written < len) {
            if (frameRemaining <= 0) {
                // 已取到媒体就先交给解封装，别为了填满调用方缓冲继续阻塞。
                if (written > 0 && lim == pos) return written
                if (!nextFrame()) return if (written > 0) written else -1
                continue
            }
            val n = minOf(frameRemaining, len - written)
            if (!ensure(n)) return if (written > 0) written else -1
            System.arraycopy(buf, pos, dst, off + written, n)
            pos += n
            frameRemaining -= n
            written += n
        }
        return written
    }

    /** 定位到下一个「属于视频信道的 RTP 包」的负载首字节。 */
    private fun nextFrame(): Boolean {
        while (true) {
            if (!ensure(4)) return false
            if (buf[pos] != 0x24.toByte()) {
                // 夹在数据里的 RTSP 响应（保活回复），吃掉它继续
                readResponse()
                continue
            }
            val ch = buf[pos + 1].toInt() and 0xFF
            val ln = ((buf[pos + 2].toInt() and 0xFF) shl 8) or (buf[pos + 3].toInt() and 0xFF)
            if (!ensure(4 + ln)) return false
            pos += 4
            if (ln <= 0) continue
            if (ch != videoChannel) {
                // 别的轨道（音频等）不要：MP2T 源里音频本来就复用在这个 TS 里
                pos += ln
                continue
            }
            val skip = rtpHeaderLength(buf, pos, ln)
            pos += skip
            frameRemaining = ln - skip
            if (frameRemaining > 0) return true
        }
    }

    private fun skipInterleaved() {
        if (!ensure(4)) return
        val ln = ((buf[pos + 2].toInt() and 0xFF) shl 8) or (buf[pos + 3].toInt() and 0xFF)
        pos += 4
        skipBytes(ln)
    }

    private fun skipBytes(n: Int) {
        var left = n
        while (left > 0) {
            if (pos >= lim) {
                pos = 0
                lim = 0
                if (!ensure(1)) return
            }
            val take = minOf(left, lim - pos)
            pos += take
            left -= take
        }
    }

    // ------------------------------------------------------------ 缓冲

    /** 保证缓冲区里至少有 n 个未消费字节；n 最大到整个交错帧。 */
    private fun ensure(n: Int): Boolean {
        if (n > buf.size) return false
        if (lim - pos >= n) return true
        if (pos > 0) {
            System.arraycopy(buf, pos, buf, 0, lim - pos)
            lim -= pos
            pos = 0
        }
        while (lim < n) {
            val inp = input ?: return false
            val r = inp.read(buf, lim, buf.size - lim)
            if (r < 0) return false
            lim += r
        }
        return true
    }

    // ------------------------------------------------------------ 收尾

    /** 保活用：PLAY 之后长时间没数据时发一条 OPTIONS 维持会话。 */
    fun keepAlive(url: String): Boolean {
        return try {
            setDataTimeout(2500)
            val r = request("OPTIONS", url)
            r.ok
        } catch (e: Exception) {
            false
        } finally {
            setDataTimeout(6000)
        }
    }

    fun teardown(url: String) {
        if (sessionId == null || inputScope?.cancelled == true) return
        try {
            setDataTimeout(1200)
            request("TEARDOWN", url)
        } catch (e: Throwable) {
        }
    }

    override fun close() {
        closeSocket()
    }

    private fun closeSocket() {
        input = null
        output = null
        socket?.let { s ->
            runCatching { s.close() }
            inputScope?.forget(s)
        }
        socket = null
        pos = 0
        lim = 0
        frameRemaining = 0
    }

    private fun parseTarget(u: String): Pair<String, Int> {
        val rest = u.substringAfter("://", u)
        val authority = rest.substringBefore('/').substringBefore('?')
        if (authority.startsWith("[")) {
            val hostPart = authority.substringBefore(']').removePrefix("[")
            val portPart = authority.substringAfter("]:", "")
            return hostPart to (portPart.toIntOrNull() ?: 554)
        }
        val h = authority.substringBefore(':')
        val p = authority.substringAfter(':', "").toIntOrNull() ?: 554
        return h to p
    }
}

/**
 * 一次完整的 RTSP 直播会话：DESCRIBE（跟随 302）→ SETUP(TCP 交错) → PLAY → 出 TS 字节。
 *
 * 只处理 **MP2T（RTP 里装 TS）** 这一种形态；裸 H.265/H.264 NALU 的 RTSP 源仍走
 * media3 自带的 RtspMediaSource，低延迟路径不受影响。
 */
internal class RtspLiveSession(
    private val originalUrl: String,
    private val hintUrl: String?,
    private val connectTimeoutMs: Int = 5000,
    private val readTimeoutMs: Int = 8000,
    private val inputScope: InputScope? = null
) : Closeable {

    private companion object {
        const val MAX_REDIRECTS = 5
        const val DATA_TIMEOUT_MS = 6000
        const val TRANSPORT_TCP = "RTP/AVP/TCP;unicast;interleaved=0-1"
    }

    private var conn: RtspConnection? = null

    /** 跟随 302 之后的地址，保活用 */
    var finalUrl = ""
        private set

    fun open(): Sdp {
        val hint = hintUrl?.takeIf { it.isNotEmpty() && it != originalUrl }
        if (hint != null) {
            try {
                return handshake(hint)
            } catch (e: IOException) {
                close()
                inputScope?.checkOpen()
                // 同一个主机都连不上，换回原始地址也没意义，别让用户多等一整个超时
                if (e is RtspException && e.kind == RtspException.Kind.CONNECT && hostOf(hint) == hostOf(originalUrl)) {
                    throw e
                }
            }
        }
        return handshake(originalUrl)
    }

    private fun hostOf(url: String): String {
        val rest = url.substringAfter("://", url)
        val authority = rest.substringBefore('/').substringBefore('?')
        return if (authority.startsWith("[")) authority.substringBefore(']')
        else authority.substringBefore(':')
    }

    private fun handshake(startUrl: String): Sdp {
        val c = RtspConnection(startUrl, connectTimeoutMs, readTimeoutMs, inputScope)
        conn = c
        c.open()

        var url = startUrl
        var resp: RtspResponse? = null
        for (hop in 0 until MAX_REDIRECTS) {
            resp = c.request("DESCRIBE", url, listOf("Accept" to "application/sdp"))
            val loc = resp.header("location")
            val redirect = resp.status == 301 || resp.status == 302 || resp.status == 303 || resp.status == 307
            if (redirect && !loc.isNullOrBlank()) {
                url = loc
                c.reconnect(url)
                continue
            }
            break
        }
        val r = resp ?: throw RtspException(RtspException.Kind.DESCRIBE, "DESCRIBE 没有响应")
        when {
            (r.status == 401 || r.status == 403) && '@' !in originalUrl.substringAfter("://").substringBefore('/') ->
                throw RtspException(RtspException.Kind.AUTH, "服务器要求鉴权（RTSP ${r.describe()}）")
            // 有些 RTSP 源只接受原生客户端的请求或使用媒体轨 SDP。
            !r.ok -> throw RtspException(RtspException.Kind.NATIVE, "DESCRIBE 失败（RTSP ${r.describe()}）")
        }

        val base = r.header("content-base")?.takeIf { it.isNotBlank() } ?: url
        val parsed = SdpParser.parse(String(r.body, Charsets.UTF_8), base)
        val track = parsed.mpegTsTrack
            ?: throw RtspException(
                RtspException.Kind.NATIVE,
                "SDP 里没有 MPEG-TS 轨道（${parsed.codecSummary}）"
            )

        finalUrl = url

        // SETUP：服务器普遍只收 RTP over TCP interleaved；
        // 地址写法各家不同，按「SDP 相对解析 → 目录拼接 → 整体追加」依次试。
        var setup: RtspResponse? = null
        for (candidate in setupCandidates(track, url)) {
            setup = c.request("SETUP", candidate, listOf("Transport" to TRANSPORT_TCP))
            if (setup.ok) break
            if (setup.status == 401 || setup.status == 403) break
        }
        val sr = setup ?: throw RtspException(RtspException.Kind.SETUP, "SETUP 没有响应")
        if (!sr.ok) {
            val extra = when (sr.status) {
                461, 462 -> "，服务器只接受 UDP 传输（当前链路只实现了 TCP 交错）"
                454 -> "，服务器不认这个会话（Session 丢失）"
                else -> ""
            }
            throw RtspException(RtspException.Kind.SETUP, "SETUP 失败（RTSP ${sr.describe()}$extra）")
        }
        c.sessionId = sr.header("session")?.substringBefore(';')?.trim()
        c.videoChannel = sr.header("transport")
            ?.let { Regex("interleaved=(\\d+)").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            ?: 0

        // PLAY 必须落在聚合地址上，落到 track 地址会被回 460 Only Aggregate Option Allowed
        var play: RtspResponse? = null
        for (candidate in playCandidates(parsed, url)) {
            play = c.request("PLAY", candidate, listOf("Range" to "npt=0.000-"))
            if (play.ok) break
        }
        val pr = play ?: throw RtspException(RtspException.Kind.PLAY, "PLAY 没有响应")
        if (!pr.ok) {
            throw RtspException(RtspException.Kind.PLAY, "PLAY 失败（RTSP ${pr.describe()}）")
        }

        c.setDataTimeout(DATA_TIMEOUT_MS)
        return parsed
    }

    private fun setupCandidates(track: SdpTrack, describeUrl: String): List<String> {
        if (track.control.isEmpty() || track.control == "*") return listOf(describeUrl)
        val path = describeUrl.substringBefore('?')
        val cut = path.lastIndexOf('/')
        val list = ArrayList<String>(3)
        list.add(track.setupUrl)
        if (cut > "rtsp://".length) {
            list.add(path.substring(0, cut + 1) + track.control.trimStart('/'))
        }
        list.add(SdpParser.appendUrl(path, track.control))
        val seen = HashSet<String>(4)
        return list.filter { it.isNotBlank() && seen.add(it) && it.substringAfter("://", "").contains('/') }
            .ifEmpty { listOf(describeUrl) }
    }

    private fun playCandidates(sdp: Sdp, describeUrl: String): List<String> {
        val list = ArrayList<String>(2)
        list.add(describeUrl)
        if (sdp.aggregateUrl.isNotEmpty()) list.add(sdp.aggregateUrl)
        val seen = HashSet<String>(4)
        return list.filter { it.isNotBlank() && seen.add(it) }
    }

    fun read(dst: ByteArray, off: Int, len: Int): Int {
        val c = conn ?: return -1
        var idle = 0
        while (true) {
            try {
                return c.readPayload(dst, off, len)
            } catch (e: SocketTimeoutException) {
                idle++
                // 10 秒没数据：先发一次保活（有些服务器靠它维持会话），
                // 再来一轮还没有就判定断流，交给播放器重连。
                if (idle > 1 || !c.keepAlive(finalUrl.ifEmpty { originalUrl })) {
                    throw RtspException(
                        RtspException.Kind.DATA,
                        "RTSP 会话已建立，但连续 10 秒没有收到媒体数据。\n" +
                            "常见原因：服务器只放行 UDP 传输、频道暂时无信号，或网络被限速。",
                        e
                    )
                }
            }
        }
    }

    override fun close() {
        val c = conn ?: return
        conn = null
        try { c.teardown(finalUrl.ifEmpty { originalUrl }) } finally { c.close() }
    }
}
