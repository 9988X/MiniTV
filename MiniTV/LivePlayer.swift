import AVFoundation
import AudioToolbox
import MiniTVCore
import SwiftUI
import UIKit

func audioTrackLabel(codec: AudioFormatID, channels: Int, sampleRate: Double) -> String {
    let name: String
    switch codec {
    case kAudioFormatMPEG4AAC: name = "AAC"
    case kAudioFormatMPEGLayer1: name = "MP1"
    case kAudioFormatMPEGLayer2: name = "MP2"
    case kAudioFormatMPEGLayer3: name = "MP3"
    case kAudioFormatLinearPCM: name = "PCM"
    default: name = "音频"
    }
    let channelLabel = channels > 0 ? " \(channels)ch" : ""
    guard sampleRate.isFinite, sampleRate > 0 else { return name + channelLabel }
    let kilohertz = (sampleRate / 1000).formatted(.number.precision(.fractionLength(0...2)))
    return "\(name)\(channelLabel) · \(kilohertz) kHz"
}

@MainActor
final class LivePlayer: ObservableObject {
    enum Status: Equatable {
        case idle, connecting, playing, failed(String)
    }

    @Published private(set) var status: Status = .idle
    @Published private(set) var audioUnavailable = false
    @Published private(set) var resolution = CGSize.zero
    @Published private(set) var videoCodec = "—"
    @Published private(set) var audioCodec = "—"
    @Published private(set) var frameRate = 0.0
    @Published private(set) var bitrate = 0.0
    @Published private(set) var droppedFrames: Int?
    @Published private(set) var bufferDuration = 0.0
    @Published private(set) var playedSeconds = 0.0
    @Published private(set) var firstFrameMilliseconds = -1
    @Published private(set) var decoder = ""

    private let avPlayer = AVPlayer()
    private lazy var avLayer: AVPlayerLayer = {
        let layer = AVPlayerLayer(player: avPlayer)
        layer.videoGravity = .resizeAspect
        return layer
    }()
    private var userAgent = "MiniTV/1.0 (iOS)"
    private var referer: String?
    private var tsPlayer: NativeTSPlayer?
    private weak var surface: PlayerSurface?
    private var requestedURL: URL?
    private var generation = 0
    private var hasAudioSession = false
    private var poll: Task<Void, Never>?
    private var firstFrameTimeout: Task<Void, Never>?
    private var startedAt = 0.0

    init(requestHeaders: [String: String] = [:]) {
        userAgent = requestHeaders["User-Agent"] ?? "MiniTV/1.0 (iOS)"
        referer = requestHeaders["Referer"]
    }

    func updateRequestHeaders(_ headers: [String: String]) {
        userAgent = headers["User-Agent"] ?? "MiniTV/1.0 (iOS)"
        referer = headers["Referer"]
    }

    func attach(_ view: PlayerSurface) {
        guard surface !== view else { return }
        if surface != nil { stop() }
        surface = view
        start()
    }

    func detach(_ view: PlayerSurface) {
        guard surface === view else { return }
        stop()
        surface = nil
        deactivateAudio()
    }

    func select(_ url: URL?, retry: Bool = false) {
        guard requestedURL != url || retry else { return }
        requestedURL = url
        let replaceAVItem = avPlayer.currentItem != nil && url.map(LiveStreamInput.isNativeAsset) == true
        stop(replacingAVItem: replaceAVItem)
        if url == nil {
            deactivateAudio()
            status = .idle
        } else {
            start()
        }
    }

