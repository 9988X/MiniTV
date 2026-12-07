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

    var formatID: AudioFormatID {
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
        var magicCookie = Data()
        if codec == .aac {
            guard !configuration.isEmpty, configuration.count <= 104 else { return nil }
            // Core Audio consumes an MPEG-4 ES descriptor containing the AudioSpecificConfig.
            magicCookie = Data([0x03, UInt8(23 + configuration.count), 0, 0, 0,
                                0x04, UInt8(15 + configuration.count), 0x40, 0x15])
            magicCookie.append(Data(repeating: 0, count: 11))
            magicCookie.append(contentsOf: [0x05, UInt8(configuration.count)])
            magicCookie.append(configuration)
            magicCookie.append(contentsOf: [0x06, 0x01, 0x02])
            var decodedLayout = layout
            var size = UInt32(MemoryLayout<AudioStreamBasicDescription>.size)
            let status = magicCookie.withUnsafeBytes { cookie in
                AudioFormatGetProperty(kAudioFormatProperty_FormatInfo, UInt32(cookie.count), cookie.baseAddress,
                                       &size, &decodedLayout)
            }
            if status == noErr && decodedLayout.mSampleRate > 0 && decodedLayout.mFramesPerPacket > 0 {
                layout = decodedLayout
            }
        }
        var format: CMAudioFormatDescription?
        let status = magicCookie.withUnsafeBytes { cookie in
            CMAudioFormatDescriptionCreate(allocator: kCFAllocatorDefault, asbd: &layout, layoutSize: 0, layout: nil,
                                           magicCookieSize: cookie.count, magicCookie: cookie.isEmpty ? nil : cookie.baseAddress,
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

private func mediaBlock(_ bytes: UnsafeRawBufferPointer) -> CMBlockBuffer? {
    guard !bytes.isEmpty, let source = bytes.baseAddress else { return nil }
    var buffer: CMBlockBuffer?
    let status = CMBlockBufferCreateWithMemoryBlock(allocator: kCFAllocatorDefault, memoryBlock: nil,
        blockLength: bytes.count, blockAllocator: kCFAllocatorDefault, customBlockSource: nil,
        offsetToData: 0, dataLength: bytes.count, flags: kCMBlockBufferAssureMemoryNowFlag, blockBufferOut: &buffer)
    guard status == kCMBlockBufferNoErr, let buffer else { return nil }
    let copied = CMBlockBufferReplaceDataBytes(with: source, blockBuffer: buffer, offsetIntoDestination: 0, dataLength: bytes.count)
    return copied == kCMBlockBufferNoErr ? buffer : nil
}

private enum NativeTSEvent {
    case tracks(hasVideo: Bool, hasAudio: Bool)
    case audioFormat(AudioFormatKey)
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
        guard let format = videoFormat, let block = frame.data.withUnsafeBytes(mediaBlock) else { return }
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
            guard let pcm = mp2Decoder.decode(frame), let block = pcm.withUnsafeBytes(mediaBlock) else { return }
            var timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: Int32(frame.sampleRate)),
                                           presentationTimeStamp: pts, decodeTimeStamp: .invalid)
            var size = MemoryLayout<Float>.size * frame.channels
            status = CMSampleBufferCreateReady(allocator: kCFAllocatorDefault, dataBuffer: block, formatDescription: format,
                sampleCount: frame.sampleCount, sampleTimingEntryCount: 1, sampleTimingArray: &timing, sampleSizeEntryCount: 1,
                sampleSizeArray: &size, sampleBufferOut: &sample)
        } else {
            guard let block = frame.data.withUnsafeBytes(mediaBlock) else { return }
            var description = AudioStreamPacketDescription(mStartOffset: 0, mVariableFramesInPacket: 0,
                                                           mDataByteSize: UInt32(frame.data.count))
            status = CMAudioSampleBufferCreateReadyWithPacketDescriptions(allocator: kCFAllocatorDefault,
                dataBuffer: block, formatDescription: format, sampleCount: 1, presentationTimeStamp: pts,
                packetDescriptions: &description, sampleBufferOut: &sample)
        }
        if status == noErr, let sample {
            if pendingAudioFormatChange { emit(.audioFormat(key)) }
            emit(.sample(sample, isVideo: false, keyFrame: false, formatChanged: pendingAudioFormatChange))
            pendingAudioFormatChange = false
        }
    }
}

