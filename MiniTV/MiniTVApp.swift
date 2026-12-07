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
            let size = geometry.size
            let safe = geometry.safeAreaInsets
            let landscape = size.width > size.height
            let videoWidth = landscape ? size.width + safe.leading + safe.trailing : size.width
            let videoHeight = landscape ? size.height + safe.top + safe.bottom : min(size.width * 9 / 16, size.height)

            ZStack(alignment: .top) {
                (landscape ? Color.black : PlayerPalette.page).ignoresSafeArea()

                if let channel = library.channel {
                    videoStage(landscape: landscape)
                        .frame(width: videoWidth, height: videoHeight)
                        .position(x: videoWidth / 2 - (landscape ? safe.leading : 0),
                                  y: videoHeight / 2 - (landscape ? safe.top : 0))
                        .allowsHitTesting(panel != .settings)

                    if landscape {
                        landscapeOverlay(channel, width: size.width)
                    } else {
                        VStack(spacing: 0) {
                            if let panel {
                                playerPanel(panel, landscape: false)
                                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
                                    .background(PlayerPalette.panel)
                                    .transition(.move(edge: .bottom).combined(with: .opacity))
                            } else if controlsVisible {
                                controls(channel)
                                    .transition(.move(edge: .bottom).combined(with: .opacity))
                            }
                        }
                        .padding(.top, videoHeight)
                    }

                    if panel == nil && player.audioUnavailable {
                        Label("当前音轨无法解码", systemImage: "speaker.slash")
                            .font(.caption)
                            .padding(8)
                            .background(.black.opacity(0.68), in: Capsule())
                            .padding(12)
                            .frame(maxWidth: .infinity, maxHeight: .infinity,
                                   alignment: landscape ? .topLeading : .bottomLeading)
                            .allowsHitTesting(false)
                    }
                } else {
                    emptyState
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .allowsHitTesting(panel != .settings)
                        .accessibilityHidden(panel == .settings)
                }

                if panel == .settings && (landscape || library.channel == nil) {
                    playerPanel(.settings, landscape: landscape)
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .transition(landscape ? .move(edge: .trailing) : .opacity)
                        .zIndex(1)
                }
            }
            .frame(width: size.width, height: size.height)
            .tint(landscape ? theme.landscapeAccent : theme.accent)
            .statusBarHidden(landscape)
            .persistentSystemOverlays(landscape ? .hidden : .visible)
            .animation(.easeInOut(duration: 0.18), value: panel)
            .task(id: controlsVisible && panel == nil ? controlsRevision : nil) {
                guard controlsVisible, panel == nil else { return }
                do { try await Task.sleep(for: .seconds(landscape ? 6 : 5)) } catch { return }
                if !Task.isCancelled { controlsVisible = false }
            }
            .task(id: queuedChannel?.id) {
                guard let target = queuedChannel else { return }
                do { try await Task.sleep(for: .milliseconds(320)) } catch { return }
                guard !Task.isCancelled else { return }
                queuedChannel = nil
                if library.channels.contains(target) { library.tune(target) }
            }
        }
        .task {
            await library.restore()
            player.updateRequestHeaders(library.streamHeaders)
        }
        .task(id: scenePhase == .background ? nil : library.guideLoadRequest) {
            if scenePhase != .background, let request = library.guideLoadRequest {
                await library.loadGuide(request)
            }
        }
        .onChange(of: library.activeSourceID) { _ in queuedChannel = nil }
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
            if phase == .background {
                queuedChannel = nil
                player.select(nil)
            }
            if phase == .active {
                player.updateRequestHeaders(library.streamHeaders)
                player.select(library.channel?.playbackURL)
            }
        }
    }

    @ViewBuilder
    private func landscapeOverlay(_ channel: Channel, width: CGFloat) -> some View {
        switch panel {
        case .channels:
            playerPanel(.channels, landscape: true)
                .frame(width: min(420, max(width * 0.43, min(320, width * 0.58))))
                .frame(maxHeight: .infinity)
                .background {
                    LandscapePalette.side(.leading)
                        .ignoresSafeArea(edges: [.top, .leading, .bottom])
                        .allowsHitTesting(false)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .transition(.move(edge: .leading))
        case .information:
            playerPanel(.information, landscape: true)
                .frame(width: min(340, max(width * 0.35, min(250, width / 2))))
                .frame(maxHeight: .infinity)
                .background {
                    LandscapePalette.side(.trailing)
                        .ignoresSafeArea(edges: [.top, .trailing, .bottom])
                        .allowsHitTesting(false)
                }
                .frame(maxWidth: .infinity, alignment: .trailing)
                .transition(.move(edge: .trailing))
        case nil where controlsVisible:
            landscapeControls(channel, width: width)
                .frame(maxHeight: .infinity, alignment: .bottom)
                .transition(.opacity)
        default:
            EmptyView()
        }
    }

    private func videoStage(landscape: Bool) -> some View {
        ZStack {
            VideoSurface(player: player)
                .accessibilityHidden(true)

            PlayerGestureSurface(
                verticalSwipesOnly: landscape,
                onTap: { tapVideo(landscape: landscape) },
                onDoubleTap: {
                    guard landscape, panel == nil || panel == .channels else { return }
                    togglePanel(.channels, landscape: landscape)
                },
                onLongPress: {
                    guard panel == nil || panel == .information else { return }
                    togglePanel(.information, landscape: landscape)
                },
                onSwipe: step
            )
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(controlsVisible ? "隐藏播放控制" : "显示播放控制")
            .accessibilityAddTraits(.isButton)
            .accessibilityAction { tapVideo(landscape: landscape) }
            .accessibilityAction(named: Text("上一频道")) { step(-1) }
            .accessibilityAction(named: Text("下一频道")) { step(1) }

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
                }
                .padding(14)
                .background(.black.opacity(0.86), in: RoundedRectangle(cornerRadius: 10))
                .padding(18)
            case .idle, .playing:
                EmptyView()
            }
        }
        .background(.black)
        .clipped()
        .accessibilityHidden(panel != nil)
    }

    private func tapVideo(landscape: Bool) {
        guard panel != .settings else { return }
        if panel != nil {
            panel = nil
            if !landscape { showControls() }
        } else {
            controlsVisible.toggle()
            controlsRevision += 1
        }
    }

    private func landscapeControls(_ channel: Channel, width: CGFloat) -> some View {
        HStack(spacing: 12) {
            LandscapeChannelLogo(channel: channel, width: 64)
            TimelineView(.periodic(from: .now, by: 30)) { timeline in
                let current = library.programmes(for: channel).last { $0.isOnAir(at: timeline.date) }
                VStack(alignment: .leading, spacing: 3) {
                    HStack(spacing: 8) {
                        Text(String(format: "%03d", channel.number))
                            .font(.system(size: 17, weight: .medium))
                            .monospacedDigit()
                            .foregroundStyle(.tint)
                            .fixedSize()
                        Text(channel.name)
                            .font(.system(size: 18, weight: .bold))
                            .layoutPriority(1)
                        Text(channel.group)
                            .foregroundStyle(LandscapePalette.secondary)
                            .frame(maxWidth: 88, alignment: .leading)
                    }
                    if let current {
                        Text("正在播  \(current.start.formatted(LandscapePalette.clock)) · \(current.title)")
                    } else {
                        Text(library.guideIsLoading ? "节目单加载中…" : "暂无在播节目")
                    }
                    Text(landscapeMetrics)
                        .foregroundStyle(LandscapePalette.secondary)
                        .monospacedDigit()
                }
                .font(.system(size: 13))
                .lineLimit(1)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            actionButtons(channel, landscape: true)
                .frame(width: min(344, max(184, width * 0.41)))
        }
        .foregroundStyle(LandscapePalette.text)
        .padding(.horizontal, 24)
        .padding(.top, 24)
        .padding(.bottom, 16)
        .background {
            LinearGradient(stops: [.init(color: .clear, location: 0),
                                   .init(color: LandscapePalette.shade.opacity(0.32), location: 0.40),
                                   .init(color: LandscapePalette.shade.opacity(0.40), location: 1)],
                           startPoint: .top, endPoint: .bottom)
                .ignoresSafeArea(edges: [.horizontal, .bottom])
                .allowsHitTesting(false)
        }
    }

    private var landscapeMetrics: String {
        guard player.status == .playing else { return statusText }
        var values: [String] = []
        if player.frameRate > 0 { values.append(String(format: "%.0f fps", player.frameRate)) }
        if player.videoCodec != "—" { values.append(player.videoCodec) }
        if player.bitrate > 0 { values.append(String(format: "%.1f Mbps", player.bitrate / 1_000_000)) }
        if player.bufferDuration > 0 { values.append(String(format: "缓冲 %.1f s", player.bufferDuration)) }
        return values.isEmpty ? "等待格式信息…" : values.joined(separator: " · ")
    }

    private func controls(_ channel: Channel) -> some View {
        let current = library.programmes(for: channel).last { $0.isOnAir(at: .now) }
        return VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .center, spacing: 11) {
                channelLogo(channel, size: 50)
                VStack(alignment: .leading, spacing: 5) {
                    HStack(alignment: .firstTextBaseline, spacing: 8) {
                        Text(String(format: "%03d", channel.number))
                            .font(.system(size: 12, design: .monospaced))
                            .foregroundStyle(theme.accent)
                        Text(channel.name)
                            .font(.system(size: 16, weight: .semibold))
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

            actionButtons(channel, landscape: false)
        }
        .padding(.horizontal, 16)
        .padding(.top, 12)
        .padding(.bottom, 10)
        .foregroundStyle(.white)
        .background(PlayerPalette.panel)
    }

    private func actionButtons(_ channel: Channel, landscape: Bool) -> some View {
        let favorite = library.favorites.contains(channel.url)
        return HStack(spacing: landscape ? 4 : 7) {
            action("频道", icon: landscape ? "list.bullet" : "list.bullet.rectangle", landscape: landscape) {
                togglePanel(.channels, landscape: landscape)
            }
            action(favorite && !landscape ? "已收藏" : "收藏", icon: favorite ? "heart.fill" : "heart",
                   isSelected: favorite, landscape: landscape) {
                library.toggleFavorite(channel)
                showControls()
            }
            action("信息", icon: landscape ? "info.circle.fill" : "info.circle", landscape: landscape) {
                togglePanel(.information, landscape: landscape)
            }
            action("设置", icon: landscape ? "gearshape.fill" : "gearshape", landscape: landscape) {
                togglePanel(.settings, landscape: landscape)
            }
        }
    }

    private func action(_ title: String, icon: String, isSelected: Bool = false,
                        landscape: Bool, perform: @escaping () -> Void) -> some View {
        let accent = landscape ? theme.landscapeAccent : theme.accent
        return Button(action: perform) {
            VStack(spacing: 4) {
                Image(systemName: icon)
                    .font(.system(size: landscape ? 20 : 18, weight: .medium))
                    .frame(height: 22)
                Text(title)
                    .font(.system(size: landscape ? 12 : 10, weight: isSelected && !landscape ? .semibold : .regular))
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity, minHeight: landscape ? 48 : 42)
            .foregroundStyle(isSelected ? accent : (landscape ? LandscapePalette.text : .white.opacity(0.76)))
            .background(isSelected && !landscape ? PlayerPalette.active : .clear, in: RoundedRectangle(cornerRadius: 9))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(title)
        .accessibilityAddTraits(isSelected ? .isSelected : [])
    }

    @ViewBuilder
    private func playerPanel(_ panel: Panel, landscape: Bool) -> some View {
        switch panel {
        case .channels:
            ChannelScreen(library: library, select: tune, isPresented: panelBinding(.channels), landscape: landscape)
        case .settings:
            SettingsScreen(library: library, isPresented: panelBinding(.settings), landscape: landscape)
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
                ChannelLogoImage(url: logo) {
                    Image(systemName: "tv").foregroundStyle(.secondary)
                }
                .padding(4)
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

    private func togglePanel(_ target: Panel, landscape: Bool) {
        if target == .channels || target == .settings { queuedChannel = nil }
        panel = panel == target ? nil : target
        if landscape { controlsVisible = false } else { showControls() }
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
