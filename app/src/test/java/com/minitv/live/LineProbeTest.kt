package com.minitv.live

import com.minitv.live.data.ChannelLine
import com.minitv.live.player.InputScope
import com.minitv.live.player.probeHttpLines
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS

class LineProbeTest {
    @Test
    fun `并测线路选最先返回有效数据的地址`() {
        val server = ServerSocket(0, 3, InetAddress.getByName("127.0.0.1"))
        val workers = Executors.newFixedThreadPool(3)
        val earlierHeaders = CountDownLatch(2)
        val releaseSlow = CountDownLatch(1)
        repeat(3) {
            workers.submit {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val reader = socket.getInputStream().bufferedReader()
                    val path = reader.readLine().split(' ')[1]
                    val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }
                        .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                    if (path == "/fast") check(earlierHeaders.await(5, SECONDS))
                    val status = when {
                        path == "/error" -> "404 Not Found"
                        path == "/fast" && (headers["user-agent"] != "AptvPlayer-UA" ||
                            headers["referer"] != "https://example.test/fast") -> "403 Forbidden"
                        else -> "200 OK"
                    }
                    val output = socket.getOutputStream()
                    output.write("HTTP/1.1 $status\r\nContent-Length: 1\r\nConnection: close\r\n\r\n".toByteArray())
                    if (path != "/fast") earlierHeaders.countDown()
                    if (path == "/slow") releaseSlow.await(5, SECONDS)
                    else output.write(1)
                }
            }
        }

        val http = OkHttpClient()
        val input = InputScope()
        val done = CountDownLatch(1)
        val base = "http://127.0.0.1:${server.localPort}"
        val lines = listOf(ChannelLine("$base/slow"), ChannelLine("$base/error"),
            ChannelLine("$base/fast", userAgent = "AptvPlayer-UA", referer = "https://example.test/fast"))
        var selected: ChannelLine? = null
        try {
            assertTrue(probeHttpLines(http, lines, input) {
                selected = it
                done.countDown()
            })
            assertTrue(done.await(4, SECONDS))
            assertEquals(lines.last(), selected)
        } finally {
            input.cancel()
            releaseSlow.countDown()
            http.dispatcher.executorService.shutdownNow()
            http.connectionPool.evictAll()
            server.close()
            workers.shutdownNow()
        }
    }
}
