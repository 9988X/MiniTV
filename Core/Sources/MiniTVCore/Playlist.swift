import Foundation

public struct Channel: Codable, Equatable, Identifiable, Sendable {
    public let number: Int
    public let name: String
    public let url: URL
    public let group: String
    public let logo: URL?
    public let guideID: String?

    public var id: Int { number }

    public var playbackURL: URL {
        guard var address = URLComponents(url: url, resolvingAgainstBaseURL: true),
              let scheme = address.scheme?.lowercased(), ["udp", "rtp"].contains(scheme) else { return url }
        let rtp = address.queryItems?.contains {
            $0.name.lowercased() == "rtp" && ["1", "true"].contains($0.value?.lowercased() ?? "")
        } ?? false
        address.scheme = rtp ? "rtp" : scheme
        address.query = nil
        address.fragment = nil
        if address.port == nil { address.port = 1234 }
        address.user = nil
        address.password = nil
        return address.url ?? url
    }
}

public struct Playlist: Codable, Sendable {
    public let channels: [Channel]
    public let guideURL: URL?

    public static func load(from url: URL, headers: [String: String] = [:]) async throws -> Playlist {
        let document = try await IPTVDocument.load(from: url, limit: 24 * 1024 * 1024, headers: headers)
        try Task.checkCancellation()
        return try parse(IPTVDocument.text(document.data), sourceURL: document.url)
    }

    public static func parse(_ text: String, sourceURL: URL) throws -> Playlist {
        let lines = text.split(whereSeparator: \.isNewline)
        let base = sourceURL.isFileURL ? nil : sourceURL
        let first = lines.lazy.map(clean).first { !$0.isEmpty }
        if first?.hasPrefix("#EXTM3U") == true && lines.contains(where: { clean($0).hasPrefix("#EXT-X-") }) {
            guard let base else { throw IPTVError.noChannels }
            let name = base.lastPathComponent.isEmpty ? "直播" : base.lastPathComponent
            let channel = Channel(number: 1, name: name, url: base, group: "未分组", logo: nil, guideID: nil)
            return Playlist(channels: [channel], guideURL: nil)
        }

        var channels: [Channel] = []
        var guideURL: URL?
        var group: String?
        var title: String?
        var attributes: [String: String] = [:]
        var groupOverride: String?
        var hasMetadata = false

        for raw in lines {
            let line = clean(raw)
            if line.isEmpty { continue }
            if line.hasPrefix("#EXTM3U") {
                let header = parseAttributes(line)
                guideURL = (header["x-tvg-url"] ?? header["url-tvg"]).flatMap { httpAddress($0, relativeTo: base) }
                continue
            }
            if line.hasPrefix("#EXTINF:") {
                let comma = titleSeparator(in: line)
                attributes = parseAttributes(comma.map { String(line[..<$0]) } ?? line)
                title = comma.flatMap { nonempty(clean(line[line.index(after: $0)...])) }
                groupOverride = nil
                hasMetadata = true
                continue
            }
            if line.hasPrefix("#EXTGRP:") {
                groupOverride = nonempty(clean(line.dropFirst(8)))
                hasMetadata = true
                continue
            }
            if line.hasPrefix("#") { continue }

            let fields = line.split(separator: ",", maxSplits: 1, omittingEmptySubsequences: false)
            let hasName = fields.count == 2 && !fields[0].contains("://")
            let address = hasName ? clean(fields[1]) : line
            if hasName && address.lowercased() == "#genre#" {
                group = nonempty(clean(fields[0]))
                continue
            }
            let name = title ?? attributes["tvg-name"] ?? (hasName ? nonempty(clean(fields[0])) : nil)
            let channelGroup = groupOverride ?? attributes["group-title"] ?? group ?? "未分组"
            let logo = attributes["tvg-logo"].flatMap { httpAddress($0, relativeTo: base) }
            let guideID = attributes["tvg-id"]
            let routes = address.split(separator: "#", omittingEmptySubsequences: false).reduce(into: [String]()) { urls, part in
                if urls.isEmpty || part.contains("://") {
                    urls.append(String(part))
                } else {
                    urls[urls.count - 1] += "#\(part)"
                }
            }
            let canUseRelativeURL = hasMetadata || address.hasPrefix("/") || address.hasPrefix("./") || address.hasPrefix("../")
            let urls = routes.compactMap { channelAddress($0, relativeTo: canUseRelativeURL ? base : nil) }
            for (index, url) in urls.enumerated() {
                let defaultName = url.lastPathComponent.isEmpty ? url.host ?? "频道" : url.lastPathComponent
                let channelName = name ?? defaultName
                let displayName = index == 0 ? channelName : "\(channelName)·线路\(index + 1)"
                let channel = Channel(number: channels.count + 1, name: displayName, url: url,
                                      group: channelGroup, logo: logo, guideID: guideID)
                channels.append(channel)
            }
            title = nil
            attributes = [:]
            groupOverride = nil
            hasMetadata = false
        }
        guard !channels.isEmpty else { throw IPTVError.noChannels }
        return Playlist(channels: channels, guideURL: guideURL)
    }

    private static func channelAddress(_ value: String, relativeTo base: URL?) -> URL? {
        let address = clean(value[...])
        guard !address.isEmpty, !address.contains(where: \.isWhitespace),
              let url = URL(string: address, relativeTo: base)?.absoluteURL,
              let scheme = url.scheme?.lowercased() else { return nil }
        if ["udp", "rtp"].contains(scheme) {
            guard (1...65535).contains(url.port ?? 1234) else { return nil }
            return url
        }
        guard ["http", "https", "rtsp"].contains(scheme), let host = url.host, !host.isEmpty else { return nil }
        return url
    }

    private static let attributePattern = try! NSRegularExpression(
        pattern: #"([a-zA-Z][\w-]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s]+))"#
    )

    private static func parseAttributes(_ text: String) -> [String: String] {
        var values: [String: String] = [:]
        for match in attributePattern.matches(in: text, range: NSRange(text.startIndex..., in: text)) {
            guard let key = Range(match.range(at: 1), in: text) else { continue }
            let value = (2...4).compactMap { Range(match.range(at: $0), in: text) }.first
            if let value { values[text[key].lowercased()] = nonempty(clean(text[value])) }
        }
        return values
    }

    private static func titleSeparator(in line: String) -> String.Index? {
        var quote: Character?
        for index in line.indices {
            let character = line[index]
            if let current = quote {
                if current == character { quote = nil }
            } else if character == "\"" || character == "'" {
                quote = character
            } else if character == "," {
                return index
            }
        }
        return nil
    }

    private static func clean(_ slice: Substring) -> String {
        slice.trimmingCharacters(in: .whitespacesAndNewlines.union(CharacterSet(charactersIn: "\u{FEFF}")))
    }

    private static func nonempty(_ value: String) -> String? { value.isEmpty ? nil : value }
}
