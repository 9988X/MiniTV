package com.minitv.live

import com.minitv.live.player.InputScope
import com.minitv.live.player.rtsp.RtspLiveSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RtspFastZapTest {
    @Test(timeout = 5000)
    fun `同一 RTSP 连接完成建流并立即交付首包且可中断读`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val io = Executors.newSingleThreadExecutor()
            val input = InputScope()
            val url = "rtsp://127.0.0.1:${server.localPort}/live"
            val session = RtspLiveSession(url, null, 1000, 1000, input)
            try {
                val disconnected = io.submit<Int> {
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        val reader = socket.getInputStream().bufferedReader()
                        val output = socket.getOutputStream()
                        val sdp = "v=0\r\nm=video 0 RTP/AVP 33\r\na=control:trackID=1\r\n"
                        fun reply(method: String, seq: Int, headers: String, body: String = "") {
                            assertEquals(method, reader.readLine().substringBefore(' '))
                            while (reader.readLine().isNotEmpty()) Unit
                            output.write("RTSP/1.0 200 OK\r\nCSeq: $seq\r\n$headers\r\n$body".toByteArray())
                        }
                        reply("DESCRIBE", 1, "Content-Length: ${sdp.length}\r\n", sdp)
                        reply("SETUP", 2, "Session: test\r\nTransport: RTP/AVP/TCP;interleaved=0-1\r\n")
                        reply("PLAY", 3, "Session: test\r\n")
                        val packet = ByteArray(4 + 12 + 188).apply {
                            this[0] = '$'.code.toByte()
                            this[3] = 200.toByte()
                            this[4] = 0x80.toByte()
                            this[5] = 33
                            this[16] = 0x47
                        }
                        output.write(packet)
                        reader.read()
                    }
                }
                assertTrue(session.open().isMpegTs)
                val bytes = ByteArray(4096)
                assertEquals(188, session.read(bytes, 0, bytes.size))
                assertEquals(0x47.toByte(), bytes[0])
                val loader = Executors.newSingleThreadExecutor()
                try {
                    val interrupted = loader.submit<Boolean> {
                        try {
                            session.read(bytes, 0, bytes.size)
                            false
                        } catch (e: IOException) {
                            true
                        }
                    }
                    input.cancel()
                    assertTrue(interrupted.get(1, TimeUnit.SECONDS))
                    assertEquals(-1, disconnected.get(1, TimeUnit.SECONDS))
                } finally {
                    loader.shutdownNow()
                }
            } finally {
                input.cancel()
                session.close()
                io.shutdownNow()
            }
        }
    }
}
