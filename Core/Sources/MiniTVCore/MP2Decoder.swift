import Foundation

// The ISO/IEC Layer II table values below were cross-checked against PL_MPEG.
// Synthesis window coefficients from PL_MPEG by Dominic Szablewski (MIT). See ios/MiniTV/MP2-LICENSE.txt.
public final class MP2Decoder {
    private var filters = [SubbandSynthesis(), SubbandSynthesis()]
    private var sampleRate = 0
    private var channels = 0

    public init() {}

    public func reset() {
        filters = [SubbandSynthesis(), SubbandSynthesis()]
        sampleRate = 0
        channels = 0
    }

    public func decode(_ frame: AudioFrame) -> [Float]? {
        guard frame.codec == .mp2, frame.data.count >= 4, (1...2).contains(frame.channels) else { return nil }
        var bits = FrameBits(frame.data)
        guard let granules = try? Self.readSubbands(&bits, channelCount: frame.channels, sampleRate: frame.sampleRate) else { return nil }
        if sampleRate != frame.sampleRate || channels != frame.channels {
            reset()
            sampleRate = frame.sampleRate
            channels = frame.channels
        }
        var pcm = [Float](repeating: 0, count: 1152 * channels)
        for (index, subbands) in granules.enumerated() {
            for sample in 0..<3 {
                let output = (index * 3 + sample) * 32 * channels
                for channel in 0..<channels {
                    filters[channel].render(subbands, channel: channel, sample: sample, channels: channels,
                                            output: &pcm, offset: output + channel)
                }
            }
        }
        return pcm
    }

    private static func readSubbands(_ bits: inout FrameBits, channelCount: Int, sampleRate: Int) throws -> [[SIMD3<Float>]] {
        let header = try bits.read(32)
        let version = (header >> 19) & 3
        let layer = (header >> 17) & 3
        let bitrateIndex = (header >> 12) & 15
        guard header >> 21 == 0x7FF, layer == 2, version == 2 || version == 3, (1...14).contains(bitrateIndex) else {
            throw FrameBits.Invalid.data
        }
        if (header >> 16) & 1 == 0 { _ = try bits.read(16) }
        let rate = [0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384][bitrateIndex]
        let perChannel = rate / channelCount
        let table: [Int]
        if version == 2 {
            table = lowSamplingRateAllocation
        } else if (sampleRate == 48000 && perChannel >= 56) || (56...80).contains(perChannel) {
            table = Array(highAllocation.prefix(27))
        } else if sampleRate != 48000 && perChannel >= 96 {
            table = highAllocation
        } else {
            table = Array(lowAllocation.prefix(sampleRate == 32000 ? 12 : 8))
        }
        let isJointStereo = ((header >> 6) & 3) == 1
        let bound = isJointStereo ? min(table.count, (((header >> 4) & 3) + 1) * 4) : table.count
        var allocations = [Int](repeating: 0, count: 32 * channelCount)
        for (band, entry) in table.enumerated() {
            let row = allocationRows[entry & 15]
            for channel in 0..<(band < bound ? channelCount : 1) {
                allocations[band * channelCount + channel] = row[try bits.read(entry >> 4)]
            }
            if band >= bound && channelCount == 2 { allocations[band * 2 + 1] = allocations[band * 2] }
        }
        var selectors = [Int](repeating: 0, count: allocations.count)
        for index in allocations.indices where allocations[index] != 0 { selectors[index] = try bits.read(2) }
        var scales = [SIMD3<Float>](repeating: .zero, count: allocations.count)
        for index in allocations.indices where allocations[index] != 0 {
            let first = scaleFactors[try bits.read(6)]
            switch selectors[index] {
            case 0: scales[index] = SIMD3(first, scaleFactors[try bits.read(6)], scaleFactors[try bits.read(6)])
            case 1: scales[index] = SIMD3(first, first, scaleFactors[try bits.read(6)])
            case 2: scales[index] = SIMD3(repeating: first)
            default:
                let last = scaleFactors[try bits.read(6)]
                scales[index] = SIMD3(first, last, last)
            }
        }
        var granules: [[SIMD3<Float>]] = []
        for group in 0..<3 {
            for _ in 0..<4 {
                var values = [SIMD3<Float>](repeating: .zero, count: allocations.count)
                for band in table.indices {
                    let offset = band * channelCount
                    for channel in 0..<(band < bound ? channelCount : 1) {
                        let slot = offset + channel
                        let code = allocations[slot]
                        guard code != 0 else { continue }
                        let samples = try readQuantized(&bits, code: code)
                        values[slot] = samples * scales[slot][group]
                        if band >= bound && channelCount == 2 { values[slot + 1] = samples * scales[slot + 1][group] }
                    }
                }
                granules.append(values)
            }
        }
        return granules
    }

