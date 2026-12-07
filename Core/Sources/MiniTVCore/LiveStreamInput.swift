import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
#if canImport(Darwin)
import Darwin
#elseif canImport(Glibc)
import Glibc
#endif

public enum LiveStreamEvent {
    case data(Data)
    case nativeAsset(URL)
    case finished(Error?)
}

public final class LiveStreamInput: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private let url: URL
    private let handler: (LiveStreamEvent) -> Void
    private let userAgent: String
    private let referer: String?
    private let queue = DispatchQueue(label: "com.minitv.stream-input", qos: .userInitiated)
    private let lock = NSLock()
    private var started = false
    private var stopped = false
    private var descriptor: Int32 = -1
    private var session: URLSession?
    private var responseURL: URL?
    private var probe = Data()
    private var isTransportStream = false
    private var routedToAsset = false

    public init(url: URL, userAgent: String = "MiniTV/1.0 (iOS)", referer: String? = nil,
                handler: @escaping (LiveStreamEvent) -> Void) {
        self.url = url
        self.handler = handler
        self.userAgent = userAgent
        self.referer = referer
    }

    public static func isNativeAsset(_ url: URL) -> Bool {
        ["m3u8", "m3u", "mp4", "mov", "m4v", "mp3", "aac"].contains(url.pathExtension.lowercased())
            && ["http", "https"].contains(url.scheme?.lowercased() ?? "")
    }

    public func start() {
        lock.lock()
        let shouldStart = !started && !stopped
        started = true
        lock.unlock()
        guard shouldStart else { return }
        queue.async { [self] in
            guard !isCancelled else { return }
            do {
                switch url.scheme?.lowercased() {
                case "http", "https": startHTTP(); return
                case "rtsp": try RTSPSession(input: self, userAgent: userAgent, referer: referer).run(url: url)
                case "udp", "rtp": try readUDP()
                default: throw LiveStreamError.invalidAddress
                }
                emit(.finished(nil))
            } catch {
                emit(.finished(error))
            }
        }
    }

    public var isCancelled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return stopped
    }

    public func cancel() {
        lock.lock()
        stopped = true
        let session = self.session
        self.session = nil
        if descriptor >= 0 { _ = shutdown(descriptor, Int32(SHUT_RDWR)) }
        lock.unlock()
        session?.invalidateAndCancel()
    }

    fileprivate func acquire(_ fd: Int32) throws {
        lock.lock()
        defer { lock.unlock() }
        guard !stopped else { throw CancellationError() }
        descriptor = fd
    }

    fileprivate func release(_ fd: Int32) {
        lock.lock()
        if descriptor == fd { descriptor = -1 }
        closeDescriptor(fd)
        lock.unlock()
    }

    func emit(_ event: LiveStreamEvent) {
        if !isCancelled { handler(event) }
    }

    private func startHTTP() {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = 12
        configuration.timeoutIntervalForResource = 24 * 3600
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        let delegateQueue = OperationQueue()
        delegateQueue.maxConcurrentOperationCount = 1
        delegateQueue.underlyingQueue = queue
        let session = URLSession(configuration: configuration, delegate: self, delegateQueue: delegateQueue)
        lock.lock()
        if stopped {
            lock.unlock()
            session.invalidateAndCancel()
            return
        }
        self.session = session
        lock.unlock()
        var request = URLRequest(url: url)
        request.setValue(userAgent, forHTTPHeaderField: "User-Agent")
        if let referer, !referer.isEmpty { request.setValue(referer, forHTTPHeaderField: "Referer") }
        request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        session.dataTask(with: request).resume()
    }

    public func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                           completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        guard let http = response as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
            emit(.finished((response as? HTTPURLResponse).map { IPTVError.httpStatus($0.statusCode) } ?? IPTVError.unexpectedResponse))
            routedToAsset = true
            completionHandler(.cancel)
            return
        }
        responseURL = http.url
        let mime = http.mimeType?.lowercased() ?? ""
        if mime.contains("mpegurl") || ["video/mp4", "video/quicktime", "audio/mp4"].contains(mime) {
            routeToAsset()
            completionHandler(.cancel)
            return
        }
        if mime == "video/mp2t" || mime == "video/mpegts" || url.pathExtension.lowercased() == "ts" { isTransportStream = true }
        completionHandler(.allow)
    }

    public func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard !isCancelled, !routedToAsset else { return }
        if isTransportStream { emit(.data(data)); return }
        probe.append(data)
        let prefix = String(decoding: probe.prefix(64), as: UTF8.self)
            .trimmingCharacters(in: .whitespacesAndNewlines.union(CharacterSet(charactersIn: "\u{FEFF}")))
        if prefix.hasPrefix("#EXTM3U") || (probe.count >= 8 && probe[4..<8].elementsEqual(Data("ftyp".utf8))) {
            routeToAsset()
            dataTask.cancel()
        } else if TransportStreamDemuxer.syncOffset(in: Array(probe)) != nil {
            isTransportStream = true
            emit(.data(probe))
            probe.removeAll()
        } else if probe.count >= 65536 {
            routeToAsset()
            dataTask.cancel()
        }
    }

    public func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if !routedToAsset && !isCancelled {
            if error == nil && !isTransportStream && !probe.isEmpty { routeToAsset() }
            else { emit(.finished(error)) }
        }
        lock.lock()
        self.session = nil
        lock.unlock()
        session.finishTasksAndInvalidate()
    }

    private func routeToAsset() {
        routedToAsset = true
        probe.removeAll()
        emit(.nativeAsset(responseURL ?? url))
    }

    private func readUDP() throws {
        let port = url.port ?? 1234
        guard (1...65535).contains(port) else { throw LiveStreamError.invalidAddress }
        let host = (url.host ?? "").trimmingCharacters(in: CharacterSet(charactersIn: "[]"))
        let socket = try StreamSocket.datagram(host: host, port: UInt16(port), owner: self)
        defer { socket.close() }
        let rtp = url.scheme?.lowercased() == "rtp"
        var lastMedia = ProcessInfo.processInfo.systemUptime
        while !isCancelled {
            if let packet = try socket.read(timeout: 1) {
                let data = rtp ? RTPPacket.payload(packet) : packet
                if let data, !data.isEmpty {
                    lastMedia = ProcessInfo.processInfo.systemUptime
                    emit(.data(data))
                }
            }
            if ProcessInfo.processInfo.systemUptime - lastMedia > 12 { throw LiveStreamError.timeout }
        }
    }
}

