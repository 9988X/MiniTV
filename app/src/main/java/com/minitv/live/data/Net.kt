package com.minitv.live.data

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.GZIPInputStream

/**
 * 极简网络层：只用系统 HttpURLConnection。
 *
 * 设计取舍（与 RustMedia 同思路）：不打包 OkHttp/FFmpeg，网络交给系统，
 * 代理、证书、HTTP/2、连接池与系统一致；同时省掉 ~800KB dex 与常驻线程池。
 * 代价是要自己处理 gzip / 字符集 / 超时，下面都覆盖了。
 */
object Net {

    /** 部分运营商源会校验 UA/Referer，这里允许整体配置（设置页可改）。 */
    @Volatile var userAgent: String = "MiniTV/1.0 (Linux; Android TV) AppleWebKit/537.36"
    @Volatile var referer: String? = null

    const val CONNECT_TIMEOUT = 6000
    const val READ_TIMEOUT = 12000
    internal const val MAX_PLAYLIST_BYTES = 24 * 1024 * 1024
    private const val MAX_REDIRECTS = 10

    class Result(
        val body: String?,
        val etag: String?,
        val lastModified: String?,
        val notModified: Boolean,
        val error: String?
    )

    class BytesResult(
        val body: ByteArray?,
        val etag: String?,
        val lastModified: String?,
        val notModified: Boolean,
        val error: String?,
        val charset: Charset?
    )

    /**
     * 拉取文本。带 If-None-Match / If-Modified-Since，列表没变就返回 304，
     * 不下载、不解析、不刷新 —— 对应 TiviMini 的「没变化就零流量」。
     */
    fun fetchText(
        url: String,
        etag: String? = null,
        lastModified: String? = null,
        connectTimeout: Int = CONNECT_TIMEOUT,
        readTimeout: Int = READ_TIMEOUT,
        maxBytes: Int = MAX_PLAYLIST_BYTES
    ): Result {
        val r = fetchBytes(url, etag, lastModified, connectTimeout, readTimeout, maxBytes, requireComplete = true)
        if (r.body == null) {
            return Result(null, r.etag, r.lastModified, r.notModified, r.error)
        }
        return Result(decode(r.body, r.charset), r.etag, r.lastModified, false, null)
    }

