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
        case .default: Color(red: 77.0 / 255, green: 163.0 / 255, blue: 1)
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

@MainActor
private struct PlayerScreen: View {
    private enum Panel: Equatable {
        case channels, settings, information
    }

    @StateObject private var library: LiveLibrary
    @StateObject private var player: LivePlayer
    @Environment(\.scenePhase) private var scenePhase
    @State private var panel: Panel?
    @State private var controlsVisible = false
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
            let screenWidth = size.width + safe.leading + safe.trailing
            let screenHeight = size.height + safe.top + safe.bottom
            let landscape = screenWidth > screenHeight
            let videoHeight = landscape ? screenHeight : min(size.width * 9 / 16, size.height)
            let centeredTop = max(0, (screenHeight - videoHeight) / 2 - safe.top)
            let videoAtTop = panel == .channels || panel == .information
            let video = CGRect(x: landscape ? -safe.leading : 0,
                               y: landscape ? -safe.top : (videoAtTop ? 0 : centeredTop),
                               width: landscape ? screenWidth : size.width, height: videoHeight)

            ZStack(alignment: .top) {
                Color.black.ignoresSafeArea()

                if let channel = library.channel {
                    playbackStage(video: video, gestureArea: landscape ? video : CGRect(origin: .zero, size: size),
                                  landscape: landscape)
                        .allowsHitTesting(panel != .settings)
                        .accessibilityHidden(panel == .settings)

                    if landscape {
                        landscapeOverlay(channel, width: size.width)
                    } else {
                        let resolution = player.resolution
                        let pictureHeight = resolution.width > 0 && resolution.height > 0
                            ? min(videoHeight, size.width * resolution.height / resolution.width) : videoHeight
                        let pictureBottom = centeredTop + (videoHeight + pictureHeight) / 2
                        portraitOverlay(channel, videoHeight: videoHeight, pictureBottom: pictureBottom)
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

                if panel == .settings {
                    playerPanel(.settings, landscape: landscape)
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .transition(.move(edge: landscape ? .trailing : .bottom))
                        .zIndex(1)
                }
            }
            .frame(width: size.width, height: size.height)
            .tint(landscape ? theme.landscapeAccent : theme.accent)
            .statusBarHidden(landscape)
            .persistentSystemOverlays(landscape ? .hidden : .visible)
            .animation(.easeInOut(duration: 0.18), value: panel)
            .animation(landscape ? nil : .easeInOut(duration: 0.18), value: controlsVisible)
            .onChange(of: library.channel?.playbackURL) { url in
                if scenePhase != .background { player.select(url) }
                if landscape { showControls() }
            }
            .onChange(of: player.status) { status in
                if landscape, case .failed = status { showControls() }
            }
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
        .onChange(of: library.streamHeaders) { headers in
            player.updateRequestHeaders(headers)
            if scenePhase != .background {
                player.select(library.channel?.playbackURL, retry: library.channel != nil)
            }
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

    @ViewBuilder
    private func portraitOverlay(_ channel: Channel, videoHeight: CGFloat, pictureBottom: CGFloat) -> some View {
        switch panel {
        case .channels:
            PortraitSheet(label: "关闭频道列表", close: { panel = nil }) {
                playerPanel(.channels, landscape: false)
            }
            .transition(.move(edge: .bottom))
            .padding(.top, videoHeight)
        case .information:
            PortraitSheet(label: "关闭播放信息", close: { panel = nil }) {
                playerPanel(.information, landscape: false)
            }
            .transition(.move(edge: .bottom))
            .padding(.top, videoHeight)
        case nil where controlsVisible:
            PortraitSheet(label: "隐藏播放控制", close: { controlsVisible = false }) {
                portraitControls(channel)
            }
            .transition(.move(edge: .bottom))
            .padding(.top, pictureBottom)
        default:
            EmptyView()
        }
    }

    private func playbackStage(video: CGRect, gestureArea: CGRect, landscape: Bool) -> some View {
        ZStack {
            VideoSurface(player: player)
                .frame(width: video.width, height: video.height)
                .position(x: video.midX, y: video.midY)
                .allowsHitTesting(false)
                .accessibilityHidden(true)

            PlayerGestureSurface(
                landscape: landscape,
                onTap: tapPlayer,
                onDoubleTap: {
                    guard panel == nil || panel == .channels else { return }
                    togglePanel(.channels)
                },
                onLongPress: {
                    guard panel == nil || panel == .information else { return }
                    togglePanel(.information)
                },
                onSwipe: { step($0, landscape: landscape) }
            )
            .frame(width: gestureArea.width, height: gestureArea.height)
            .position(x: gestureArea.midX, y: gestureArea.midY)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(controlsVisible ? "隐藏播放控制" : "显示播放控制")
            .accessibilityAddTraits(.isButton)
            .accessibilityAction { tapPlayer() }
            .accessibilityAction(named: Text("上一频道")) { step(-1, landscape: landscape) }
            .accessibilityAction(named: Text("下一频道")) { step(1, landscape: landscape) }
            .accessibilityHidden(panel != nil)

            playbackStatus(landscape: landscape)
                .frame(width: video.width, height: video.height)
                .position(x: video.midX, y: video.midY)
        }
    }

    @ViewBuilder
    private func playbackStatus(landscape: Bool) -> some View {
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
                Button { retry(landscape: landscape) } label: {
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

    private func tapPlayer() {
        if panel == .settings { return }
        if panel != nil {
            panel = nil
        } else if controlsVisible {
            controlsVisible = false
        } else {
            showControls()
        }
    }

    private func landscapeControls(_ channel: Channel, width: CGFloat) -> some View {
        HStack(spacing: 12) {
            ChannelLogoView(channel: channel, width: 64)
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
                        Text("正在播  \(current.start.formatted(programmeClock)) · \(current.title)")
                    } else {
                        Text(library.guideIsLoading ? "节目单加载中…" : "暂无在播节目")
                    }
                    Text(playbackMetrics)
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

    private var playbackMetrics: String {
        guard player.status == .playing else { return statusText }
        var values: [String] = []
        if player.frameRate > 0 { values.append(String(format: "%.0f fps", player.frameRate)) }
        if player.videoCodec != "—" { values.append(player.videoCodec) }
        if player.bitrate > 0 { values.append(String(format: "%.1f Mbps", player.bitrate / 1_000_000)) }
        if player.bufferDuration > 0 { values.append(String(format: "缓冲 %.1f s", player.bufferDuration)) }
        return values.isEmpty ? "等待格式信息…" : values.joined(separator: " · ")
    }

    private func portraitControls(_ channel: Channel) -> some View {
        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 8) {
                    ChannelLogoView(channel: channel, width: 90)
                    TimelineView(.periodic(from: .now, by: 30)) { timeline in
                        let current = library.programmes(for: channel).last { $0.isOnAir(at: timeline.date) }
                        VStack(alignment: .leading, spacing: 3) {
                            HStack(spacing: 8) {
                                Text(channel.number, format: .number.grouping(.never))
                                    .monospacedDigit()
                                    .fixedSize()
                                Text(channel.name)
                                    .font(.system(size: 16, weight: .bold))
                                    .foregroundStyle(.white)
                                    .layoutPriority(1)
                                Text(channel.group)
                                    .frame(maxWidth: 112, alignment: .leading)
                            }
                            .frame(minHeight: 24)
                            if let current {
                                Text("正在播 \(current.start.formatted(programmeClock)) · \(current.title)")
                            } else {
                                Text(library.guideIsLoading ? "节目单加载中…" : "暂无在播节目")
                            }
                        }
                        .font(.system(size: 12))
                        .foregroundStyle(PortraitPalette.dim)
                        .lineLimit(1)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                }

                Text(playbackMetrics)
                    .font(.system(size: 12, design: .monospaced))
                    .foregroundStyle(PortraitPalette.secondary)
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
                    .frame(minHeight: 16, alignment: .leading)

                actionButtons(channel, landscape: false)
                    .padding(.top, 4)
            }
            .padding(.horizontal, 16)
            .padding(.bottom, 20)
        }
        .padding(.top, 26)
    }

    private func actionButtons(_ channel: Channel, landscape: Bool) -> some View {
        let favorite = library.favorites.contains(channel.url)
        return HStack(spacing: landscape ? 4 : 7) {
            action("频道", icon: "list.bullet", landscape: landscape) {
                togglePanel(.channels)
            }
            action("收藏", icon: favorite ? "heart.fill" : "heart",
                   isSelected: favorite, landscape: landscape) {
                library.toggleFavorite(channel)
                showControls()
            }
            action("信息", icon: "info.circle.fill", landscape: landscape) {
                togglePanel(.information)
            }
            action("设置", icon: "gearshape.fill", landscape: landscape) {
                togglePanel(.settings)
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
                    .font(.system(size: 12))
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity, minHeight: landscape ? 48 : 44)
            .foregroundStyle(isSelected ? accent : (landscape ? LandscapePalette.text : PortraitPalette.dim))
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
            ChannelScreen(library: library, select: { tune($0, landscape: landscape) },
                          isPresented: panelBinding(.channels), landscape: landscape)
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

    private var statusText: String {
        switch player.status {
        case .idle: "正在载入频道…"
        case .connecting: "正在连接"
        case .playing: "直播中"
        case .failed: "播放失败"
        }
    }

    private func togglePanel(_ target: Panel) {
        if target == .channels || target == .settings { queuedChannel = nil }
        controlsVisible = false
        panel = panel == target ? nil : target
    }

    private func showControls() {
        controlsVisible = true
        controlsRevision += 1
    }

    private func step(_ offset: Int, landscape: Bool) {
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
        if landscape { showControls() } else { controlsVisible = false }
    }

    private func tune(_ channel: Channel, landscape: Bool) {
        let retryCurrent = library.channel?.id == channel.id
        queuedChannel = nil
        library.tune(channel)
        if retryCurrent { retry(landscape: landscape) }
        if landscape { showControls() }
    }

    private func retry(landscape: Bool) {
        guard scenePhase != .background else { return }
        player.updateRequestHeaders(library.streamHeaders)
        player.select(library.channel?.playbackURL, retry: true)
        if landscape { showControls() }
    }
}