private func closeDescriptor(_ fd: Int32) {
    #if canImport(Darwin)
    _ = Darwin.close(fd)
    #else
    _ = Glibc.close(fd)
    #endif
}

final class StreamSocket {
    private let fd: Int32
    private let owner: LiveStreamInput
    private var closed = false
    private var readBuffer = [UInt8](repeating: 0, count: 64 * 1024)
    private var sourceIPv4: UInt32?
    private var sourceIPv6: [UInt8]?

    private init(fd: Int32, owner: LiveStreamInput) throws {
        self.fd = fd
        self.owner = owner
        do { try owner.acquire(fd) } catch { closeDescriptor(fd); throw error }
        #if canImport(Darwin)
        var yes: Int32 = 1
        _ = setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &yes, socklen_t(MemoryLayout<Int32>.size))
        #endif
        let flags = fcntl(fd, F_GETFL)
        guard flags >= 0, fcntl(fd, F_SETFL, flags | O_NONBLOCK) >= 0 else { close(); throw LiveStreamError.connection }
    }

    #if canImport(Darwin)
    private static let tcp = SOCK_STREAM
    private static let udp = SOCK_DGRAM
    #else
    private static let tcp = Int32(SOCK_STREAM.rawValue)
    private static let udp = Int32(SOCK_DGRAM.rawValue)
    #endif

    static func connect(to url: URL, defaultPort: Int, owner: LiveStreamInput) throws -> StreamSocket {
        guard let host = url.host?.trimmingCharacters(in: CharacterSet(charactersIn: "[]")), !host.isEmpty else {
            throw LiveStreamError.invalidAddress
        }
        let port = url.port ?? defaultPort
        guard (1...65535).contains(port) else { throw LiveStreamError.invalidAddress }
        var hints = addrinfo()
        hints.ai_family = AF_UNSPEC
        hints.ai_socktype = tcp
        var addresses: UnsafeMutablePointer<addrinfo>?
        guard getaddrinfo(host, String(port), &hints, &addresses) == 0, let first = addresses else { throw LiveStreamError.connection }
        defer { freeaddrinfo(first) }
        var entry: UnsafeMutablePointer<addrinfo>? = first
        let deadline = ProcessInfo.processInfo.systemUptime + 6
        while let current = entry, !owner.isCancelled {
            let address = current.pointee
            entry = address.ai_next
            let fd = socket(address.ai_family, address.ai_socktype, address.ai_protocol)
            if fd < 0 { continue }
            let stream = try StreamSocket(fd: fd, owner: owner)
            do {
                #if canImport(Darwin)
                let result = Darwin.connect(fd, address.ai_addr, address.ai_addrlen)
                #else
                let result = Glibc.connect(fd, address.ai_addr, address.ai_addrlen)
                #endif
                if result == 0 { return stream }
                if errno == EINPROGRESS, try stream.wait(events: Int16(POLLOUT), deadline: deadline) {
                    var failure: Int32 = 0
                    var length = socklen_t(MemoryLayout<Int32>.size)
                    if getsockopt(fd, SOL_SOCKET, SO_ERROR, &failure, &length) == 0 && failure == 0 { return stream }
                }
            } catch {
                stream.close()
                throw error
            }
            stream.close()
            if ProcessInfo.processInfo.systemUptime >= deadline { break }
        }
        if owner.isCancelled { throw CancellationError() }
        throw LiveStreamError.connection
    }

    static func datagram(host: String, port: UInt16, owner: LiveStreamInput) throws -> StreamSocket {
        let ipv6 = host.contains(":")
        let family = ipv6 ? AF_INET6 : AF_INET
        let fd = socket(family, udp, 0)
        guard fd >= 0 else { throw LiveStreamError.connection }
        let stream = try StreamSocket(fd: fd, owner: owner)
        do {
            var reuse: Int32 = 1
            var receiveBuffer: Int32 = 4 * 1024 * 1024
            _ = setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &reuse, socklen_t(MemoryLayout<Int32>.size))
            _ = setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &receiveBuffer, socklen_t(MemoryLayout<Int32>.size))
            if ipv6 {
                var group = in6_addr()
                guard inet_pton(AF_INET6, host, &group) == 1 else { throw LiveStreamError.invalidAddress }
                var address = sockaddr_in6()
                address.sin6_family = sa_family_t(AF_INET6)
                address.sin6_port = port.bigEndian
                #if canImport(Darwin)
                address.sin6_len = UInt8(MemoryLayout<sockaddr_in6>.size)
                #endif
                guard bindAddress(fd, &address) == 0 else { throw LiveStreamError.connection }
                if host.lowercased().hasPrefix("ff") {
                    var membership = ipv6_mreq(ipv6mr_multiaddr: group, ipv6mr_interface: 0)
                    guard setsockopt(fd, Int32(IPPROTO_IPV6), IPV6_JOIN_GROUP, &membership, socklen_t(MemoryLayout<ipv6_mreq>.size)) == 0 else {
                        throw LiveStreamError.multicast
                    }
                } else if host != "::" {
                    stream.sourceIPv6 = withUnsafeBytes(of: group) { Array($0) }
                }
            } else {
                var group = in_addr()
                if !host.isEmpty && inet_pton(AF_INET, host, &group) != 1 { throw LiveStreamError.invalidAddress }
                var address = sockaddr_in()
                address.sin_family = sa_family_t(AF_INET)
                address.sin_port = port.bigEndian
                #if canImport(Darwin)
                address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
                #endif
                guard bindAddress(fd, &address) == 0 else { throw LiveStreamError.connection }
                let first = UInt32(bigEndian: group.s_addr) >> 24
                if (224...239).contains(first) {
                    var membership = ip_mreq(imr_multiaddr: group, imr_interface: in_addr(s_addr: 0))
                    guard setsockopt(fd, Int32(IPPROTO_IP), IP_ADD_MEMBERSHIP, &membership, socklen_t(MemoryLayout<ip_mreq>.size)) == 0 else {
                        throw LiveStreamError.multicast
                    }
                } else if group.s_addr != 0 {
                    stream.sourceIPv4 = group.s_addr
                }
            }
            return stream
        } catch {
            stream.close()
            throw error
        }
    }

    private static func bindAddress<T>(_ fd: Int32, _ address: inout T) -> Int32 {
        withUnsafePointer(to: &address) { pointer in
            pointer.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(fd, $0, socklen_t(MemoryLayout<T>.size)) }
        }
    }

    func close() {
        if !closed { closed = true; owner.release(fd) }
    }

    func read(timeout: Double) throws -> Data? {
        let deadline = ProcessInfo.processInfo.systemUptime + timeout
        guard try wait(events: Int16(POLLIN), deadline: deadline) else { return nil }
        if let sourceIPv4 {
            var peer = sockaddr_in()
            let count = receive(from: &peer)
            if count >= 0 { return peer.sin_addr.s_addr == sourceIPv4 ? Data(readBuffer.prefix(count)) : nil }
            return try readFailure(count)
        }
        if let sourceIPv6 {
            var peer = sockaddr_in6()
            let count = receive(from: &peer)
            if count >= 0 {
                let matches = withUnsafeBytes(of: peer.sin6_addr) { $0.elementsEqual(sourceIPv6) }
                return matches ? Data(readBuffer.prefix(count)) : nil
            }
            return try readFailure(count)
        }
        let count = readBuffer.withUnsafeMutableBytes { recv(fd, $0.baseAddress, $0.count, 0) }
        if count > 0 { return Data(readBuffer.prefix(count)) }
        return try readFailure(count)
    }

    private func receive<T>(from peer: inout T) -> Int {
        var length = socklen_t(MemoryLayout<T>.size)
        return withUnsafeMutablePointer(to: &peer) { pointer in
            pointer.withMemoryRebound(to: sockaddr.self, capacity: 1) { address in
                readBuffer.withUnsafeMutableBytes { recvfrom(fd, $0.baseAddress, $0.count, 0, address, &length) }
            }
        }
    }

    private func readFailure(_ count: Int) throws -> Data? {
        if owner.isCancelled { throw CancellationError() }
        if count < 0 && (errno == EAGAIN || errno == EINTR) { return nil }
        throw LiveStreamError.closed
    }

    func write(_ bytes: Data) throws {
        let deadline = ProcessInfo.processInfo.systemUptime + 6
        try bytes.withUnsafeBytes { raw in
            var offset = 0
            while offset < raw.count {
                guard try wait(events: Int16(POLLOUT), deadline: deadline) else { throw LiveStreamError.timeout }
                #if canImport(Darwin)
                let flags: Int32 = 0
                #else
                let flags = Int32(MSG_NOSIGNAL)
                #endif
                let count = send(fd, raw.baseAddress?.advanced(by: offset), raw.count - offset, flags)
                if count > 0 { offset += count }
                else if count == 0 || (errno != EAGAIN && errno != EINTR) { throw LiveStreamError.closed }
            }
        }
    }

    private func wait(events: Int16, deadline: Double) throws -> Bool {
        while !owner.isCancelled {
            let remaining = deadline - ProcessInfo.processInfo.systemUptime
            if remaining <= 0 { return false }
            var descriptor = pollfd(fd: fd, events: events, revents: 0)
            let count = poll(&descriptor, 1, Int32(min(250, max(1, remaining * 1000))))
            if count > 0 { return true }
            if count < 0 && errno != EINTR { throw LiveStreamError.connection }
        }
        throw CancellationError()
    }
}
