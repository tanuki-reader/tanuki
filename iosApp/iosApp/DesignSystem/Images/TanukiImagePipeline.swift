import Nuke

extension ImagePipeline {
    /// The app's image pipeline. Kotlin fetches and disk-caches (`KotlinDataLoader`); Nuke decodes off
    /// the main thread, coalesces duplicate requests and keeps the in-memory cache. No Nuke disk cache:
    /// Coil's `cover_cache` is the only one.
    static let tanuki: ImagePipeline = {
        var configuration = Configuration(dataLoader: KotlinDataLoader())
        // Covers are resized to their view (`TanukiImage`), so ~300 of ~400 KB bitmaps fit; Android's cover cache is 25 % of app RAM.
        configuration.imageCache = ImageCache(costLimit: 128 * 1024 * 1024)
        return ImagePipeline(configuration: configuration)
    }()

    /// Reader pages: the same Kotlin-first fetch through the page loader (`PageDataLoader`), with its own
    /// small memory cache, so a long chapter's full-width pages can't push every cover out of memory —
    /// the split Android makes with its dedicated page `ImageLoader`. Pages are decoded at the screen's
    /// width by the reader's requests (`ImageProcessors.Resize`), so a 10 000 px strip costs what it shows.
    static let tanukiPages: ImagePipeline = {
        var configuration = Configuration(dataLoader: PageDataLoader())
        let cache = ImageCache(costLimit: 96 * 1024 * 1024, countLimit: 24)
        // Nuke's default refuses any entry over 10 % of the limit (~9.6 MB), which is most full-width pages
        // and every tall strip: prefetch decoded them and threw them away, and scrolling back decoded again.
        cache.entryCostLimit = 0.5
        configuration.imageCache = cache
        return ImagePipeline(configuration: configuration)
    }()
}
