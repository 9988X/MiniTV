import AVFoundation
import AudioToolbox
import CoreFoundation
import CoreMedia
import Foundation
import MiniTVCore

private struct AudioFormatKey: Equatable {
    let codec: AudioFrame.Codec
    let rate: Int
    let channels: Int
    let configuration: Data

    init(_ frame: AudioFrame) {
        codec = frame.codec
        rate = frame.sampleRate
        channels = frame.channels
        configuration = frame.configuration
    }

    private var formatID: AudioFormatID {
        switch codec {
        case .aac: return kAudioFormatMPEG4AAC
        case .mp1: return kAudioFormatMPEGLayer1
        case .mp2: return kAudioFormatMPEGLayer2
        case .mp3: return kAudioFormatMPEGLayer3
        }
    }

    func makeDescription(samples: Int) -> CMAudioFormatDescription? {
        var layout: AudioStreamBasicDescription
        if codec == .mp2 {
            let bytesPerFrame = UInt32(MemoryLayout<Float>.size * channels)
            layout = AudioStreamBasicDescription(mSampleRate: Double(rate), mFormatID: kAudioFormatLinearPCM,
                mFormatFlags: kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked, mBytesPerPacket: bytesPerFrame,
                mFramesPerPacket: 1, mBytesPerFrame: bytesPerFrame, mChannelsPerFrame: UInt32(channels),
                mBitsPerChannel: 32, mReserved: 0)
        } else {
            if codec != .aac {
                var id = formatID
                var size: UInt32 = 0
                guard AudioFormatGetPropertyInfo(kAudioFormatProperty_Decoders, UInt32(MemoryLayout<AudioFormatID>.size), &id, &size) == noErr,
                      size >= MemoryLayout<AudioClassDescription>.size else { return nil }
            }
            layout = AudioStreamBasicDescription(mSampleRate: Double(rate), mFormatID: formatID, mFormatFlags: 0,
                mBytesPerPacket: 0, mFramesPerPacket: UInt32(samples), mBytesPerFrame: 0,
                mChannelsPerFrame: UInt32(channels), mBitsPerChannel: 0, mReserved: 0)
        }
        var format: CMAudioFormatDescription?
        let status = configuration.withUnsafeBytes { cookie in
            CMAudioFormatDescriptionCreate(allocator: kCFAllocatorDefault, asbd: &layout, layoutSize: 0, layout: nil,
                                           magicCookieSize: cookie.count, magicCookie: cookie.baseAddress,
                                           extensions: nil, formatDescriptionOut: &format)
        }
        return status == noErr ? format : nil
    }
}

private func videoDescription(_ frame: VideoFrame) -> CMVideoFormatDescription? {
    let parameters = frame.parameterSets
    var joined = Data()
    var offsets: [Int] = []
    for nal in parameters {
        offsets.append(joined.count)
        joined.append(nal)
    }
    let sizes = parameters.map(\.count)
    var format: CMVideoFormatDescription?
    let status: OSStatus = joined.withUnsafeBytes { raw in
        guard let first = raw.bindMemory(to: UInt8.self).baseAddress else { return -1 }
        let pointers = offsets.map { first.advanced(by: $0) }
        if frame.codec == .h264 {
            return CMVideoFormatDescriptionCreateFromH264ParameterSets(allocator: kCFAllocatorDefault,
                parameterSetCount: pointers.count, parameterSetPointers: pointers,
                parameterSetSizes: sizes, nalUnitHeaderLength: 4, formatDescriptionOut: &format)
        }
        return CMVideoFormatDescriptionCreateFromHEVCParameterSets(allocator: kCFAllocatorDefault,
            parameterSetCount: pointers.count, parameterSetPointers: pointers,
            parameterSetSizes: sizes, nalUnitHeaderLength: 4, extensions: nil, formatDescriptionOut: &format)
    }
    return status == noErr ? format : nil
}

