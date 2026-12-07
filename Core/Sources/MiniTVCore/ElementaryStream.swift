import Foundation

public struct VideoFrame: Sendable {
    public let codec: TSCodec
    public let presentationTime: Int64
    public let decodeTime: Int64?
    public let parameterSets: [Data]
    public let data: Data
    public let isKeyFrame: Bool
}

public final class VideoFrameReader {
    private var codec: TSCodec?
    private var parameterSets: [Int: Data] = [:]
    private var pending = Data()
    private var pts: Int64?
    private var dts: Int64?
    private var needsKeyFrame = true
    private var discardingRASL = false

    public init() {}

    public func reset(keepParameters: Bool = true) {
        pending.removeAll(keepingCapacity: true)
        pts = nil
        dts = nil
        needsKeyFrame = true
        discardingRASL = false
        if !keepParameters { parameterSets.removeAll() }
    }

    public func consume(_ packet: PESPacket) -> VideoFrame? {
        guard packet.codec.isVideo else { return nil }
        if codec != packet.codec {
            reset(keepParameters: false)
            codec = packet.codec
        }
        var result: VideoFrame?
        if let time = packet.presentationTime, pts != time {
            result = finish()
            pending.removeAll(keepingCapacity: true)
            pts = time
            dts = packet.decodeTime
        }
        // Preserve NAL units spanning PES boundaries, using the picture's presentation timestamp.
        guard pending.count + packet.data.count <= 12 * 1024 * 1024 else { reset(); return result }
        pending.append(packet.data)
        return result
    }

    public func finish() -> VideoFrame? {
        guard let codec, let pts, !pending.isEmpty else { return nil }
        let nals = annexBNALUnits(pending)
        let required = codec == .h264 ? [7, 8] : [32, 33, 34]
        var accessUnit = Data()
        var hasPicture = false
        var keyFrame = false
        var hevcPictureType: Int?
        for nal in nals {
            guard let first = nal.first, codec == .h264 || nal.count >= 2 else { continue }
            let type = codec == .h264 ? Int(first & 0x1F) : Int((first >> 1) & 0x3F)
            if required.contains(type) {
                if parameterSets[type] != nal { needsKeyFrame = true; parameterSets[type] = nal }
                continue
            }
            if codec == .h264 ? (1...5).contains(type) : type < 32 {
                hasPicture = true
                if codec == .hevc && hevcPictureType == nil { hevcPictureType = type }
                if codec == .h264 ? type == 5 : (16...23).contains(type) { keyFrame = true }
            }
            if codec == .h264 ? type == 9 || type == 12 : type == 35 || type == 38 { continue }
            let length = UInt32(nal.count)
            accessUnit.append(contentsOf: [UInt8(truncatingIfNeeded: length >> 24), UInt8(truncatingIfNeeded: length >> 16),
                                           UInt8(truncatingIfNeeded: length >> 8), UInt8(truncatingIfNeeded: length)])
            accessUnit.append(nal)
        }
        let sets = required.compactMap { parameterSets[$0] }
        guard hasPicture, sets.count == required.count, !needsKeyFrame || keyFrame else { return nil }
        if let type = hevcPictureType {
            // CRA pictures can be followed in decode order by leading pictures that need the old GOP.
            if discardingRASL && (8...9).contains(type) { return nil }
            if needsKeyFrame && type == 21 { discardingRASL = true }
            else if !(6...9).contains(type) { discardingRASL = false }
        }
        needsKeyFrame = false
        return VideoFrame(codec: codec, presentationTime: pts, decodeTime: dts,
                          parameterSets: sets, data: accessUnit, isKeyFrame: keyFrame)
    }
}

// One pass over the Annex B stream; the start code itself is excluded from the sample.
func annexBNALUnits(_ data: Data) -> [Data] {
    let bytes = [UInt8](data)
    var result: [Data] = []
    var zeroes = 0
    var start: Int?
    for (index, byte) in bytes.enumerated() {
        if byte == 0 { zeroes += 1; continue }
        if byte == 1 && zeroes >= 2 {
            let end = index - zeroes
            if let start, start < end { result.append(Data(bytes[start..<end])) }
            start = index + 1
        }
        zeroes = 0
    }
    if let start, start < bytes.count - zeroes { result.append(Data(bytes[start..<(bytes.count - zeroes)])) }
    return result
}

public struct AudioFrame: Sendable {
    public enum Codec: Equatable, Sendable { case aac, mp1, mp2, mp3 }
    public let codec: Codec
    public let presentationTime: Int64
    public let sampleRate: Int
    public let channels: Int
    public let sampleCount: Int
    public let configuration: Data
    public let data: Data
}

private struct AudioHeader {
    let codec: AudioFrame.Codec
    let size: Int
    let headerSize: Int
    let sampleRate: Int
    let channels: Int
    let samples: Int
    let configuration: Data

    static func adts(_ data: ArraySlice<UInt8>) -> AudioHeader? {
        let i = data.startIndex
        guard data.count >= 7, data[i] == 0xFF, data[i + 1] & 0xF6 == 0xF0 else { return nil }
        let index = Int((data[i + 2] >> 2) & 0x0F)
        let channels = Int(data[i + 2] & 1) * 4 + Int(data[i + 3] >> 6)
        guard index < aacSampleRates.count, channels > 0, data[i + 6] & 3 == 0 else { return nil }
        let size = (Int(data[i + 3] & 3) << 11) | (Int(data[i + 4]) << 3) | Int(data[i + 5] >> 5)
        let header = data[i + 1] & 1 == 0 ? 9 : 7
        guard size > header else { return nil }
        let profile = (data[i + 2] >> 6) + 1
        let config = Data([profile << 3 | UInt8(index >> 1), UInt8(index & 1) << 7 | UInt8(channels) << 3])
        return AudioHeader(codec: .aac, size: size, headerSize: header, sampleRate: aacSampleRates[index],
                           channels: channels == 7 ? 8 : channels, samples: 1024, configuration: config)
    }

