import Foundation
import MiniTVCore
import SwiftUI

struct PlaylistSource: Codable, Identifiable, Sendable {
    let id: UUID
    let name: String
    let address: URL?
    let playlist: Playlist
}

private actor SourceStorage {
    private func fileURL() throws -> URL {
        try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                    appropriateFor: nil, create: true)
            .appendingPathComponent("MiniTV/sources.json")
    }

    func load() throws -> [PlaylistSource] {
        do {
            return try JSONDecoder().decode([PlaylistSource].self, from: Data(contentsOf: fileURL()))
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile {
            return []
        }
    }

    func save(_ sources: [PlaylistSource]) throws {
        let file = try fileURL()
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try JSONEncoder().encode(sources).write(to: file, options: .atomic)
    }
}

@MainActor
final class LiveLibrary: ObservableObject {
    struct GuideRequest: Equatable {
        let url: URL
        let revision: Int
    }

    @Published private(set) var sources: [PlaylistSource] = []
    @Published private(set) var activeSourceID: UUID?
    @Published private(set) var channel: Channel?
    @Published private(set) var favorites: Set<URL>
    @Published private(set) var history: [URL]
    @Published private(set) var ready = false
    @Published private(set) var loadError: String?
    @Published private(set) var editingSources = false
    @Published private(set) var guideAddress: String
    @Published private(set) var themeColor: String
    @Published private(set) var userAgent: String
    @Published private(set) var referer: String
    @Published var preferGuideName: Bool {
        didSet { defaults.set(preferGuideName, forKey: "preferGuideName") }
    }
    @Published private var guideRevision = 0
    @Published private var clearedGuideURL: URL?
    @Published private var loadingGuide: GuideRequest?
    @Published private var loadedGuide: (url: URL, guide: ProgrammeGuide, updatedAt: Date)?
    @Published private var failedGuide: GuideRequest?

    private let storage = SourceStorage()
    private let defaults = UserDefaults.standard

    init() {
        let savedFavorites = defaults.stringArray(forKey: "favorites") ?? []
        favorites = Set(savedFavorites.compactMap { URL(string: $0) })
        let savedHistory = defaults.stringArray(forKey: "history") ?? []
        history = savedHistory.compactMap { URL(string: $0) }
        guideAddress = defaults.string(forKey: "guideAddress") ?? ""
        themeColor = defaults.string(forKey: "themeColor") ?? "default"
        userAgent = defaults.string(forKey: "userAgent") ?? "MiniTV/1.0 (iOS)"
        referer = defaults.string(forKey: "referer") ?? ""
        preferGuideName = defaults.bool(forKey: "preferGuideName")
    }

    var activeSource: PlaylistSource? { sources.first { $0.id == activeSourceID } }
    var channels: [Channel] { activeSource?.playlist.channels ?? [] }

    var guideRequest: GuideRequest? {
        let url = httpAddress(guideAddress) ?? activeSource?.playlist.guideURL
        return url.map { GuideRequest(url: $0, revision: guideRevision) }
    }

    var guideLoadRequest: GuideRequest? {
        guard let request = guideRequest, request.url != clearedGuideURL else { return nil }
        return request
    }

    private var activeGuide: ProgrammeGuide? {
        guard let loadedGuide, loadedGuide.url == guideRequest?.url else { return nil }
        return loadedGuide.guide
    }

    var guideHasData: Bool { activeGuide != nil }

    var guideIsLoading: Bool {
        guard let request = guideLoadRequest else { return false }
        return loadingGuide == request || (!guideHasData && failedGuide != request)
    }

    var guideStatus: String {
        guard let request = guideRequest else { return "当前直播源没有节目单地址" }
        if request.url == clearedGuideURL { return "等待更新节目单" }
        if failedGuide == request { return "节目单更新失败，可重试" }
        if guideIsLoading { return "正在加载节目单…" }
        return "节目单已载入"
    }

    var guideUpdateLabel: String {
        guard let loadedGuide, loadedGuide.url == guideRequest?.url, !guideIsLoading,
              failedGuide != guideRequest else { return guideStatus }
        return "上次更新 \(loadedGuide.updatedAt.formatted(Self.guideTimestamp))"
    }

    var guideCoverage: String {
        guard let guide = activeGuide else { return "—" }
        return "\(guide.channelCount) 个频道 · \(guide.programmeCount) 档节目"
    }

    var guideDateRange: String {
        guard let range = activeGuide?.dateRange else { return "—" }
        return "\(range.lowerBound.formatted(Self.guideTimestamp)) – \(range.upperBound.formatted(Self.guideTimestamp))"
    }

    private static let guideTimestamp = Date.VerbatimFormatStyle(
        format: "\(month: .twoDigits)-\(day: .twoDigits) \(hour: .twoDigits(clock: .twentyFourHour, hourCycle: .zeroBased)):\(minute: .twoDigits)",
        locale: .autoupdatingCurrent, timeZone: .autoupdatingCurrent, calendar: .autoupdatingCurrent)

    func restore() async {
        guard !ready else { return }
        loadError = nil
        do {
            sources = try await storage.load()
            let saved = defaults.string(forKey: "activeSource").flatMap { UUID(uuidString: $0) }
            selectSource(saved)
            ready = true
        } catch {
            loadError = "读取本地直播源失败"
        }
    }