    /**
     * 拉取原始字节。节目单（XMLTV）动辄 1–2MB 且多半是 .gz，
     * 交给 SAX 流式解析比先解成一个 20MB 的 String 省一次拷贝。
     *
     * 无论服务端有没有写 `Content-Encoding: gzip`，都按文件头 1f 8b 再兜一次：
     * 静态站点托管 .xml.gz 时经常只给 `Content-Type: application/gzip`。
     */
    fun fetchBytes(
        url: String,
        etag: String? = null,
        lastModified: String? = null,
        connectTimeout: Int = CONNECT_TIMEOUT,
        readTimeout: Int = READ_TIMEOUT,
        maxBytes: Int = MAX_PLAYLIST_BYTES,
        requireComplete: Boolean = false
    ): BytesResult {
        var conn: HttpURLConnection? = null
        try {
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                return fetchLocalBytes(url, maxBytes, requireComplete)
            }
            var target = URL(url)
            var redirects = 0
            var code: Int
            // HttpURLConnection 的自动跳转不会从 HTTP 切到 HTTPS。
            while (true) {
                val request = (target.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    this.connectTimeout = connectTimeout
                    this.readTimeout = readTimeout
                    setRequestProperty("User-Agent", userAgent)
                    setRequestProperty("Accept", "*/*")
                    setRequestProperty("Accept-Encoding", "gzip, deflate")
                    setRequestProperty("Connection", "close")
                    referer?.let { setRequestProperty("Referer", it) }
                    etag?.let { setRequestProperty("If-None-Match", it) }
                    lastModified?.let { setRequestProperty("If-Modified-Since", it) }
                }
                conn = request
                code = request.responseCode
                if (code !in 301..303 && code != 307 && code != 308) break
                val location = request.getHeaderField("Location")?.trim()
                if (location.isNullOrEmpty()) break
                if (++redirects > MAX_REDIRECTS) throw IOException("重定向次数过多")
                target = URL(target, location)
                if (target.protocol != "http" && target.protocol != "https") throw IOException("无效的重定向地址")
                request.disconnect()
            }
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                return BytesResult(null, etag, lastModified, true, null, null)
            }
            if (code !in 200..299) {
                return BytesResult(null, null, null, false, "HTTP $code", null)
            }
            if (requireComplete && code == HttpURLConnection.HTTP_PARTIAL) {
                return BytesResult(null, null, null, false, "播放列表下载不完整", null)
            }
            val response = checkNotNull(conn)
            val gzip = response.contentEncoding?.contains("gzip", ignoreCase = true) == true
            var bytes = response.inputStream.use { input ->
                val stream = if (gzip) GZIPInputStream(input) else input
                readAll(stream, maxBytes, rejectOverflow = requireComplete)
            }
            val contentLength = response.getHeaderField("Content-Length")?.toLongOrNull()
            if (requireComplete && !gzip && contentLength != null && contentLength != bytes.size.toLong()) {
                return BytesResult(null, null, null, false, "播放列表下载不完整", null)
            }
            if (isGzip(bytes)) {
                bytes = try {
                    readAll(GZIPInputStream(bytes.inputStream()), maxBytes, rejectOverflow = requireComplete)
                } catch (e: Exception) {
                    if (requireComplete) throw e
                    bytes
                }
            }
            return BytesResult(
                bytes,
                response.getHeaderField("ETag"),
                response.getHeaderField("Last-Modified"),
                false,
                null,
                charsetOf(response.contentType)
            )
        } catch (e: Exception) {
            return BytesResult(null, null, null, false, e.message ?: e.javaClass.simpleName, null)
        } finally {
            conn?.disconnect()
        }
    }

    private fun isGzip(b: ByteArray): Boolean =
        b.size > 2 && b[0] == 0x1F.toByte() && b[1] == 0x8B.toByte()

    /** 只取前 n 字节，用来判断流类型（TS / HLS / FLV），不读完就断开。 */
    fun sniff(url: String, bytesWanted: Int = 2048): ByteArray? {        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 4000
                readTimeout = 5000
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Range", "bytes=0-${bytesWanted - 1}")
                referer?.let { setRequestProperty("Referer", it) }
            }
            if (conn.responseCode !in 200..299) return null
            val buf = ByteArray(bytesWanted)
            var read = 0
            conn.inputStream.use { input ->
                while (read < bytesWanted) {
                    val n = input.read(buf, read, bytesWanted - read)
                    if (n <= 0) break
                    read += n
                }
            }
            if (read <= 0) null else buf.copyOf(read)
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** 本地文件（file://）：U 盘 / 内置存储里的播放列表、节目单。 */
    private fun fetchLocalBytes(url: String, maxBytes: Int, requireComplete: Boolean): BytesResult {
        return try {
            val file = java.io.File(java.net.URI(url))
            if (!file.exists()) return BytesResult(null, null, null, false, "文件不存在", null)
            if (file.length() > maxBytes) return BytesResult(null, null, null, false, "文件过大", null)
            var bytes = readAll(file.inputStream(), maxBytes, rejectOverflow = true)
            if (isGzip(bytes)) {
                bytes = readAll(GZIPInputStream(bytes.inputStream()), maxBytes, rejectOverflow = requireComplete)
            }
            BytesResult(bytes, null, null, false, null, null)
        } catch (e: Exception) {
            BytesResult(null, null, null, false, e.message ?: "读取失败", null)
        }
    }

    internal fun readPlaylistText(input: InputStream, maxBytes: Int = MAX_PLAYLIST_BYTES): String =
        decode(readAll(input, maxBytes, rejectOverflow = true))

    private fun readAll(input: InputStream, maxBytes: Int, rejectOverflow: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream(64 * 1024)
        val buf = ByteArray(32 * 1024)
        var total = 0
        input.use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    if (rejectOverflow) throw IOException("文件过大")
                    break
                }
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    /** 国内 m3u 大量是 GBK，先严格按 UTF-8 解，失败再退 GBK，避免频道名乱码。 */
    internal fun decode(bytes: ByteArray, charset: Charset? = null): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (charset != null) {
            return try { String(bytes, charset) } catch (e: Exception) { String(bytes, Charsets.UTF_8) }
        }
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (e: CharacterCodingException) {
            try { String(bytes, Charset.forName("GBK")) } catch (e2: Exception) { String(bytes, Charsets.UTF_8) }
        }
    }

    private fun charsetOf(contentType: String?): Charset? {
        if (contentType == null) return null
        val lower = contentType.lowercase()
        val idx = lower.indexOf("charset=")
        if (idx < 0) return null
        var cs = lower.substring(idx + 8).trim()
        val semi = cs.indexOf(';')
        if (semi >= 0) cs = cs.substring(0, semi)
        cs = cs.trim().trim('"', '\'')
        if (cs.isEmpty()) return null
        return try { Charset.forName(cs) } catch (e: Exception) { null }
    }
}
