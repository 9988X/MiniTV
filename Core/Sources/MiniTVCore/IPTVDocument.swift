import CoreFoundation
import CZlib
import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

public enum IPTVError: LocalizedError {
    case invalidAddress, noChannels, unsupportedText, fileTooLarge, invalidGzip, invalidGuide, invalidHeaders
    case unexpectedResponse, httpStatus(Int)

    public var errorDescription: String? {
        switch self {
        case .invalidAddress: return "请输入有效的 HTTP 或 HTTPS 地址"
        case .noChannels: return "列表中没有可播放的频道"
        case .unsupportedText: return "无法识别列表编码"
        case .fileTooLarge: return "文件超过大小限制"
        case .invalidGzip: return "无法解压文件"
        case .invalidGuide: return "XMLTV 文件中没有有效的节目单"
        case .invalidHeaders: return "User-Agent 或 Referer 格式无效"
        case .unexpectedResponse: return "服务器响应格式异常"
        case .httpStatus(let code): return "服务器返回 HTTP \(code)"
        }
    }
}

public func httpAddress(_ text: String, relativeTo base: URL? = nil) -> URL? {
    let address = text.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !address.isEmpty,
          let url = URL(string: address, relativeTo: base)?.absoluteURL,
          ["http", "https"].contains(url.scheme?.lowercased() ?? ""),
          let host = url.host, !host.isEmpty else { return nil }
    return url
}

struct IPTVDocument {
    let data: Data
    let url: URL

    private static let session: URLSession = {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        configuration.timeoutIntervalForRequest = 15
        configuration.timeoutIntervalForResource = 45
        return URLSession(configuration: configuration)
    }()

    static func load(from url: URL, limit: Int, headers: [String: String] = [:]) async throws -> IPTVDocument {
        if url.isFileURL {
            #if os(iOS) || os(macOS)
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            #endif
            let data = try read(url, limit: limit)
            return IPTVDocument(data: data, url: url)
        }

        var request = URLRequest(url: url)
        for (field, value) in headers { request.setValue(value, forHTTPHeaderField: field) }
        let (temporary, response) = try await session.download(for: request)
        defer { try? FileManager.default.removeItem(at: temporary) }
        guard let http = response as? HTTPURLResponse, let finalURL = http.url else {
            throw IPTVError.unexpectedResponse
        }
        guard (200..<300).contains(http.statusCode) else { throw IPTVError.httpStatus(http.statusCode) }
        let data = try read(temporary, limit: limit)
        return IPTVDocument(data: data, url: finalURL)
    }

    private static func read(_ url: URL, limit: Int) throws -> Data {
        let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        guard size <= limit else { throw IPTVError.fileTooLarge }
        let data = try Data(contentsOf: url)
        guard data.count <= limit else { throw IPTVError.fileTooLarge }
        return try unzip(data, limit: limit)
    }

    static func text(_ data: Data) throws -> String {
        if let utf8 = String(data: data, encoding: .utf8) {
            return utf8.hasPrefix("\u{FEFF}") ? String(utf8.dropFirst()) : utf8
        }
        if data.starts(with: [0xFF, 0xFE]) || data.starts(with: [0xFE, 0xFF]),
           let utf16 = String(data: data, encoding: .utf16) {
            return utf16
        }
        let gb18030 = CFStringEncoding(CFStringEncodings.GB_18030_2000.rawValue)
        let decoded = data.withUnsafeBytes { bytes in
            CFStringCreateWithBytes(nil, bytes.bindMemory(to: UInt8.self).baseAddress,
                                    bytes.count, gb18030, false)
        }
        guard let decoded else { throw IPTVError.unsupportedText }
        return String(describing: decoded)
    }

    static func unzip(_ data: Data, limit: Int) throws -> Data {
        guard data.starts(with: [0x1F, 0x8B]) else { return data }
        return try data.withUnsafeBytes { input in
            var stream = z_stream()
            guard inflateInit2_(&stream, MAX_WBITS + 16, ZLIB_VERSION,
                                Int32(MemoryLayout<z_stream>.size)) == Z_OK else {
                throw IPTVError.invalidGzip
            }
            defer { inflateEnd(&stream) }
            stream.next_in = UnsafeMutablePointer(mutating: input.bindMemory(to: UInt8.self).baseAddress)
            stream.avail_in = UInt32(input.count)
            var result = Data()
            var buffer = [UInt8](repeating: 0, count: 32 * 1024)
            while true {
                try Task.checkCancellation()
                let status = buffer.withUnsafeMutableBufferPointer { output in
                    stream.next_out = output.baseAddress
                    stream.avail_out = UInt32(output.count)
                    return inflate(&stream, Z_NO_FLUSH)
                }
                guard status == Z_OK || status == Z_STREAM_END else { throw IPTVError.invalidGzip }
                let count = buffer.count - Int(stream.avail_out)
                guard result.count + count <= limit else { throw IPTVError.fileTooLarge }
                result.append(contentsOf: buffer.prefix(count))
                if status == Z_STREAM_END { return result }
            }
        }
    }
}
