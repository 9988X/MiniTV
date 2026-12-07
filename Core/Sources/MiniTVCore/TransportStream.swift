import Foundation

public enum TSCodec: UInt8, Equatable, Sendable {
    case h264 = 0x1B, hevc = 0x24, aac = 0x0F, aacLATM = 0x11, mpegAudio = 0x03, mpeg2Audio = 0x04

    var isVideo: Bool { self == .h264 || self == .hevc }
}

public struct PESPacket: Sendable {
    public let codec: TSCodec
    public let presentationTime: Int64?
    public let decodeTime: Int64?
    public let data: Data
}

public enum TSEvent: Sendable {
    case packet(PESPacket)
    case discontinuity(TSCodec)
    case tracks(hasVideo: Bool, hasAudio: Bool)
}

public enum RTPPacket {
    public static func payload(_ packet: Data, type: UInt8? = nil) -> Data? {
        let start = packet.startIndex
        guard packet.count >= 12, packet[start] >> 6 == 2 else { return nil }
        if let type, packet[start + 1] & 0x7F != type { return nil }
        var offset = 12 + Int(packet[start] & 0x0F) * 4
        let padded = packet[start] & 0x20 != 0
        let extended = packet[start] & 0x10 != 0
        if extended {
            guard packet.count >= offset + 4 else { return nil }
            let size = (Int(packet[start + offset + 2]) << 8) | Int(packet[start + offset + 3])
            offset += 4 + size * 4
        }
        let padding = padded ? Int(packet[packet.endIndex - 1]) : 0
        guard (!padded || padding > 0), offset < packet.count - padding else { return nil }
        return packet.subdata(in: (start + offset)..<(packet.endIndex - padding))
    }
}

private struct PSIReader {
    private var pending = [UInt8]()

    mutating func consume(_ payload: ArraySlice<UInt8>, start: Bool) -> [[UInt8]] {
        var sections: [[UInt8]] = []
        if start {
            guard let pointer = payload.first, Int(pointer) + 1 <= payload.count else {
                pending.removeAll()
                return []
            }
            let before = payload.dropFirst().prefix(Int(pointer))
            if !pending.isEmpty {
                pending.append(contentsOf: before)
                sections += takeSections()
            }
            pending.removeAll(keepingCapacity: true)
            pending.append(contentsOf: payload.dropFirst(1 + Int(pointer)))
        } else if !pending.isEmpty {
            pending.append(contentsOf: payload)
        }
        return sections + takeSections()
    }

    private mutating func takeSections() -> [[UInt8]] {
        var result: [[UInt8]] = []
        while pending.count >= 3 {
            if pending[0] == 0xFF { pending.removeAll(); break }
            let size = 3 + (Int(pending[1] & 0x0F) << 8) + Int(pending[2])
            guard (7...1024).contains(size) else { pending.removeAll(); break }
            guard pending.count >= size else { break }
            let section = Array(pending.prefix(size))
            if Self.crc(section) == 0 { result.append(section) }
            pending.removeFirst(size)
        }
        return result
    }

    private static func crc(_ bytes: [UInt8]) -> UInt32 {
        var value: UInt32 = 0xFFFFFFFF
        for byte in bytes {
            value ^= UInt32(byte) << 24
            for _ in 0..<8 { value = (value << 1) ^ (value & 0x80000000 == 0 ? 0 : 0x04C11DB7) }
        }
        return value
    }
}

private final class PESReader {
    private var pending = Data()
    private var expected: Int?
    private var collecting = false
    private let limit: Int

    init(video: Bool) { limit = video ? 12 * 1024 * 1024 : 512 * 1024 }

    func reset() {
        pending.removeAll(keepingCapacity: true)
        expected = nil
        collecting = false
    }

    func consume(_ payload: ArraySlice<UInt8>, start: Bool) -> [Data] {
        var result: [Data] = []
        if start {
            if collecting, let packet = finish() { result.append(packet) }
            reset()
            collecting = true
        }
        guard collecting else { return result }
        guard pending.count + payload.count <= limit else { reset(); return result }
        pending.append(contentsOf: payload)
        if expected == nil, pending.count >= 6 {
            guard pending.prefix(3).elementsEqual([0, 0, 1]) else { reset(); return result }
            let length = (Int(pending[4]) << 8) | Int(pending[5])
            expected = length == 0 ? 0 : 6 + length
        }
        if let expected, expected > 0, pending.count >= expected {
            result.append(Data(pending.prefix(expected)))
            reset()
        }
        return result
    }

