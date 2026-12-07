package com.minitv.live.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface

/**
 * UDP / RTP 组播数据源。
 *
 * 运营商 IPTV 网络里大量频道是 udp://239.x.x.x:port 的组播 TS。
 * ExoPlayer 本身没有 UDP 能力，这里补上，省掉 udpxy / rtp2httpd 中转：
 * 少一跳转发 = 少一份缓冲 = 少一份抖动，对 2G 内存盒子尤其明显。
 *
 * 支持：
 *  - udp://239.1.1.1:8000     纯 MPEG-TS over UDP
 *  - udp://239.1.1.1:8000?rtp=1 / rtp://  RTP 封装（剥离 12+N 字节头）
 *  - 单播 udp://ip:port
 */
internal class UdpDataSource(
    private val context: Context,
    private val inputScope: InputScope,
    private val probe: StreamProbe
) : BaseDataSource(/* isNetwork= */ true) {

    private var socket: DatagramSocket? = null
    private var uri: Uri? = null
    private var packet: DatagramPacket? = null
    private var stripRtp = false
    private var sender: InetAddress? = null
    private var lock: android.net.wifi.WifiManager.MulticastLock? = null
    private var pending: ByteArray? = null
    private var pendingOffset = 0
    private var pendingLength = 0
    private var opened = false

    companion object {
        private const val SOCKET_TIMEOUT_MS = 8000
        private const val RECEIVE_BUFFER = 4 * 1024 * 1024
        private const val MAX_PACKET = 65536
    }

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        uri = dataSpec.uri
        val scheme = dataSpec.uri.scheme?.lowercase() ?: "udp"
        val host = dataSpec.uri.host ?: throw IOException("UDP 地址缺少主机：${dataSpec.uri}")
        val port = if (dataSpec.uri.port > 0) dataSpec.uri.port else 1234
        val query = dataSpec.uri.query ?: ""
        stripRtp = scheme == "rtp" || query.contains("rtp=1") || query.contains("rtp=true")

        try {
            val addr = InetAddress.getByName(host)
            val multicast = addr.isMulticastAddress
            val local = !multicast && (addr.isAnyLocalAddress || NetworkInterface.getByInetAddress(addr) != null)
            sender = addr.takeUnless { multicast || local }
            val s = if (multicast) MulticastSocket(null) else DatagramSocket(null)
            socket = s
            // 在 bind 前注册，取消后的旧套接字无法再占用本地端口。
            inputScope.track(s, s::close)
            s.bind(if (local) InetSocketAddress(addr, port) else InetSocketAddress(port))
            s.soTimeout = SOCKET_TIMEOUT_MS
            runCatching { s.receiveBufferSize = RECEIVE_BUFFER }
            if (s is MulticastSocket) {
                val wifi = context.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
                lock = wifi?.createMulticastLock("minitv-udp")?.apply {
                    setReferenceCounted(false)
                    runCatching { acquire() }
                }
                s.joinGroup(addr)
            }
            inputScope.checkOpen()
            packet = DatagramPacket(ByteArray(MAX_PACKET), MAX_PACKET)
            opened = true
            transferStarted(dataSpec)
            // 长度未知的直播流
            return C.LENGTH_UNSET.toLong()
        } catch (e: Exception) {
            close()
            throw IOException("UDP 打开失败：${e.message}", e)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        inputScope.checkOpen()
        if (!opened) return C.RESULT_END_OF_INPUT
        val s = socket ?: return C.RESULT_END_OF_INPUT
        val p = packet ?: return C.RESULT_END_OF_INPUT

        // 先把上一次没读完的包吐完
        val pend = pending
        if (pend != null && pendingOffset < pendingLength) {
            val n = minOf(length, pendingLength - pendingOffset)
            System.arraycopy(pend, pendingOffset, buffer, offset, n)
            pendingOffset += n
            bytesTransferred(n)
            probe.feed(buffer, offset, n)
            if (pendingOffset >= pendingLength) { pending = null; pendingOffset = 0; pendingLength = 0 }
            return n
        }

        return try {
            do {
                p.setLength(MAX_PACKET)
                s.receive(p)
                inputScope.checkOpen()
            } while (sender != null && sender != p.address)
            var dataOff = 0
            var dataLen = p.length
            if (stripRtp && dataLen > 12) {
                val b0 = p.data[0].toInt() and 0xFF
                if (b0 ushr 6 == 2) { // RTP v2
                    val cc = b0 and 0x0F
                    val ext = (b0 and 0x10) != 0
                    var hdr = 12 + cc * 4
                    if (ext && dataLen > hdr + 4) {
                        val extLen = ((p.data[hdr + 2].toInt() and 0xFF) shl 8) or (p.data[hdr + 3].toInt() and 0xFF)
                        hdr += 4 + extLen * 4
                    }
                    if (hdr < dataLen) { dataOff = hdr; dataLen -= hdr }
                }
            }
            if (dataLen <= 0) return 0
            val n = minOf(length, dataLen)
            System.arraycopy(p.data, dataOff, buffer, offset, n)
            if (n < dataLen) {
                pending = p.data.copyOfRange(dataOff, dataOff + dataLen)
                pendingOffset = n
                pendingLength = dataLen
            }
            bytesTransferred(n)
            probe.feed(buffer, offset, n)
            n
        } catch (e: java.net.SocketTimeoutException) {
            throw IOException("UDP 读取超时（8s 无数据）", e)
        } catch (e: Exception) {
            throw IOException("UDP 读取失败：${e.message}", e)
        }
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        pending = null
        pendingOffset = 0
        pendingLength = 0
        socket?.let {
            it.close()
            inputScope.forget(it)
        }
        socket = null
        packet = null
        lock?.let { if (it.isHeld) runCatching { it.release() } }
        lock = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }
}
