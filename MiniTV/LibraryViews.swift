import MiniTVCore
import SwiftUI
import UniformTypeIdentifiers

@MainActor
struct ChannelScreen: View {
    private enum Filter: Hashable {
        case all, favorites, history, group(String)

        var title: String {
            switch self {
            case .all: "全部"
            case .favorites: "收藏"
            case .history: "最近"
            case .group(let name): name
            }
        }
    }

    @ObservedObject var library: LiveLibrary
    let select: (Channel) -> Void
    @Binding var isPresented: Bool
    @Environment(\.tint) private var tint
    @State private var filter: Filter = .all
    @State private var query = ""

    private var groups: [String] {
        var seen: Set<String> = []
        return library.channels.compactMap { seen.insert($0.group).inserted ? $0.group : nil }
    }

    private var channels: [Channel] {
        let filtered: [Channel]
        switch filter {
        case .all:
            filtered = library.channels
        case .favorites:
            filtered = library.channels.filter { library.favorites.contains($0.url) }
        case .history:
            filtered = library.history.compactMap { url in library.channels.first { $0.url == url } }
        case .group(let group):
            filtered = library.channels.filter { $0.group == group }
        }
        let search = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !search.isEmpty else { return filtered }
        return filtered.filter { $0.name.localizedCaseInsensitiveContains(search) || String($0.number) == search }
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 12) {
                Button { isPresented = false } label: {
                    Image(systemName: "xmark")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(.secondary)
                        .frame(width: 36, height: 36)
                        .background(PlayerPalette.card, in: Circle())
                }
                .accessibilityLabel("关闭频道列表")
                VStack(alignment: .leading, spacing: 3) {
                    Text(filter == .all ? "频道列表" : filter.title).font(.headline)
                    Text("\(channels.count) 个频道")
                        .font(.caption.monospacedDigit())
                        .foregroundStyle(.secondary)
                }
                Spacer(minLength: 6)
                TextField("搜索频道或频道号", text: $query)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .padding(.horizontal, 12)
                    .frame(width: 150, height: 38)
                    .background(PlayerPalette.card, in: RoundedRectangle(cornerRadius: 9))
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 10)

