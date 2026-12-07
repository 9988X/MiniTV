import Foundation
import XCTest
@testable import MiniTVCore

final class NativeStreamTests: XCTestCase {
    func testAVCMPEGTSWithAACAcrossNetworkBoundaries() throws {
        let tracks = try readFixture("avc-aac")
        XCTAssertEqual(tracks.video.count, 10)
        XCTAssertEqual(tracks.audio.count, 39)
        XCTAssertTrue(try XCTUnwrap(tracks.video.first).isKeyFrame)
        XCTAssertTrue(tracks.video.dropFirst().contains { $0.presentationTime != $0.decodeTime })
        XCTAssertTrue(tracks.video.allSatisfy { $0.codec == .h264 && $0.parameterSets.count == 2 })
        XCTAssertTrue(tracks.audio.allSatisfy { $0.codec == .aac && $0.sampleRate == 48000 && $0.sampleCount == 1024 })
        let timeDelta = tracks.audio[1].presentationTime - tracks.audio[0].presentationTime
        XCTAssertEqual(timeDelta, 1920)
    }

    func testLATMAACAcrossNetworkBoundaries() throws {
        let adts = try readFixture("avc-aac").audio.prefix(8)
        let latm = try readFixture("aac-latm").audio
        XCTAssertEqual(latm.count, 8)
        XCTAssertEqual(latm.map(\.data), adts.map(\.data))
        XCTAssertTrue(latm.allSatisfy { $0.codec == .aac && $0.sampleRate == 48000 && $0.channels == 1 })
        XCTAssertEqual(latm.map(\.configuration), adts.map(\.configuration))
        let first = try XCTUnwrap(latm.first)
        XCTAssertEqual(latm.map { $0.presentationTime - first.presentationTime }, (0..<8).map { Int64($0 * 1920) })
    }

    func testHEVCMain10MPEGTSWithMP2() throws {
        let tracks = try readFixture("hevc-mp2")
        XCTAssertEqual(tracks.video.count, 10)
        XCTAssertEqual(tracks.audio.count, 34)
        XCTAssertTrue(tracks.video.allSatisfy { $0.codec == .hevc && $0.parameterSets.count == 3 })
        XCTAssertTrue(tracks.audio.allSatisfy { $0.codec == .mp2 && $0.sampleRate == 48000 && $0.sampleCount == 1152 })
        XCTAssertTrue(try XCTUnwrap(tracks.audio.first).data.starts(with: [0xFF, 0xFD]))
    }

    func testMP2DecodesToReferencePCM() throws {
        let mp2 = try readFixture("hevc-mp2").audio
        let decoder = MP2Decoder()
        var decoded: [Float] = []
        for frame in mp2.prefix(9) { decoded = try XCTUnwrap(decoder.decode(frame)) }
        XCTAssertEqual(decoded.count, 1152)
        let url = try XCTUnwrap(Bundle.module.url(forResource: "hevc-mp2-reference", withExtension: "pcm"))
        let reference = [UInt8](try Data(contentsOf: url))
        XCTAssertEqual(reference.count, 512)
        for i in 0..<256 {
            let value = UInt16(reference[i * 2]) | UInt16(reference[i * 2 + 1]) << 8
            XCTAssertEqual(decoded[i], Float(Int16(bitPattern: value)) / 32768, accuracy: 0.0001)
        }
        let first = try XCTUnwrap(mp2.first)
        let truncated = AudioFrame(codec: first.codec, presentationTime: first.presentationTime,
            sampleRate: first.sampleRate, channels: first.channels, sampleCount: first.sampleCount,
            configuration: first.configuration, data: Data(first.data.prefix(8)))
        XCTAssertNil(decoder.decode(truncated))
        XCTAssertNotNil(decoder.decode(first))
    }

    func testPacketLossDropsCorruptPESAndResumesAtKeyFrame() throws {
        let file = try fixture("avc-aac")
        var data = Data()
        var dropped = false
        for offset in stride(from: 0, to: file.count, by: 188) {
            let packet = file.subdata(in: offset..<(offset + 188))
            let pid = Int(packet[1] & 0x1F) << 8 | Int(packet[2])
            if pid == 0x100 && packet[1] & 0x40 == 0 && !dropped { dropped = true; continue }
            data.append(packet)
        }
        XCTAssertTrue(dropped)
        let tracks = read(data)
        XCTAssertGreaterThanOrEqual(tracks.discontinuities, 1)
        XCTAssertLessThan(tracks.video.count, 10)
        XCTAssertTrue(try XCTUnwrap(tracks.video.first).isKeyFrame)
    }

