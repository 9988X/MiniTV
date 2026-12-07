package com.minitv.live

import com.minitv.live.player.InputScope
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.InterruptedIOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

class InputScopeTest {
    @Test
    fun `取消会先关闭旧 UDP 端口且过期输入不能重新打开`() {
        val input = InputScope()
        val loopback = InetAddress.getLoopbackAddress()
        val old = DatagramSocket(InetSocketAddress(loopback, 0))
        val port = old.localPort
        old.use {
            input.track(old, old::close)
            input.cancel()
            assertTrue(old.isClosed)
            DatagramSocket(InetSocketAddress(loopback, port)).use { assertTrue(it.isBound) }
            DatagramSocket(null).use { late ->
                assertThrows(InterruptedIOException::class.java) { input.track(late, late::close) }
                assertTrue(late.isClosed)
            }
        }
    }
}