    private static func readQuantized(_ bits: inout FrameBits, code: Int) throws -> SIMD3<Float> {
        let quantizer = quantizers[code - 1]
        let levels = quantizer.levels
        let values: SIMD3<Float>
        if quantizer.grouped {
            let value = try bits.read(quantizer.bits)
            guard value < levels * levels * levels else { throw FrameBits.Invalid.data }
            values = SIMD3(Float(value % levels), Float(value / levels % levels), Float(value / (levels * levels)))
        } else {
            values = SIMD3(Float(try bits.read(quantizer.bits)), Float(try bits.read(quantizer.bits)), Float(try bits.read(quantizer.bits)))
        }
        return (2 * values + 1) / Float(levels) - 1
    }

    private static let scaleFactors = (0..<64).map { $0 == 63 ? 0 : 2 * powf(2, -Float($0) / 3) }
    private static let quantizers: [(levels: Int, bits: Int, grouped: Bool)] = [
        (3, 5, true), (5, 7, true), (7, 3, false), (9, 10, true), (15, 4, false),
        (31, 5, false), (63, 6, false), (127, 7, false), (255, 8, false), (511, 9, false),
        (1023, 10, false), (2047, 11, false), (4095, 12, false), (8191, 13, false),
        (16383, 14, false), (32767, 15, false), (65535, 16, false)
    ]
    // Each band's upper nibble gives the number of allocation bits; the lower selects a row.
    private static let lowAllocation = [0x44, 0x44] + Array(repeating: 0x34, count: 10)
    private static let highAllocation = Array(repeating: 0x43, count: 3) + Array(repeating: 0x42, count: 8)
        + Array(repeating: 0x31, count: 12) + Array(repeating: 0x20, count: 7)
    private static let lowSamplingRateAllocation = Array(repeating: 0x45, count: 4)
        + Array(repeating: 0x34, count: 7) + Array(repeating: 0x24, count: 19)
    private static let allocationRows = [
        [0, 1, 2, 17],
        [0, 1, 2, 3, 4, 5, 6, 17],
        [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 17],
        [0, 1, 3, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17],
        [0, 1, 2, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 17],
        [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15]
    ]
}

private struct FrameBits {
    enum Invalid: Error { case data }
    private let bytes: [UInt8]
    private var position = 0

    init(_ data: Data) { bytes = Array(data) }

    mutating func read(_ count: Int) throws -> Int {
        guard position + count <= bytes.count * 8 else { throw Invalid.data }
        var result = 0
        var remaining = count
        while remaining > 0 {
            let available = 8 - (position & 7)
            let length = min(remaining, available)
            let chunk = Int(bytes[position / 8]) >> (available - length)
            result = (result << length) | (chunk & ((1 << length) - 1))
            position += length
            remaining -= length
        }
        return result
    }
}

private struct SubbandSynthesis {
    private var history = [Float](repeating: 0, count: 1024)
    private var position = 0

