package com.minitv.live.ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class LogoLoaderTest {

    @Test
    fun `小于上限的响应完整返回`() {
        val data = ByteArray(4096) { (it and 0xFF).toByte() }
        val result = readLimited(ByteArrayInputStream(data), 8192)
        assertArrayEquals(data, result)
    }

    @Test
    fun `超过上限的响应返回 null`() {
        val data = ByteArray(8193) { 1 }
        assertNull(readLimited(ByteArrayInputStream(data), 8192))
    }

    @Test
    fun `超限时最多读取上限加一字节`() {
        val source = CountingInputStream(1024 * 1024)
        assertNull(readLimited(source, 100))
        assertEquals(101, source.readCount)
    }

    private class CountingInputStream(private var remaining: Int) : InputStream() {
        var readCount = 0
            private set

        override fun read(): Int {
            if (remaining <= 0) return -1
            remaining--
            readCount++
            return 0
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = minOf(len, remaining)
            remaining -= n
            readCount += n
            return n
        }
    }
}