    func finish() -> Data? {
        guard let expected, expected == 0 || pending.count >= expected else { return nil }
        return pending.count >= 9 ? pending : nil
    }
}

public final class TransportStreamDemuxer {
    private var bytes = [UInt8]()
    private var synchronized = false
    private var continuity: [Int: UInt8] = [:]
    private var pat = PSIReader()
    private var pmt = PSIReader()
    private var programMapPID: Int?
    private var streams: [Int: TSCodec] = [:]
    private var readers: [Int: PESReader] = [:]
    private var timestampReference: Int64?

    public init() {}

    public static func syncOffset(in bytes: [UInt8]) -> Int? {
        guard bytes.count > 188 else { return nil }
        return (0..<(bytes.count - 188)).first { bytes[$0] == 0x47 && bytes[$0 + 188] == 0x47 }
    }

    public func consume(_ data: Data) -> [TSEvent] {
        bytes.append(contentsOf: data)
        var events: [TSEvent] = []
        var position = 0
        while position + 188 <= bytes.count {
            if !synchronized {
                while position + 188 < bytes.count && !(bytes[position] == 0x47 && bytes[position + 188] == 0x47) {
                    position += 1
                }
                guard position + 188 < bytes.count else { break }
                synchronized = true
            }
            guard bytes[position] == 0x47 else {
                synchronized = false
                for (pid, codec) in streams {
                    readers[pid]?.reset()
                    events.append(.discontinuity(codec))
                }
                pat = PSIReader()
                pmt = PSIReader()
                continuity.removeAll()
                position += 1
                continue
            }
            consumePacket(bytes[position..<(position + 188)], into: &events)
            position += 188
        }
        if position > 0 { bytes.removeFirst(position) }
        return events
    }

    public func finish() -> [TSEvent] {
        var events: [TSEvent] = []
        for (pid, reader) in readers {
            if let codec = streams[pid], let bytes = reader.finish(), let packet = decodePES(bytes, codec: codec) {
                events.append(.packet(packet))
            }
            reader.reset()
        }
        return events
    }

    private func consumePacket(_ packet: ArraySlice<UInt8>, into events: inout [TSEvent]) {
        let start = packet.startIndex
        let pid = (Int(packet[start + 1] & 0x1F) << 8) | Int(packet[start + 2])
        guard pid == 0 || pid == programMapPID || streams[pid] != nil else { return }
        let control = packet[start + 3]
        let hasPayload = control & 0x10 != 0
        let hasAdaptation = control & 0x20 != 0
        let begins = packet[start + 1] & 0x40 != 0
        var offset = start + 4
        var discontinuity = false
        if hasAdaptation {
            let length = Int(packet[offset])
            guard offset + 1 + length <= packet.endIndex else { lose(pid, into: &events); return }
            if length > 0 { discontinuity = packet[offset + 1] & 0x80 != 0 }
            offset += 1 + length
        }
        if packet[start + 1] & 0x80 != 0 || control & 0xC0 != 0 {
            lose(pid, into: &events)
            return
        }
        if discontinuity { lose(pid, into: &events) }
        guard hasPayload, offset < packet.endIndex else { return }
        let counter = control & 0x0F
        if let previous = continuity[pid] {
            if counter == previous { return }
            if counter != (previous + 1) & 0x0F { lose(pid, into: &events) }
        }
        continuity[pid] = counter
        let payload = packet[offset...]
        if pid == 0 {
            for section in pat.consume(payload, start: begins) { parsePAT(section, into: &events) }
        } else if pid == programMapPID {
            for section in pmt.consume(payload, start: begins) { parsePMT(section, into: &events) }
        } else if let codec = streams[pid], let reader = readers[pid] {
            for bytes in reader.consume(payload, start: begins) {
                if let packet = decodePES(bytes, codec: codec) { events.append(.packet(packet)) }
            }
        }
    }

    private func lose(_ pid: Int, into events: inout [TSEvent]) {
        continuity.removeValue(forKey: pid)
        if pid == 0 { pat = PSIReader() }
        if pid == programMapPID { pmt = PSIReader() }
        if let codec = streams[pid] {
            readers[pid]?.reset()
            events.append(.discontinuity(codec))
        }
    }

