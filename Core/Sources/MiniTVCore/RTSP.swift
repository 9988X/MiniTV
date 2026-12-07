import Foundation

public enum LiveStreamError: LocalizedError {
    case invalidAddress, connection, timeout, closed, invalidResponse, unsupportedRTSP
    case rtspStatus(Int), multicast, unsupportedStream

    public var errorDescription: String? {
        switch self {
        case .invalidAddress: return "直播地址无效"
        case .connection: return "无法连接直播源，请检查网络"
        case .timeout: return "直播源长时间没有返回数据"
        case .closed: return "直播连接已结束"
        case .invalidResponse: return "直播服务器响应格式异常"
        case .unsupportedRTSP: return "该 RTSP 源没有可用的 MPEG-TS 轨道"
        case .rtspStatus(let code): return "RTSP 服务器返回 \(code)"
        case .multicast: return "无法加入组播，请检查局域网和组播权限"
        case .unsupportedStream: return "无法识别或播放此音视频格式"
        }
    }
}

struct RTSPResponse {
    let status: Int
    let headers: [String: String]
    let body: Data
    var ok: Bool { (200...299).contains(status) }
}

enum RTSPMessage {
    case response(RTSPResponse)
    case interleaved(channel: UInt8, data: Data)
}

final class RTSPMessageReader {
    private var buffer = Data()
    private let separator = Data([13, 10, 13, 10])

    func append(_ bytes: Data) { buffer.append(bytes) }

    func next() throws -> RTSPMessage? {
        guard let first = buffer.first else { return nil }
        let i = buffer.startIndex
        if first == 0x24 {
            guard buffer.count >= 4 else { return nil }
            let length = (Int(buffer[i + 2]) << 8) | Int(buffer[i + 3])
            guard buffer.count >= 4 + length else { return nil }
            let channel = buffer[i + 1]
            let data = buffer.subdata(in: (i + 4)..<(i + 4 + length))
            buffer.removeFirst(4 + length)
            return .interleaved(channel: channel, data: data)
        }
        guard let separatorRange = buffer.range(of: separator) else {
            guard buffer.count <= 64 * 1024 else { throw LiveStreamError.invalidResponse }
            return nil
        }
        guard separatorRange.lowerBound - i <= 64 * 1024 else { throw LiveStreamError.invalidResponse }
        let text = String(decoding: buffer[i..<separatorRange.lowerBound], as: UTF8.self)
        let lines = text.components(separatedBy: "\r\n")
        let statusLine = lines.first?.split(separator: " ") ?? []
        guard statusLine.count >= 2, statusLine[0].hasPrefix("RTSP/"), let status = Int(statusLine[1]), (100...599).contains(status) else {
            throw LiveStreamError.invalidResponse
        }
        var headers: [String: String] = [:]
        for line in lines.dropFirst() {
            guard let colon = line.firstIndex(of: ":") else { continue }
            headers[line[..<colon].lowercased()] = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
        }
        let length: Int
        if let value = headers["content-length"] {
            guard let count = Int(value), (0...128 * 1024).contains(count) else { throw LiveStreamError.invalidResponse }
            length = count
        } else {
            length = 0
        }
        let end = separatorRange.upperBound + length
        guard buffer.endIndex >= end else { return nil }
        let body = buffer.subdata(in: separatorRange.upperBound..<end)
        buffer.removeFirst(end - i)
        return .response(RTSPResponse(status: status, headers: headers, body: body))
    }
}

struct RTSPTrack {
    let payload: UInt8
    let control: String
}

struct RTSPDescription {
    let base: URL
    let sessionControl: String?
    let track: RTSPTrack

