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

enum PlayerTheme: String, CaseIterable, Identifiable {
    case `default`, blue, green, purple, orange

    var id: String { rawValue }

    var label: String {
        switch self {
        case .default: "默认"
        case .blue: "海洋蓝"
        case .green: "翡翠绿"
        case .purple: "薰衣草紫"
        case .orange: "珊瑚橙"
        }
    }

    var accent: Color {
        switch self {
        case .default: Color(red: 0.588, green: 0.773, blue: 1)
        case .blue: Color(red: 0.412, green: 0.718, blue: 1)
        case .green: Color(red: 0.427, green: 0.867, blue: 0.694)
        case .purple: Color(red: 0.769, green: 0.655, blue: 1)
        case .orange: Color(red: 1, green: 0.678, blue: 0.541)
        }
    }

    var landscapeAccent: Color {
        self == .default ? Color(red: 0.941, green: 0.906, blue: 0.553) : accent
    }
}

enum PlayerPalette {
    static let page = Color(red: 0.051, green: 0.067, blue: 0.09)
    static let panel = Color(red: 0.071, green: 0.086, blue: 0.114)
    static let card = Color(red: 0.11, green: 0.133, blue: 0.169)
    static let accent = Color(red: 0.588, green: 0.773, blue: 1)
    static let active = Color(red: 0.141, green: 0.302, blue: 0.639).opacity(0.34)
    static let divider = Color.white.opacity(0.08)
}

@MainActor
private struct PlayerScreen: View {
    private enum Panel: Equatable {
        case channels, settings, information
    }

    @StateObject private var library: LiveLibrary
    @StateObject private var player: LivePlayer
    @Environment(\.scenePhase) private var scenePhase
    @State private var panel: Panel?
    @State private var controlsVisible = true
    @State private var controlsRevision = 0
    @State private var queuedChannel: Channel?

    init() {
        let library = LiveLibrary()
        _library = StateObject(wrappedValue: library)
        _player = StateObject(wrappedValue: LivePlayer(requestHeaders: library.streamHeaders))
    }

    private var theme: PlayerTheme { PlayerTheme(rawValue: library.themeColor) ?? .default }

