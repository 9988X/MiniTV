package com.minitv.live

import com.minitv.live.player.rtsp.SdpParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SDP 解析测试。
 *
 * 这几条断言直接对应上一版验收的失败原因：把 `m=video 0 RTP/AVP 33` 判成
 * 「普通 RTSP」交给 media3，结果握手全成功、解码器不创建、一帧不出。
 * 所以「能不能认出 MP2T」必须是纯逻辑、可回归的。
 */
class RtspSdpTest {

    /** 现场抓的真实 SDP（中国电信 ZMSS，CCTV 某频道）。注意 Content-Base 以 / 结尾。 */
    private val zteSdp = """
        v=0
        o=- 0 0 IN IP4 123.147.113.73
        s=ZMSS RTSP Server
        c=IN IP4 0.0.0.0
        b=AS:37907
        t=0 0
        a=x-ZMSSForceUnicast
        a=control:*
        a=x-ZMSSProcessMode:2
        a=slicetime:1800
        m=video 0 RTP/AVP 33
        a=rtpmap:33 MP2T/90000
        a=control:trackID=2
    """.trimIndent().replace("\n", "\r\n")

    private val contentBase =
        "rtsp://123.147.113.73:1554/iptv/import/Tvod/iptv/001/040000010400000200000001/01000000004000000000000000000447.rsc/25005_Uni.sdp/"

    @Test
    fun `认出运营商源是 MP2T`() {
        val sdp = SdpParser.parse(zteSdp, contentBase)
        assertTrue("必须判定为 MPEG-TS over RTP", sdp.isMpegTs)
        val t = sdp.mpegTsTrack
        assertNotNull(t)
        assertEquals(33, t!!.payloadType)
        assertEquals("MP2T/90000", t.rtpmap)
        assertEquals("MPEG-TS over RTP", t.codecLabel)
        assertEquals(1, sdp.tracks.size)
    }

    @Test
    fun `会话级 control 为星号时 PLAY 用基准地址`() {
        val sdp = SdpParser.parse(zteSdp, contentBase)
        assertEquals("*", sdp.sessionControl)
        assertEquals("Content-Base 以 / 结尾时应原样作为聚合地址", contentBase, sdp.aggregateUrl)
    }

    @Test
    fun `基准地址以斜杠结尾时 trackID 直接接在后面`() {
        val sdp = SdpParser.parse(zteSdp, contentBase)
        assertEquals(contentBase + "trackID=2", sdp.mpegTsTrack!!.setupUrl)
    }

    @Test
    fun `基准地址不以斜杠结尾时按目录拼接`() {
        val base = "rtsp://1.2.3.4:554/iptv/a/b.sdp"
        assertEquals("rtsp://1.2.3.4:554/iptv/a/trackID=2", SdpParser.resolveUrl(base, "trackID=2"))
    }

    @Test
    fun `绝对 control 地址直接使用`() {
        val abs = "rtsp://9.9.9.9:1554/live/ch1"
        assertEquals(abs, SdpParser.resolveUrl("rtsp://1.1.1.1/x.sdp", abs))
    }

    @Test
    fun `没有 rtpmap 但负载类型 33 也算 MP2T`() {
        val sdp = SdpParser.parse("m=video 0 RTP/AVP 33\na=control:trackID=1", "rtsp://h/a.sdp")
        assertTrue(sdp.isMpegTs)
        assertEquals(33, sdp.mpegTsTrack!!.payloadType)
    }

    @Test
    fun `裸 H265 NALU 的源不走 TS 通道`() {
        val text = """
            v=0
            m=video 0 RTP/AVP 96
            a=rtpmap:96 H265/90000
            a=control:trackID=1
            m=audio 0 RTP/AVP 97
            a=rtpmap:97 MPEG4-GENERIC/44100/2
            a=control:trackID=2
        """.trimIndent().replace("\n", "\r\n")
        val sdp = SdpParser.parse(text, "rtsp://h/live.sdp")
        assertFalse(sdp.isMpegTs)
        assertNull(sdp.mpegTsTrack)
        assertEquals(2, sdp.tracks.size)
        assertTrue(sdp.codecSummary.contains("H265/90000"))
    }

    @Test
    fun `音视频都带 MP2T 时优先取视频轨`() {
        val text = "m=audio 0 RTP/AVP 33\r\na=control:trackID=9\r\n" +
            "m=video 0 RTP/AVP 33\r\na=rtpmap:33 MP2T/90000\r\na=control:trackID=2"
        val sdp = SdpParser.parse(text, "rtsp://h/a.sdp")
        assertEquals("trackID=2", sdp.mpegTsTrack!!.control)
    }

    @Test
    fun `空 SDP 不崩且判为非 TS`() {
        val sdp = SdpParser.parse("", "rtsp://h/a.sdp")
        assertFalse(sdp.isMpegTs)
        assertEquals(0, sdp.tracks.size)
    }

    @Test
    fun `整体追加写法只用于兜底重试`() {
        assertEquals(
            "rtsp://h/a.sdp/trackID=2",
            SdpParser.appendUrl("rtsp://h/a.sdp", "trackID=2")
        )
    }
}