    private func parsePAT(_ section: [UInt8], into events: inout [TSEvent]) {
        guard section.count >= 12, section[0] == 0, section[5] & 1 != 0 else { return }
        for index in stride(from: 8, to: section.count - 7, by: 4) {
            let program = (Int(section[index]) << 8) | Int(section[index + 1])
            guard program != 0 else { continue }
            let pid = (Int(section[index + 2] & 0x1F) << 8) | Int(section[index + 3])
            if pid != programMapPID {
                if let old = programMapPID { continuity.removeValue(forKey: old) }
                programMapPID = pid
                pmt = PSIReader()
                updateStreams([:], into: &events)
            }
            return
        }
    }

    private func parsePMT(_ section: [UInt8], into events: inout [TSEvent]) {
        guard section.count >= 16, section[0] == 2, section[5] & 1 != 0 else { return }
        let informationLength = (Int(section[10] & 0x0F) << 8) | Int(section[11])
        var index = 12 + informationLength
        let end = section.count - 4
        var selected: [Int: TSCodec] = [:]
        var hasVideo = false
        var hasAudio = false
        while index + 5 <= end {
            let pid = (Int(section[index + 1] & 0x1F) << 8) | Int(section[index + 2])
            let length = (Int(section[index + 3] & 0x0F) << 8) | Int(section[index + 4])
            guard index + 5 + length <= end else { return }
            if let codec = TSCodec(rawValue: section[index]) {
                if codec.isVideo && !hasVideo {
                    selected[pid] = codec
                    hasVideo = true
                } else if !codec.isVideo && !hasAudio {
                    selected[pid] = codec
                    hasAudio = true
                }
            }
            index += 5 + length
        }
        updateStreams(selected, into: &events)
    }

    private func updateStreams(_ selected: [Int: TSCodec], into events: inout [TSEvent]) {
        guard streams != selected else { return }
        for (pid, codec) in streams where selected[pid] != codec {
            events.append(.discontinuity(codec))
            readers.removeValue(forKey: pid)
            continuity.removeValue(forKey: pid)
        }
        for (pid, codec) in selected where streams[pid] != codec {
            readers[pid] = PESReader(video: codec.isVideo)
        }
        streams = selected
        if !streams.isEmpty {
            events.append(.tracks(hasVideo: streams.values.contains(where: \.isVideo),
                                  hasAudio: streams.values.contains { !$0.isVideo }))
        }
    }

    private func decodePES(_ data: Data, codec: TSCodec) -> PESPacket? {
        guard data.count >= 9, data[6] & 0xC0 == 0x80 else { return nil }
        let payloadOffset = 9 + Int(data[8])
        guard payloadOffset < data.count else { return nil }
        let flags = data[7] >> 6
        let rawPTS = flags >= 2 && data[8] >= 5 ? timestamp(data, at: 9) : nil
        let rawDTS = flags == 3 && data[8] >= 10 ? timestamp(data, at: 14) : nil
        let pts = rawPTS.map { unwrap($0, near: timestampReference) }
        if let pts { timestampReference = pts }
        let dts = rawDTS.map { unwrap($0, near: pts ?? timestampReference) }
        return PESPacket(codec: codec, presentationTime: pts, decodeTime: dts, data: Data(data.dropFirst(payloadOffset)))
    }

    private func timestamp(_ data: Data, at start: Int) -> Int64? {
        guard start + 5 <= data.count, data[start] & 1 == 1, data[start + 2] & 1 == 1, data[start + 4] & 1 == 1 else { return nil }
        return (Int64(data[start] & 0x0E) << 29) | (Int64(data[start + 1]) << 22)
             | (Int64(data[start + 2] & 0xFE) << 14) | (Int64(data[start + 3]) << 7) | Int64(data[start + 4] >> 1)
    }

    private func unwrap(_ raw: Int64, near reference: Int64?) -> Int64 {
        guard let reference else { return raw }
        let modulo: Int64 = 1 << 33
        let delta = (raw - (reference & (modulo - 1)) + modulo / 2) & (modulo - 1)
        return reference + delta - modulo / 2
    }
}