    private func start() {
        guard let surface, let url = requestedURL else { return }
        let current = generation
        status = .connecting
        startedAt = ProcessInfo.processInfo.systemUptime
        firstFrameMilliseconds = -1
        if !hasAudioSession {
            let audio = AVAudioSession.sharedInstance()
            try? audio.setCategory(.playback)
            hasAudioSession = (try? audio.setActive(true)) != nil
        }
        if LiveStreamInput.isNativeAsset(url) {
            startAVPlayer(url, generation: current)
        } else {
            decoder = "AVSampleBufferDisplayLayer"
            let player = NativeTSPlayer(surface: surface, userAgent: userAgent, referer: referer) { [weak self] event in
                guard let self, generation == current else { return }
                switch event {
                case .playing(let size, let codec, let audio, let fps, let rate, let buffer):
                    videoCodec = codec
                    audioCodec = audio
                    frameRate = fps
                    bitrate = rate
                    bufferDuration = buffer
                    playing(size: size)
                case .audioUnavailable: audioUnavailable = true
                case .asset(let url):
                    tsPlayer?.stop()
                    tsPlayer = nil
                    startAVPlayer(url, generation: current)
                case .failed(let error): fail(error.localizedDescription)
                }
            }
            tsPlayer = player
            player.start(url: url)
        }
        firstFrameTimeout = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(22)) } catch { return }
            guard let self, generation == current, status == .connecting else { return }
            fail("连接超时，请重试或切换频道")
        }
    }

    private func startAVPlayer(_ url: URL, generation current: Int) {
        decoder = "AVPlayer"
        let layer = avLayer
        surface?.show(layer)
        var headers = ["User-Agent": userAgent]
        if let referer, !referer.isEmpty { headers["Referer"] = referer }
        let asset = AVURLAsset(url: url, options: ["AVURLAssetHTTPHeaderFieldsKey": headers])
        let item = AVPlayerItem(asset: asset)
        item.preferredForwardBufferDuration = 2
        avPlayer.replaceCurrentItem(with: item)
        Task { [weak self, weak item] in
            guard let self, let item, let tracks = try? await asset.loadTracks(withMediaType: .video),
                  !tracks.isEmpty, generation == current else { return }
            if let rate = try? await tracks[0].load(.nominalFrameRate), rate > 0, generation == current {
                frameRate = Double(rate)
            }
            if let dataRate = try? await tracks[0].load(.estimatedDataRate), dataRate > 0, generation == current {
                bitrate = Double(dataRate)
            }
            if let formats = try? await tracks[0].load(.formatDescriptions),
               let format = formats.first, generation == current {
                videoCodec = Self.videoCodecName(format)
            }
            if let audioTracks = try? await asset.loadTracks(withMediaType: .audio),
               let audioTrack = audioTracks.first,
               let formats = try? await audioTrack.load(.formatDescriptions),
               let format = formats.first, generation == current {
                let layout = CMAudioFormatDescriptionGetStreamBasicDescription(format)?.pointee
                audioCodec = audioTrackLabel(codec: CMFormatDescriptionGetMediaSubType(format),
                                             channels: Int(layout?.mChannelsPerFrame ?? 0),
                                             sampleRate: layout?.mSampleRate ?? 0)
            }
            if generation == current { refreshAVMetrics(item) }
        }
        avPlayer.play()
        poll = Task { [weak self, weak item, weak layer] in
            var lastTime = CMTime.invalid
            var lastProgress = ProcessInfo.processInfo.systemUptime
            var lastMetricsAt = 0.0
            while !Task.isCancelled {
                let interval = self?.status == .connecting ? 32 : 250
                do { try await Task.sleep(for: .milliseconds(interval)) } catch { return }
                guard let self, let item, let layer, generation == current else { return }
                if item.status == .failed {
                    fail(item.error?.localizedDescription ?? LiveStreamError.unsupportedStream.localizedDescription)
                    return
                }
                let time = item.currentTime()
                if time.isNumeric && time != lastTime && item.status == .readyToPlay {
                    lastTime = time
                    lastProgress = ProcessInfo.processInfo.systemUptime
                    if avPlayer.timeControlStatus == .playing && lastProgress - lastMetricsAt >= 1 {
                        let size = item.presentationSize
                        if status == .connecting && !layer.isReadyForDisplay {
                            // Audio-only channels never produce a video frame.
                            let hasVideo = size != .zero || item.tracks.contains {
                                $0.isEnabled && $0.assetTrack?.mediaType == .video
                            }
                            if hasVideo { continue }
                        }
                        lastMetricsAt = lastProgress
                        playing(size: size)
                        refreshAVMetrics(item)
                    }
                } else if status == .playing && ProcessInfo.processInfo.systemUptime - lastProgress > 12 {
                    fail("直播已停止，请重试或切换频道")
                    return
                }
            }
        }
    }

    private static func videoCodecName(_ format: CMFormatDescription) -> String {
        switch CMFormatDescriptionGetMediaSubType(format) {
        case kCMVideoCodecType_H264: return "H.264"
        case kCMVideoCodecType_HEVC: return "HEVC"
        default: return "视频"
        }
    }

    private func refreshAVMetrics(_ item: AVPlayerItem) {
        let time = item.currentTime()
        let bufferedRange = item.loadedTimeRanges.lazy.map(\.timeRangeValue)
            .first { $0.start <= time && time < $0.end }
        let remaining = bufferedRange.map { CMTimeGetSeconds($0.end - time) } ?? 0
        bufferDuration = remaining.isFinite ? max(0, remaining) : 0
        if let event = item.accessLog()?.events.last {
            let drops = Int(event.numberOfDroppedVideoFrames)
            if drops >= 0 { droppedFrames = drops }
            if event.indicatedBitrate.isFinite && event.indicatedBitrate > 0 { bitrate = event.indicatedBitrate }
        }
    }

    private func playing(size: CGSize) {
        if resolution != size { resolution = size }
        let elapsed = ProcessInfo.processInfo.systemUptime - startedAt
        if status != .playing {
            firstFrameMilliseconds = Int(elapsed * 1000)
            firstFrameTimeout?.cancel()
            status = .playing
        }
        playedSeconds = max(0, elapsed - Double(firstFrameMilliseconds) / 1000)
    }

    private func fail(_ message: String) {
        stop()
        deactivateAudio()
        status = .failed(message)
    }

    private func deactivateAudio() {
        if hasAudioSession {
            try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
            hasAudioSession = false
        }
    }

    private func stop(replacingAVItem: Bool = false) {
        generation += 1
        firstFrameTimeout?.cancel()
        firstFrameTimeout = nil
        poll?.cancel()
        poll = nil
        tsPlayer?.stop()
        tsPlayer = nil
        if !replacingAVItem {
            avPlayer.pause()
            avPlayer.replaceCurrentItem(with: nil)
            surface?.show(nil)
        }
        if resolution != .zero { resolution = .zero }
        videoCodec = "—"
        audioCodec = "—"
        frameRate = 0
        bitrate = 0
        droppedFrames = nil
        bufferDuration = 0
        playedSeconds = 0
        if audioUnavailable { audioUnavailable = false }
    }
}

