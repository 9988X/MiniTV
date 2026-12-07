import MiniTVCore
import SwiftUI
import UIKit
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
    var landscape: Bool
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
        GeometryReader { geometry in
            VStack(alignment: .leading, spacing: landscape ? 6 : 0) {
                if landscape {
                    Text("频道列表")
                        .font(.system(size: 18, weight: .bold))
                        .accessibilityAddTraits(.isHeader)
                        .frame(height: 36)
                        .padding(.leading, 12)
                } else {
                    portraitHeader
                }
                HStack(spacing: landscape ? 8 : 0) {
                    groupList
                        .frame(width: landscape ? (max(0, geometry.size.width - 52) * 0.30) : 112)
                        .background(landscape ? .clear : Color.black.opacity(0.14))
                    channelList
                }
            }
            .padding(.leading, landscape ? 12 : 0)
            .padding(.trailing, landscape ? 32 : 0)
            .padding(.top, landscape ? 20 : 0)
            .padding(.bottom, landscape ? 16 : 0)
        }
        .foregroundStyle(landscape ? LandscapePalette.text : .white)
        .background(landscape ? .clear : PlayerPalette.panel)
        .overlay(alignment: .top) {
            if landscape {
                LandscapePanelHandle(label: "关闭频道列表", close: { isPresented = false })
            }
        }
    }

    private var portraitHeader: some View {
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
    }

    private var groupList: some View {
        ScrollView(showsIndicators: !landscape) {
            LazyVStack(spacing: landscape ? 0 : 3) {
                filterButton(.all, icon: "list.bullet")
                filterButton(.favorites, icon: "heart")
                filterButton(.history, icon: "clock.arrow.circlepath")
                ForEach(groups, id: \.self) { name in
                    filterButton(.group(name), icon: "square.stack.3d.up")
                }
            }
            .padding(landscape ? 0 : 8)
        }
    }

    private var channelList: some View {
        let filtered = channels
        return ScrollViewReader { scroll in
            ScrollView(showsIndicators: !landscape) {
                LazyVStack(spacing: 2) {
                    if filtered.isEmpty {
                        Text(query.isEmpty ? "此分组没有频道" : "没有匹配的频道")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .frame(maxWidth: .infinity, minHeight: 160)
                    }
                    ForEach(filtered) { channel in channelRow(channel) }
                }
                .padding(landscape ? 0 : 8)
            }
            .onAppear {
                if landscape { scrollToChannel(in: filtered, with: scroll) }
            }
            .onChange(of: filter) { _ in
                if landscape { scrollToChannel(in: filtered, with: scroll) }
            }
        }
    }

    private func scrollToChannel(in channels: [Channel], with scroll: ScrollViewProxy) {
        let anchor = channels.first { $0.id == library.channel?.id } ?? channels.first
        if let anchor { scroll.scrollTo(anchor.id, anchor: .top) }
    }

    private func filterButton(_ value: Filter, icon: String) -> some View {
        Button { filter = value } label: {
            Group {
                if landscape { Text(value.title) }
                else { Label(value.title, systemImage: icon) }
            }
            .font(.system(size: landscape ? 16 : 13, weight: filter == value ? .semibold : .regular))
            .lineLimit(landscape ? 2 : 1)
            .padding(.leading, 10)
            .padding(.trailing, 6)
            .frame(maxWidth: .infinity, minHeight: landscape ? 48 : 40, alignment: .leading)
            .background(!landscape && filter == value ? PlayerPalette.active : .clear,
                        in: RoundedRectangle(cornerRadius: 8))
            .foregroundStyle(filter == value ? AnyShapeStyle(.tint) : AnyShapeStyle(landscape ? LandscapePalette.text : .white.opacity(0.72)))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(filter == value ? .isSelected : [])
    }

    private func channelRow(_ channel: Channel) -> some View {
        TimelineView(.periodic(from: .now, by: landscape ? 1 : 30)) { timeline in
            channelRow(channel, at: timeline.date)
        }
    }

    private func channelRow(_ channel: Channel, at time: Date) -> some View {
        let schedule = library.programmes(for: channel)
        let current = schedule.last { $0.isOnAir(at: time) }
        let upcoming = Array(schedule.lazy.filter { $0.start > time }.prefix(landscape && current == nil ? 3 : 2))
        let progress = current.map { programme in
            let duration = programme.effectiveEnd.timeIntervalSince(programme.start)
            return min(max(time.timeIntervalSince(programme.start) / max(1, duration), 0), 1)
        } ?? 0

        let selected = library.channel?.id == channel.id
        let favorite = library.favorites.contains(channel.url)
        return Button {
            select(channel)
            isPresented = false
        } label: {
            Group {
                if landscape {
                    VStack(alignment: .leading, spacing: 0) {
                        HStack(spacing: 8) {
                            Text(String(format: "%03d", channel.number))
                                .font(.system(size: channel.number > 999 ? 13 : 16, weight: .medium))
                                .monospacedDigit()
                                .frame(width: 34, alignment: .leading)
                            LandscapeChannelLogo(channel: channel, width: 46)
                            Text(channel.name)
                                .font(.system(size: 17))
                                .lineLimit(2)
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        .foregroundStyle(selected ? AnyShapeStyle(.tint) : AnyShapeStyle(LandscapePalette.text))
                        .frame(minHeight: schedule.isEmpty ? 50 : 40)
                        if !schedule.isEmpty {
                            landscapeProgramme(current, upcoming: upcoming, progress: progress)
                                .padding(.bottom, 8)
                        }
                    }
                    .padding(.horizontal, 10)
                } else {
                    VStack(alignment: .leading, spacing: 5) {
                        HStack(spacing: 11) {
                            channelLogo(channel)
                            VStack(alignment: .leading, spacing: 3) {
                                HStack(spacing: 7) {
                                    Text(String(format: "%03d", channel.number))
                                        .font(.system(size: 11, weight: .medium, design: .monospaced))
                                        .foregroundStyle(.tint)
                                    Text(channel.name)
                                        .font(.system(size: 14, weight: selected ? .semibold : .regular))
                                        .lineLimit(1)
                                    Spacer(minLength: 2)
                                    if favorite {
                                        Image(systemName: "heart.fill")
                                            .font(.system(size: 11))
                                            .foregroundStyle(.tint)
                                    }
                                }
                                HStack(spacing: 5) {
                                    Text(channel.group).lineLimit(1)
                                    if let current { Text("· \(current.title)").lineLimit(1) }
                                }
                                .font(.system(size: 11))
                                .foregroundStyle(.white.opacity(0.54))
                            }
                            if selected {
                                Image(systemName: "speaker.wave.2.fill")
                                    .font(.system(size: 12, weight: .semibold))
                                    .foregroundStyle(.tint)
                                    .accessibilityLabel("正在播放")
                            }
                        }
                        if selected {
                            portraitProgramme(current, upcoming: upcoming, progress: progress)
                        }
                    }
                    .padding(.horizontal, 10)
                    .padding(.vertical, 9)
                    .background(selected ? PlayerPalette.active : .clear, in: RoundedRectangle(cornerRadius: 9))
                }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(selected ? .isSelected : [])
        .contextMenu {
            Button {
                library.toggleFavorite(channel)
            } label: {
                Label(favorite ? "取消收藏" : "收藏频道", systemImage: favorite ? "heart.slash" : "heart")
            }
        }
    }

    private func landscapeProgramme(_ current: Programme?, upcoming: [Programme], progress: Double) -> some View {
        VStack(alignment: .leading, spacing: 1) {
            if let current {
                HStack(spacing: 6) {
                    Text(programmeTimeRange(current))
                        .monospacedDigit()
                        .fixedSize()
                    Text(current.title).foregroundStyle(LandscapePalette.text)
                }
                progressBar(progress, track: Color.white.opacity(0.25))
                    .frame(height: 2)
                    .padding(.vertical, 3)
            } else if upcoming.isEmpty {
                Text("暂无在播节目")
            }
            ForEach(upcoming.indices, id: \.self) { index in
                let programme = upcoming[index]
                Text("\(programme.start.formatted(LandscapePalette.clock)) \(programme.title)")
            }
        }
        .font(.system(size: 11))
        .lineLimit(1)
        .foregroundStyle(LandscapePalette.secondary)
    }

    @ViewBuilder
    private func portraitProgramme(_ current: Programme?, upcoming: [Programme], progress: Double) -> some View {
        if let current {
            HStack(spacing: 7) {
                Text(programmeTimeRange(current))
                    .font(.system(size: 9, design: .monospaced))
                    .foregroundStyle(.white.opacity(0.64))
                progressBar(progress, track: Color.white.opacity(0.11))
                    .frame(height: 3)
            }
        }
        ForEach(upcoming.indices, id: \.self) { index in
            let programme = upcoming[index]
            HStack(spacing: 7) {
                Text(programme.start, format: .dateTime.hour().minute())
                    .font(.system(size: 9, design: .monospaced))
                    .foregroundStyle(.tint)
                Text(programme.title)
                    .font(.system(size: 10))
                    .foregroundStyle(.white.opacity(0.62))
                    .lineLimit(1)
            }
        }
    }

    private func programmeTimeRange(_ programme: Programme) -> String {
        "\(programme.start.formatted(LandscapePalette.clock))–\(programme.effectiveEnd.formatted(LandscapePalette.clock))"
    }

    private func progressBar(_ progress: Double, track: Color) -> some View {
        GeometryReader { geometry in
            ZStack(alignment: .leading) {
                Capsule().fill(track)
                Capsule().fill(.tint).frame(width: geometry.size.width * progress)
            }
        }
        .accessibilityHidden(true)
    }

    private func channelLogo(_ channel: Channel) -> some View {
        ZStack {
            RoundedRectangle(cornerRadius: 7).fill(PlayerPalette.card)
            if let logo = channel.logo {
                ChannelLogoImage(url: logo) {
                    Image(systemName: "tv").foregroundStyle(.secondary)
                }
                .padding(3)
            } else {
                Text(String(channel.name.prefix(1)))
                    .font(.system(size: 13, weight: .bold))
                    .foregroundStyle(.tint)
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
    var landscape: Bool
    @State private var name = ""
    @State private var address = ""
    @State private var guideAddress = ""
    @State private var userAgent = ""
    @State private var referer = ""
    @State private var showFiles = false
    @State private var showImport = false
    @State private var showImportFiles = false
    @State private var showImportError = false
    @State private var selectedPage: SettingsPage = .live
    @State private var logoCacheBytes = 0
    @State private var showError = false
    @State private var showEditError = false
    @State private var errorMessage = ""
    @State private var showRemoval = false
    @State private var sourceToRemove: PlaylistSource?
    @State private var editor: SettingsField?
    @State private var editValue = ""

    private enum SettingsPage: String, CaseIterable, Identifiable {
        case live = "直播", guide = "节目", playback = "播放", network = "网络", device = "设备", about = "关于"
        var id: String { rawValue }
        var icon: String {
            switch self {
            case .live: "list.bullet"
            case .guide: "clock.arrow.circlepath"
            case .playback: "play.fill"
            case .network: "wifi"
            case .device: "iphone"
            case .about: "info.circle"
            }
        }
    }

    private enum SettingsField: String, Identifiable {
        case guide = "节目单地址", userAgent = "User-Agent", referer = "Referer"
        var id: String { rawValue }

        var detail: String {
            switch self {
            case .guide: "留空则使用列表自带的地址；列表没写时可以在这里手动指定"
            case .userAgent: "运营商源常按 UA 下发不同清晰度"
            case .referer: "部分源要求带 Referer 才放行"
            }
        }

        var icon: String { self == .guide ? "list.bullet" : "wifi" }
    }

    private var theme: PlayerTheme { PlayerTheme(rawValue: library.themeColor) ?? .default }
    private var appVersion: String { Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "—" }

    var body: some View {
        Group {
            if landscape { landscapeSettings }
            else { portraitSettings }
        }
        .tint(landscape ? theme.landscapeAccent : theme.accent)
        .onAppear {
            guideAddress = library.guideAddress
            userAgent = library.userAgent
            referer = library.referer
            logoCacheBytes = ChannelLogoImageCache.byteCount
        }
        .sheet(isPresented: $showImport) { importSheet }
        .sheet(item: $editor) { field in editSheet(field) }
        .fileImporter(isPresented: $showFiles, allowedContentTypes: sourceFileTypes, onCompletion: importFile)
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

    private var landscapeSettings: some View {
        VStack(spacing: 0) {
            ZStack(alignment: .trailing) {
                Text(appVersion)
                    .font(.system(size: 13, design: .monospaced))
                    .foregroundStyle(LandscapePalette.secondary)
                    .padding(.trailing, 16)
                LandscapePanelHandle(label: "关闭设置", title: "设置", horizontal: true, close: { isPresented = false })
                    .frame(maxWidth: .infinity)
            }
            .frame(height: 46)
            .contentShape(Rectangle())
            .simultaneousGesture(DragGesture(minimumDistance: 24).onEnded { gesture in
                let movement = gesture.translation
                if movement.width >= 60 && movement.width > abs(movement.height) * 1.5 { isPresented = false }
            })

            HStack(alignment: .top, spacing: 12) {
                ScrollView(showsIndicators: false) {
                    LazyVStack(spacing: 0) {
                        ForEach(SettingsPage.allCases) { page in settingsNav(page) }
                    }
                    .padding(.top, 8)
                }
                .frame(minWidth: 100, idealWidth: 150, maxWidth: 150)

                ScrollView(showsIndicators: false) {
                    VStack(alignment: .leading, spacing: 0) {
                        Text(selectedPage.rawValue)
                            .font(.system(size: 14))
                            .foregroundStyle(.tint)
                            .accessibilityAddTraits(.isHeader)
                            .padding(.top, 12)
                            .padding(.bottom, 6)
                        settingsPage
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.bottom, 16)
                }
                .id(selectedPage)
            }
            .padding(.horizontal, 16)
        }
        .foregroundStyle(LandscapePalette.text)
        .background(LandscapePalette.shade.opacity(0.90).ignoresSafeArea())
    }

    private func settingsNav(_ page: SettingsPage) -> some View {
        let isSelected = selectedPage == page
        return Button { selectedPage = page } label: {
            HStack(spacing: 10) {
                Image(systemName: page.icon).frame(width: 20)
                Text(page.rawValue)
            }
            .font(.system(size: 16, weight: isSelected ? .semibold : .regular))
            .padding(.leading, 12)
            .frame(maxWidth: .infinity, minHeight: 48, alignment: .leading)
            .foregroundStyle(isSelected ? AnyShapeStyle(.tint) : AnyShapeStyle(LandscapePalette.text))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(isSelected ? .isSelected : [])
    }

    @ViewBuilder
    private var settingsPage: some View {
        switch selectedPage {
        case .live: sourceSettings
        case .guide: guideSettings
        case .playback: playbackSettings
        case .network: networkSettings
        case .device: deviceSettings
        case .about: aboutSettings
        }
    }

    private var sourceSettings: some View {
        VStack(spacing: 0) {
            Menu {
                ForEach(library.sources) { source in
                    Button {
                        library.selectSource(source.id)
                    } label: {
                        if source.id == library.activeSourceID { Label(source.name, systemImage: "checkmark") }
                        else { Text(source.name) }
                    }
                }
            } label: {
                settingsRow("切换直播源", icon: "list.bullet", value: library.activeSource.map {
                    "\($0.name) · \($0.playlist.channels.count) 个"
                } ?? "未导入")
            }
            .buttonStyle(.plain)
            .disabled(library.sources.isEmpty || library.editingSources)

            settingsButton("刷新直播源", icon: "list.bullet", detail: "重新拉取并解析",
                           value: library.editingSources ? "正在更新…" : "立即刷新") {
                if let source = library.activeSource, let url = source.address { importPlaylist(url, refreshing: source) }
            }
            .disabled(library.activeSource?.address == nil || library.editingSources)

            settingsButton("导入直播源", icon: "list.bullet", detail: "m3u / m3u8 / txt，支持局域网共享地址", value: "＋ 添加") {
                showImport = true
            }
            .disabled(library.editingSources)

            Menu {
                ForEach(library.sources) { source in
                    Button(source.name, role: .destructive) {
                        sourceToRemove = source
                        showRemoval = true
                    }
                }
            } label: {
                settingsRow("删除直播源", icon: "list.bullet", value: library.sources.isEmpty ? "暂无播放源" : "选择")
            }
            .buttonStyle(.plain)
            .disabled(library.sources.isEmpty || library.editingSources)

            settingsButton("清理频道台标缓存", icon: "internaldrive", detail: "清理后下次显示重新联网加载",
                           value: logoCacheBytes == 0 ? "无缓存" : ByteCountFormatter.string(fromByteCount: Int64(logoCacheBytes), countStyle: .file),
                           drawsDivider: false) {
                ChannelLogoImageCache.clear()
                logoCacheBytes = 0
            }
            .disabled(logoCacheBytes == 0)
        }
    }

    private var guideSettings: some View {
        VStack(spacing: 0) {
            editRow(.guide, value: guideAddressLabel)
            settingsRow("优先按频道名称匹配", icon: "gearshape.fill", detail: "先按名称模糊匹配，找不到时使用节目单频道 ID") {
                Text(library.preferGuideName ? "已开启" : "已关闭")
                    .font(.system(size: 13))
                    .foregroundStyle(library.preferGuideName ? AnyShapeStyle(.tint) : AnyShapeStyle(LandscapePalette.secondary))
                    .accessibilityHidden(true)
                Toggle("优先按频道名称匹配", isOn: $library.preferGuideName)
                    .labelsHidden()
            }
            settingsButton("立即更新", icon: "gearshape.fill", detail: library.guideUpdateLabel,
                           value: library.guideIsLoading ? "正在更新…" : "重新获取", action: library.refreshGuide)
                .disabled(library.guideRequest == nil || library.guideIsLoading)
            settingsButton("清理节目单缓存", icon: "internaldrive", detail: "清理后下次更新会重新下载",
                           value: library.guideHasData ? "清理" : "无缓存", action: library.clearGuideCache)
                .disabled(!library.guideHasData && !library.guideIsLoading)
            settingsRow("覆盖范围", icon: "gearshape.fill", value: library.guideCoverage)
            settingsRow("数据时间", icon: "gearshape.fill", value: library.guideDateRange, drawsDivider: false)
        }
    }

    private var guideAddressLabel: String {
        guard let url = library.guideRequest?.url, let host = url.host else { return "未提供" }
        return "\(library.guideAddress.isEmpty ? "列表自带" : "手动") · \(host)"
    }

    private var playbackSettings: some View {
        VStack(spacing: 0) {
            Menu {
                ForEach(PlayerTheme.allCases) { option in
                    Button {
                        library.setThemeColor(option.rawValue)
                    } label: {
                        if option == theme { Label(option.label, systemImage: "checkmark") }
                        else { Text(option.label) }
                    }
                }
            } label: {
                settingsRow("主题色", icon: "paintpalette.fill") {
                    Circle().fill(theme.landscapeAccent).frame(width: 12, height: 12)
                    Text(theme.label).font(.system(size: 13)).foregroundStyle(.tint)
                }
            }
            .buttonStyle(.plain)
            settingsRow("帧率匹配", icon: "slider.horizontal.3", detail: "显示刷新率由 iOS 管理", value: "系统管理")
            settingsRow("去隔行", icon: "slider.horizontal.3", detail: "处理方式取决于系统解码器与视频流", value: "系统解码", drawsDivider: false)
        }
    }

    private var networkSettings: some View {
        VStack(spacing: 0) {
            editRow(.userAgent, value: library.userAgent)
            editRow(.referer, value: library.referer.isEmpty ? "未设置" : library.referer, drawsDivider: false)
        }
    }

    private var deviceSettings: some View {
        VStack(spacing: 0) {
            settingsRow("机型", icon: "iphone", value: UIDevice.current.model)
            settingsRow("系统", icon: "iphone", value: "\(UIDevice.current.systemName) \(UIDevice.current.systemVersion)", drawsDivider: false)
        }
    }

    private var aboutSettings: some View {
        VStack(spacing: 0) {
            settingsRow("版本", icon: "info.circle", value: appVersion)
            settingsRow("播放内核", icon: "play.fill", value: "AVFoundation")
            settingsRow("源数量", icon: "list.bullet", value: "\(library.sources.count) 个列表 / \(library.channels.count) 个频道", drawsDivider: false)
        }
    }

    private func settingsButton(_ title: String, icon: String, detail: String? = nil, value: String,
                                drawsDivider: Bool = true, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            settingsRow(title, icon: icon, detail: detail, value: value, drawsDivider: drawsDivider)
        }
        .buttonStyle(.plain)
    }

    private func settingsRow(_ title: String, icon: String, detail: String? = nil, value: String,
                             drawsDivider: Bool = true) -> some View {
        settingsRow(title, icon: icon, detail: detail, drawsDivider: drawsDivider) {
            Text(value)
                .font(.system(size: 13))
                .foregroundStyle(LandscapePalette.secondary)
                .lineLimit(1)
                .frame(maxWidth: 150, alignment: .trailing)
        }
    }

    private func settingsRow<Accessory: View>(_ title: String, icon: String, detail: String? = nil,
                                               drawsDivider: Bool = true, @ViewBuilder accessory: () -> Accessory) -> some View {
        HStack(spacing: 16) {
            Image(systemName: icon)
                .font(.system(size: 17))
                .foregroundStyle(LandscapePalette.secondary)
                .frame(width: 22)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 5) {
                Text(title).font(.system(size: 16))
                if let detail {
                    Text(detail)
                        .font(.system(size: 12))
                        .foregroundStyle(LandscapePalette.secondary)
                        .lineLimit(2)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .layoutPriority(1)
            HStack(spacing: 8, content: accessory)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 6)
        .frame(minHeight: 56)
        .foregroundStyle(LandscapePalette.text)
        .contentShape(Rectangle())
        .overlay(alignment: .bottom) {
            if drawsDivider { Rectangle().fill(.white.opacity(0.07)).frame(height: 0.5) }
        }
    }

    private func editRow(_ field: SettingsField, value: String, drawsDivider: Bool = true) -> some View {
        settingsButton(field.rawValue, icon: field.icon, detail: field.detail, value: value, drawsDivider: drawsDivider) {
            switch field {
            case .guide: editValue = library.guideAddress
            case .userAgent: editValue = library.userAgent
            case .referer: editValue = library.referer
            }
            editor = field
        }
    }

    private func editSheet(_ field: SettingsField) -> some View {
        NavigationStack {
            Form {
                if field == .userAgent {
                    TextField(field.rawValue, text: $editValue, axis: .vertical)
                        .lineLimit(1...3)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                } else {
                    addressField(field.rawValue, text: $editValue)
                }
                Text(field.detail).font(.footnote).foregroundStyle(.secondary)
            }
            .navigationTitle(field.rawValue)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("取消") { editor = nil } }
                ToolbarItem(placement: .confirmationAction) { Button("保存") { saveEdit(field) } }
            }
            .alert("操作失败", isPresented: $showEditError) {
                Button("确定", role: .cancel) {}
            } message: { Text(errorMessage) }
        }
    }

    private func saveEdit(_ field: SettingsField) {
        do {
            switch field {
            case .guide: try library.setGuideAddress(editValue)
            case .userAgent: try library.setNetworkSettings(userAgent: editValue, referer: library.referer)
            case .referer: try library.setNetworkSettings(userAgent: library.userAgent, referer: editValue)
            }
            guideAddress = library.guideAddress
            userAgent = library.userAgent
            referer = library.referer
            editor = nil
        } catch {
            errorMessage = error.localizedDescription
            showEditError = true
        }
    }

    private var importSheet: some View {
        NavigationStack {
            Form {
                TextField("名称（可选）", text: $name)
                addressField("M3U、M3U8 或 TXT 地址", text: $address)
                Button("从地址导入", action: importAddress)
                    .disabled(address.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || library.editingSources)
                Button("从文件导入") { showImportFiles = true }
                    .disabled(library.editingSources)
                if library.editingSources { ProgressView("正在更新直播源…") }
            }
            .navigationTitle("导入直播源")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("完成") { showImport = false } } }
            .alert("操作失败", isPresented: $showImportError) {
                Button("确定", role: .cancel) {}
            } message: { Text(errorMessage) }
            .fileImporter(isPresented: $showImportFiles, allowedContentTypes: sourceFileTypes, onCompletion: importFile)
        }
        .presentationDetents([.medium, .large])
    }

    private var portraitSettings: some View {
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
        }
        .foregroundStyle(.white)
        .background(PlayerPalette.page)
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

    private var sourceFileTypes: [UTType] {
        [.plainText, UTType(filenameExtension: "m3u") ?? .data,
         UTType(filenameExtension: "m3u8") ?? .data, UTType(filenameExtension: "gz") ?? .data]
    }

    private func importFile(_ result: Result<URL, Error>) {
        do { importPlaylist(try result.get()) } catch { present(error) }
    }

    private func importAddress() {
        guard let url = httpAddress(address) else { present(IPTVError.invalidAddress); return }
        importPlaylist(url)
    }

    private func importPlaylist(_ url: URL, refreshing source: PlaylistSource? = nil) {
        let enteredName = name
        let closeAfterImport = !landscape || library.channel == nil
        Task {
            do {
                try await library.importSource(from: url, name: source?.name ?? enteredName, refreshing: source)
                if source == nil {
                    showImport = false
                    if closeAfterImport { isPresented = false }
                }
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
        if showImport { showImportError = true } else { showError = true }
    }
}

@MainActor
struct PlaybackDetails: View {
    @ObservedObject var library: LiveLibrary
    @ObservedObject var player: LivePlayer
    @Binding var isPresented: Bool
    var landscape: Bool

    var body: some View {
        Group {
            if landscape {
                landscapeDetails
            } else {
                portraitDetails
            }
        }
        .foregroundStyle(landscape ? LandscapePalette.text : .white)
    }

    private var landscapeDetails: some View {
        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: 0) {
                Text("播放信息")
                    .font(.system(size: 18, weight: .bold))
                    .frame(height: 36)
                    .accessibilityAddTraits(.isHeader)
                if let channel = library.channel {
                    HStack(spacing: 8) {
                        LandscapeChannelLogo(channel: channel, width: 64)
                        Text(channel.name)
                            .font(.system(size: 18, weight: .bold))
                            .foregroundStyle(.tint)
                            .lineLimit(2)
                    }
                    .padding(.vertical, 8)
                }
                if player.audioUnavailable {
                    Text("当前音轨无法解码")
                        .font(.system(size: 12))
                        .foregroundStyle(.orange)
                        .padding(.bottom, 4)
                }
                ForEach(metrics) { metric in
                    HStack(spacing: 12) {
                        Text(metric.title)
                            .font(.system(size: 13))
                            .foregroundStyle(LandscapePalette.secondary)
                            .fixedSize()
                        Text(metric.value)
                            .font(.system(size: 14))
                            .monospacedDigit()
                            .multilineTextAlignment(.trailing)
                            .frame(maxWidth: .infinity, alignment: .trailing)
                    }
                    .padding(.vertical, 4)
                    .frame(minHeight: 27)
                    .accessibilityElement(children: .combine)
                }
            }
            .padding(.leading, 40)
            .padding(.trailing, 24)
            .padding(.top, 20)
            .padding(.bottom, 16)
        }
        .overlay(alignment: .top) {
            LandscapePanelHandle(label: "关闭播放信息", close: { isPresented = false })
        }
    }

    private var portraitDetails: some View {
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
                    LazyVGrid(columns: Array(repeating: GridItem(.flexible()), count: 3), spacing: 6) {
                        ForEach(metrics) { metric in detailCell(metric.title, metric.value) }
                    }
                    if let channel = library.channel {
                        programmeRows(channel, at: timeline.date)
                    }
                }
                .padding(.horizontal, 16)
                .padding(.top, 12)
                .padding(.bottom, 16)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .background(PlayerPalette.panel)
        }
    }

    private struct Metric: Identifiable {
        let title: String
        let value: String
        var id: String { title }

        init(_ title: String, _ value: String) {
            self.title = title
            self.value = value
        }
    }

    private var metrics: [Metric] {
        let playing = player.status == .playing
        return [
            Metric("分辨率", resolutionLabel),
            Metric("编码", player.videoCodec),
            Metric("帧率", player.frameRate > 0 ? String(format: "%.1f fps", player.frameRate) : "—"),
            Metric("码率", player.bitrate > 0 ? String(format: "%.1f Mbps", player.bitrate / 1_000_000) : "—"),
            Metric("解码", playing ? "系统解码" : statusLabel),
            Metric("传输", transportLabel),
            Metric("音频", player.audioUnavailable ? "不可用" : player.audioCodec),
            Metric("时长", Duration.seconds(player.playedSeconds).formatted(.time(pattern: .minuteSecond))),
            Metric("解码器", playing ? player.decoder : "—"),
            Metric("起播", player.firstFrameMilliseconds >= 0 ? "\(player.firstFrameMilliseconds) ms" : "—"),
            Metric("缓冲", playing ? String(format: "%.1f s", player.bufferDuration) : "—"),
            Metric("丢帧", player.droppedFrames.map { String($0) } ?? "—")
        ]
    }

    private var transportLabel: String {
        guard let url = library.channel?.playbackURL else { return "—" }
        switch url.scheme?.lowercased() {
        case "rtsp": return "RTSP / TCP MPEG-TS"
        case "udp": return "UDP / MPEG-TS"
        case "rtp": return "RTP / MPEG-TS"
        default: return url.scheme?.uppercased() ?? "—"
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
        case .playing: "播放中"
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
        return VStack(alignment: .leading, spacing: 7) {
            HStack(spacing: 6) {
                Image(systemName: "dot.radiowaves.left.and.right")
                    .foregroundStyle(.tint)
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
                .foregroundStyle(.tint)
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