    mutating func render(_ granule: [SIMD3<Float>], channel: Int, sample: Int, channels: Int,
                         output: inout [Float], offset: Int) {
        var bands = SIMD32<Float>()
        for band in 0..<32 { bands[band] = granule[band * channels + channel][sample] }
        position = (position - 64) & 1023
        for (i, coefficients) in Self.matrix.enumerated() { history[position + i] = (bands * coefficients).sum() }
        for sample in 0..<32 {
            var total: Float = 0
            for block in 0..<8 {
                let start = (position + 128 * block + sample) & 1023
                let end = (start + 96) & 1023
                total += history[start] * Self.window[64 * block + sample]
                total += history[end] * Self.window[64 * block + 32 + sample]
            }
            output[offset + sample * channels] = min(1, max(-1, total))
        }
    }

    private static let matrix: [SIMD32<Float>] = (0..<64).map { index in
        var row = SIMD32<Float>()
        let phase = Float(16 + index) * Float.pi / 64
        for band in 0..<32 { row[band] = cosf(phase * Float(2 * band + 1)) }
        return row
    }

    private static let window: [Float] = ([
        0.0, -0.5, -0.5, -0.5, -0.5, -0.5, -0.5, -1.0,
        -1.0, -1.0, -1.0, -1.5, -1.5, -2.0, -2.0, -2.5,
        -2.5, -3.0, -3.5, -3.5, -4.0, -4.5, -5.0, -5.5,
        -6.5, -7.0, -8.0, -8.5, -9.5, -10.5, -12.0, -13.0,
        -14.5, -15.5, -17.5, -19.0, -20.5, -22.5, -24.5, -26.5,
        -29.0, -31.5, -34.0, -36.5, -39.5, -42.5, -45.5, -48.5,
        -52.0, -55.5, -58.5, -62.5, -66.0, -69.5, -73.5, -77.0,
        -80.5, -84.5, -88.0, -91.5, -95.0, -98.0, -101.0, -104.0,
        106.5, 109.0, 111.0, 112.5, 113.5, 114.0, 114.0, 113.5,
        112.0, 110.5, 107.5, 104.0, 100.0, 94.5, 88.5, 81.5,
        73.0, 63.5, 53.0, 41.5, 28.5, 14.5, -1.0, -18.0,
        -36.0, -55.5, -76.5, -98.5, -122.0, -147.0, -173.5, -200.5,
        -229.5, -259.5, -290.5, -322.5, -355.5, -389.5, -424.0, -459.5,
        -495.5, -532.0, -568.5, -605.0, -641.5, -678.0, -714.0, -749.0,
        -783.5, -817.0, -849.0, -879.5, -908.5, -935.0, -959.5, -981.0,
        -1000.5, -1016.0, -1028.5, -1037.5, -1042.5, -1043.5, -1040.0, -1031.5,
        1018.5, 1000.0, 976.0, 946.5, 911.0, 869.5, 822.0, 767.5,
        707.0, 640.0, 565.5, 485.0, 397.0, 302.5, 201.0, 92.5,
        -22.5, -144.0, -272.5, -407.0, -547.5, -694.0, -846.0, -1003.0,
        -1165.0, -1331.5, -1502.0, -1675.5, -1852.5, -2031.5, -2212.5, -2394.0,
        -2576.5, -2758.5, -2939.5, -3118.5, -3294.5, -3467.5, -3635.5, -3798.5,
        -3955.0, -4104.5, -4245.5, -4377.5, -4499.0, -4609.5, -4708.0, -4792.5,
        -4863.5, -4919.0, -4958.0, -4979.5, -4983.0, -4967.5, -4931.5, -4875.0,
        -4796.0, -4694.5, -4569.5, -4420.0, -4246.0, -4046.0, -3820.0, -3567.0,
        3287.0, 2979.5, 2644.0, 2280.5, 1888.0, 1467.5, 1018.5, 541.0,
        35.0, -499.0, -1061.0, -1650.0, -2266.5, -2909.0, -3577.0, -4270.0,
        -4987.5, -5727.5, -6490.0, -7274.0, -8077.5, -8899.5, -9739.0, -10594.5,
        -11464.5, -12347.0, -13241.0, -14144.5, -15056.0, -15973.5, -16895.5, -17820.0,
        -18744.5, -19668.0, -20588.0, -21503.0, -22410.5, -23308.5, -24195.0, -25068.5,
        -25926.5, -26767.0, -27589.0, -28389.0, -29166.5, -29919.0, -30644.5, -31342.0,
        -32009.5, -32645.0, -33247.0, -33814.5, -34346.0, -34839.5, -35295.0, -35710.0,
        -36084.5, -36417.5, -36707.5, -36954.0, -37156.5, -37315.0, -37428.0, -37496.0,
        37519.0, 37496.0, 37428.0, 37315.0, 37156.5, 36954.0, 36707.5, 36417.5,
        36084.5, 35710.0, 35295.0, 34839.5, 34346.0, 33814.5, 33247.0, 32645.0,
        32009.5, 31342.0, 30644.5, 29919.0, 29166.5, 28389.0, 27589.0, 26767.0,
        25926.5, 25068.5, 24195.0, 23308.5, 22410.5, 21503.0, 20588.0, 19668.0,
        18744.5, 17820.0, 16895.5, 15973.5, 15056.0, 14144.5, 13241.0, 12347.0,
        11464.5, 10594.5, 9739.0, 8899.5, 8077.5, 7274.0, 6490.0, 5727.5,
        4987.5, 4270.0, 3577.0, 2909.0, 2266.5, 1650.0, 1061.0, 499.0,
        -35.0, -541.0, -1018.5, -1467.5, -1888.0, -2280.5, -2644.0, -2979.5,
        3287.0, 3567.0, 3820.0, 4046.0, 4246.0, 4420.0, 4569.5, 4694.5,
        4796.0, 4875.0, 4931.5, 4967.5, 4983.0, 4979.5, 4958.0, 4919.0,
        4863.5, 4792.5, 4708.0, 4609.5, 4499.0, 4377.5, 4245.5, 4104.5,
        3955.0, 3798.5, 3635.5, 3467.5, 3294.5, 3118.5, 2939.5, 2758.5,
        2576.5, 2394.0, 2212.5, 2031.5, 1852.5, 1675.5, 1502.0, 1331.5,
        1165.0, 1003.0, 846.0, 694.0, 547.5, 407.0, 272.5, 144.0,
        22.5, -92.5, -201.0, -302.5, -397.0, -485.0, -565.5, -640.0,
        -707.0, -767.5, -822.0, -869.5, -911.0, -946.5, -976.0, -1000.0,
        1018.5, 1031.5, 1040.0, 1043.5, 1042.5, 1037.5, 1028.5, 1016.0,
        1000.5, 981.0, 959.5, 935.0, 908.5, 879.5, 849.0, 817.0,
        783.5, 749.0, 714.0, 678.0, 641.5, 605.0, 568.5, 532.0,
        495.5, 459.5, 424.0, 389.5, 355.5, 322.5, 290.5, 259.5,
        229.5, 200.5, 173.5, 147.0, 122.0, 98.5, 76.5, 55.5,
        36.0, 18.0, 1.0, -14.5, -28.5, -41.5, -53.0, -63.5,
        -73.0, -81.5, -88.5, -94.5, -100.0, -104.0, -107.5, -110.5,
        -112.0, -113.5, -114.0, -114.0, -113.5, -112.5, -111.0, -109.0,
        106.5, 104.0, 101.0, 98.0, 95.0, 91.5, 88.0, 84.5,
        80.5, 77.0, 73.5, 69.5, 66.0, 62.5, 58.5, 55.5,
        52.0, 48.5, 45.5, 42.5, 39.5, 36.5, 34.0, 31.5,
        29.0, 26.5, 24.5, 22.5, 20.5, 19.0, 17.5, 15.5,
        14.5, 13.0, 12.0, 10.5, 9.5, 8.5, 8.0, 7.0,
        6.5, 5.5, 5.0, 4.5, 4.0, 3.5, 3.5, 3.0,
        2.5, 2.5, 2.0, 2.0, 1.5, 1.5, 1.0, 1.0,
        1.0, 1.0, 0.5, 0.5, 0.5, 0.5, 0.5, 0.5,
    ] as [Float]).map { $0 / 32768 }
}
