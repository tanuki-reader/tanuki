import Nuke
import NukeUI
import SwiftUI

/// A remote image (a cover, a source icon), loaded through the app's pipeline: the Cloudflare-aware
/// Kotlin fetch and disk cache, plus Nuke's decoding and memory cache (`ImagePipeline.tanuki`).
///
/// Screens use this and nothing else. They never import Nuke and never call the Kotlin bridge.
/// `placeholder` shows while loading, on failure and when there's no URL. A loaded image fades in over
/// it and fills the frame the caller gives it.
///
/// ```swift
/// TanukiImage(url: item.coverUrl, headers: item.coverHeaders) { CoverGradient(seed: item.mangaId) }
///     .frame(width: 96)
/// ```
struct TanukiImage<Placeholder: View>: View {
    let url: String?
    var headers: [String: String] = [:]
    @ViewBuilder let placeholder: () -> Placeholder

    var body: some View {
        // The size is read off the (placeholder-sized) frame; the request waits for it, so no layout loop.
        GeometryReader { proxy in
            LazyImage(request: request(size: proxy.size), transaction: Transaction(animation: TK.Motion.enter)) { state in
                if let image = state.image {
                    image.resizable().scaledToFill()
                } else {
                    placeholder()
                }
            }
            .pipeline(.tanuki)
            .frame(width: proxy.size.width, height: proxy.size.height)
        }
    }

    private func request(size: CGSize) -> ImageRequest? {
        guard size.width > 0, size.height > 0 else { return nil }
        guard let url, let parsed = URL(string: url) else { return nil }
        var urlRequest = URLRequest(url: parsed)
        for (name, value) in headers {
            urlRequest.setValue(value, forHTTPHeaderField: name)
        }
        // Decode at the displayed pixel size (`.points` = × screen scale; fill, never upscale), not the source's.
        return ImageRequest(urlRequest: urlRequest, processors: [.resize(size: size, unit: .points, contentMode: .aspectFill, upscale: false)])
    }
}