    var body: some View {
        GeometryReader { geometry in
            let landscape = geometry.size.width > geometry.size.height
            let videoHeight = min(geometry.size.width * 9 / 16, geometry.size.height)

            ZStack {
                PlayerPalette.page.ignoresSafeArea()

                if let channel = library.channel {
                    VStack(spacing: 0) {
                        videoStage(channel, landscape: landscape)
                            .frame(maxWidth: .infinity)
                            .frame(height: landscape ? geometry.size.height : videoHeight)

                        if !landscape {
                            if let panel {
                                playerPanel(panel, landscape: false)
                                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
                                    .background(PlayerPalette.panel)
                                    .transition(.move(edge: .bottom).combined(with: .opacity))
                            } else if controlsVisible {
                                controls(channel, landscape: false)
                                    .background(PlayerPalette.panel)
                                    .transition(.move(edge: .bottom).combined(with: .opacity))
                            } else {
                                Spacer(minLength: 0)
                            }
                        }
                    }
                    .frame(width: geometry.size.width, height: geometry.size.height)
                    .overlay(alignment: .bottom) {
                        if landscape && controlsVisible && panel == nil {
                            controls(channel, landscape: true)
                                .background {
                                    LinearGradient(colors: [.clear, .black.opacity(0.86)],
                                                   startPoint: .top, endPoint: .bottom)
                                    .ignoresSafeArea(edges: .bottom)
                                }
                                .transition(.move(edge: .bottom).combined(with: .opacity))
                        }
                    }
                    .overlay(alignment: .leading) {
                        if landscape, panel == .channels {
                            playerPanel(.channels, landscape: true)
                                .frame(width: min(max(geometry.size.width * 0.43, 320),
                                                  min(geometry.size.width * 0.58, 420)))
                                .frame(maxHeight: .infinity)
                                .transition(.move(edge: .leading).combined(with: .opacity))
                                .zIndex(1)
                        }
                    }
                    .overlay(alignment: .trailing) {
                        if landscape, panel == .information {
                            playerPanel(.information, landscape: true)
                                .frame(width: min(max(geometry.size.width * 0.35, 300),
                                                  min(geometry.size.width * 0.5, 360)))
                                .frame(maxHeight: .infinity)
                                .transition(.move(edge: .trailing).combined(with: .opacity))
                                .zIndex(1)
                        }
                    }
                    .overlay {
                        if landscape, panel == .settings {
                            playerPanel(.settings, landscape: true)
                                .frame(maxWidth: .infinity, maxHeight: .infinity)
                                .transition(.opacity)
                                .zIndex(2)
                        }
                    }
                    .overlay {
                        if panel == nil, let status = secondaryStatus {
                            Text(status)
                                .font(.system(size: 11, weight: .medium))
                                .foregroundStyle(.white.opacity(0.8))
                                .padding(.horizontal, 11)
                                .padding(.vertical, 8)
                                .background(.black.opacity(0.68), in: Capsule())
                                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: landscape ? .topLeading : .bottomLeading)
                                .padding(12)
                                .allowsHitTesting(false)
                        }
                    }
                    .animation(.easeInOut(duration: 0.22), value: panel)
                } else {
                    emptyState
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                }

                if library.channel == nil && panel == .settings {
                    playerPanel(.settings, landscape: landscape)
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .background(PlayerPalette.page)
                        .transition(.opacity)
                        .zIndex(2)
                }
            }
            .tint(landscape ? theme.landscapeAccent : theme.accent)
            .statusBarHidden(landscape)
            .persistentSystemOverlays(landscape ? .hidden : .visible)
            .task(id: landscape && controlsVisible && panel == nil ? controlsRevision : nil) {
                guard landscape, controlsVisible, panel == nil else { return }
                do { try await Task.sleep(for: .seconds(6)) } catch { return }
                if !Task.isCancelled { controlsVisible = false }
            }
            .task(id: !landscape && controlsVisible && panel == nil ? controlsRevision : nil) {
                guard !landscape, controlsVisible, panel == nil else { return }
                do { try await Task.sleep(for: .seconds(5)) } catch { return }
                if !Task.isCancelled { controlsVisible = false }
            }
            .task(id: queuedChannel?.id) {
                guard let target = queuedChannel else { return }
                do { try await Task.sleep(for: .milliseconds(320)) } catch { return }
                guard !Task.isCancelled else { return }
                library.tune(target)
                queuedChannel = nil
            }
        }
        .tint(theme.accent)
        .task {
            await library.restore()
            player.updateRequestHeaders(library.streamHeaders)
        }
        .task(id: scenePhase == .background ? nil : library.guideRequest) {
            if scenePhase != .background, let request = library.guideRequest {
                await library.loadGuide(request)
            }
        }
        .onChange(of: library.channel?.playbackURL) { url in
            if scenePhase != .background { player.select(url) }
            showControls()
        }
        .onChange(of: library.streamHeaders) { headers in
            player.updateRequestHeaders(headers)
            if scenePhase != .background {
                player.select(library.channel?.playbackURL, retry: library.channel != nil)
            }
        }
        .onChange(of: player.status) { status in
            if case .failed = status { showControls() }
        }
        .onChange(of: scenePhase) { phase in
            if phase == .background { player.select(nil) }
            if phase == .active {
                player.updateRequestHeaders(library.streamHeaders)
                player.select(library.channel?.playbackURL)
            }
        }
    }

    private var secondaryStatus: String? {
        player.audioUnavailable ? "当前音轨无法解码" : nil
    }

    private func videoStage(_ channel: Channel, landscape: Bool) -> some View {
        ZStack {
            VideoSurface(player: player)
                .accessibilityHidden(true)

            PlayerGestureSurface(
                onTap: {
                    guard panel != .settings else { return }
                    if panel != nil {
                        panel = nil
                        showControls()
                    } else {
                        controlsVisible.toggle()
                        controlsRevision += 1
                    }
                },
                onDoubleTap: {
                    guard landscape, panel != .settings else { return }
                    togglePanel(.channels)
                },
                onLongPress: {
                    guard panel == nil || panel == .information else { return }
                    togglePanel(.information)
                },
                onSwipe: { offset in
                    guard panel == nil else { return }
                    step(offset)
                }
            )
            .accessibilityHidden(true)

            switch player.status {
            case .connecting:
                ProgressView("正在连接直播…")
                    .padding(.horizontal, 16)
                    .padding(.vertical, 13)
                    .background(.black.opacity(0.79), in: RoundedRectangle(cornerRadius: 11))
                    .allowsHitTesting(false)
            case .failed(let message):
                VStack(spacing: 10) {
                    Text(message)
                        .font(.system(size: 13))
                        .multilineTextAlignment(.center)
                        .lineLimit(5)
                    Button(action: retry) {
                        Label("重试当前频道", systemImage: "arrow.clockwise")
                            .font(.system(size: 13, weight: .semibold))
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(theme.accent)
                }
                .padding(14)
                .background(.black.opacity(0.86), in: RoundedRectangle(cornerRadius: 10))
                .padding(18)
            case .idle, .playing:
                EmptyView()
            }

            if landscape && panel == nil && controlsVisible {
                HStack(spacing: 11) {
                    channelLogo(channel, size: 53)
                    VStack(alignment: .leading, spacing: 4) {
                        Text(String(format: "%03d  %@", channel.number, channel.name))
                            .font(.system(size: 16, weight: .semibold))
                            .foregroundStyle(theme.landscapeAccent)
                            .lineLimit(1)
                        Text(channel.group)
                            .font(.system(size: 11))
                            .foregroundStyle(.white.opacity(0.68))
                            .lineLimit(1)
                    }
                    Spacer()
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                .padding(.leading, 25)
                .padding(.top, 22)
                .allowsHitTesting(false)
            }
        }
        .background(.black)
        .clipped()
    }

    @ViewBuilder
    private func controls(_ channel: Channel, landscape: Bool) -> some View {
        let current = library.programmes(for: channel).last { $0.isOnAir(at: .now) }
        VStack(alignment: .leading, spacing: landscape ? 8 : 10) {
            HStack(alignment: .center, spacing: 11) {
                if !landscape { channelLogo(channel, size: 50) }
                VStack(alignment: .leading, spacing: 5) {
                    HStack(alignment: .firstTextBaseline, spacing: 8) {
                        if !landscape {
                            Text(String(format: "%03d", channel.number))
                                .font(.system(size: 12, design: .monospaced))
                                .foregroundStyle(theme.accent)
                        }
                        Text(channel.name)
                            .font(.system(size: landscape ? 18 : 16, weight: .semibold))
                            .foregroundStyle(.white)
                            .lineLimit(1)
                        Text(channel.group)
                            .font(.system(size: 11))
                            .foregroundStyle(.white.opacity(0.56))
                            .lineLimit(1)
                    }
                    if let current {
                        HStack(spacing: 6) {
                            Text("正在播")
                                .foregroundStyle(theme.landscapeAccent)
                            Text(current.title)
                                .foregroundStyle(.white.opacity(0.82))
                                .lineLimit(1)
                            Spacer(minLength: 4)
                            if current.end != nil {
                                Text(current.start, style: .time)
                                    .font(.system(size: 10, design: .monospaced))
                                    .foregroundStyle(.white.opacity(0.6))
                            }
                        }
                        .font(.system(size: 11))
                    }
                    HStack(spacing: 7) {
                        Label {
                            Text(player.status == .playing ? "直播中" : statusText)
                        } icon: {
                            Image(systemName: player.status == .playing ? "circle.fill" : "dot.radiowaves.left.and.right")
                                .foregroundStyle(player.status == .playing ? .red : theme.accent)
                        }
                        if player.resolution.width > 0 {
                            Text("· \(Int(player.resolution.width)) × \(Int(player.resolution.height))")
                        }
                        if player.frameRate > 0 { Text("· \(Int(player.frameRate.rounded())) fps") }
                        if player.bitrate > 0 { Text("· \(String(format: "%.1f", player.bitrate / 1_000_000)) Mbps") }
                    }
                    .font(.system(size: 10, design: .monospaced))
                    .foregroundStyle(.white.opacity(0.63))
                }
                Spacer(minLength: 8)
            }

            HStack(spacing: landscape ? 5 : 7) {
                action("频道", icon: "list.bullet.rectangle", landscape: landscape) {
                    togglePanel(.channels)
                }
                action(library.favorites.contains(channel.url) ? "已收藏" : "收藏",
                       icon: library.favorites.contains(channel.url) ? "heart.fill" : "heart",
                       isSelected: library.favorites.contains(channel.url), landscape: landscape) {
                    library.toggleFavorite(channel)
                    showControls()
                }
                action("信息", icon: "info.circle", landscape: landscape) {
                    panel = .information
                }
                action("设置", icon: "gearshape", landscape: landscape) {
                    panel = .settings
                }
            }
        }
        .padding(.horizontal, landscape ? 24 : 16)
        .padding(.top, landscape ? 30 : 12)
        .padding(.bottom, landscape ? 18 : 10)
        .foregroundStyle(.white)
        .background(landscape ? .clear : PlayerPalette.panel)
    }

    private func action(_ title: String, icon: String, isSelected: Bool = false,
                        landscape: Bool, perform: @escaping () -> Void) -> some View {
        let accent = landscape ? theme.landscapeAccent : theme.accent
        return Button(action: perform) {
            VStack(spacing: 4) {
                Image(systemName: icon)
                    .font(.system(size: landscape ? 19 : 18, weight: .medium))
                    .frame(height: 22)
                Text(title)
                    .font(.system(size: 10, weight: isSelected ? .semibold : .regular))
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity, minHeight: landscape ? 44 : 42)
            .foregroundStyle(isSelected ? accent : .white.opacity(0.76))
            .background(isSelected ? PlayerPalette.active : .clear, in: RoundedRectangle(cornerRadius: 9))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(title)
    }

    @ViewBuilder
    private func playerPanel(_ panel: Panel, landscape: Bool) -> some View {
        switch panel {
        case .channels:
            ChannelScreen(library: library, select: tune, isPresented: panelBinding(.channels))
        case .settings:
            SettingsScreen(library: library, isPresented: panelBinding(.settings))
        case .information:
            PlaybackDetails(library: library, player: player, isPresented: panelBinding(.information), landscape: landscape)
        }
    }

    private func panelBinding(_ expected: Panel) -> Binding<Bool> {
        Binding(
            get: { panel == expected },
            set: { if !$0 && panel == expected { panel = nil } }
        )
    }

    private var emptyState: some View {
        VStack(spacing: 15) {
            if let error = library.loadError {
                Text(error).font(.headline)
                Button("重试读取") { Task { await library.restore() } }
                    .buttonStyle(.borderedProminent)
            } else if library.ready {
                Image(systemName: "play.tv")
                    .font(.system(size: 39, weight: .light))
                    .foregroundStyle(theme.accent)
                Text("MiniTV 直播").font(.title2.weight(.semibold))
                Text("导入直播源后，频道会直接显示在播放页。")
                    .font(.system(size: 13))
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                Button { panel = .settings } label: {
                    Label("导入直播源", systemImage: "plus")
                        .frame(minWidth: 145)
                }
                .buttonStyle(.borderedProminent)
                .tint(theme.accent)
            } else {
                ProgressView("正在读取直播源…")
            }
        }
        .multilineTextAlignment(.center)
        .padding(24)
    }

    private func channelLogo(_ channel: Channel, size: CGFloat) -> some View {
        ZStack {
            RoundedRectangle(cornerRadius: 9).fill(PlayerPalette.card)
            if let logo = channel.logo {
                AsyncImage(url: logo) { image in
                    image.resizable().scaledToFit().padding(4)
                } placeholder: {
                    Image(systemName: "tv").foregroundStyle(.secondary)
                }
            } else {
                Text(String(channel.name.prefix(1)))
                    .font(.system(size: 18, weight: .bold))
                    .foregroundStyle(theme.accent)
            }
        }
        .frame(width: size, height: size * 0.66)
        .accessibilityHidden(true)
    }

    private var statusText: String {
        switch player.status {
        case .idle: "正在载入频道…"
        case .connecting: "正在连接"
        case .playing: "直播中"
        case .failed: "播放失败"
        }
    }

    private func togglePanel(_ target: Panel) {
        withAnimation(.easeInOut(duration: 0.22)) {
            panel = panel == target ? nil : target
        }
        showControls()
    }

    private func showControls() {
        controlsVisible = true
        controlsRevision += 1
    }

    private func step(_ offset: Int) {
        guard panel == nil else { return }
        let channels = library.channels
        guard !channels.isEmpty else {
            panel = .settings
            return
        }
        let starting = queuedChannel ?? library.channel
        let index = starting.flatMap { current in channels.firstIndex { $0.id == current.id } } ?? 0
        let next = (index + offset + channels.count) % channels.count
        queuedChannel = channels[next]
        showControls()
    }

    private func tune(_ channel: Channel) {
        let retryCurrent = library.channel?.id == channel.id
        queuedChannel = nil
        library.tune(channel)
        if retryCurrent { retry() }
        showControls()
    }

    private func retry() {
        guard scenePhase != .background else { return }
        player.updateRequestHeaders(library.streamHeaders)
        player.select(library.channel?.playbackURL, retry: true)
        showControls()
    }
}
