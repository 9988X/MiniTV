import MiniTVCore
import SwiftUI
import UniformTypeIdentifiers

@MainActor
struct ChannelScreen: View {
    private enum Filter: Hashable {
        case all, favorites, history, group(String)

        var title: String {
            switch self {
            case .all: return "全部频道"
            case .favorites: return "收藏"
            case .history: return "最近观看"
            case .group(let name): return name
            }
        }
    }

    @ObservedObject var library: LiveLibrary
    let select: (Channel) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var filter: Filter = .all
    @State private var query = ""

    private var groups: [String] {
        var seen: Set<String> = []
        return library.channels.compactMap { seen.insert($0.group).inserted ? $0.group : nil }
    }

    private var channels: [Channel] {
        let channels = library.channels
        let filtered: [Channel]
        switch filter {
        case .all:
            filtered = channels
        case .favorites:
            filtered = channels.filter { library.favorites.contains($0.url) }
        case .history:
            filtered = library.history.compactMap { url in channels.first { $0.url == url } }
        case .group(let group):
            filtered = channels.filter { $0.group == group }
        }
        let search = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !search.isEmpty else { return filtered }
        return filtered.filter { $0.name.localizedCaseInsensitiveContains(search) || String($0.number) == search }
    }

    var body: some View {
        NavigationStack {
            List(channels) { channel in
                Button {
                    select(channel)
                    dismiss()
                } label: {
                    HStack(spacing: 12) {
                        if let logo = channel.logo {
                            AsyncImage(url: logo) { image in
                                image.resizable().scaledToFit()
                            } placeholder: {
                                Image(systemName: "tv").foregroundStyle(.secondary)
                            }
                            .frame(width: 36, height: 24)
                            .accessibilityHidden(true)
                        }
                        VStack(alignment: .leading, spacing: 3) {
                            Text(channel.name).foregroundStyle(.primary)
                            Text("\(channel.number) · \(channel.group)")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Spacer()
                        if library.channel?.id == channel.id {
                            Image(systemName: "play.fill")
                                .foregroundStyle(.tint)
                                .accessibilityLabel("当前频道")
                        }
                        if library.favorites.contains(channel.url) {
                            Image(systemName: "heart.fill")
                                .foregroundStyle(.secondary)
                                .accessibilityLabel("已收藏")
                        }
                    }
                    .padding(.vertical, 2)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .contextMenu {
                    Button(library.favorites.contains(channel.url) ? "取消收藏" : "收藏频道") {
                        library.toggleFavorite(channel)
                    }
                }
            }
            .overlay {
                if channels.isEmpty { Text("没有匹配的频道").foregroundStyle(.secondary).allowsHitTesting(false) }
            }
            .navigationTitle(filter.title)
            .navigationBarTitleDisplayMode(.inline)
            .searchable(text: $query, prompt: "搜索频道名或频道号")
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    Menu {
                        Picker("频道分组", selection: $filter) {
                            Text("全部频道").tag(Filter.all)
                            Text("收藏").tag(Filter.favorites)
                            Text("最近观看").tag(Filter.history)
                            ForEach(groups, id: \.self) { name in Text(name).tag(Filter.group(name)) }
                        }
                    } label: {
                        Label("分组", systemImage: "line.3.horizontal.decrease.circle")
                    }
                }
                ToolbarItem(placement: .confirmationAction) { Button("完成") { dismiss() } }
            }
        }
    }
}

@MainActor
struct SettingsScreen: View {
    @ObservedObject var library: LiveLibrary
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var address = ""
    @State private var guideAddress = ""
    @State private var showFiles = false
    @State private var showError = false
    @State private var errorMessage = ""
    @State private var showRemoval = false
    @State private var sourceToRemove: PlaylistSource?

    var body: some View {
        NavigationStack {
            Form {
                if !library.sources.isEmpty {
                    Section("直播源") {
                        ForEach(library.sources) { source in sourceRow(source) }
                    }
                    .disabled(library.editingSources)
                }
                Section("导入直播源") {
                    TextField("名称（可选）", text: $name)
                    addressField("M3U、M3U8 或 TXT 地址", text: $address)
                    Button("从地址导入", action: importAddress)
                        .disabled(address.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    Button("从文件导入") { showFiles = true }
                }
                .disabled(library.editingSources)
                if library.editingSources { ProgressView("正在更新直播源…") }
                Section {
                    addressField("XMLTV 地址", text: $guideAddress)
                    Button("保存节目单地址") { saveGuideAddress() }
                    Toggle("优先按频道名称匹配", isOn: $library.preferGuideName)
                    Button("刷新节目单") { library.refreshGuide() }
                        .disabled(library.guideRequest == nil)
                } header: {
                    Text("节目单")
                } footer: {
                    Text("\(library.guideStatus)。地址留空时使用直播列表附带的节目单。")
                }
            }
            .navigationTitle("设置")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("完成") { dismiss() }.disabled(library.editingSources)
                }
            }
        }
        .onAppear { guideAddress = library.guideAddress }
        .interactiveDismissDisabled(library.editingSources)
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
        .confirmationDialog("删除直播源？", isPresented: $showRemoval, titleVisibility: .visible, presenting: sourceToRemove) { source in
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
                dismiss()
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
                if source == nil { dismiss() }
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

    private func present(_ error: Error) {
        errorMessage = error.localizedDescription
        showError = true
    }
}

@MainActor
struct PlaybackDetails: View {
    @ObservedObject var library: LiveLibrary
    @ObservedObject var player: LivePlayer
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            TimelineView(.periodic(from: .now, by: 15)) { timeline in
                List {
                    if let channel = library.channel {
                        Section("频道") {
                            LabeledContent("名称", value: channel.name)
                            LabeledContent("分组", value: channel.group)
                            LabeledContent("协议", value: channel.playbackURL.scheme?.uppercased() ?? "—")
                            let size = player.resolution
                            if size.width > 0 && size.height > 0 {
                                LabeledContent("分辨率", value: "\(Int(size.width)) × \(Int(size.height))")
                            }
                        }
                        Section("节目单") {
                            programmeRows(channel, at: timeline.date)
                        }
                    }
                }
            }
            .navigationTitle("播放信息")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("完成") { dismiss() } }
            }
        }
    }

    @ViewBuilder
    private func programmeRows(_ channel: Channel, at date: Date) -> some View {
        let schedule = library.programmes(for: channel)
        let current = schedule.last { $0.isOnAir(at: date) }
        let upcoming = Array(schedule.lazy.filter { $0.start > date }.prefix(8))
        if let current { LabeledContent("正在播", value: current.title) }
        ForEach(upcoming.indices, id: \.self) { index in
            let next = upcoming[index]
            LabeledContent {
                Text(next.title)
            } label: {
                Text(next.start, format: .dateTime.month().day().hour().minute())
                    .monospacedDigit()
            }
        }
        if current == nil && upcoming.isEmpty {
            Text(schedule.isEmpty ? "该频道暂无节目单" : "节目单已播完")
                .foregroundStyle(.secondary)
        }
    }
}
