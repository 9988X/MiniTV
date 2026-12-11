package com.minitv.live

import com.minitv.live.data.ChannelLine
import com.minitv.live.data.M3uParser
import com.minitv.live.data.Net
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.Charset
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 解析器是整条链路的第一环，也是最容易在真实源上翻车的一环
 * （GBK 乱码、引号里的逗号、#genre# 分组、多线路）。这里把这些都钉住。
 */
class M3uParserTest {

    @Test
    fun `标准 m3u 带属性`() {
        val text = """
            #EXTM3U x-tvg-url="http://epg.example/e.xml"
            #EXTINF:-1 tvg-id="cctv1" tvg-logo="http://l/1.png" group-title="央视",CCTV-1 综合
            http://a.example/1.m3u8
            #EXTINF:-1 tvg-id="cctv2" group-title="央视",CCTV-2 财经
            http://a.example/2.m3u8
        """.trimIndent()

        val r = M3uParser.parse(text)
        assertEquals(2, r.channels.size)
        assertEquals("http://epg.example/e.xml", r.tvgUrl)

        val c1 = r.channels[0]
        assertEquals("CCTV-1 综合", c1.name)
        assertEquals("央视", c1.group)
        assertEquals("cctv1", c1.tvgId)
        assertEquals("http://l/1.png", c1.logo)
        assertEquals("http://a.example/1.m3u8", c1.url)
        assertEquals(1, c1.num)
        assertTrue(r.groups.contains("央视"))
    }

    @Test
    fun `APTV 同地址线路各自保留请求头 节目单取首个地址`() {
        val parsed = M3uParser.parse("""
            #EXTM3U x-tvg-url="https://epg.example/guide.xml.gz, https://epg.example/xml"
            #EXT-X-APP APTV
            #EXT-X-APTV-TYPE remote
            #EXT-X-APTV-LATENCY: FALSE
            #EXTINF:-1 tvg-id="CCTV5" tvg-name="CCTV5" group-title="央视IPV4" http-user-agent="iPhone" http-referer="https://example.test/first",CCTV5
            http://example.test/live.php?id=CCTV5
            #EXTINF:-1 tvg-name="CCTV5" http-user-agent="aliplayer" http-header="Referer=https://example.test/alternate?a=b",CCTV5
            http://example.test/live.php?id=CCTV5
            #EXTINF:-1 tvg-name="CCTV5" response-time="60ms" http-user-agent="iPhone" http-referer="https://example.test/first",CCTV5
            http://example.test/live.php?id=CCTV5
            #EXTINF:-1 group-title="历年春晚",春晚1983
            https://example.test/1983.mp4
        """.trimIndent(), sourceUrl = "https://example.test/aptv.m3u")

        assertEquals("https://epg.example/guide.xml.gz", parsed.tvgUrl)
        assertEquals(listOf(M3uParser.ALL, "央视IPV4", "历年春晚"), parsed.groups)
        assertEquals("CCTV5", parsed.channels.first().tvgId)
        assertEquals(listOf(
            ChannelLine("http://example.test/live.php?id=CCTV5", 60, "iPhone", "https://example.test/first"),
            ChannelLine("http://example.test/live.php?id=CCTV5", referer = "https://example.test/alternate?a=b", userAgent = "aliplayer")
        ), parsed.channels.first().lines)
        assertEquals(ChannelLine("https://example.test/1983.mp4"), parsed.channels.last().lines.single())
    }