    func importSource(from url: URL, name: String, refreshing source: PlaylistSource? = nil) async throws {
        guard !editingSources else { return }
        editingSources = true
        defer { editingSources = false }

        let playlist = try await Playlist.load(from: url, headers: streamHeaders)
        let existing = source ?? sources.first { $0.address == url }
        let enteredName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let suggestedName = url.deletingPathExtension().lastPathComponent
        let defaultName = suggestedName.isEmpty ? url.host ?? "直播源" : suggestedName
        let updated = PlaylistSource(id: existing?.id ?? UUID(),
                                     name: enteredName.isEmpty ? existing?.name ?? defaultName : enteredName,
                                     address: url.isFileURL ? nil : url, playlist: playlist)
        var updatedSources = sources
        if let index = updatedSources.firstIndex(where: { $0.id == updated.id }) {
            updatedSources[index] = updated
        } else {
            updatedSources.append(updated)
        }
        try await storage.save(updatedSources)
        sources = updatedSources
        if source == nil || updated.id == activeSourceID { selectSource(updated.id) }
    }

    func removeSource(_ source: PlaylistSource) async throws {
        guard !editingSources else { return }
        editingSources = true
        defer { editingSources = false }
        let remaining = sources.filter { $0.id != source.id }
        try await storage.save(remaining)
        sources = remaining
        defaults.removeObject(forKey: "channel.\(source.id.uuidString)")
        if activeSourceID == source.id { selectSource(nil) }
    }

    func selectSource(_ id: UUID?) {
        let previousGuideURL = guideRequest?.url
        let source = sources.first { $0.id == id } ?? sources.first
        activeSourceID = source?.id
        if guideRequest?.url != previousGuideURL { clearedGuideURL = nil }
        defaults.set(source?.id.uuidString, forKey: "activeSource")
        guard let source else { channel = nil; return }
        let lastURL = defaults.string(forKey: "channel.\(source.id.uuidString)")
        let channels = source.playlist.channels
        let recent = history.compactMap { url in channels.first { $0.url == url } }.first
        let previous = channels.first { $0.url.absoluteString == lastURL }
        if let selected = recent ?? previous ?? channels.first { tune(selected) }
    }

    func tune(_ channel: Channel) {
        self.channel = channel
        if let activeSourceID {
            defaults.set(channel.url.absoluteString, forKey: "channel.\(activeSourceID.uuidString)")
        }
        history = Array(([channel.url] + history.filter { $0 != channel.url }).prefix(30))
        defaults.set(history.map(\.absoluteString), forKey: "history")
    }

    func step(_ offset: Int) {
        let channels = self.channels
        guard !channels.isEmpty, let channel else { return }
        let index = (channel.number - 1 + offset + channels.count) % channels.count
        tune(channels[index])
    }

    func toggleFavorite(_ channel: Channel) {
        if favorites.remove(channel.url) == nil { favorites.insert(channel.url) }
        defaults.set(favorites.map(\.absoluteString), forKey: "favorites")
    }

    var streamHeaders: [String: String] {
        var headers = ["User-Agent": userAgent]
        if !referer.isEmpty { headers["Referer"] = referer }
        return headers
    }

    func setNetworkSettings(userAgent value: String, referer address: String) throws {
        let cleanedAgent = value.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanedReferer = address.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanedAgent.isEmpty, cleanedAgent.utf8.count <= 512,
              !cleanedAgent.contains("\r"), !cleanedAgent.contains("\n"),
              cleanedReferer.isEmpty || httpAddress(cleanedReferer) != nil else {
            throw IPTVError.invalidHeaders
        }
        userAgent = cleanedAgent
        referer = cleanedReferer
        defaults.set(cleanedAgent, forKey: "userAgent")
        defaults.set(cleanedReferer, forKey: "referer")
        refreshGuide()
    }

    func setThemeColor(_ value: String) {
        themeColor = PlayerTheme(rawValue: value) == nil ? "default" : value
        defaults.set(themeColor, forKey: "themeColor")
    }

    func setGuideAddress(_ value: String) throws {
        let address = value.trimmingCharacters(in: .whitespacesAndNewlines)
        guard address.isEmpty || httpAddress(address) != nil else { throw IPTVError.invalidAddress }
        guideAddress = address
        defaults.set(address, forKey: "guideAddress")
        refreshGuide()
    }

    func refreshGuide() {
        clearedGuideURL = nil
        guideRevision += 1
    }

    func clearGuideCache() {
        clearedGuideURL = guideRequest?.url
        guideRevision += 1
        loadedGuide = nil
        failedGuide = nil
    }

    func loadGuide(_ request: GuideRequest) async {
        while !Task.isCancelled && guideLoadRequest == request {
            await downloadGuide(request)
            let delay = failedGuide == request ? 900 : 6 * 3600
            do { try await Task.sleep(for: .seconds(delay)) } catch { return }
        }
    }

    private func downloadGuide(_ request: GuideRequest) async {
        let headers = streamHeaders
        loadingGuide = request
        failedGuide = nil
        defer { if loadingGuide == request { loadingGuide = nil } }
        do {
            let guide = try await ProgrammeGuide.load(from: request.url, headers: headers)
            guard !Task.isCancelled, guideLoadRequest == request else { return }
            loadedGuide = (request.url, guide, .now)
        } catch {
            guard !Task.isCancelled, guideLoadRequest == request else { return }
            failedGuide = request
        }
    }

    func programmes(for channel: Channel) -> [Programme] {
        activeGuide?.schedule(for: channel, preferName: preferGuideName) ?? []
    }
}