private func mediaBlock(_ data: Data) -> CMBlockBuffer? {
    guard !data.isEmpty else { return nil }
    var buffer: CMBlockBuffer?
    let status = CMBlockBufferCreateWithMemoryBlock(allocator: kCFAllocatorDefault, memoryBlock: nil,
        blockLength: data.count, blockAllocator: kCFAllocatorDefault, customBlockSource: nil,
        offsetToData: 0, dataLength: data.count, flags: kCMBlockBufferAssureMemoryNowFlag, blockBufferOut: &buffer)
    guard status == kCMBlockBufferNoErr, let buffer else { return nil }
    let copied = data.withUnsafeBytes { bytes -> OSStatus in
        guard let source = bytes.baseAddress else { return -1 }
        return CMBlockBufferReplaceDataBytes(with: source, blockBuffer: buffer, offsetIntoDestination: 0, dataLength: bytes.count)
    }
    return copied == kCMBlockBufferNoErr ? buffer : nil
}

private enum NativeTSEvent {
    case tracks(hasVideo: Bool, hasAudio: Bool)
    case sample(CMSampleBuffer, isVideo: Bool, keyFrame: Bool, formatChanged: Bool)
    case discontinuity(isVideo: Bool)
    case unsupportedAudio
    case asset(URL)
    case finished(Error?)
}

private final class TSSampleReader {
    private let demux = TransportStreamDemuxer()
    private let videoReader = VideoFrameReader()
    private let audioReader = AudioFrameReader()
    private let mp2Decoder = MP2Decoder()
    private var videoParameters: [Data] = []
    private var videoCodec: TSCodec?
    private var videoFormat: CMVideoFormatDescription?
    private var pendingVideoFormatChange = false
    private var audioKey: AudioFormatKey?
    private var audioFormat: CMAudioFormatDescription?
    private var pendingAudioFormatChange = false

    func consume(_ event: LiveStreamEvent, emit: (NativeTSEvent) -> Void) {
        switch event {
        case .data(let bytes):
            emitSamples(demux.consume(bytes), emit: emit)
        case .nativeAsset(let url):
            emit(.asset(url))
        case .finished(let error):
            if error == nil {
                emitSamples(demux.finish(), emit: emit)
                if let frame = videoReader.finish() { video(frame, emit: emit) }
            }
            emit(.finished(error))
        }
    }

    private func emitSamples(_ events: [TSEvent], emit: (NativeTSEvent) -> Void) {
        for event in events {
            switch event {
            case .tracks(let hasVideo, let hasAudio): emit(.tracks(hasVideo: hasVideo, hasAudio: hasAudio))
            case .discontinuity(let codec):
                let isVideo = codec == .h264 || codec == .hevc
                if isVideo {
                    videoReader.reset()
                } else {
                    audioReader.reset()
                    mp2Decoder.reset()
                }
                emit(.discontinuity(isVideo: isVideo))
            case .packet(let packet):
                if packet.codec == .h264 || packet.codec == .hevc {
                    if let frame = videoReader.consume(packet) { video(frame, emit: emit) }
                } else {
                    for frame in audioReader.consume(packet) { audio(frame, emit: emit) }
                }
            }
        }
    }