    @Test(timeout = 5000)
    fun `跳转到 HLS 清单时只导入原地址`() {
        val manifest = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:8
            #EXTINF:7.2,
            segment0.ts?key=current
            #EXTINF:7.2,
            https://cdn.example.test/live/segment1.ts
        """.trimIndent().encodeToByteArray()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 3000
            val worker = Executors.newSingleThreadExecutor()
            try {
                val served = worker.submit {
                    for (path in listOf("/tv/cwjd.php", "/live/playlist")) {
                        server.accept().use { socket ->
                            socket.soTimeout = 3000
                            val reader = socket.getInputStream().bufferedReader()
                            assertEquals(path, reader.readLine().split(' ')[1])
                            while (reader.readLine()?.isNotEmpty() == true) Unit
                            val response = if (path.endsWith(".php")) {
                                "HTTP/1.1 302 Found\r\nLocation: ../live/playlist\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray()
                            } else {
                                ("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\n" +
                                    "Content-Length: ${manifest.size}\r\nConnection: close\r\n\r\n").encodeToByteArray() + manifest
                            }
                            socket.getOutputStream().write(response)
                        }
                    }
                }
                val original = "http://127.0.0.1:${server.localPort}/tv/cwjd.php"
                val downloaded = Net.fetchText(original)
                assertNull(downloaded.error)
                val channel = M3uParser.parse(checkNotNull(downloaded.body), sourceUrl = original).channels.single()
                assertEquals("cwjd", channel.name)
                assertEquals(M3uParser.stableId(original), channel.id)
                assertEquals(ChannelLine(original, isHls = true), channel.lines.single())
                served.get(1, TimeUnit.SECONDS)
            } finally {
                worker.shutdownNow()
            }
        }
    }

    @Test
    fun `HLS 主清单中的变体属于一个频道`() {
        val original = "https://example.test/master.m3u8"
        val parsed = M3uParser.parse("""
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000
            https://example.test/480p.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1600000
            https://example.test/720p.m3u8
        """.trimIndent(), sourceUrl = original)
        assertEquals(ChannelLine(original, isHls = true), parsed.channels.single().lines.single())
        assertTrue(M3uParser.parse("<html>保存失败</html>", sourceUrl = original).channels.isEmpty())
    }

    @Test
    fun `节目单 URL 的查询参数可以包含逗号`() {
        assertEquals("https://example.test/guide.xml?ids=a,b", M3uParser.firstGuideUrl(
            "https://example.test/guide.xml?ids=a,b,https://backup.test/guide.xml"
        ))
        assertEquals("https://backup.test/guide.xml", M3uParser.firstGuideUrl("file:///invalid,https://backup.test/guide.xml"))
        assertEquals("file:///guide.xml", M3uParser.firstGuideUrl("file:///guide.xml"))
    }

    @Test
    fun `引号里的逗号不当作标题分隔`() {
        val text = """
            #EXTM3U
            #EXTINF:-1 group-title="A,B",频道, 带逗号的名字
            http://a/1.ts
        """.trimIndent()
        val c = M3uParser.parse(text).channels[0]
        assertEquals("A,B", c.group)
        assertEquals("频道, 带逗号的名字", c.name)
    }

    @Test
    fun `txt 的 genre 分组`() {
        val text = """
            央视,#genre#
            CCTV-1,http://a/1
            CCTV-2,http://a/2
            卫视,#genre#
            湖南卫视,http://b/1
        """.trimIndent()
        val r = M3uParser.parse(text)
        assertEquals(3, r.channels.size)
        assertEquals("央视", r.channels[0].group)
        assertEquals("卫视", r.channels[2].group)
        assertEquals("CCTV-1", r.channels[0].name)
        assertEquals("http://b/1", r.channels[2].url)
    }

    @Test
    fun `同一行 TXT 的井号分隔地址属于同一频道`() {
        val text = """
            央视,#genre#
            CCTV-1,http://a/1#http://a/1b#http://a/1c
        """.trimIndent()
        val r = M3uParser.parse(text)
        val ch = r.channels.single()
        assertEquals("CCTV-1", ch.name)
        assertEquals(listOf("http://a/1", "http://a/1b", "http://a/1c"), ch.lines.map { it.url })
    }

    @Test
    fun `相同 tvg-name 共用频道号并保留线路顺序与耗时`() {
        val text = """
            #EXTM3U
            #EXTINF:-1 tvg-name="CCTV2" group-title="央视" tvg-id="cctv2" response-time="120ms",CCTV-2
            http://a/2.m3u8
            #EXTINF:-1 tvg-name="CCTV3",CCTV-3
            http://a/3.m3u8
            #EXTINF:-1 tvg-name="CCTV2" group-title="其他" response-time="30ms",CCTV2 高清
            https://b/2.m3u8
            #EXTINF:-1 tvg-name="CCTV2" response-time="80ms",CCTV2
            http://a/2.m3u8
            #EXTINF:-1 tvg-id="cctv2",CCTV-2
            http://c/2.m3u8
        """.trimIndent()

        val r = M3uParser.parse(text, startNum = 9)
        assertEquals(listOf(9, 10, 11), r.channels.map { it.num })
        assertEquals(listOf("CCTV-2", "CCTV-3", "CCTV-2"), r.channels.map { it.name })
        assertEquals(listOf(M3uParser.ALL, "央视", "未分组"), r.groups)
        val ch = r.channels.first()
        assertEquals("cctv2", ch.tvgId)
        assertEquals(M3uParser.stableId("http://a/2.m3u8"), ch.id)
        assertEquals(listOf(ChannelLine("http://a/2.m3u8", 80), ChannelLine("https://b/2.m3u8", 30)), ch.lines)
    }

    @Test
    fun `EXTGRP 覆盖分组`() {
        val text = """
            #EXTM3U
            #EXTINF:-1,CCTV-5 体育
            #EXTGRP:体育
            http://a/5.ts
        """.trimIndent()
        val c = M3uParser.parse(text).channels[0]
        assertEquals("体育", c.group)
    }

    @Test
    fun `裸 URL 用路径末段作名字`() {
        val text = "http://a.example/live/cctv1.m3u8\n"
        val c = M3uParser.parse(text).channels[0]
        assertEquals("cctv1.m3u8", c.name)
    }

    @Test
    fun `跳过 EXTVLCOPT 与 HLS 标签`() {
        val text = """
            #EXTM3U
            #EXTINF:-1,频道A
            #EXTVLCOPT:http-user-agent=Mozilla
            #EXTVLCOPT:network-caching=1000
            http://a/1
        """.trimIndent()
        val r = M3uParser.parse(text)
        assertEquals(1, r.channels.size)
        assertEquals("http://a/1", r.channels[0].url)
    }

    @Test
    fun `忽略非播放行`() {
        val text = """
            #EXTM3U
            #EXTINF:-1,坏行
            这不是地址
            #EXTINF:-1,好行
            rtsp://1.2.3.4/live
        """.trimIndent()
        val r = M3uParser.parse(text)
        assertEquals(1, r.channels.size)
        assertEquals("好行", r.channels[0].name)
    }

    @Test
    fun `组播地址被保留`() {
        val text = "组播,#genre#\nCCTV-1 udp,udp://239.1.1.1:8000?rtp=1\n"
        val c = M3uParser.parse(text).channels[0]
        assertEquals("udp://239.1.1.1:8000?rtp=1", c.url)
    }

    @Test
    fun `二万行列表解析保持线性`() {
        val sb = StringBuilder(2 * 1024 * 1024)
        sb.append("#EXTM3U\n")
        for (i in 1..20000) {
            sb.append("#EXTINF:-1 tvg-id=\"ch$i\" group-title=\"分组${i % 30}\",频道 $i\n")
            sb.append("http://cdn.example.com/live/channel_$i/index.m3u8\n")
        }
        val text = sb.toString()

        // 预热，排除 JIT
        M3uParser.parse(text)

        val t0 = System.nanoTime()
        val r = M3uParser.parse(text)
        val ms = (System.nanoTime() - t0) / 1_000_000

        assertEquals(20000, r.channels.size)
        assertEquals(31, r.groups.size) // 全部频道 + 30 个分组
        println("解析 20000 个频道耗时 ${ms}ms")
        assertTrue("解析太慢：${ms}ms", ms < 400)
    }

    @Test
    fun `同 url 的 id 稳定`() {
        val a = M3uParser.stableId("http://a/1.m3u8")
        val b = M3uParser.stableId("http://a/1.m3u8")
        val c = M3uParser.stableId("http://a/2.m3u8")
        assertEquals(a, b)
        assertTrue(a != c)
        assertTrue(a > 0)
    }

    @Test
    fun `GBK 列表不乱码`() {
        val gbk = "央视,#genre#\nCCTV-1 综合,http://a/1\n".toByteArray(Charset.forName("GBK"))
        val text = Net.decode(gbk, null)
        assertNotNull(text)
        assertTrue("GBK 解码失败：$text", text.contains("综合"))
        val r = M3uParser.parse(text)
        assertEquals(1, r.channels.size)
    }

    @Test
    fun `UTF8 BOM 被剥掉`() {
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "#EXTM3U\n#EXTINF:-1,A\nhttp://a/1\n".toByteArray(Charsets.UTF_8)
        val text = Net.decode(bytes, null)
        assertTrue(text.startsWith("#EXTM3U"))
    }

    @Test
    fun `本地文件按原编码导入并拒绝超出大小上限的文件`() {
        val bytes = "央视,#genre#\nCCTV-1 综合,http://a/1\n".toByteArray(Charset.forName("GBK"))
        val text = Net.readPlaylistText(bytes.inputStream(), maxBytes = bytes.size)
        val channel = M3uParser.parse(text).channels.single()
        assertEquals("CCTV-1 综合", channel.name)
        assertEquals("央视", channel.group)
        assertThrows(IOException::class.java) {
            Net.readPlaylistText(bytes.inputStream(), maxBytes = bytes.size - 1)
        }
    }

    @Test(timeout = 5000)
    fun `网络列表超过大小限制时拒绝可解析的前半部分`() {
        val body = ("CCTV-1,http://a/1\n" + "#".repeat(32 * 1024)).toByteArray()
        val headers = "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 3000
            val io = Executors.newSingleThreadExecutor()
            try {
                val replies = io.submit {
                    repeat(2) {
                        server.accept().use { socket ->
                            socket.soTimeout = 3000
                            val reader = socket.getInputStream().bufferedReader()
                            while (!reader.readLine().isNullOrEmpty()) Unit
                            socket.getOutputStream().write(headers.toByteArray() + body)
                        }
                    }
                }
                val url = "http://127.0.0.1:${server.localPort}/playlist"
                val tooLarge = Net.fetchText(url, maxBytes = 32 * 1024)
                assertNull(tooLarge.body)
                assertNotNull(tooLarge.error)
                assertEquals(body.decodeToString(), Net.fetchText(url, maxBytes = body.size).body)
                replies.get(1, TimeUnit.SECONDS)
            } finally {
                io.shutdownNow()
            }
        }
    }
}