// A slot is held until its event is handled or its sample reaches the renderer.
private final class SampleDelivery: @unchecked Sendable {
    final class Slot: Sendable {
        private let semaphore: DispatchSemaphore

        init(_ semaphore: DispatchSemaphore) { self.semaphore = semaphore }
        deinit { semaphore.signal() }
    }

    private let slots = DispatchSemaphore(value: 96)
    private let lock = NSLock()
    private var cancelled = false
    private var pending: [(NativeTSEvent, Slot)] = []

    func cancel() {
        lock.lock()
        cancelled = true
        pending.removeAll()
        lock.unlock()
    }

    private var isCancelled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return cancelled
    }

    private func takePending() -> [(NativeTSEvent, Slot)] {
        lock.lock()
        defer { lock.unlock() }
        let batch = pending
        pending = []
        return batch
    }

    func send(_ event: NativeTSEvent, to handler: @escaping @MainActor (NativeTSEvent, Slot) -> Void) {
        while !isCancelled {
            guard slots.wait(timeout: .now() + .milliseconds(50)) == .success else { continue }
            let slot = Slot(slots)
            lock.lock()
            guard !cancelled else { lock.unlock(); return }
            let scheduleDrain = pending.isEmpty
            pending.append((event, slot))
            lock.unlock()
            if scheduleDrain {
                DispatchQueue.main.async { [self] in
                    for (event, slot) in takePending() {
                        guard !isCancelled else { return }
                        handler(event, slot)
                    }
                }
            }
            return
        }
    }
}

@MainActor
private final class RendererQueue {
    private let renderer: any AVQueuedSampleBufferRendering
    private var pending: [(CMSampleBuffer, SampleDelivery.Slot)] = []

    init(_ renderer: any AVQueuedSampleBufferRendering) { self.renderer = renderer }

    func enqueue(_ sample: CMSampleBuffer, slot: SampleDelivery.Slot) {
        if pending.isEmpty && renderer.isReadyForMoreMediaData {
            renderer.enqueue(sample)
            return
        }
        pending.append((sample, slot))
        if pending.count == 1 {
            renderer.requestMediaDataWhenReady(on: .main) { [weak self] in
                MainActor.assumeIsolated { self?.drain() }
            }
        }
    }

    func discardPending() {
        if !pending.isEmpty { renderer.stopRequestingMediaData() }
        pending.removeAll()
    }

    func flush() {
        discardPending()
        renderer.flush()
    }

