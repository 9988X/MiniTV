import Foundation

let aacSampleRates = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350]

struct LATMAACReader {
    struct Format {
        let rate: Int
        let channels: Int
        let samples: Int
        let configuration: Data
    }

    private var format: Format?

    mutating func consume(_ packet: ArraySlice<UInt8>) -> (format: Format, data: Data)? {
        var bits = Bits(bytes: packet)
        guard let sameConfig = bits.read(1) else { return nil }
        if sameConfig == 0 { format = Self.readMuxConfig(&bits) }
        guard let format else { return nil }
        var length = 0
        while let byte = bits.read(8) {
            length += byte
            if byte < 255 {
                guard length > 0, let payload = bits.takeBytes(length) else { return nil }
                return (format, payload)
            }
        }
        return nil
    }

    private static func readMuxConfig(_ bits: inout Bits) -> Format? {
        guard let version = bits.read(1) else { return nil }
        if version == 1 {
            guard bits.read(1) == 0, bits.readLATMValue() != nil else { return nil }
        }
        // IPTV uses a single AAC program, layer, and subframe per LOAS packet.
        guard bits.read(1) == 1, bits.read(6) == 0, bits.read(4) == 0, bits.read(3) == 0 else { return nil }
        let ascLength = version == 1 ? bits.readLATMValue() : nil
        if version == 1 && ascLength == nil { return nil }
        guard let format = readAudioConfig(&bits, length: ascLength),
              bits.read(3) == 0, bits.read(8) != nil,
              let otherData = bits.read(1) else { return nil }
        if otherData == 1 {
            if version == 1 {
                guard bits.readLATMValue() != nil else { return nil }
            } else {
                var more: Int
                repeat {
                    guard let flag = bits.read(1), bits.read(8) != nil else { return nil }
                    more = flag
                } while more == 1
            }
        }
        guard let crc = bits.read(1), crc == 0 || bits.read(8) != nil else { return nil }
        return format
    }

    private static func readAudioConfig(_ bits: inout Bits, length: Int?) -> Format? {
        var configurationBits = bits
        guard let objectType = bits.read(5), let coreRate = readRate(&bits),
              let channelCode = bits.read(4), (1...7).contains(channelCode) else { return nil }
        var rate = coreRate
        var baseType = objectType
        var channels = channelCode == 7 ? 8 : channelCode
        if objectType == 5 || objectType == 29 {
            guard let outputRate = readRate(&bits), let type = bits.read(5) else { return nil }
            rate = outputRate
            baseType = type
            if objectType == 29 && channels == 1 { channels = 2 }
        }
        guard (1...4).contains(baseType), let shortFrame = bits.read(1), let coreCoder = bits.read(1) else { return nil }
        if coreCoder == 1, bits.read(14) == nil { return nil }
        guard let extensionFlag = bits.read(1), extensionFlag == 0 || bits.read(1) == 0 else { return nil }
        let parsedLength = bits.offset - configurationBits.offset
        let size = length ?? parsedLength
        guard size >= parsedLength, configurationBits.canRead(size) else { return nil }
        bits.offset = configurationBits.offset + size
        // Retain the AudioSpecificConfig extension bits when their length is signalled.
        guard size <= 256, var configuration = configurationBits.takeBytes(size / 8) else { return nil }
        if size % 8 > 0, let tail = configurationBits.read(size % 8) {
            configuration.append(UInt8(tail << (8 - size % 8)))
        }
        let samples = (shortFrame == 0 ? 1024 : 960) * rate / coreRate
        guard samples > 0 else { return nil }
        return Format(rate: rate, channels: channels, samples: samples, configuration: configuration)
    }

    private static func readRate(_ bits: inout Bits) -> Int? {
        guard let code = bits.read(4) else { return nil }
        if code < aacSampleRates.count { return aacSampleRates[code] }
        guard code == 15, let rate = bits.read(24), (7350...96000).contains(rate) else { return nil }
        return rate
    }

    private struct Bits {
        let bytes: ArraySlice<UInt8>
        var offset = 0

        func canRead(_ count: Int) -> Bool { count <= bytes.count * 8 - offset }

        mutating func read(_ count: Int) -> Int? {
            guard canRead(count) else { return nil }
            var value = 0
            for _ in 0..<count {
                let byte = bytes[bytes.startIndex + offset / 8]
                value = (value << 1) | Int((byte >> (7 - offset % 8)) & 1)
                offset += 1
            }
            return value
        }

        mutating func readLATMValue() -> Int? {
            guard let length = read(2) else { return nil }
            return read((length + 1) * 8)
        }

        mutating func takeBytes(_ count: Int) -> Data? {
            guard canRead(count * 8) else { return nil }
            let start = bytes.startIndex + offset / 8
            let shift = offset % 8
            offset += count * 8
            let range = start..<(start + count)
            if shift == 0 { return Data(bytes[range]) }
            return Data(range.map { (bytes[$0] << shift) | (bytes[$0 + 1] >> (8 - shift)) })
        }
    }
}
