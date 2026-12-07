import AVFoundation
import MiniTVCore
import SwiftUI
import UIKit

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
        stop()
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
        decoder = LiveStreamInput.isNativeAsset(url) ? "AVFoundation" : "VideoToolbox"
        if !hasAudioSession {
            let audio = AVAudioSession.sharedInstance()
            try? audio.setCategory(.playback)
            hasAudioSession = (try? audio.setActive(true)) != nil
        }
        if LiveStreamInput.isNativeAsset(url) {
            startAVPlayer(url, generation: current)
        } else {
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
        let layer = AVPlayerLayer(player: avPlayer)
        layer.videoGravity = .resizeAspect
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
               let format = formats.first as? CMFormatDescription, generation == current {
                videoCodec = Self.codecName(format, video: true)
            }
            if let audioTracks = try? await asset.loadTracks(withMediaType: .audio),
               let audioTrack = audioTracks.first,
               let formats = try? await audioTrack.load(.formatDescriptions),
               let format = formats.first as? CMFormatDescription, generation == current {
                audioCodec = Self.codecName(format, video: false)
            }
            if let currentItem = avPlayer.currentItem {
                refreshAVMetrics(currentItem)
            }
        }
        avPlayer.play()
        poll = Task { [weak self, weak item] in
            var lastTime = CMTime.invalid
            var lastProgress = ProcessInfo.processInfo.systemUptime
            while !Task.isCancelled {
                do { try await Task.sleep(for: .milliseconds(250)) } catch { return }
                guard let self, let item, generation == current else { return }
                if item.status == .failed {
                    fail(item.error?.localizedDescription ?? LiveStreamError.unsupportedStream.localizedDescription)
                    return
                }
                let time = item.currentTime()
                if time.isNumeric && time != lastTime && item.status == .readyToPlay {
                    lastTime = time
                    lastProgress = ProcessInfo.processInfo.systemUptime
                    if avPlayer.timeControlStatus == .playing {
                        playing(size: item.presentationSize)
                        refreshAVMetrics(item)
                    }
                } else if status == .playing && ProcessInfo.processInfo.systemUptime - lastProgress > 12 {
                    fail("直播已停止，请重试或切换频道")
                    return
                }
            }
        }
    }

    private static func codecName(_ format: CMFormatDescription, video: Bool) -> String {
        let subtype = CMFormatDescriptionGetMediaSubType(format)
        if video {
            switch subtype {
            case kCMVideoCodecType_H264: return "H.264"
            case kCMVideoCodecType_HEVC: return "HEVC"
            default: return "视频"
            }
        }
        switch subtype {
        case kAudioFormatMPEG4AAC: return "AAC"
        case kAudioFormatMPEGLayer1: return "MP1"
        case kAudioFormatMPEGLayer2: return "MP2"
        case kAudioFormatMPEGLayer3: return "MP3"
        default: return "音频"
        }
    }

    private func refreshAVMetrics(_ item: AVPlayerItem) {
        playedSeconds = item.currentTime().seconds.isFinite ? max(0, item.currentTime().seconds) : 0
        bufferDuration = CMTimeGetSeconds(item.loadedTimeRanges.last?.timeRangeValue.end ?? .zero) - playedSeconds
        bufferDuration = max(0, bufferDuration)
        if let event = item.accessLog()?.events.last {
            droppedFrames = max(0, Int(event.numberOfDroppedVideoFrames))
            if event.observedBitrate.isFinite && event.observedBitrate > 0 { bitrate = event.observedBitrate }
        }
    }

    private func playing(size: CGSize) {
        if resolution != size { resolution = size }
        playedSeconds = ProcessInfo.processInfo.systemUptime - startedAt
        if status != .playing {
            firstFrameMilliseconds = Int(playedSeconds * 1000)
            firstFrameTimeout?.cancel()
            status = .playing
        }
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

    private func stop() {
        generation += 1
        firstFrameTimeout?.cancel()
        firstFrameTimeout = nil
        poll?.cancel()
        poll = nil
        tsPlayer?.stop()
        tsPlayer = nil
        avPlayer.pause()
        avPlayer.replaceCurrentItem(with: nil)
        surface?.show(nil)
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
        doubleTap.delegate = context.coordinator
        singleTap.delegate = context.coordinator
        singleTap.require(toFail: doubleTap)
        view.addGestureRecognizer(doubleTap)
        let longPress = UILongPressGestureRecognizer(target: context.coordinator,
                                                      action: #selector(Coordinator.didLongPress(_:)))
        longPress.minimumPressDuration = 0.65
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
            let distance = horizontal ? translation.x : translation.y
            guard abs(distance) >= 60 else { return }
            parent.onSwipe(distance < 0 ? 1 : -1)
        }
    }
}
