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

    private var groups: [String] {
        var seen: Set<String> = []
        return library.channels.compactMap { seen.insert($0.group).inserted ? $0.group : nil }
    }

    private var channels: [Channel] {
        switch filter {
        case .all: library.channels
        case .favorites: library.channels.filter { library.favorites.contains($0.url) }
        case .history: library.history.compactMap { url in library.channels.first { $0.url == url } }
        case .group(let group): library.channels.filter { $0.group == group }
        }
    }

    var body: some View {
        GeometryReader { geometry in
            VStack(alignment: .leading, spacing: landscape ? 6 : 0) {
                Text(landscape ? "频道列表" : "频道")
                    .font(.system(size: landscape ? 18 : 16, weight: .bold))
                    .accessibilityAddTraits(.isHeader)
                    .frame(height: landscape ? 36 : 44)
                    .padding(.leading, landscape ? 12 : 16)
                HStack(spacing: landscape ? 8 : 0) {
                    groupList
                        .frame(width: landscape ? (max(0, geometry.size.width - 52) * 0.30) : 104)
                    channelList
                }
            }
            .padding(.leading, landscape ? 12 : 0)
            .padding(.trailing, landscape ? 32 : 0)
            .padding(.top, landscape ? 20 : 28)
            .padding(.bottom, landscape ? 16 : 0)
        }
        .foregroundStyle(landscape ? LandscapePalette.text : .white)
        .overlay(alignment: .top) {
            if landscape {
                LandscapePanelHandle(label: "关闭频道列表", close: { isPresented = false })
            }
        }
    }

    private var groupList: some View {
        ScrollView(showsIndicators: false) {
            LazyVStack(spacing: 0) {
                filterButton(.all)
                filterButton(.favorites)
                filterButton(.history)
                ForEach(groups, id: \.self) { name in filterButton(.group(name)) }
            }
        }
    }

    private var channelList: some View {
        let filtered = channels
        return ScrollViewReader { scroll in
            ScrollView(showsIndicators: false) {
                LazyVStack(spacing: landscape ? 2 : 0) {
                    if filtered.isEmpty {
                        Text("此分组没有频道")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .frame(maxWidth: .infinity, minHeight: 160)
                    }
                    ForEach(filtered) { channel in channelRow(channel) }
                }
            }
            .onAppear { scrollToChannel(in: filtered, with: scroll) }
            .onChange(of: filter) { _ in scrollToChannel(in: filtered, with: scroll) }
        }
    }

    private func scrollToChannel(in channels: [Channel], with scroll: ScrollViewProxy) {
        let anchor = channels.first { $0.id == library.channel?.id } ?? channels.first
        if let anchor { scroll.scrollTo(anchor.id, anchor: .top) }
    }

    private func filterButton(_ value: Filter) -> some View {
        let selected = filter == value
        let normalColor = landscape ? LandscapePalette.text : PortraitPalette.dim
        let selectedColor = landscape ? AnyShapeStyle(.tint) : AnyShapeStyle(Color.white)
        return Button { filter = value } label: {
            Text(value.title)
                .font(.system(size: landscape ? 16 : 13, weight: selected && landscape ? .semibold : .regular))
                .lineLimit(landscape ? 2 : 1)
                .padding(.leading, landscape ? 10 : 16)
                .padding(.trailing, landscape ? 6 : 8)
                .frame(maxWidth: .infinity, minHeight: landscape ? 48 : 52, alignment: .leading)
                .foregroundStyle(selected ? selectedColor : AnyShapeStyle(normalColor))
                .background(!landscape && selected ? PortraitPalette.groupSelection : .clear)
                .overlay(alignment: .leading) {
                    if !landscape && selected { Rectangle().fill(.tint).frame(width: 4) }
                }
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(selected ? .isSelected : [])
    }

    private func channelRow(_ channel: Channel) -> some View {
        TimelineView(.periodic(from: .now, by: 1)) { timeline in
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
        } label: {
            Group {
                if landscape {
                    VStack(alignment: .leading, spacing: 0) {
                        HStack(spacing: 8) {
                            Text(String(format: "%03d", channel.number))
                                .font(.system(size: channel.number > 999 ? 13 : 16, weight: .medium))
                                .monospacedDigit()
                                .frame(width: 34, alignment: .leading)
                            ChannelLogoView(channel: channel, width: 46)
                            Text(channel.name)
                                .font(.system(size: 17))
                                .lineLimit(2)
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        .foregroundStyle(selected ? AnyShapeStyle(.tint) : AnyShapeStyle(LandscapePalette.text))
                        .frame(minHeight: schedule.isEmpty ? 50 : 40)
                        if !schedule.isEmpty {
                            channelProgramme(current, upcoming: upcoming, progress: progress)
                                .padding(.bottom, 8)
                        }
                    }
                    .padding(.horizontal, 10)
                } else {
                    VStack(alignment: .leading, spacing: 0) {
                        HStack(spacing: 0) {
                            Text(channel.number, format: .number.grouping(.never))
                                .font(.system(size: channel.number > 999 ? 17 : 22, weight: .bold))
                                .monospacedDigit()
                                .lineLimit(1)
                                .minimumScaleFactor(0.8)
                                .frame(width: 44, alignment: .leading)
                            ChannelLogoView(channel: channel, width: 34)
                                .padding(.leading, 8)
                                .padding(.trailing, 6)
                            Text(channel.name)
                                .font(.system(size: 14))
                                .lineLimit(1)
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        .frame(height: schedule.isEmpty ? 52 : 42)
                        .padding(.horizontal, 12)
                        if !schedule.isEmpty {
                            channelProgramme(current, upcoming: upcoming, progress: progress)
                                .padding(.leading, 64)
                                .padding(.trailing, 12)
                                .padding(.bottom, 3)
                        }
                    }
                    .background {
                        if selected { Rectangle().fill(.tint).opacity(0.14) }
                    }
                    .overlay(alignment: .bottom) {
                        Rectangle().fill(PortraitPalette.divider).frame(height: 0.5).allowsHitTesting(false)
                    }
                    .overlay(alignment: .leading) {
                        if selected { Rectangle().fill(.tint).frame(width: 4).allowsHitTesting(false) }
                    }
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

    private func channelProgramme(_ current: Programme?, upcoming: [Programme], progress: Double) -> some View {
        VStack(alignment: .leading, spacing: 1) {
            if let current {
                HStack(spacing: landscape ? 6 : 4) {
                    Text(programmeTimeRange(current))
                        .monospacedDigit()
                        .fixedSize()
                    Text(current.title).foregroundStyle(landscape ? LandscapePalette.text : .white)
                }
                progressBar(progress, track: landscape ? .white.opacity(0.25) : PortraitPalette.track)
                    .frame(height: landscape ? 2 : 6)
                    .padding(.vertical, landscape ? 3 : 4)
            } else if !landscape || upcoming.isEmpty {
                Text(upcoming.first.map { "\($0.start.formatted(programmeClock)) 起" } ?? "暂无在播节目")
            }
            ForEach(upcoming.indices, id: \.self) { index in
                let programme = upcoming[index]
                Text("\(programme.start.formatted(programmeClock)) \(programme.title)")
            }
        }
        .font(.system(size: landscape ? 11 : 12))
        .lineLimit(1)
        .foregroundStyle(landscape ? LandscapePalette.secondary : PortraitPalette.dim)
    }

    private func programmeTimeRange(_ programme: Programme) -> String {
        "\(programme.start.formatted(programmeClock))–\(programme.effectiveEnd.formatted(programmeClock))"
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
}

@MainActor
struct SettingsScreen: View {
    @ObservedObject var library: LiveLibrary
    @Binding var isPresented: Bool
    var landscape: Bool
    @State private var name = ""
    @State private var address = ""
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
    private var detailColor: Color { landscape ? LandscapePalette.secondary : PortraitPalette.secondary }
    private var valueColor: Color { landscape ? LandscapePalette.secondary : PortraitPalette.dim }

    var body: some View {
        Group {
            if landscape { landscapeSettings }
            else { portraitSettings }
        }
        .tint(landscape ? theme.landscapeAccent : theme.accent)
        .onAppear { logoCacheBytes = ChannelLogoImageCache.byteCount }
        .sheet(isPresented: $showImport) { importSheet }
        .sheet(item: $editor) { field in editSheet(field) }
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
                        settingsPage(selectedPage)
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
    private func settingsPage(_ page: SettingsPage) -> some View {
        switch page {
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
                    .foregroundStyle(library.preferGuideName ? AnyShapeStyle(.tint) : AnyShapeStyle(valueColor))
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
                    Circle().fill(.tint).frame(width: 12, height: 12)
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
                .font(.system(size: 13, design: landscape ? .default : .monospaced))
                .foregroundStyle(valueColor)
                .multilineTextAlignment(.trailing)
                .lineLimit(2)
                .frame(maxWidth: landscape ? 150 : 100, alignment: .trailing)
        }
    }

    private func settingsRow<Accessory: View>(_ title: String, icon: String, detail: String? = nil,
                                               drawsDivider: Bool = true, @ViewBuilder accessory: () -> Accessory) -> some View {
        HStack(spacing: landscape ? 16 : 14) {
            Image(systemName: icon)
                .font(.system(size: landscape ? 17 : 13, weight: landscape ? .regular : .semibold))
                .foregroundStyle(landscape ? AnyShapeStyle(detailColor) : AnyShapeStyle(.tint))
                .frame(width: landscape ? 22 : 24, height: 24)
                .background {
                    if !landscape { RoundedRectangle(cornerRadius: 6).fill(.tint).opacity(0.14) }
                }
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 5) {
                Text(title).font(.system(size: 16))
                if let detail {
                    Text(detail)
                        .font(.system(size: 12))
                        .foregroundStyle(detailColor)
                        .lineLimit(landscape ? 2 : 1)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            HStack(spacing: 8, content: accessory)
                .layoutPriority(1)
        }
        .padding(.horizontal, landscape ? 16 : 14)
        .padding(.vertical, landscape ? 6 : 12)
        .frame(minHeight: landscape ? 56 : 64)
        .foregroundStyle(landscape ? LandscapePalette.text : .white)
        .contentShape(Rectangle())
        .overlay(alignment: .bottom) {
            if drawsDivider {
                Rectangle().fill(landscape ? .white.opacity(0.07) : PortraitPalette.divider)
                    .frame(height: 0.5)
                    .allowsHitTesting(false)
            }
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
            portraitSettingsHeader

            ScrollView(showsIndicators: false) {
                VStack(alignment: .leading, spacing: 0) {
                    ForEach(SettingsPage.allCases) { page in
                        Text(page.rawValue)
                            .font(.system(size: 14))
                            .foregroundStyle(PortraitPalette.secondary)
                            .accessibilityAddTraits(.isHeader)
                            .padding(.top, 16)
                            .padding(.bottom, 8)
                        settingsPage(page)
                            .padding(4)
                            .background(PortraitPalette.card, in: RoundedRectangle(cornerRadius: 8))
                            .padding(.bottom, 8)
                    }
                }
                .padding(.horizontal, 16)
                .padding(.bottom, 12)
            }

            Text("下滑标题栏退出设置")
                .font(.system(size: 12))
                .foregroundStyle(PortraitPalette.secondary)
                .padding(.top, 6)
                .padding(.bottom, 8)
        }
        .background(PortraitPalette.page.ignoresSafeArea())
        .accessibilityAction(.escape) { isPresented = false }
    }

    private var portraitSettingsHeader: some View {
        Button { isPresented = false } label: {
            Text("设置")
                .font(.system(size: 16, weight: .bold))
                .padding(.top, 4)
                .frame(maxWidth: .infinity, minHeight: 44)
                .overlay(alignment: .top) {
                    Capsule().fill(Color(white: 0.29))
                        .frame(width: 32, height: 4)
                        .padding(.top, 4)
                }
                .overlay(alignment: .trailing) {
                    Text(appVersion)
                        .font(.system(size: 12, design: .monospaced))
                        .foregroundStyle(PortraitPalette.secondary)
                        .padding(.trailing, 16)
                        .accessibilityHidden(true)
                }
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("关闭设置")
        .simultaneousGesture(DragGesture(minimumDistance: 16).onEnded { drag in
            let movement = drag.translation
            if movement.height >= 60 && movement.height > abs(movement.width) * 1.5 { isPresented = false }
        })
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
                        ChannelLogoView(channel: channel, width: 64)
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
                ForEach(Metric.allCases) { metric in
                    HStack(spacing: 12) {
                        Text(metric.rawValue)
                            .font(.system(size: 13))
                            .foregroundStyle(LandscapePalette.secondary)
                            .fixedSize()
                        Text(value(of: metric))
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
        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: 0) {
                if let channel = library.channel {
                    HStack(spacing: 10) {
                        ChannelLogoView(channel: channel, width: 90)
                        Text(channel.name)
                            .font(.system(size: 17, weight: .bold))
                            .lineLimit(1)
                    }
                    .accessibilityAddTraits(.isHeader)
                }
                if player.audioUnavailable {
                    Text("当前音轨无法解码")
                        .font(.system(size: 12))
                        .foregroundStyle(.orange)
                        .padding(.top, 12)
                }
                LazyVGrid(columns: [GridItem(.flexible(), spacing: 7), GridItem(.flexible())], spacing: 7) {
                    ForEach(portraitMetrics) { metric in detailCell(metric) }
                }
                .padding(.top, 16)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 16)
            .padding(.bottom, 16)
        }
        .padding(.top, 28)
    }

    private enum Metric: String, CaseIterable, Identifiable {
        case resolution = "分辨率", codec = "编码", frameRate = "帧率", bitrate = "码率"
        case decoding = "解码", transport = "传输", audio = "音频", duration = "时长"
        case decoder = "解码器", startup = "起播", buffer = "缓冲", droppedFrames = "丢帧"

        var id: Self { self }

        var portraitTitle: String {
            switch self {
            case .codec: "编码格式"
            case .duration: "播放时长"
            default: rawValue
            }
        }
    }

    private let portraitMetrics: [Metric] = [
        .resolution, .codec, .bitrate, .frameRate, .transport, .decoding,
        .audio, .duration, .decoder, .startup, .buffer, .droppedFrames
    ]

    private func value(of metric: Metric) -> String {
        let playing = player.status == .playing
        switch metric {
        case .resolution: return resolutionLabel
        case .codec: return player.videoCodec
        case .frameRate: return player.frameRate > 0 ? String(format: "%.1f fps", player.frameRate) : "—"
        case .bitrate: return player.bitrate > 0 ? String(format: "%.1f Mbps", player.bitrate / 1_000_000) : "—"
        case .decoding: return playing ? "系统解码" : statusLabel
        case .transport: return transportLabel
        case .audio: return player.audioUnavailable ? "不可用" : player.audioCodec
        case .duration:
            let pattern: Duration.TimeFormatStyle.Pattern = player.playedSeconds >= 3600 ? .hourMinuteSecond : .minuteSecond
            return Duration.seconds(player.playedSeconds).formatted(.time(pattern: pattern))
        case .decoder: return playing ? player.decoder : "—"
        case .startup: return player.firstFrameMilliseconds >= 0 ? "\(player.firstFrameMilliseconds) ms" : "—"
        case .buffer: return playing ? String(format: "%.1f s", player.bufferDuration) : "—"
        case .droppedFrames: return player.droppedFrames.map { String($0) } ?? "—"
        }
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

    private func detailCell(_ metric: Metric) -> some View {
        HStack(spacing: 4) {
            Text(metric.portraitTitle)
                .font(.system(size: 12))
                .foregroundStyle(PortraitPalette.dim)
                .fixedSize()
            Text(value(of: metric))
                .font(.system(size: 12, design: .monospaced))
                .foregroundStyle(.white)
                .lineLimit(1)
                .truncationMode(.middle)
                .minimumScaleFactor(0.8)
                .frame(maxWidth: .infinity, alignment: .trailing)
        }
        .padding(.horizontal, 10)
        .frame(minHeight: 36)
        .background(.white.opacity(0.05), in: RoundedRectangle(cornerRadius: 8))
        .overlay {
            RoundedRectangle(cornerRadius: 8).strokeBorder(.white.opacity(0.08), lineWidth: 0.5)
                .allowsHitTesting(false)
        }
        .accessibilityElement(children: .combine)
    }
}