    private func video(_ frame: VideoFrame, emit: (NativeTSEvent) -> Void) {
        let changed = videoCodec != frame.codec || videoParameters != frame.parameterSets
        if changed {
            videoCodec = frame.codec
            videoParameters = frame.parameterSets
            videoFormat = videoDescription(frame)
            pendingVideoFormatChange = true
        }
        guard let format = videoFormat, let block = mediaBlock(frame.data) else { return }
        var timing = CMSampleTimingInfo(duration: .invalid,
            presentationTimeStamp: CMTime(value: frame.presentationTime, timescale: 90000),
            decodeTimeStamp: frame.decodeTime.map { CMTime(value: $0, timescale: 90000) } ?? .invalid)
        var size = frame.data.count
        var sample: CMSampleBuffer?
        let status = CMSampleBufferCreateReady(allocator: kCFAllocatorDefault, dataBuffer: block, formatDescription: format,
            sampleCount: 1, sampleTimingEntryCount: 1, sampleTimingArray: &timing, sampleSizeEntryCount: 1, sampleSizeArray: &size,
            sampleBufferOut: &sample)
        guard status == noErr, let sample else { return }
        if !frame.isKeyFrame,
           let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true),
           CFArrayGetCount(attachments) > 0, let entry = CFArrayGetValueAtIndex(attachments, 0) {
            let dictionary = Unmanaged<CFMutableDictionary>.fromOpaque(entry).takeUnretainedValue()
            CFDictionarySetValue(dictionary,
                Unmanaged.passUnretained(kCMSampleAttachmentKey_NotSync).toOpaque(),
                Unmanaged.passUnretained(kCFBooleanTrue).toOpaque())
        }
        emit(.sample(sample, isVideo: true, keyFrame: frame.isKeyFrame, formatChanged: pendingVideoFormatChange))
        pendingVideoFormatChange = false
    }

    private func audio(_ frame: AudioFrame, emit: (NativeTSEvent) -> Void) {
        let key = AudioFormatKey(frame)
        let changed = audioKey != key
        if changed {
            audioKey = key
            audioFormat = key.makeDescription(samples: frame.sampleCount)
            pendingAudioFormatChange = true
            if audioFormat == nil { emit(.unsupportedAudio) }
        }
        guard let format = audioFormat else { return }
        let pts = CMTime(value: frame.presentationTime, timescale: 90000)
        var sample: CMSampleBuffer?
        let status: OSStatus
        if frame.codec == .mp2 {
            guard let pcm = mp2Decoder.decode(frame), let block = pcm.withUnsafeBytes({ mediaBlock(Data($0)) }) else { return }
            var timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: Int32(frame.sampleRate)),
                                           presentationTimeStamp: pts, decodeTimeStamp: .invalid)
            var size = MemoryLayout<Float>.size * frame.channels
            status = CMSampleBufferCreateReady(allocator: kCFAllocatorDefault, dataBuffer: block, formatDescription: format,
                sampleCount: frame.sampleCount, sampleTimingEntryCount: 1, sampleTimingArray: &timing, sampleSizeEntryCount: 1,
                sampleSizeArray: &size, sampleBufferOut: &sample)
        } else {
            guard let block = mediaBlock(frame.data) else { return }
            var description = AudioStreamPacketDescription(mStartOffset: 0, mVariableFramesInPacket: 0,
                                                           mDataByteSize: UInt32(frame.data.count))
            status = CMAudioSampleBufferCreateReadyWithPacketDescriptions(allocator: kCFAllocatorDefault,
                dataBuffer: block, formatDescription: format, sampleCount: 1, presentationTimeStamp: pts,
                packetDescriptions: &description, sampleBufferOut: &sample)
        }
        if status == noErr, let sample {
            emit(.sample(sample, isVideo: false, keyFrame: false, formatChanged: pendingAudioFormatChange))
            pendingAudioFormatChange = false
        }
    }
}

// Bound the amount of compressed samples pending on the main queue during a burst.
private final class SampleDelivery: @unchecked Sendable {
    private let slots = DispatchSemaphore(value: 96)
    private let lock = NSLock()
    private var cancelled = false

    func cancel() {
        lock.lock()
        cancelled = true
        lock.unlock()
    }

    private var isCancelled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return cancelled
    }

    func send(_ event: NativeTSEvent, to handler: @escaping @MainActor (NativeTSEvent) -> Void) {
        while !isCancelled {
            if slots.wait(timeout: .now() + .milliseconds(50)) == .success {
                DispatchQueue.main.async { [self] in
                    defer { slots.signal() }
                    if !isCancelled { handler(event) }
                }
                return
            }
        }
    }
}

@MainActor
final class NativeTSPlayer {
    enum Event {
        case playing(CGSize, String, String, Double, Double, Double)
        case audioUnavailable
        case asset(URL)
        case failed(Error)
    }

