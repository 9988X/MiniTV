import Foundation
import XCTest
@testable import MiniTVCore

final class MiniTVCoreTests: XCTestCase {
    private let base = URL(string: "https://example.com/iptv/list.m3u")!

    func testM3UMetadataAndRelativeAddresses() throws {
        let playlist = try Playlist.parse("""
            #EXTM3U x-tvg-url="../guide.xml.gz"
            #EXTINF:-1 tvg-id="7" tvg-logo="logo.png" group-title="A,B",频道,电视
            #EXTGRP:央视
            #EXTVLCOPT:network-caching=1000
            live/a.m3u8
            #EXTINF:-1 tvg-name="体育" group-title="体育",
            rtsp://example.com/live
            """, sourceURL: base)
        XCTAssertEqual(playlist.guideURL?.absoluteString, "https://example.com/guide.xml.gz")
        XCTAssertEqual(playlist.channels.map(\.name), ["频道,电视", "体育"])
        XCTAssertEqual(playlist.channels.map(\.group), ["央视", "体育"])
        XCTAssertEqual(playlist.channels.map(\.number), [1, 2])
        XCTAssertEqual(playlist.channels[0].guideID, "7")
        XCTAssertEqual(playlist.channels[0].logo?.absoluteString, "https://example.com/iptv/logo.png")
        XCTAssertEqual(playlist.channels[0].url.absoluteString, "https://example.com/iptv/live/a.m3u8")
    }

    func testGroupedTextMultipleRoutesAndMulticast() throws {
        let playlist = try Playlist.parse("""
            央视,#genre#
            CCTV-1,http://example.com/1?token=a,b#rtsp://example.com/1
            卫视,#genre#
            浙江卫视,udp://239.1.2.3:8000?rtp=1
            普通单播,udp://192.0.2.1:1234
            RTP,rtp://@239.1.2.4:1234
            无端口,udp://239.1.2.5
            """, sourceURL: base)
        XCTAssertEqual(playlist.channels.count, 6)
        XCTAssertEqual(playlist.channels[1].name, "CCTV-1·线路2")
        XCTAssertEqual(playlist.channels[0].url.absoluteString, "http://example.com/1?token=a,b")
        XCTAssertEqual(playlist.channels[2].group, "卫视")
        XCTAssertEqual(playlist.channels[2].playbackURL.absoluteString, "rtp://239.1.2.3:8000")
        XCTAssertEqual(playlist.channels[3].playbackURL.absoluteString, "udp://192.0.2.1:1234")
        XCTAssertEqual(playlist.channels[4].playbackURL.absoluteString, "rtp://239.1.2.4:1234")
        XCTAssertEqual(playlist.channels[5].playbackURL.absoluteString, "udp://239.1.2.5:1234")
    }

    func testHLSIsImportedAsOneStream() throws {
        let url = URL(string: "https://example.com/live/index.m3u8")!
        let playlist = try Playlist.parse("""
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXTINF:6,
            first.ts
            #EXTINF:6,
            second.ts
            """, sourceURL: url)
        XCTAssertEqual(playlist.channels.count, 1)
        XCTAssertEqual(playlist.channels.first?.url, url)
    }

    func testIgnoresInvalidAndUnsupportedURLs() throws {
        let playlist = try Playlist.parse("""
            #EXTM3U
            #EXTINF:-1,坏行
            这不是地址 也不是文件名
            #EXTINF:-1,错误线路
            javascript:alert(1)
            #EXTINF:-1,直播
            http://example.com/live
            file:///etc/passwd
            """, sourceURL: base)
        XCTAssertEqual(playlist.channels.map(\.name), ["直播"])
        XCTAssertThrowsError(try Playlist.parse("没有任何频道", sourceURL: base))
        XCTAssertNil(httpAddress("file:///tmp/test"))
        XCTAssertNil(httpAddress("http://"))
    }

    func testTextEncodingAndGzipSizeLimit() throws {
        let bom = Data([0xEF, 0xBB, 0xBF]) + Data("#EXTM3U".utf8)
        XCTAssertEqual(try IPTVDocument.text(bom), "#EXTM3U")
        let gbk = Data([0xD1, 0xEB, 0xCA, 0xD3])
        XCTAssertEqual(try IPTVDocument.text(gbk), "央视")
        let gzip = Data(base64Encoded: "H4sIAAAAAAACA0tMSgYAwkEkNQMAAAA=")!
        XCTAssertEqual(try IPTVDocument.unzip(gzip, limit: 3), Data("abc".utf8))
        XCTAssertThrowsError(try IPTVDocument.unzip(gzip, limit: 2))
        XCTAssertThrowsError(try IPTVDocument.unzip(gzip.dropLast(), limit: 100))
    }