    func testRTPWithCSRCHeaderExtensionAndPadding() throws {
        let header: [UInt8] = [0xB1, 0xA1, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 2]
        let extensionBytes: [UInt8] = [0xBE, 0xDE, 0, 1, 1, 2, 3, 4]
        let data = Data([0x47] + Array(repeating: 0, count: 187))
        let packet = Data(header + extensionBytes) + data + Data([0, 2])
        XCTAssertEqual(RTPPacket.payload(packet, type: 33), data)
        XCTAssertNil(RTPPacket.payload(packet, type: 32))
        XCTAssertNil(RTPPacket.payload(Data(packet.prefix(19))))
        XCTAssertNil(RTPPacket.payload(Data(packet.dropLast()) + Data([255])))
    }

    func testRTSPFragmentationAndDynamicPayloadSDP() throws {
        let body = """
            v=0
            a=control:*
            m=audio 0 RTP/AVP 97
            a=rtpmap:97 MPEG4-GENERIC/48000/2
            a=control:audio
            m=video 0 RTP/AVP 96 33
            a=rtpmap:96 MP2T/90000
            a=control:trackID=2
            """
        let head = "RTSP/1.0 200 OK\r\nCSeq: 1\r\nContent-Length: \(body.utf8.count)\r\n\r\n"
        let bytes = Data(head.utf8) + Data(body.utf8) + Data([0x24, 2, 0, 3, 1, 2, 3])
        let decoder = RTSPMessageReader()
        decoder.append(Data(bytes.prefix(8)))
        XCTAssertNil(try decoder.next())
        decoder.append(Data(bytes.dropFirst(8).dropLast(2)))
        guard case .response(let reply) = try decoder.next() else { return XCTFail("Missing RTSP reply") }
        let base = try XCTUnwrap(URL(string: "rtsp://example.com/playlist/"))
        let describe = try XCTUnwrap(URL(string: "rtsp://example.com/live"))
        let sdp = try RTSPDescription(text: String(decoding: reply.body, as: UTF8.self), base: base)
        XCTAssertEqual(sdp.track.payload, 96)
        XCTAssertEqual(sdp.setupURLs(describe: describe).first?.absoluteString, "rtsp://example.com/playlist/trackID=2")
        XCTAssertEqual(sdp.playURLs(describe: describe).first, describe)
        XCTAssertNil(try decoder.next())
        decoder.append(Data(bytes.suffix(2)))
        guard case .interleaved(let channel, let data) = try decoder.next() else { return XCTFail("Missing RTP frame") }
        XCTAssertEqual(channel, 2)
        XCTAssertEqual(data, Data([1, 2, 3]))
    }

    func testRTSPRejectsUnboundedOrUnsupportedResponses() throws {
        let reader = RTSPMessageReader()
        reader.append(Data("RTSP/1.0 200 OK\r\nContent-Length: 999999\r\n\r\n".utf8))
        XCTAssertThrowsError(try reader.next())
        let base = try XCTUnwrap(URL(string: "rtsp://example.com/live"))
        XCTAssertThrowsError(try RTSPDescription(text: "m=video 0 RTP/AVP 96\na=rtpmap:96 H264/90000", base: base))
    }

    private func fixture(_ name: String) throws -> Data {
        try Data(contentsOf: XCTUnwrap(Bundle.module.url(forResource: name, withExtension: "ts")))
    }

    private func readFixture(_ name: String) throws -> Tracks {
        read(try fixture(name))
    }

    private struct Tracks {
        var video: [VideoFrame] = []
        var audio: [AudioFrame] = []
        var discontinuities = 0
    }

    private func read(_ data: Data) -> Tracks {
        let demuxer = TransportStreamDemuxer()
        let video = VideoFrameReader()
        let audio = AudioFrameReader()
        var tracks = Tracks()
        func consume(_ events: [TSEvent]) {
            for event in events {
                switch event {
                case .tracks: break
                case .discontinuity(let codec):
                    tracks.discontinuities += 1
                    if codec.isVideo { video.reset() } else { audio.reset() }
                case .packet(let packet):
                    if packet.codec.isVideo {
                        if let frame = video.consume(packet) { tracks.video.append(frame) }
                    } else {
                        tracks.audio += audio.consume(packet)
                    }
                }
            }
        }
        var offset = 0
        while offset < data.count {
            let size = min(data.count - offset, 1 + (offset * 89 + 127) % 911)
            consume(demuxer.consume(data.subdata(in: offset..<(offset + size))))
            offset += size
        }
        consume(demuxer.finish())
        if let last = video.finish() { tracks.video.append(last) }
        return tracks
    }
}