    private let picture = AVSampleBufferDisplayLayer()
    private let audio = AVSampleBufferAudioRenderer()
    private let synchronizer = AVSampleBufferRenderSynchronizer()
    private let delivery = SampleDelivery()
    private var input: LiveStreamInput?
    private var hasVideo = true
    private var hasAudioRenderer = false
    private var needsKeyFrame = true
    private var needsClock = true
    private var audioFailed = false
    private var videoSize = CGSize.zero
    private var videoCodec = "—"
    private var audioCodec = "—"
    private var videoSamples = 0
    private var byteSamples = 0
    private var windowStartedAt = ProcessInfo.processInfo.systemUptime
    private var measuredFPS = 0.0
    private var measuredBitrate = 0.0
    private var lastSampleAt: TimeInterval?
    private var bufferedUntil = CMTime.invalid
    private var endAt: CMTime?
    private var poll: Task<Void, Never>?
    private let onEvent: (Event) -> Void
    private let userAgent: String
    private let referer: String?

    init(surface: PlayerSurface, userAgent: String, referer: String?, onEvent: @escaping (Event) -> Void) {
        self.onEvent = onEvent
        self.userAgent = userAgent
        self.referer = referer
        picture.videoGravity = .resizeAspect
        surface.show(picture)
        synchronizer.delaysRateChangeUntilHasSufficientMediaData = false
        synchronizer.addRenderer(picture)
    }

    func start(url: URL) {
        let reader = TSSampleReader()
        let delivery = self.delivery
        let consume: @MainActor (NativeTSEvent) -> Void = { [weak self] in self?.consume($0) }
        let input = LiveStreamInput(url: url, userAgent: userAgent, referer: referer) { event in
            reader.consume(event) { delivery.send($0, to: consume) }
        }
        self.input = input
        input.start()
        poll = Task { [weak self] in
            while !Task.isCancelled {
                do { try await Task.sleep(for: .milliseconds(250)) } catch { return }
                self?.checkRenderers()
            }
        }
    }

    func stop() {
        delivery.cancel()
        input?.cancel()
        input = nil
        poll?.cancel()
        poll = nil
        synchronizer.rate = 0
        audio.flush()
        picture.flushAndRemoveImage()
        picture.removeFromSuperlayer()
    }

    private func consume(_ event: NativeTSEvent) {
        switch event {
        case .asset(let url): onEvent(.asset(url))
        case .finished(let error):
            if let error { onEvent(.failed(error)) }
            else if bufferedUntil.isNumeric { endAt = bufferedUntil }
            else { onEvent(.failed(LiveStreamError.unsupportedStream)) }
        case .tracks(let hasVideo, let hasAudio):
            if self.hasVideo != hasVideo { resetClock() }
            self.hasVideo = hasVideo
            if hasAudio && !hasAudioRenderer {
                synchronizer.addRenderer(audio)
                hasAudioRenderer = true
            }
        case .discontinuity(let isVideo):
            if isVideo { resetClock() } else { audio.flush() }
        case .unsupportedAudio: markAudioUnavailable()
        case .sample(let sample, let isVideo, let keyFrame, let formatChanged):
            enqueue(sample, isVideo: isVideo, keyFrame: keyFrame, formatChanged: formatChanged)
        }
    }