    func testXMLTVTimezonesMissingEndAndMatchingPriority() throws {
        let xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <channel id="a"><display-name>CCTV-1</display-name></channel>
              <channel id="7"><display-name>央视综合</display-name></channel>
              <channel id="sports"><display-name>CCTV-5+ 体育赛事</display-name></channel>
              <programme channel="a" start="20261206100000 +0800"><title>节目一</title></programme>
              <programme channel="a" start="2026-12-06 11:00 +08:00" stop="20261206040000 Z"><title><![CDATA[节目二]]></title></programme>
              <programme channel="7" start="20261206020000 Z" stop="20261206040000 Z"><title>按 ID</title></programme>
              <programme channel="sports" start="20261206020000 Z" stop="20261206040000 Z"><title>体育</title></programme>
            </tv>
            """
        let guide = try ProgrammeGuide.parse(Data(xml.utf8))

        XCTAssertEqual(guide.channelCount, 3)
        XCTAssertEqual(guide.programmeCount, 4)
        let range = try XCTUnwrap(guide.dateRange)
        let dates = ISO8601DateFormatter()
        XCTAssertEqual(range.lowerBound, dates.date(from: "2026-12-06T02:00:00Z"))
        XCTAssertEqual(range.upperBound, dates.date(from: "2026-12-06T04:00:00Z"))
        let playlist = try Playlist.parse("""
            #EXTM3U
            #EXTINF:-1 tvg-id="007",CCTV-1 综合高清
            https://example.com/1
            #EXTINF:-1,央视5+ 高清
            https://example.com/2
            #EXTINF:-1,CCTV5
            https://example.com/3
            """, sourceURL: base)
        let programmes = guide.schedule(for: playlist.channels[0], preferName: true)
        let reference = ISO8601DateFormatter().date(from: "2026-12-06T03:30:00Z")!
        XCTAssertEqual(programmes.map(\.title), ["节目一", "节目二"])
        XCTAssertEqual(programmes[0].end, programmes[1].start)
        XCTAssertFalse(programmes[0].isOnAir(at: programmes[1].start))
        XCTAssertTrue(programmes[1].isOnAir(at: reference))
        XCTAssertEqual(guide.schedule(for: playlist.channels[0]).first?.title, "按 ID")
        XCTAssertEqual(guide.schedule(for: playlist.channels[1]).first?.title, "体育")
        XCTAssertTrue(guide.schedule(for: playlist.channels[2]).isEmpty)
    }

    func testGuideKeepsCCTV4KAndRegionalChannelsDistinct() throws {
        let xml = """
            <tv>
              <channel id="4"><display-name>CCTV-4</display-name></channel>
              <channel id="4k"><display-name>CCTV4K</display-name></channel>
              <programme channel="4" start="20261206020000 Z"><title>中文国际</title></programme>
              <programme channel="4k" start="20261206020000 Z"><title>超高清</title></programme>
            </tv>
            """
        let guide = try ProgrammeGuide.parse(Data(xml.utf8))
        let playlist = try Playlist.parse("""
            #EXTM3U
            #EXTINF:-1,央视4K超高清
            https://example.com/4k
            #EXTINF:-1,央视4中文国际
            https://example.com/4
            #EXTINF:-1,CCTV4欧洲
            https://example.com/europe
            """, sourceURL: base)
        XCTAssertEqual(guide.schedule(for: playlist.channels[0]).first?.title, "超高清")
        XCTAssertEqual(guide.schedule(for: playlist.channels[1]).first?.title, "中文国际")
        XCTAssertTrue(guide.schedule(for: playlist.channels[2]).isEmpty)
    }

    func testRejectsInvalidXMLTV() {
        XCTAssertThrowsError(try ProgrammeGuide.parse(Data("<html>error</html>".utf8)))
        XCTAssertThrowsError(try ProgrammeGuide.parse(Data("""
            <tv><programme channel="1" start="20260231000000 Z"><title>无效日期</title></programme></tv>
            """.utf8)))
    }

    func testImportLocalPlaylistAndCacheRoundTrip() async throws {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".txt")
        defer { try? FileManager.default.removeItem(at: file) }
        try Data("央视,#genre#\nCCTV1,http://example.com/live".utf8).write(to: file)
        let result = try await Playlist.load(from: file)
        let encoded = try JSONEncoder().encode(result)
        let restored = try JSONDecoder().decode(Playlist.self, from: encoded)
        XCTAssertEqual(restored.channels, result.channels)
        XCTAssertEqual(restored.channels.first?.name, "CCTV1")
    }
}