    private static let layer1 = [0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448, 0]
    private static let layer2 = [0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 0]
    private static let layer3 = [0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0]
    private static let lowLayer1 = [0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256, 0]
    private static let lowLayers = [0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0]

    static func mpeg(_ data: ArraySlice<UInt8>) -> AudioHeader? {
        let i = data.startIndex
        guard data.count >= 4, data[i] == 0xFF, data[i + 1] & 0xE0 == 0xE0 else { return nil }
        let version = (data[i + 1] >> 3) & 3
        let layer = (data[i + 1] >> 1) & 3
        let bitrateIndex = Int(data[i + 2] >> 4)
        let rateIndex = Int((data[i + 2] >> 2) & 3)
        guard version != 1, layer != 0, rateIndex < 3, (1...14).contains(bitrateIndex) else { return nil }
        let rate = [44100, 48000, 32000][rateIndex] / (version == 3 ? 1 : version == 2 ? 2 : 4)
        let table = version == 3 ? (layer == 3 ? layer1 : layer == 2 ? layer2 : layer3) : (layer == 3 ? lowLayer1 : lowLayers)
        let bitrate = table[bitrateIndex] * 1000
        let padding = Int((data[i + 2] >> 1) & 1)
        let samples = layer == 3 ? 384 : layer == 1 && version != 3 ? 576 : 1152
        let size = layer == 3 ? (12 * bitrate / rate + padding) * 4 : (samples / 8) * bitrate / rate + padding
        guard size >= 4 && size <= 8192 else { return nil }
        let codec: AudioFrame.Codec = layer == 3 ? .mp1 : layer == 2 ? .mp2 : .mp3
        return AudioHeader(codec: codec, size: size, headerSize: 0, sampleRate: rate,
                           channels: data[i + 3] >> 6 == 3 ? 1 : 2, samples: samples, configuration: Data())
    }
}

public final class AudioFrameReader {
    private var latm = LATMAACReader()
    private var bytes = [UInt8]()
    private var streamOffset = 0
    private var timestamps: [(offset: Int, time: Int64)] = []
    private var anchor: Int64?
    private var samplesSinceAnchor: Int64 = 0
    private var rate = 0
    private var codec: TSCodec?

    public init() {}

    public func reset() {
        bytes.removeAll(keepingCapacity: true)
        timestamps.removeAll(keepingCapacity: true)
        streamOffset = 0
        anchor = nil
        samplesSinceAnchor = 0
        rate = 0
        latm = LATMAACReader()
    }

    public func consume(_ packet: PESPacket) -> [AudioFrame] {
        guard !packet.codec.isVideo else { return [] }
        if codec != packet.codec { reset(); codec = packet.codec }
        if let pts = packet.presentationTime { timestamps.append((streamOffset + bytes.count, pts)) }
        bytes.append(contentsOf: packet.data)
        var frames: [AudioFrame] = []
        var index = 0
        let isLATM = packet.codec == .aacLATM
        let isADTS = packet.codec == .aac
        let minimumHeader = isLATM ? 3 : (isADTS ? 7 : 4)
        while bytes.count - index >= minimumHeader {
            let header: AudioHeader
            let data: Data
            if isLATM {
                guard bytes[index] == 0x56, bytes[index + 1] & 0xE0 == 0xE0 else { index += 1; continue }
                let size = 3 + (Int(bytes[index + 1] & 0x1F) << 8) + Int(bytes[index + 2])
                guard bytes.count - index >= size else { break }
                guard let frame = latm.consume(bytes[(index + 3)..<(index + size)]) else { index += size; continue }
                header = AudioHeader(codec: .aac, size: size, headerSize: 3, sampleRate: frame.format.rate,
                                     channels: frame.format.channels, samples: frame.format.samples,
                                     configuration: frame.format.configuration)
                data = frame.data
            } else {
                let slice = bytes[index...]
                guard let parsed = isADTS ? AudioHeader.adts(slice) : AudioHeader.mpeg(slice) else { index += 1; continue }
                guard bytes.count - index >= parsed.size else { break }
                header = parsed
                data = Data(bytes[(index + header.headerSize)..<(index + header.size)])
            }
            while let marker = timestamps.first, marker.offset <= streamOffset + index {
                anchor = marker.time
                samplesSinceAnchor = 0
                timestamps.removeFirst()
            }
            if rate > 0, rate != header.sampleRate {
                anchor = anchor.map { $0 + samplesSinceAnchor * 90000 / Int64(rate) }
                samplesSinceAnchor = 0
            }
            rate = header.sampleRate
            if let anchor {
                let time = anchor + samplesSinceAnchor * 90000 / Int64(rate)
                let frame = AudioFrame(codec: header.codec, presentationTime: time, sampleRate: rate,
                                       channels: header.channels, sampleCount: header.samples, configuration: header.configuration,
                                       data: data)
                frames.append(frame)
                samplesSinceAnchor += Int64(header.samples)
            }
            index += header.size
        }
        if index > 0 {
            bytes.removeFirst(index)
            streamOffset += index
        }
        // A damaged stream cannot leave an unbounded number of timestamp anchors queued.
        if timestamps.count > 64 { timestamps = Array(timestamps.suffix(1)) }
        return frames
    }
}
