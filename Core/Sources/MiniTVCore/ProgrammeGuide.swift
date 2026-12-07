import Foundation
#if canImport(FoundationXML)
import FoundationXML
#endif

public struct Programme: Equatable, Sendable {
    public let title: String
    public let start: Date
    public let end: Date?

    public var effectiveEnd: Date { end ?? start.addingTimeInterval(3600) }

    public func isOnAir(at time: Date) -> Bool {
        start <= time && time < effectiveEnd
    }
}

public struct ProgrammeGuide: Sendable {
    private let schedules: [String: [Programme]]
    private let channelIDsByName: [String: String]

    public var channelCount: Int { schedules.count }

    public let programmeCount: Int
    public let dateRange: ClosedRange<Date>?

    private init(schedules: [String: [Programme]], channelIDsByName: [String: String]) {
        self.schedules = schedules
        self.channelIDsByName = channelIDsByName
        programmeCount = schedules.values.reduce(0) { $0 + $1.count }
        if let start = schedules.values.compactMap({ $0.first?.start }).min(),
           let end = schedules.values.joined().lazy.map(\.effectiveEnd).max() {
            dateRange = start...end
        } else {
            dateRange = nil
        }
    }

    public static func load(from url: URL, headers: [String: String] = [:]) async throws -> ProgrammeGuide {
        let document = try await IPTVDocument.load(from: url, limit: 32 * 1024 * 1024, headers: headers)
        return try parse(document.data)
    }

    public static func parse(_ data: Data) throws -> ProgrammeGuide {
        let reader = XMLTVReader()
        let parser = XMLParser(data: data)
        parser.delegate = reader
        parser.shouldResolveExternalEntities = false
        parser.externalEntityResolvingPolicy = .never
        let parsed = parser.parse()
        try Task.checkCancellation()
        guard parsed, !reader.schedules.isEmpty else { throw IPTVError.invalidGuide }

        let schedules = reader.schedules.mapValues { programmes in
            let sorted = programmes.sorted { $0.start < $1.start }
            return sorted.enumerated().map { index, programme in
                guard programme.end == nil, index + 1 < sorted.count else { return programme }
                return Programme(title: programme.title, start: programme.start, end: sorted[index + 1].start)
            }
        }
        var exact: [String: String] = [:]
        var names: [(key: String, id: String)] = []
        for (id, name) in reader.names where schedules[id] != nil {
            let key = normalize(name)
            if !key.isEmpty && exact[key] == nil {
                exact[key] = id
                names.append((key, id))
            }
        }
        var index = exact
        for (key, id) in names {
            for alias in aliases(key) where index[alias] == nil { index[alias] = id }
        }
        return ProgrammeGuide(schedules: schedules, channelIDsByName: index)
    }

    public func schedule(for channel: Channel, preferName: Bool = false) -> [Programme] {
        let byID = channel.guideID.flatMap { id in
            schedules[id] ?? schedules[String(id.drop(while: { $0 == "0" }))]
        }
        if !preferName, let byID { return byID }
        let key = Self.normalize(channel.name)
        let matchedID = ([key] + Self.aliases(key)).compactMap { channelIDsByName[$0] }.first
        return matchedID.flatMap { schedules[$0] } ?? byID ?? []
    }

    private static func normalize(_ name: String) -> String {
        let normalized = name.folding(options: [.caseInsensitive, .widthInsensitive], locale: nil)
        return String(normalized.unicodeScalars.filter { CharacterSet.alphanumerics.contains($0) || $0 == "+" })
    }

    private static let cctvLabels: [String: Set<String>] = [
        "1": ["综合"], "2": ["财经"], "3": ["综艺"], "4": ["中文国际"],
        "5": ["体育"], "5+": ["体育赛事", "赛事"], "6": ["电影"],
        "7": ["国防军事", "军事"], "8": ["电视剧"], "9": ["纪录", "记录", "纪录片"],
        "10": ["科教"], "11": ["戏曲"], "12": ["社会与法"], "13": ["新闻"],
        "14": ["少儿"], "15": ["音乐"], "16": ["奥林匹克"], "17": ["农业农村"]
    ]

