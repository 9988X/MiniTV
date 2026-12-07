import MiniTVCore
import SwiftUI

@main
@MainActor
struct MiniTVApp: App {
    var body: some Scene {
        WindowGroup {
            PlayerScreen()
                .preferredColorScheme(.dark)
        }
    }
}

@MainActor
private struct PlayerScreen: View {
    private enum Panel: String, Identifiable {
        case channels, settings, information
        var id: Self { self }
    }

    @StateObject private var library = LiveLibrary()
    @StateObject private var player = LivePlayer()
    @Environment(\.scenePhase) private var scenePhase
    @State private var panel: Panel?
    @State private var controlsVisible = true
    @State private var controlsRevision = 0

    var body: some View {
        GeometryReader { geometry in
            let landscape = geometry.size.width > geometry.size.height
            ZStack {
                Color.black.ignoresSafeArea()
                if let channel = library.channel {
                    VStack(spacing: 0) {
                        if !landscape { Spacer(minLength: 0) }
                        stage
                            .frame(height: landscape ? geometry.size.height : geometry.size.width * 9 / 16)
                            .overlay(alignment: .bottom) {
                                if landscape && controlsVisible {
                                    controls(channel)
                                        .background(.black.opacity(0.86))
                                }
                            }
                        if !landscape {
                            Spacer(minLength: 0)
                            if controlsVisible { controls(channel) }
                        }
                    }
                } else {
                    emptyState
                }
            }
            .task(id: landscape && controlsVisible && panel == nil && player.status == .playing ? controlsRevision : nil) {
                guard landscape, controlsVisible, panel == nil, player.status == .playing else { return }
                do { try await Task.sleep(for: .seconds(6)) } catch { return }
                if !Task.isCancelled { controlsVisible = false }
            }
        }
        .tint(Color(red: 0.30, green: 0.64, blue: 1))
        .task { await library.restore() }
        .task(id: scenePhase == .background ? nil : library.guideRequest) {
            if scenePhase != .background, let request = library.guideRequest { await library.loadGuide(request) }
        }
        .onChange(of: library.channel?.playbackURL) { url in
            if scenePhase != .background { player.select(url) }
            showControls()
        }
        .onChange(of: player.status) { status in
            if case .failed = status { showControls() }
        }
        .onChange(of: scenePhase) { phase in
            if phase == .background { player.select(nil) }
            if phase == .active { player.select(library.channel?.playbackURL) }
        }
        .sheet(item: $panel) { selection in
            switch selection {
            case .channels: ChannelScreen(library: library, select: tune)
            case .settings: SettingsScreen(library: library)
            case .information: PlaybackDetails(library: library, player: player)
            }
        }
    }

    private var stage: some View {
        ZStack {
            VideoSurface(player: player)
                .accessibilityHidden(true)
            Color.clear
                .contentShape(Rectangle())
                .onTapGesture { controlsVisible.toggle() }
                .gesture(DragGesture(minimumDistance: 30).onEnded { gesture in
                    let vertical = gesture.translation.height
                    if abs(vertical) > abs(gesture.translation.width) && abs(vertical) > 40 {
                        step(vertical < 0 ? 1 : -1)
                    }
                })
                .accessibilityElement()
                .accessibilityLabel(controlsVisible ? "隐藏播放控制" : "显示播放控制")
                .accessibilityAddTraits(.isButton)
                .accessibilityAction { controlsVisible.toggle() }
            switch player.status {
            case .connecting:
                ProgressView("正在连接直播…")
                    .padding(16)
                    .background(.black.opacity(0.8), in: RoundedRectangle(cornerRadius: 12))
                    .allowsHitTesting(false)
            case .failed(let message):
                VStack(spacing: 10) {
                    Text(message)
                        .multilineTextAlignment(.center)
                    Button("重试", action: retry)
                        .buttonStyle(.borderedProminent)
                }
                .padding(12)
                .background(.black.opacity(0.86), in: RoundedRectangle(cornerRadius: 12))
                .padding(.horizontal, 12)
            default:
                EmptyView()
            }
        }
        .clipped()
    }

    private var emptyState: some View {
        VStack(spacing: 16) {
            if let error = library.loadError {
                Text(error).font(.headline)
                Button("重试") { Task { await library.restore() } }
                    .buttonStyle(.borderedProminent)
            } else if library.ready {
                Image(systemName: "play.tv")
                    .font(.system(size: 42))
                    .foregroundStyle(.tint)
                    .accessibilityHidden(true)
                Text("MiniTV 直播").font(.title2.bold())
                Button { panel = .settings } label: { Label("导入直播源", systemImage: "plus") }
                    .buttonStyle(.borderedProminent)
            } else {
                ProgressView("正在读取直播源…")
            }
        }
        .multilineTextAlignment(.center)
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private func controls(_ channel: Channel) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .firstTextBaseline) {
                Text(channel.name)
                    .font(.headline)
                    .lineLimit(1)
                Spacer(minLength: 8)
                if player.status == .playing {
                    Label("直播中", systemImage: "circle.fill")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.red)
                }
            }
            if player.audioUnavailable {
                Label("系统无法解码当前音轨", systemImage: "speaker.slash")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            TimelineView(.periodic(from: .now, by: 30)) { timeline in
                let programme = library.programmes(for: channel).last { $0.isOnAir(at: timeline.date) }
                if let programme {
                    Label(programme.title, systemImage: "clock")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
            }
            HStack(spacing: 0) {
                control("频道列表", icon: "list.bullet.rectangle") { panel = .channels }
                control("上一频道", icon: "backward.end.fill") { step(-1) }
                control("下一频道", icon: "forward.end.fill") { step(1) }
                let favorite = library.favorites.contains(channel.url)
                control(favorite ? "取消收藏" : "收藏频道", icon: favorite ? "heart.fill" : "heart") {
                    library.toggleFavorite(channel)
                    showControls()
                }
                control("播放信息", icon: "info.circle") { panel = .information }
                control("设置", icon: "gearshape") { panel = .settings }
            }
        }
        .padding(.horizontal, 16)
        .padding(.top, 12)
        .padding(.bottom, 4)
    }

    private func control(_ label: String, icon: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: icon)
                .font(.title3)
                .frame(maxWidth: .infinity, minHeight: 44)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
    }

    private func showControls() {
        controlsVisible = true
        controlsRevision += 1
    }

    private func step(_ offset: Int) {
        library.step(offset)
        showControls()
    }

    private func tune(_ channel: Channel) {
        let sameURL = library.channel?.playbackURL == channel.playbackURL
        library.tune(channel)
        if sameURL { retry() }
    }

    private func retry() {
        if scenePhase != .background { player.select(library.channel?.playbackURL, retry: true) }
    }
}