    init(text: String, base: URL) throws {
        struct Media {
            let payloads: [UInt8]
            var mappings: [UInt8: String] = [:]
            var control = ""
        }
        var session: String?
        var media: [Media] = []
        for line in text.split(whereSeparator: \.isNewline) {
            let value = line.trimmingCharacters(in: .whitespaces)
            if value.hasPrefix("m=") {
                let fields = value.dropFirst(2).split(whereSeparator: \.isWhitespace)
                media.append(Media(payloads: fields.dropFirst(3).compactMap { UInt8($0) }))
            } else if value.hasPrefix("a=control:") {
                let control = String(value.dropFirst(10)).trimmingCharacters(in: .whitespaces)
                if media.isEmpty { session = control } else { media[media.count - 1].control = control }
            } else if value.hasPrefix("a=rtpmap:"), !media.isEmpty {
                let fields = value.dropFirst(9).split(whereSeparator: \.isWhitespace)
                if fields.count >= 2, let type = UInt8(fields[0]) {
                    media[media.count - 1].mappings[type] = fields[1].split(separator: "/").first.map { $0.uppercased() }
                }
            }
        }
        for item in media {
            if let type = item.payloads.first(where: { payload in
                guard payload < 128 else { return false }
                if let name = item.mappings[payload] { return ["MP2T", "MPEG-TS", "MPEG2-TS"].contains(name) }
                return payload == 33
            }) {
                self.base = base
                sessionControl = session
                track = RTSPTrack(payload: type, control: item.control)
                return
            }
        }
        throw LiveStreamError.unsupportedRTSP
    }

    func setupURLs(describe: URL) -> [URL] {
        let control = track.control
        if control.isEmpty || control == "*" { return [describe] }
        if let absolute = URL(string: control), absolute.scheme?.lowercased() == "rtsp" { return [absolute] }
        let fromBase = URL(string: control, relativeTo: base)?.absoluteURL
        let fromDescribe = URL(string: control, relativeTo: describe)?.absoluteURL
        var parts = URLComponents(url: describe, resolvingAgainstBaseURL: true)
        parts?.query = nil
        let appended = parts?.url?.appendingPathComponent(control)
        return unique([fromBase, fromDescribe, appended].compactMap { $0 })
    }

    func playURLs(describe: URL) -> [URL] {
        guard let sessionControl, !sessionControl.isEmpty, sessionControl != "*" else { return unique([describe, base]) }
        let aggregate = URL(string: sessionControl, relativeTo: base)?.absoluteURL
        return unique([describe, aggregate].compactMap { $0 })
    }

    private func unique(_ urls: [URL]) -> [URL] {
        var seen = Set<URL>()
        return urls.filter { $0.scheme?.lowercased() == "rtsp" && seen.insert($0).inserted }
    }
}

final class RTSPSession {
    private let input: LiveStreamInput
    private var socket: StreamSocket?
    private var reader = RTSPMessageReader()
    private var cseq = 0
    private var sessionID: String?
    private var auth: String?
    private let userAgent: String
    private let referer: String?

    init(input: LiveStreamInput, userAgent: String, referer: String?) {
        self.input = input
        self.userAgent = userAgent
        self.referer = referer
    }