final class PlayerSurface: UIView {
    private var mediaLayer: CALayer?

    func show(_ mediaLayer: CALayer?) {
        guard self.mediaLayer !== mediaLayer else { return }
        self.mediaLayer?.removeFromSuperlayer()
        self.mediaLayer = mediaLayer
        if let mediaLayer {
            layer.addSublayer(mediaLayer)
            mediaLayer.frame = bounds
        }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        mediaLayer?.frame = bounds
        CATransaction.commit()
    }
}

@MainActor
struct VideoSurface: UIViewRepresentable {
    let player: LivePlayer

    func makeCoordinator() -> LivePlayer { player }

    func makeUIView(context: Context) -> PlayerSurface {
        let view = PlayerSurface()
        view.backgroundColor = .black
        view.clipsToBounds = true
        player.attach(view)
        return view
    }

    func updateUIView(_ uiView: PlayerSurface, context: Context) {}

    static func dismantleUIView(_ uiView: PlayerSurface, coordinator: LivePlayer) {
        coordinator.detach(uiView)
    }
}


@MainActor
struct PlayerGestureSurface: UIViewRepresentable {
    let landscape: Bool
    var onTap: () -> Void
    var onDoubleTap: () -> Void
    var onLongPress: () -> Void
    var onSwipe: (Int) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeUIView(context: Context) -> UIView {
        let view = UIView()
        view.backgroundColor = .clear
        view.isAccessibilityElement = false
        let singleTap = UITapGestureRecognizer(target: context.coordinator,
                                               action: #selector(Coordinator.didTap))
        singleTap.delegate = context.coordinator
        view.addGestureRecognizer(singleTap)
        let doubleTap = UITapGestureRecognizer(target: context.coordinator,
                                               action: #selector(Coordinator.didDoubleTap))
        doubleTap.numberOfTapsRequired = 2
        doubleTap.isEnabled = landscape
        doubleTap.delegate = context.coordinator
        singleTap.require(toFail: doubleTap)
        view.addGestureRecognizer(doubleTap)
        let longPress = UILongPressGestureRecognizer(target: context.coordinator,
                                                      action: #selector(Coordinator.didLongPress(_:)))
        longPress.minimumPressDuration = 0.65
        longPress.isEnabled = landscape
        longPress.delegate = context.coordinator
        singleTap.require(toFail: longPress)
        doubleTap.require(toFail: longPress)
        view.addGestureRecognizer(longPress)
        let pan = UIPanGestureRecognizer(target: context.coordinator,
                                         action: #selector(Coordinator.didPan(_:)))
        pan.maximumNumberOfTouches = 1
        pan.delegate = context.coordinator
        view.addGestureRecognizer(pan)
        return view
    }

    func updateUIView(_ uiView: UIView, context: Context) {
        context.coordinator.parent = self
        for gesture in uiView.gestureRecognizers ?? [] {
            if gesture is UILongPressGestureRecognizer || (gesture as? UITapGestureRecognizer)?.numberOfTapsRequired == 2 {
                gesture.isEnabled = landscape
            }
        }
    }

    @MainActor
    final class Coordinator: NSObject, UIGestureRecognizerDelegate {
        var parent: PlayerGestureSurface

        init(_ parent: PlayerGestureSurface) { self.parent = parent }

        func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer,
                               shouldRecognizeSimultaneouslyWith otherGestureRecognizer: UIGestureRecognizer) -> Bool {
            !(gestureRecognizer is UITapGestureRecognizer && otherGestureRecognizer is UITapGestureRecognizer)
        }

        @objc func didTap() { parent.onTap() }
        @objc func didDoubleTap() { parent.onDoubleTap() }

        @objc func didLongPress(_ gesture: UILongPressGestureRecognizer) {
            if gesture.state == .began { parent.onLongPress() }
        }

        @objc func didPan(_ gesture: UIPanGestureRecognizer) {
            guard gesture.state == .ended else { return }
            let translation = gesture.translation(in: gesture.view)
            let horizontal = abs(translation.x) > abs(translation.y)
            guard !horizontal || !parent.landscape else { return }
            let distance = horizontal ? translation.x : translation.y
            guard abs(distance) > 60 else { return }
            parent.onSwipe(distance < 0 ? 1 : -1)
        }
    }
}
