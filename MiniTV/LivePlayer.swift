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

    private let avPlayer = AVPlayer()
    private var tsPlayer: NativeTSPlayer?
    private weak var surface: PlayerSurface?
    private var requestedURL: URL?
    private var generation = 0
    private var hasAudioSession = false
    private var poll: Task<Void, Never>?
    private var firstFrameTimeout: Task<Void, Never>?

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
        if !hasAudioSession {
            let audio = AVAudioSession.sharedInstance()
            try? audio.setCategory(.playback)
            hasAudioSession = (try? audio.setActive(true)) != nil
        }
        if LiveStreamInput.isNativeAsset(url) {
            startAVPlayer(url, generation: current)
        } else {
            let player = NativeTSPlayer(surface: surface) { [weak self] event in
                guard let self, generation == current else { return }
                switch event {
                case .playing(let size): playing(size: size)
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
        let item = AVPlayerItem(url: url)
        avPlayer.replaceCurrentItem(with: item)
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
                    if avPlayer.timeControlStatus == .playing { playing(size: item.presentationSize) }
                } else if status == .playing && ProcessInfo.processInfo.systemUptime - lastProgress > 12 {
                    fail("直播已停止，请重试或切换频道")
                    return
                }
            }
        }
    }

    private func playing(size: CGSize) {
        if resolution != size { resolution = size }
        if status != .playing {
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