    private func enqueue(_ sample: CMSampleBuffer, isVideo: Bool, keyFrame: Bool, formatChanged: Bool) {
        if isVideo {
            if formatChanged { resetClock() }
            if needsKeyFrame && !keyFrame { return }
        } else {
            if formatChanged {
                audioFailed = false
                audio.flush()
            }
            if audioFailed || (hasVideo && needsKeyFrame) { return }
        }
        let pts = sample.presentationTimeStamp
        if !needsClock {
            let lead = CMTimeGetSeconds(pts - synchronizer.currentTime())
            if abs(lead) > 1.5 {
                if !isVideo && hasVideo { return }
                resetClock()
                if isVideo && !keyFrame { return }
            }
        }
        if isVideo {
            guard picture.isReadyForMoreMediaData else {
                resetClock()
                return
            }
            needsKeyFrame = false
            if let format = sample.formatDescription {
                let dimensions = CMVideoFormatDescriptionGetDimensions(format)
                videoSize = CGSize(width: Int(dimensions.width), height: Int(dimensions.height))
            }
            videoCodec = Self.codecName(sample.formatDescription)
            videoSamples += 1
            byteSamples += max(0, CMSampleBufferGetTotalSampleSize(sample))
            picture.enqueue(sample)
        } else {
            guard hasAudioRenderer, audio.isReadyForMoreMediaData else { return }
            audio.enqueue(sample)
            if let format = sample.formatDescription, let asbd = CMAudioFormatDescriptionGetStreamBasicDescription(format)?.pointee {
                audioCodec = switch asbd.mFormatID {
                case kAudioFormatMPEG4AAC: "AAC"
                case kAudioFormatMPEGLayer1: "MP1"
                case kAudioFormatMPEGLayer2: "MP2"
                case kAudioFormatMPEGLayer3: "MP3"
                case kAudioFormatLinearPCM: "PCM"
                default: "Audio"
                }
            }
        }
        let duration = sample.duration
        let end = pts + (duration.isNumeric && duration > .zero ? duration : CMTime(value: 1, timescale: 20))
        if !bufferedUntil.isNumeric || end > bufferedUntil { bufferedUntil = end }
        lastSampleAt = ProcessInfo.processInfo.systemUptime
        if needsClock {
            synchronizer.setRate(1, time: pts - CMTime(value: 1, timescale: 4))
            needsClock = false
        }
    }

    private func resetClock() {
        synchronizer.rate = 0
        picture.flush()
        audio.flush()
        needsKeyFrame = true
        needsClock = true
        bufferedUntil = .invalid
    }

    private func markAudioUnavailable() {
        guard !audioFailed else { return }
        audioFailed = true
        audio.flush()
        if hasVideo { onEvent(.audioUnavailable) }
        else { onEvent(.failed(LiveStreamError.unsupportedStream)) }
    }

    private static func codecName(_ format: CMFormatDescription?) -> String {
        guard let format else { return "—" }
        switch CMFormatDescriptionGetMediaSubType(format) {
        case kCMVideoCodecType_H264: return "H.264"
        case kCMVideoCodecType_HEVC: return "HEVC"
        default: return "Video"
        }
    }

    private func checkRenderers() {
        if picture.status == .failed {
            onEvent(.failed(picture.error ?? LiveStreamError.unsupportedStream))
            return
        }
        if audio.status == .failed {
            markAudioUnavailable()
            if !hasVideo { return }
        }
        if let endAt, synchronizer.currentTime() >= endAt {
            onEvent(.failed(LiveStreamError.closed))
            return
        }
        if let lastSampleAt, ProcessInfo.processInfo.systemUptime - lastSampleAt > 12 {
            onEvent(.failed(LiveStreamError.timeout))
            return
        }
        let displaying: Bool
        if #available(iOS 17.4, *) { displaying = picture.isReadyForDisplay }
        else { displaying = picture.status == .rendering }
        let now = ProcessInfo.processInfo.systemUptime
        if now - windowStartedAt >= 1 {
            let duration = now - windowStartedAt
            measuredFPS = Double(videoSamples) / duration
            measuredBitrate = Double(byteSamples * 8) / duration
            videoSamples = 0
            byteSamples = 0
            windowStartedAt = now
        }
        if !needsClock && (hasVideo ? displaying : audio.status == .rendering) {
            onEvent(.playing(videoSize, videoCodec, audioCodec, measuredFPS, measuredBitrate,
                             max(0, CMTimeGetSeconds(bufferedUntil - synchronizer.currentTime()))))
        }
    }
}
