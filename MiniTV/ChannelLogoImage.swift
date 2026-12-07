import SwiftUI
import UIKit

// Use a separate HTTP cache so clearing channel logos cannot affect other requests.
enum ChannelLogoImageCache {
    private static let cache: URLCache = {
        let directory = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first?
            .appendingPathComponent("MiniTV-ChannelLogos", isDirectory: true)
        return URLCache(memoryCapacity: 4 * 1024 * 1024, diskCapacity: 24 * 1024 * 1024, directory: directory)
    }()
    private static let session: URLSession = {
        let configuration = URLSessionConfiguration.default
        configuration.urlCache = cache
        configuration.timeoutIntervalForRequest = 15
        return URLSession(configuration: configuration)
    }()

    static var byteCount: Int { max(cache.currentDiskUsage, cache.currentMemoryUsage) }

    static func clear() { cache.removeAllCachedResponses() }

    static func load(_ url: URL) async -> UIImage? {
        guard let (data, response) = try? await session.data(from: url),
              let http = response as? HTTPURLResponse, (200..<300).contains(http.statusCode),
              data.count <= 4 * 1024 * 1024 else { return nil }
        return UIImage(data: data)
    }
}

struct ChannelLogoImage<Placeholder: View>: View {
    let url: URL
    var placeholder: () -> Placeholder
    @State private var image: UIImage?

    var body: some View {
        Group {
            if let image { Image(uiImage: image).resizable().scaledToFit() }
            else { placeholder() }
        }
        .task(id: url) {
            image = nil
            let loaded = await ChannelLogoImageCache.load(url)
            if !Task.isCancelled { image = loaded }
        }
    }
}