            HStack(spacing: 0) {
                ScrollView {
                    VStack(spacing: 3) {
                        filterButton(.all, icon: "list.bullet")
                        filterButton(.favorites, icon: "heart")
                        filterButton(.history, icon: "clock.arrow.circlepath")
                        ForEach(groups, id: \.self) { name in
                            filterButton(.group(name), icon: "square.stack.3d.up")
                        }
                    }
                    .padding(.horizontal, 8)
                    .padding(.vertical, 8)
                }
                .frame(width: 112)
                .background(Color.black.opacity(0.14))

                ScrollView {
                    LazyVStack(spacing: 2) {
                        ForEach(channels) { channel in channelRow(channel) }
                        if channels.isEmpty {
                            Text(query.isEmpty ? "此分组没有频道" : "没有匹配的频道")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                                .frame(maxWidth: .infinity, minHeight: 160)
                        }
                    }
                    .padding(8)
                }
            }
        }
        .foregroundStyle(.white)
        .background(PlayerPalette.panel)
    }

    private func filterButton(_ value: Filter, icon: String) -> some View {
        Button { filter = value } label: {
            Label(value.title, systemImage: icon)
                .font(.system(size: 13, weight: filter == value ? .semibold : .regular))
                .lineLimit(1)
                .frame(maxWidth: .infinity, minHeight: 40, alignment: .leading)
                .padding(.horizontal, 10)
                .background(filter == value ? PlayerPalette.active : .clear,
                            in: RoundedRectangle(cornerRadius: 8))
                .foregroundStyle(filter == value ? (tint ?? PlayerPalette.accent) : Color.white.opacity(0.72))
        }
        .buttonStyle(.plain)
    }

    private func channelRow(_ channel: Channel) -> some View {
        TimelineView(.periodic(from: .now, by: 30)) { timeline in
            channelRow(channel, at: timeline.date)
        }
    }

    private func channelRow(_ channel: Channel, at time: Date) -> some View {
        let schedule = library.programmes(for: channel)
        let current = schedule.last { $0.isOnAir(at: time) }
        let upcoming = Array(schedule.lazy.filter { $0.start > time }.prefix(2))
        let progress = current.map { programme in
            let duration = programme.end?.timeIntervalSince(programme.start) ?? 3600
            return min(max(time.timeIntervalSince(programme.start) / max(1, duration), 0), 1)
        } ?? 0

        return Button {
            select(channel)
            isPresented = false
        } label: {
            VStack(alignment: .leading, spacing: 5) {
                HStack(spacing: 11) {
                    channelLogo(channel)
                    VStack(alignment: .leading, spacing: 3) {
                        HStack(spacing: 7) {
                            Text(String(format: "%03d", channel.number))
                                .font(.system(size: 11, weight: .medium, design: .monospaced))
                                .foregroundStyle(tint ?? PlayerPalette.accent)
                            Text(channel.name)
                                .font(.system(size: 14, weight: library.channel?.id == channel.id ? .semibold : .regular))
                                .foregroundStyle(.white)
                                .lineLimit(1)
                            Spacer(minLength: 2)
                            if library.favorites.contains(channel.url) {
                                Image(systemName: "heart.fill")
                                    .font(.system(size: 11))
                                    .foregroundStyle(tint ?? PlayerPalette.accent)
                            }
                        }
                        HStack(spacing: 5) {
                            Text(channel.group).lineLimit(1)
                            if let current { Text("· \(current.title)").lineLimit(1) }
                        }
                        .font(.system(size: 11))
                        .foregroundStyle(.white.opacity(0.54))
                    }
                    if library.channel?.id == channel.id {
                        Image(systemName: "speaker.wave.2.fill")
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(tint ?? PlayerPalette.accent)
                            .accessibilityLabel("正在播放")
                    }
                }

                if library.channel?.id == channel.id {
                    if let current {
                        HStack(spacing: 7) {
                            Text("\(current.start.formatted(date: .omitted, time: .shortened))–\((current.end ?? current.start.addingTimeInterval(3600)).formatted(date: .omitted, time: .shortened))")
                                .font(.system(size: 9, design: .monospaced))
                                .foregroundStyle(.white.opacity(0.64))
                            GeometryReader { geometry in
                                ZStack(alignment: .leading) {
                                    Capsule().fill(Color.white.opacity(0.11))
                                    Capsule().fill(tint ?? PlayerPalette.accent)
                                        .frame(width: geometry.size.width * progress)
                                }
                            }
                            .frame(height: 3)
                        }
                    }
                    ForEach(upcoming, id: \.start) { programme in
                        HStack(spacing: 7) {
                            Text(programme.start, format: .dateTime.hour().minute())
                                .font(.system(size: 9, design: .monospaced))
                                .foregroundStyle(tint ?? PlayerPalette.accent)
                            Text(programme.title)
                                .font(.system(size: 10))
                                .foregroundStyle(.white.opacity(0.62))
                                .lineLimit(1)
                        }
                    }
                }
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 9)
            .background(library.channel?.id == channel.id ? PlayerPalette.active : .clear,
                        in: RoundedRectangle(cornerRadius: 9))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .contextMenu {
            Button {
                library.toggleFavorite(channel)
            } label: {
                Label(library.favorites.contains(channel.url) ? "取消收藏" : "收藏频道",
                      systemImage: library.favorites.contains(channel.url) ? "heart.slash" : "heart")
            }
        }
    }

    private func channelLogo(_ channel: Channel) -> some View {
        ZStack {
            RoundedRectangle(cornerRadius: 7).fill(PlayerPalette.card)
            if let logo = channel.logo {
                AsyncImage(url: logo) { image in
                    image.resizable().scaledToFit().padding(3)
                } placeholder: {
                    Image(systemName: "tv").foregroundStyle(.secondary)
                }
            } else {
                Text(String(channel.name.prefix(1)))
                    .font(.system(size: 13, weight: .bold))
                    .foregroundStyle(tint ?? PlayerPalette.accent)
            }
        }
        .frame(width: 40, height: 32)
        .accessibilityHidden(true)
    }
}