    private static func aliases(_ key: String) -> [String] {
        let brands = ["cctv", "中央电视台", "央视"]
        let quality = ["超高清", "高清", "标清", "4k", "uhd", "hd", "sd"]
        var name = key
        while let suffix = quality.first(where: { name.hasSuffix($0) && name.count > $0.count }) {
            if suffix == "4k" && brands.contains(String(name.dropLast(2))) { break }
            name.removeLast(suffix.count)
        }
        guard let brand = brands.first(where: { name.hasPrefix($0) }) else { return [name] }
        var suffix = name.dropFirst(brand.count)
        if suffix.hasSuffix("频道") { suffix = suffix.dropLast(2) }
        if suffix == "4k" { return [name, "cctv4k"] }
        if suffix == "体育赛事" { return [name, "cctv5+"] }
        let digits = suffix.prefix(while: \.isNumber)
        guard let number = Int(digits) else { return [name] }
        var qualifier = suffix.dropFirst(digits.count)
        var channel = String(number)
        if qualifier.hasPrefix("+") {
            channel += "+"
            qualifier = qualifier.dropFirst()
        } else if qualifier.hasPrefix("plus") {
            channel += "+"
            qualifier = qualifier.dropFirst(4)
        }
        if qualifier.hasPrefix("套") { qualifier = qualifier.dropFirst() }
        guard let labels = cctvLabels[channel], qualifier.isEmpty || labels.contains(String(qualifier)) else { return [name] }
        return [name, "cctv\(channel)"]
    }
}

private final class XMLTVReader: NSObject, XMLParserDelegate {
    var names: [(String, String)] = []
    var schedules: [String: [Programme]] = [:]
    private var channelID: String?
    private var programmeChannel: String?
    private var start: Date?
    private var end: Date?
    private var title: String?
    private var capturing: String?
    private var text = ""
    private var programmeCount = 0

    func parser(_ parser: XMLParser, didStartElement element: String, namespaceURI: String?,
                qualifiedName: String?, attributes: [String: String]) {
        switch element {
        case "channel":
            channelID = attributes["id"]
        case "programme":
            programmeChannel = attributes["channel"]
            start = attributes["start"].flatMap(Self.date)
            end = attributes["stop"].flatMap(Self.date)
            title = nil
        case "display-name" where channelID != nil, "title" where programmeChannel != nil && title == nil:
            capturing = element
            text = ""
        default:
            break
        }
    }

    func parser(_ parser: XMLParser, foundCharacters string: String) {
        if capturing != nil { text += string }
    }

    func parser(_ parser: XMLParser, foundCDATA data: Data) {
        if capturing != nil, let value = String(data: data, encoding: .utf8) { text += value }
    }

    func parser(_ parser: XMLParser, foundInternalEntityDeclarationWithName name: String, value: String?) {
        parser.abortParsing()
    }

    func parser(_ parser: XMLParser, didEndElement element: String, namespaceURI: String?, qualifiedName: String?) {
        if element == capturing {
            let value = text.trimmingCharacters(in: .whitespacesAndNewlines)
            if !value.isEmpty {
                if element == "display-name", let channelID { names.append((channelID, value)) }
                if element == "title" { title = value }
            }
            capturing = nil
        }
        if element == "channel" { channelID = nil }
        if element == "programme" {
            guard !Task.isCancelled, programmeCount < 200_000 else {
                parser.abortParsing()
                return
            }
            if let programmeChannel, let start, let title {
                let validEnd = end.flatMap { $0 > start ? $0 : nil }
                schedules[programmeChannel, default: []].append(Programme(title: title, start: start, end: validEnd))
                programmeCount += 1
            }
            programmeChannel = nil
        }
    }

    private static func date(_ value: String) -> Date? {
        var fields = value.split(whereSeparator: \.isWhitespace)
        guard let last = fields.last else { return nil }
        var timeZone = TimeZone.current
        if last.uppercased() == "Z" {
            timeZone = TimeZone(secondsFromGMT: 0)!
            fields.removeLast()
        } else if last.hasPrefix("+") || last.hasPrefix("-") {
            let offset = last.dropFirst().filter { $0 != ":" }
            guard offset.count == 4, let hours = Int(offset.prefix(2)), let minutes = Int(offset.suffix(2)),
                  (0...59).contains(minutes), let zone = TimeZone(secondsFromGMT: (last.hasPrefix("-") ? -1 : 1) * (hours * 3600 + minutes * 60)) else { return nil }
            timeZone = zone
            fields.removeLast()
        }
        let digits = Array(fields.joined().filter { $0.isASCII && $0.isNumber })
        guard digits.count == 12 || digits.count == 14 else { return nil }
        func number(_ start: Int, _ length: Int) -> Int? { Int(String(digits[start..<(start + length)])) }
        let components = DateComponents(year: number(0, 4), month: number(4, 2), day: number(6, 2),
                                        hour: number(8, 2), minute: number(10, 2),
                                        second: digits.count == 14 ? number(12, 2) : 0)
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = timeZone
        guard let date = calendar.date(from: components),
              calendar.dateComponents([.year, .month, .day, .hour, .minute, .second], from: date) == components else { return nil }
        return date
    }
}
