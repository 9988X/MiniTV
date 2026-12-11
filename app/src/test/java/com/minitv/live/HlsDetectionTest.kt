package com.minitv.live

import com.minitv.live.player.HlsDetection
import com.minitv.live.player.HlsStreamDetected
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS

class HlsDetectionTest {
    @Test(timeout = 6000)
    fun `跳转后的无后缀 HLS 可识别 普通媒体字节保留`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 3000
            val worker = Executors.newSingleThreadExecutor()
            val client = OkHttpClient.Builder().addInterceptor(HlsDetection).build()
            val media = "progressive media sample"
            try {
                val replies = worker.submit {
                    repeat(3) {
                        server.accept().use { socket ->
                            socket.soTimeout = 3000
                            val reader = socket.getInputStream().bufferedReader()
                            val path = reader.readLine().split(' ')[1]
                            while (reader.readLine()?.isNotEmpty() == true) Unit
                            val response = if (path == "/live.php") {
                                "HTTP/1.1 302 Found\r\nLocation: /nested/playlist\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            } else {
                                val body = if (path == "/nested/playlist") "\uFEFF#EXTM3U\n#EXT-X-VERSION:3\n" else media
                                "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
                                    "Content-Length: ${body.encodeToByteArray().size}\r\nConnection: close\r\n\r\n$body"
                            }
                            socket.getOutputStream().write(response.encodeToByteArray())
                        }
                    }
                }
                val base = "http://127.0.0.1:${server.localPort}"
                assertThrows(HlsStreamDetected::class.java) {
                    client.newCall(Request.Builder().url("$base/live.php").build()).execute().close()
                }
                client.newCall(Request.Builder().url("$base/media").build()).execute().use {
                    assertEquals(media, it.body?.string())
                }
                replies.get(2, SECONDS)
            } finally {
                client.connectionPool.evictAll()
                worker.shutdownNow()
            }
        }
    }
}