@MainActor
struct SettingsScreen: View {
    @ObservedObject var library: LiveLibrary
    @Binding var isPresented: Bool
    @State private var name = ""
    @State private var address = ""
    @State private var guideAddress = ""
    @State private var userAgent = ""
    @State private var referer = ""
    @State private var showFiles = false
    @State private var showError = false
    @State private var errorMessage = ""
    @State private var showRemoval = false
    @State private var sourceToRemove: PlaylistSource?

    private var themeTint: Color { PlayerTheme(rawValue: library.themeColor)?.accent ?? PlayerTheme.default.accent }

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Button { isPresented = false } label: {
                    Image(systemName: "chevron.down")
                        .font(.system(size: 15, weight: .semibold))
                        .frame(width: 38, height: 38)
                        .background(PlayerPalette.card, in: Circle())
                }
                Spacer()
                Text("设置").font(.headline)
                Spacer()
                Button("完成") { isPresented = false }
                    .font(.subheadline.weight(.semibold))
                    .frame(minWidth: 42)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 9)

            Form {
                Section("播放") {
                    Picker("主题色", selection: Binding(
                        get: { library.themeColor },
                        set: { library.setThemeColor($0) }
                    )) {
                        ForEach(PlayerTheme.allCases) { theme in
                            Text(theme.label).tag(theme.rawValue)
                        }
                    }
                }
                Section("网络") {
                    TextField("User-Agent", text: $userAgent, axis: .vertical)
                        .lineLimit(1...3)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    addressField("Referer（可选）", text: $referer)
                    Button("保存网络设置", action: saveNetworkSettings)
                }
                if !library.sources.isEmpty {
                    Section("直播源") {
                        ForEach(library.sources) { sourceRow($0) }
                        .disabled(library.editingSources)
                    }
                }
                Section("导入直播源") {
                    TextField("名称（可选）", text: $name)
                    addressField("M3U、M3U8 或 TXT 地址", text: $address)
                    Button("从地址导入", action: importAddress)
                        .disabled(address.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || library.editingSources)
                    Button("从文件导入") { showFiles = true }
                        .disabled(library.editingSources)
                }
                if library.editingSources { ProgressView("正在更新直播源…") }
                Section {
                    addressField("XMLTV 节目单地址", text: $guideAddress)
                    Button("保存节目单地址", action: saveGuideAddress)
                    Toggle("优先按频道名称匹配", isOn: $library.preferGuideName)
                    LabeledContent("状态", value: library.guideStatus)
                    Button("刷新节目单", action: library.refreshGuide)
                        .disabled(library.guideRequest == nil)
                } header: {
                    Text("节目")
                } footer: {
                    Text("地址留空时使用直播列表附带的节目单。")
                }
            }
            .scrollContentBackground(.hidden)
            .background(PlayerPalette.page)
            .tint(themeTint)
        }
        .foregroundStyle(.white)
        .background(PlayerPalette.page)
        .onAppear {
            guideAddress = library.guideAddress
            userAgent = library.userAgent
            referer = library.referer
        }
        .fileImporter(isPresented: $showFiles, allowedContentTypes: [
            .plainText,
            UTType(filenameExtension: "m3u") ?? .data,
            UTType(filenameExtension: "m3u8") ?? .data,
            UTType(filenameExtension: "gz") ?? .data
        ]) { result in
            do { importPlaylist(try result.get()) } catch { present(error) }
        }
        .alert("操作失败", isPresented: $showError) {
            Button("确定", role: .cancel) {}
        } message: {
            Text(errorMessage)
        }
        .confirmationDialog("删除直播源？", isPresented: $showRemoval, titleVisibility: .visible,
                            presenting: sourceToRemove) { source in
            Button("删除", role: .destructive) {
                Task {
                    do { try await library.removeSource(source) } catch { present(error) }
                }
            }
        } message: { source in Text(source.name) }
    }

    private func sourceRow(_ source: PlaylistSource) -> some View {
        HStack(spacing: 12) {
            Button {
                library.selectSource(source.id)
                isPresented = false
            } label: {
                HStack {
                    VStack(alignment: .leading, spacing: 3) {
                        Text(source.name).foregroundStyle(.primary)
                        Text("\(source.playlist.channels.count) 个频道")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    Spacer()
                    if source.id == library.activeSourceID {
                        Image(systemName: "checkmark").accessibilityLabel("当前直播源")
                    }
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.borderless)
            Menu {
                if let url = source.address {
                    Button { importPlaylist(url, refreshing: source) } label: {
                        Label("刷新", systemImage: "arrow.clockwise")
                    }
                }
                Button(role: .destructive) {
                    sourceToRemove = source
                    showRemoval = true
                } label: { Label("删除", systemImage: "trash") }
            } label: {
                Image(systemName: "ellipsis.circle")
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.borderless)
            .accessibilityLabel("管理\(source.name)")
        }
    }

    private func addressField(_ title: String, text: Binding<String>) -> some View {
        TextField(title, text: text)
            .keyboardType(.URL)
            .textContentType(.URL)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
    }

    private func importAddress() {
        guard let url = httpAddress(address) else { present(IPTVError.invalidAddress); return }
        importPlaylist(url)
    }

    private func importPlaylist(_ url: URL, refreshing source: PlaylistSource? = nil) {
        let enteredName = name
        Task {
            do {
                try await library.importSource(from: url, name: source?.name ?? enteredName, refreshing: source)
                if source == nil { isPresented = false }
            } catch {
                present(error)
            }
        }
    }

    private func saveGuideAddress() {
        do {
            try library.setGuideAddress(guideAddress)
            guideAddress = library.guideAddress
        } catch {
            present(error)
        }
    }

    private func saveNetworkSettings() {
        do {
            try library.setNetworkSettings(userAgent: userAgent, referer: referer)
        } catch {
            present(error)
        }
    }

    private func present(_ error: Error) {
        errorMessage = error.localizedDescription
        showError = true
    }
}

@MainActor
struct PlaybackDetails: View {
    @ObservedObject var library: LiveLibrary
    @ObservedObject var player: LivePlayer
    @Binding var isPresented: Bool
    var landscape: Bool
    @Environment(\.tint) private var tint

    var body: some View {
        TimelineView(.periodic(from: .now, by: 5)) { timeline in
            ScrollView {
                VStack(alignment: .leading, spacing: 10) {
                HStack {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("播放信息").font(.headline)
                        Text(library.channel.map { String(format: "%03d · %@ · %@", $0.number, $0.name, $0.group) } ?? "等待频道")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                    Spacer()
                    Button { isPresented = false } label: {
                        Image(systemName: "xmark")
                            .font(.system(size: 13, weight: .semibold))
                            .frame(width: 34, height: 34)
                            .background(PlayerPalette.card, in: Circle())
                    }
                    .accessibilityLabel("关闭播放信息")
                }
                .padding(.bottom, 2)
                LazyVGrid(columns: Array(repeating: GridItem(.flexible()), count: landscape ? 1 : 3), spacing: 6) {
                    detailCell("分辨率", resolutionLabel)
                    detailCell("编码", player.videoCodec)
                    detailCell("帧率", player.frameRate > 0 ? String(format: "%.1f fps", player.frameRate) : "—")
                    detailCell("码率", player.bitrate > 0 ? String(format: "%.1f Mbps", player.bitrate / 1_000_000) : "—")
                    detailCell("解码", player.status == .playing ? player.decoder : statusLabel)
                    detailCell("传输", library.channel?.playbackURL.scheme?.uppercased() ?? "—")
                    detailCell("音频", player.audioUnavailable ? "\(player.audioCodec) · 不可用" : player.audioCodec)
                    detailCell("时长", clockLabel(player.playedSeconds))
                    detailCell("解码器", player.status == .playing ? "iOS 系统媒体" : "—")
                    detailCell("起播", player.firstFrameMilliseconds >= 0 ? "\(player.firstFrameMilliseconds) ms" : "—")
                    detailCell("缓冲", player.status == .playing ? String(format: "%.1f s", player.bufferDuration) : "—")
                    detailCell("丢帧", player.droppedFrames.map(String.init) ?? "—")
                }
                if let channel = library.channel {
                    programmeRows(channel, at: timeline.date)
                }
                }
            .padding(.horizontal, 16)
            .padding(.top, 12)
            .padding(.bottom, 16)
            .frame(maxWidth: .infinity, alignment: .leading)
            .foregroundStyle(.white)
                .background(PlayerPalette.panel)
            }
        }
    }

    private var resolutionLabel: String {
        let size = player.resolution
        return size.width > 0 && size.height > 0 ? "\(Int(size.width)) × \(Int(size.height))" : "—"
    }

    private var statusLabel: String {
        switch player.status {
        case .idle: "待机"
        case .connecting: "连接中"
        case .playing: "硬件加速"
        case .failed: "播放失败"
        }
    }

    private func detailCell(_ title: String, _ value: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title)
                .font(.system(size: 10, weight: .medium))
                .foregroundStyle(.white.opacity(0.57))
            Text(value)
                .font(.system(size: 12, weight: .medium))
                .foregroundStyle(.white)
                .lineLimit(2)
                .minimumScaleFactor(0.8)
        }
        .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
        .padding(.horizontal, 9)
        .padding(.vertical, 5)
        .background(PlayerPalette.card, in: RoundedRectangle(cornerRadius: 8))
    }

    private func programmeRows(_ channel: Channel, at date: Date) -> some View {
        let schedule = library.programmes(for: channel)
        let current = schedule.last { $0.isOnAir(at: date) }
        let upcoming = Array(schedule.lazy.filter { $0.start > date }.prefix(4))
        VStack(alignment: .leading, spacing: 7) {
            HStack(spacing: 6) {
                Image(systemName: "dot.radiowaves.left.and.right")
                    .foregroundStyle(tint ?? PlayerPalette.accent)
                Text("节目")
                    .font(.system(size: 12, weight: .semibold))
                Spacer()
                Text(library.guideStatus)
                    .font(.system(size: 10))
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            }
            if let current {
                programmeLine("正在播", current.title, at: current.start)
            }
            ForEach(upcoming, id: \.start) { next in
                programmeLine("即将播", next.title, at: next.start)
            }
            if current == nil && upcoming.isEmpty {
                Text(schedule.isEmpty ? "该频道暂无节目单" : "节目单已播完")
                    .font(.system(size: 11))
                    .foregroundStyle(.secondary)
            }
        }
        .padding(10)
        .background(PlayerPalette.card, in: RoundedRectangle(cornerRadius: 8))
    }

    private func programmeLine(_ kind: String, _ title: String, at date: Date) -> some View {
        HStack(alignment: .top, spacing: 8) {
            Text(kind)
                .font(.system(size: 10, weight: .medium))
                .foregroundStyle(tint ?? PlayerPalette.accent)
                .frame(width: 40, alignment: .leading)
            Text(date, format: .dateTime.hour().minute())
                .font(.system(size: 10, design: .monospaced))
                .foregroundStyle(.secondary)
            Text(title)
                .font(.system(size: 11))
                .foregroundStyle(.white)
                .lineLimit(1)
        }
    }
}