    private func drain() {
        guard !pending.isEmpty else { return }
        var consumed = 0
        while consumed < pending.count && renderer.isReadyForMoreMediaData {
            renderer.enqueue(pending[consumed].0)
            consumed += 1
        }
        pending.removeFirst(consumed)
        if pending.isEmpty { renderer.stopRequestingMediaData() }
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

    private static let audioWaitTimeout: TimeInterval = 2
    private static let bufferRefillRate: Float = 0.94

    private let picture = AVSampleBufferDisplayLayer()
    private let audio = AVSampleBufferAudioRenderer()
    private let synchronizer = AVSampleBufferRenderSynchronizer()
    private let delivery = SampleDelivery()
    private lazy var videoQueue = RendererQueue(picture)
    private lazy var audioQueue = RendererQueue(audio)
    private var input: LiveStreamInput?
    private var usesLiveRateControl = false
    private var hasVideo = true
    private var hasAudio = false
    private var hasAudioRenderer = false
    private var needsKeyFrame = true
    private var startTime = CMTime.invalid
    private var resumeTime: CMTime?
    private var lastVideoTimestamp = CMTime.invalid
    private var lastAudioTimestamp = CMTime.invalid
    private var videoUntil = CMTime.invalid
    private var audioUntil = CMTime.invalid
    private var audioWaitDeadline: TimeInterval = 0
    private var startedClock = false
    private var reportedPlaying = false
    private var lastReportAt = 0.0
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
        usesLiveRateControl = ["rtsp", "udp", "rtp"].contains(url.scheme?.lowercased() ?? "")
        if usesLiveRateControl { audio.audioTimePitchAlgorithm = .timeDomain }
        let reader = TSSampleReader()
        let delivery = self.delivery
        let consume: @MainActor (NativeTSEvent, SampleDelivery.Slot) -> Void = { [weak self] in self?.consume($0, slot: $1) }
        let input = LiveStreamInput(url: url, userAgent: userAgent, referer: referer) { event in
            reader.consume(event) { delivery.send($0, to: consume) }
        }
        self.input = input
        input.start()
        poll = Task { [weak self] in
            while !Task.isCancelled {
                let interval = self?.reportedPlaying == true ? 100 : 32
                do { try await Task.sleep(for: .milliseconds(interval)) } catch { return }
                guard let self else { return }
                checkRenderers()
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
        audioQueue.flush()
        videoQueue.discardPending()
        picture.flushAndRemoveImage()
        picture.removeFromSuperlayer()
    }

    private func consume(_ event: NativeTSEvent, slot: SampleDelivery.Slot) {
        switch event {
        case .asset(let url): onEvent(.asset(url))
        case .finished(let error):
            if let error { onEvent(.failed(error)) }
            else if let end = [videoUntil, audioUntil].filter(\.isNumeric).max() {
                endAt = end
                updateClock(at: ProcessInfo.processInfo.systemUptime)
            } else { onEvent(.failed(LiveStreamError.unsupportedStream)) }
        case .tracks(let hasVideo, let hasAudio):
            if self.hasVideo != hasVideo { resetClock() }
            self.hasVideo = hasVideo
            if hasAudio && !self.hasAudio && startTime.isNumeric {
                audioWaitDeadline = ProcessInfo.processInfo.systemUptime + Self.audioWaitTimeout
            }
            self.hasAudio = hasAudio
            if hasAudio && !hasAudioRenderer {
                synchronizer.addRenderer(audio)
                hasAudioRenderer = true
            }
        case .discontinuity(let isVideo):
            if isVideo || !hasVideo { resetClock() } else { flushAudio() }
        case .unsupportedAudio: markAudioUnavailable()
        case .audioFormat(let source):
            audioCodec = audioTrackLabel(codec: source.formatID, channels: source.channels, sampleRate: Double(source.rate))
        case .sample(let sample, let isVideo, let keyFrame, let formatChanged):
            enqueue(sample, isVideo: isVideo, keyFrame: keyFrame, formatChanged: formatChanged, slot: slot)
        }
    }

    private func playableUntil(at now: TimeInterval) -> CMTime {
        let primary = hasVideo ? videoUntil : audioUntil
        // Live MPEG-TS can deliver audio later than video with the same PTS.
        guard hasVideo && hasAudio && !audioFailed && endAt == nil && now < audioWaitDeadline else { return primary }
        guard primary.isNumeric && audioUntil.isNumeric else { return .invalid }
        return min(primary, audioUntil)
    }

    private func enqueue(_ sample: CMSampleBuffer, isVideo: Bool, keyFrame: Bool, formatChanged: Bool,
                         slot: SampleDelivery.Slot) {
        let pts = sample.presentationTimeStamp
        let dts = sample.decodeTimeStamp
        let timestamp = isVideo && dts.isNumeric ? dts : pts
        let previous = isVideo ? lastVideoTimestamp : lastAudioTimestamp
        // Compare adjacent source timestamps. A burst can be far ahead of the playback clock.
        let jumped = previous.isNumeric && abs(CMTimeGetSeconds(timestamp - previous)) > 1.5
        if isVideo {
            if formatChanged || jumped { resetClock() }
            if needsKeyFrame && !keyFrame { return }
        } else {
            if formatChanged { audioFailed = false }
            if jumped && !hasVideo { resetClock() }
            else if formatChanged || jumped { flushAudio() }
            if !hasAudioRenderer || audioFailed || (hasVideo && needsKeyFrame) { return }
        }
        let duration = sample.duration
        let end = pts + (duration.isNumeric && duration > .zero ? duration : CMTime(value: 1, timescale: 25))
        if !isVideo && hasVideo && startTime.isNumeric && end <= startTime { return }
        let now = ProcessInfo.processInfo.systemUptime
        if !startTime.isNumeric {
            startTime = pts
            audioWaitDeadline = now + Self.audioWaitTimeout
            resumeTime = pts
            synchronizer.setRate(0, time: pts)
        }
        if isVideo {
            if needsKeyFrame, let format = sample.formatDescription {
                let dimensions = CMVideoFormatDescriptionGetDimensions(format)
                videoSize = CGSize(width: Int(dimensions.width), height: Int(dimensions.height))
                videoCodec = Self.codecName(format)
            }
            needsKeyFrame = false
            lastVideoTimestamp = timestamp
            if !videoUntil.isNumeric || end > videoUntil { videoUntil = end }
            videoSamples += 1
            byteSamples += max(0, CMSampleBufferGetTotalSampleSize(sample))
            videoQueue.enqueue(sample, slot: slot)
        } else {
            lastAudioTimestamp = timestamp
            audioWaitDeadline = now + Self.audioWaitTimeout
            if !audioUntil.isNumeric || end > audioUntil { audioUntil = end }
            audioQueue.enqueue(sample, slot: slot)
        }
        lastSampleAt = now
        if resumeTime != nil { updateClock(at: now) }
    }

    private func updateClock(at now: TimeInterval) {
        guard startTime.isNumeric else { return }
        let time = resumeTime ?? synchronizer.currentTime()
        let end = playableUntil(at: now)
        let lead = end.isNumeric ? CMTimeGetSeconds(end - time) : 0
        let refilling = resumeTime != nil || synchronizer.rate == Self.bufferRefillRate
        let refillThreshold = refilling ? 1.0 : 0.667
        let shouldRefill = usesLiveRateControl && endAt == nil && lead < refillThreshold
        let rate: Float = shouldRefill ? Self.bufferRefillRate : 1
        if resumeTime != nil {
            let minimumBuffer = startedClock ? 0.8 : 0.5
            if lead >= minimumBuffer || endAt != nil {
                synchronizer.setRate(rate, time: time)
                startedClock = true
                resumeTime = nil
            }
        } else if lead <= 0 && endAt == nil {
            resumeTime = time
            synchronizer.setRate(0, time: time)
        } else if synchronizer.rate != rate {
            synchronizer.rate = rate
        }
    }

    private func resetClock() {
        synchronizer.rate = 0
        videoQueue.flush()
        flushAudio()
        needsKeyFrame = true
        startTime = .invalid
        resumeTime = nil
        lastVideoTimestamp = .invalid
        videoUntil = .invalid
    }

    private func flushAudio() {
        audioQueue.flush()
        audioUntil = .invalid
        lastAudioTimestamp = .invalid
    }

    private func markAudioUnavailable() {
        guard !audioFailed else { return }
        audioFailed = true
        flushAudio()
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
        let now = ProcessInfo.processInfo.systemUptime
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
        if let lastSampleAt, now - lastSampleAt > 12 {
            onEvent(.failed(LiveStreamError.timeout))
            return
        }
        updateClock(at: now)
        let displaying: Bool
        if !hasVideo { displaying = startedClock && audio.status == .rendering }
        else if #available(iOS 17.4, *) { displaying = startTime.isNumeric && picture.isReadyForDisplay }
        else { displaying = startedClock && startTime.isNumeric && picture.status == .rendering }
        if now - windowStartedAt >= 1 {
            let duration = now - windowStartedAt
            measuredFPS = Double(videoSamples) / duration
            measuredBitrate = Double(byteSamples * 8) / duration
            videoSamples = 0
            byteSamples = 0
            windowStartedAt = now
        }
        if (reportedPlaying || displaying) && now - lastReportAt >= 1 {
            reportedPlaying = true
            lastReportAt = now
            let end = playableUntil(at: now)
            let buffer = end.isNumeric ? max(0, CMTimeGetSeconds(end - synchronizer.currentTime())) : 0
            onEvent(.playing(videoSize, videoCodec, audioCodec, measuredFPS, measuredBitrate, buffer))
        }
    }
}