    func run(url original: URL) throws {
        var current = original
        var response: RTSPResponse?
        defer { socket?.close() }
        for _ in 0..<6 {
            socket?.close()
            socket = try StreamSocket.connect(to: current, defaultPort: 554, owner: input)
            reader = RTSPMessageReader()
            auth = current.user.map { user in
                "Basic " + Data("\(user):\(current.password ?? "")".utf8).base64EncodedString()
            }
            let result = try request("DESCRIBE", url: current, headers: ["Accept: application/sdp"])
            if [301, 302, 303, 307, 308].contains(result.status), let location = result.headers["location"],
               let target = URL(string: location, relativeTo: current)?.absoluteURL, target.scheme?.lowercased() == "rtsp" {
                current = target
                continue
            }
            response = result
            break
        }
        guard let response else { throw LiveStreamError.invalidResponse }
        guard response.ok else { throw LiveStreamError.rtspStatus(response.status) }
        let base = response.headers["content-base"].flatMap { URL(string: $0, relativeTo: current)?.absoluteURL } ?? current
        let description = try RTSPDescription(text: String(decoding: response.body, as: UTF8.self), base: base)
        var setup: RTSPResponse?
        for candidate in description.setupURLs(describe: current) {
            setup = try request("SETUP", url: candidate, headers: ["Transport: RTP/AVP/TCP;unicast;interleaved=0-1"])
            if setup?.ok == true || setup?.status == 401 || setup?.status == 403 { break }
        }
        guard let setup else { throw LiveStreamError.invalidResponse }
        guard setup.ok else { throw LiveStreamError.rtspStatus(setup.status) }
        guard let session = setup.headers["session"]?.split(separator: ";").first else { throw LiveStreamError.invalidResponse }
        let identifier = session.trimmingCharacters(in: .whitespaces)
        guard !identifier.isEmpty else { throw LiveStreamError.invalidResponse }
        sessionID = identifier
        let transport = setup.headers["transport"]?.lowercased() ?? ""
        guard transport.contains("/tcp"), let marker = transport.range(of: "interleaved=") else { throw LiveStreamError.invalidResponse }
        guard let channel = UInt8(transport[marker.upperBound...].prefix(while: \.isNumber)) else { throw LiveStreamError.invalidResponse }
        var played: RTSPResponse?
        var playURL = current
        for candidate in description.playURLs(describe: current) {
            played = try request("PLAY", url: candidate, headers: ["Range: npt=0.000-"])
            if played?.ok == true { playURL = candidate; break }
        }
        guard let played else { throw LiveStreamError.invalidResponse }
        guard played.ok else { throw LiveStreamError.rtspStatus(played.status) }

        let timeoutHeader = setup.headers["session"]?.split(separator: ";").dropFirst().first { $0.trimmingCharacters(in: .whitespaces).hasPrefix("timeout=") }
        let sessionTimeout = timeoutHeader.flatMap { Int($0.trimmingCharacters(in: .whitespaces).dropFirst(8)) } ?? 60
        let keepAliveInterval = Double(max(3, min(20, sessionTimeout / 2)))
        var nextKeepAlive = ProcessInfo.processInfo.systemUptime + keepAliveInterval
        var lastMedia = ProcessInfo.processInfo.systemUptime
        while !input.isCancelled {
            let now = ProcessInfo.processInfo.systemUptime
            if now >= nextKeepAlive {
                try send("OPTIONS", url: playURL, headers: [])
                nextKeepAlive = now + keepAliveInterval
            }
            guard now - lastMedia < 12 else { throw LiveStreamError.timeout }
            if let message = try readMessage(timeout: 1) {
                if case .interleaved(let gotChannel, let data) = message, gotChannel == channel,
                   let payload = RTPPacket.payload(data, type: description.track.payload) {
                    lastMedia = ProcessInfo.processInfo.systemUptime
                    input.emit(.data(payload))
                } else if case .response(let reply) = message, reply.status == 454 {
                    throw LiveStreamError.rtspStatus(reply.status)
                }
            }
        }
    }

    private func request(_ method: String, url: URL, headers: [String]) throws -> RTSPResponse {
        try send(method, url: url, headers: headers)
        let deadline = ProcessInfo.processInfo.systemUptime + 8
        while ProcessInfo.processInfo.systemUptime < deadline {
            if let message = try readMessage(timeout: 1), case .response(let response) = message {
                if let sequence = response.headers["cseq"], Int(sequence) != cseq { continue }
                return response
            }
        }
        throw LiveStreamError.timeout
    }

    private func send(_ method: String, url: URL, headers: [String]) throws {
        guard let socket else { throw LiveStreamError.closed }
        var address = URLComponents(url: url, resolvingAgainstBaseURL: true)
        address?.user = nil
        address?.password = nil
        address?.fragment = nil
        guard let target = address?.url?.absoluteString else { throw LiveStreamError.invalidAddress }
        cseq += 1
        var request = ["\(method) \(target) RTSP/1.0", "CSeq: \(cseq)", "User-Agent: \(userAgent)"]
        if let sessionID, method != "DESCRIBE", method != "SETUP" { request.append("Session: \(sessionID)") }
        if let auth { request.append("Authorization: \(auth)") }
        if let referer, !referer.isEmpty { request.append("Referer: \(referer)") }
        request += headers
        try socket.write(Data((request.joined(separator: "\r\n") + "\r\n\r\n").utf8))
    }

    private func readMessage(timeout: Double) throws -> RTSPMessage? {
        if let message = try reader.next() { return message }
        guard let socket else { throw LiveStreamError.closed }
        let deadline = ProcessInfo.processInfo.systemUptime + timeout
        while !input.isCancelled {
            let remaining = deadline - ProcessInfo.processInfo.systemUptime
            guard remaining > 0 else { return nil }
            guard let bytes = try socket.read(timeout: remaining) else { return nil }
            reader.append(bytes)
            if let message = try reader.next() { return message }
        }
        throw CancellationError()
    }
}
