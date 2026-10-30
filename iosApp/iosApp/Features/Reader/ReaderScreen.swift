import Nuke
import Shared
import SwiftUI

/// The reader. Everything it shows comes from `ReaderViewModel`: the item list (pages of a sliding window
/// of chapters with transition slides between them), the chrome, the sheets. Swift lays the items out,
/// reports which item is in focus **by key**, applies the ViewModel's jumps, also by key — the contract
/// that survives the list being re-indexed when a neighbouring chapter loads or leaves — and keeps the page
/// in focus on screen across that re-indexing (`reanchor()`), which is the layout's job, not the ViewModel's.
///
/// The layouts are SwiftUI scroll views (a strip for webtoons, a paging scroll for the paged modes),
/// chosen by measurement over a `UICollectionView`: both kept the visible page through a 60-page prepend
/// and through late height changes above it, and SwiftUI scrolled 200 pages with no dropped frames
/// (docs/swiftui-migration.md, Phase 8 C).
struct ReaderScreen: View {
    @Binding var path: [Route]
    @State private var model: ScreenModel<ReaderViewModel, ReaderState>

    init(mangaId: KotlinUuid, chapterId: KotlinUuid, page: KotlinInt?, path: Binding<[Route]>) {
        _path = path
        _model = State(initialValue: ScreenModel({ $0.readerViewModel(mangaId: mangaId, chapterId: chapterId, page: page) }, uiState: \.uiState))
    }

    var body: some View {
        let content = model.state as? ReaderStateContent
        ZStack {
            ReaderGround(background: content?.background).ignoresSafeArea()
            switch onEnum(of: model.state) {
            case .loading:
                ProgressView().tint(ReaderGround.ink(content?.background))
            case .error:
                VStack(spacing: TK.Space.s4) {
                    Text(tr("reader_error_message", table: .reader))
                        .tkStyle(.body)
                        .foregroundStyle(ReaderGround.ink(nil))
                    Button(tr("reader_retry", table: .reader)) { model.vm.onRetry() }
                        .buttonStyle(.glassProminent)
                        .tint(Color.tk.accent)
                }
            case let .content(content):
                ReaderContentView(content: content, vm: model.vm, latest: { model.state as? ReaderStateContent })
            }
            // Loading and the error have no chrome, so this is their way back.
            if content == nil {
                Button { model.vm.onBack() } label: { Image(systemName: "chevron.backward") }
                    .buttonStyle(.glass(.clear))
                    .accessibilityLabel(tr("reader_back", table: .reader))
                    .environment(\.colorScheme, ReaderGround.scheme(nil))
                    .padding(.horizontal, TK.Space.s4)
                    .padding(.vertical, TK.Space.s2)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
            }
        }
        .toolbar(.hidden, for: .navigationBar)
        .toolbar(.hidden, for: .tabBar)
        .statusBarHidden(!(content?.chromeVisible ?? true))
        .persistentSystemOverlays(content?.chromeVisible == false ? .hidden : .automatic)
        .task { await model.observe() }
        .navEvents(model.vm.navEvents, path: $path)
    }
}

/// The page ground the user picked, and the ink for text drawn straight on it (slides, errors): white on
/// black, `reader-sepia-ink` on paper and sepia.
struct ReaderGround: View {
    let background: ReaderBackground?

    var body: some View { Self.color(background) }

    static func color(_ background: ReaderBackground?) -> Color {
        switch background {
        case .paper: Color.tk.readerPaper
        case .sepia: Color.tk.readerSepia
        default: Color.tk.readerBlack
        }
    }

    static func ink(_ background: ReaderBackground?) -> Color {
        background == nil || background == .black ? Color.tk.readerPaper : Color.tk.readerSepiaInk
    }

    /// The scheme for what floats over the ground (the glass chrome and its labels), not the app's theme:
    /// dark on black, light on paper and sepia.
    static func scheme(_ background: ReaderBackground?) -> ColorScheme {
        background == nil || background == .black ? .dark : .light
    }
}

/// The content state: the layout for the reading mode, the chrome over it, the sheets.
private struct ReaderContentView: View {
    let content: ReaderStateContent
    let vm: ReaderViewModel
    /// The newest state, for the command collector: it outlives any one `content` value.
    let latest: () -> ReaderStateContent?

    @State private var position = ScrollPosition(idType: String.self)
    /// Focus is ignored until the layout has parked: before that it reports wherever a fresh scroll view
    /// starts (the first item, a leading transition), which would move the reader's window for nothing.
    @State private var parked = false
    /// The keys on screen right now, so a re-anchor can tell whether its page is still in view.
    @State private var visible: Set<String> = []
    /// The key last reported to the ViewModel as in focus: the page a re-anchor keeps on screen.
    @State private var focusedKey: String?
    @State private var scrolling = false
    /// A re-anchor held back while the viewport moved (it would cancel the fling), run once it stops.
    @State private var reanchorPending = false
    @State private var reanchorTask: Task<Void, Never>?
    @State private var zoomed = false
    @State private var prefetcher = ImagePrefetcher(pipeline: .tanukiPages)
    @State private var prefetched: [ImageRequest] = []
    @State private var ratios = PageRatios()

    var body: some View {
        ZStack {
            if content.items.isEmpty {
                Text(tr("reader_no_pages", table: .reader))
                    .tkStyle(.body)
                    .foregroundStyle(ReaderGround.ink(content.background))
            } else {
                layout
                    // A new mode is a new layout, parked on `initialItemIndex` — which the ViewModel moves to
                    // the page on screen when the mode changes.
                    .id(content.readingMode)
                    // Pages run edge to edge, under the status bar and the home indicator; only the chrome
                    // keeps to the safe area.
                    .ignoresSafeArea()
            }
            ReaderChrome(content: content, vm: vm)
        }
        // Before `.sheet`, so the sheets keep the app's theme.
        .environment(\.colorScheme, ReaderGround.scheme(content.background))
        .sheet(isPresented: Binding(get: { content.sheet != nil }, set: { if !$0 { vm.onDismissSheet() } })) {
            ReaderSheets(content: content, vm: vm)
        }
        .task(id: content.readingMode) { await applyCommands() }
        // The first key changes exactly when the list is re-indexed above the viewport: the previous chapter
        // prepended, or the one two behind evicted. Growth below the viewport moves nothing.
        .onChange(of: content.items.first?.key) {
            if scrolling { reanchorPending = true } else { reanchor() }
        }
    }

    @ViewBuilder
    private var layout: some View {
        let items = content.items
        let onVisible: ([String]) -> Void = { keys in
            visible = Set(keys)
            guard parked, let key = topmost(keys, in: items) else { return }
            focusedKey = key
            vm.onItemFocused(key: key)
            prefetch(around: key)
        }
        let onScrolling: (Bool) -> Void = { moving in
            scrolling = moving
            vm.onScrollingChange(scrolling: moving)
            if !moving && reanchorPending { reanchor() }
        }
        switch content.readingMode {
        case .webtoon, .continuousVertical:
            WebtoonStrip(items: items, position: $position, ground: content.background, ratios: ratios, onVisible: onVisible, onScrolling: onScrolling, onTap: vm.onToggleChrome)
                .onAppear { park() }
        default:
            PagedReader(
                items: items,
                axis: content.readingMode == .vertical ? .vertical : .horizontal,
                rightToLeft: content.readingMode == .rightToLeft,
                position: $position,
                zoomed: $zoomed,
                ground: content.background,
                onVisible: onVisible,
                onScrolling: onScrolling,
                onTap: vm.onToggleChrome
            )
            .onAppear { park() }
        }
    }

    /// First appearance: park on the resume page (or, after a mode switch, the page that was on screen) —
    /// by key, so a list that changed before this ran can't send it to another chapter's page.
    private func park() {
        reanchorTask?.cancel()
        reanchorTask = nil
        // Until the user moves, the parking page is the one to keep on screen if the list shifts above it.
        focusedKey = content.initialItemKey
        parked = false
        if let key = content.initialItemKey { position.scrollTo(id: key, anchor: .top) }
        Task { @MainActor in
            // One layout pass for the scroll to land before focus counts again.
            try? await Task.sleep(for: .milliseconds(100))
            parked = true
        }
    }

    /// The ViewModel's jumps, by key. A jump is sent right after the list it names is published, which this
    /// view may not have drawn yet, so each waits (briefly) for its key to appear.
    private func applyCommands() async {
        for await command in vm.commands {
            let key = command.key
            var waited = 0
            while latest()?.items.contains(where: { $0.key == key }) != true, waited < 20 {
                try? await Task.sleep(for: .milliseconds(50))
                waited += 1
            }
            guard latest()?.items.contains(where: { $0.key == key }) == true else { continue }
            // A jump outranks a re-anchor still settling, which would scroll back to the page being left.
            if let task = reanchorTask {
                task.cancel()
                reanchorTask = nil
                parked = true
            }
            reanchorPending = false
            position.scrollTo(id: key, anchor: .top)
        }
    }

    /// Keeps the page in focus on screen after the list changed above it. SwiftUI usually keeps it by id on
    /// its own, and a `scrollTo` would drop the offset into it (a webtoon page can be thousands of points
    /// tall), so this only scrolls if the page has actually left the screen. Focus is held meanwhile: a page
    /// that slipped would otherwise be reported as the one being read, and the reader would move on to its
    /// chapter. Skipped when the page itself left the list (a jump reseated the window).
    private func reanchor() {
        reanchorPending = false
        guard let key = focusedKey, latest()?.items.contains(where: { $0.key == key }) == true else { return }
        reanchorTask?.cancel()
        parked = false
        reanchorTask = Task { @MainActor in
            try? await Task.sleep(for: .milliseconds(100)) // one layout pass for the new list to report
            guard !Task.isCancelled else { return }
            if !visible.contains(key) { position.scrollTo(id: key, anchor: .top) }
            try? await Task.sleep(for: .milliseconds(100))
            guard !Task.isCancelled else { return }
            parked = true
            reanchorTask = nil
        }
    }

    /// Warms the page images around [key] — the pages `PagePrefetchBudget.pagesAround` picks, the same ones
    /// Android warms, as far as the connection allows.
    private func prefetch(around key: String) {
        let items = content.items
        guard let index = items.firstIndex(where: { $0.key == key }) else { return }
        let pages = vm.prefetchBudget.value.pagesAround(items: items, focusedIndex: Int32(index))
        let requests = pages.compactMap(PageRequest.make)
        // Only cancel what left the window; start is a no-op for requests already cached or in flight.
        // ImageRequest isn't Equatable; all share one resize width, so the URL identifies them.
        let kept = Set(requests.compactMap(\.url))
        prefetcher.stopPrefetching(with: prefetched.filter { !kept.contains($0.url ?? URL(fileURLWithPath: "/")) })
        prefetcher.startPrefetching(with: requests)
        prefetched = requests
    }
}

/// The Nuke request for a page: a source page by URL (through `PageDataLoader` → Kotlin), a downloaded
/// one by file URL; decoded at the screen's width, so a tall strip costs what it shows.
enum PageRequest {
    static func make(_ page: ReaderItemPageItem) -> ImageRequest? {
        make(url: page.imageUrl, headers: page.imageHeaders, localPath: page.localPath, width: screenPixels)
    }

    static func make(url: String?, headers: [String: String], localPath: String?, width: CGFloat) -> ImageRequest? {
        let target: URL? = localPath.map { URL(fileURLWithPath: $0) } ?? url.flatMap(URL.init(string:))
        guard let target else { return nil }
        var request = URLRequest(url: target)
        for (name, value) in headers { request.setValue(value, forHTTPHeaderField: name) }
        return ImageRequest(urlRequest: request, processors: [.resize(width: width, unit: .pixels, upscale: false)])
    }

    private static var screenPixels: CGFloat {
        let screen = (UIApplication.shared.connectedScenes.first as? UIWindowScene)?.screen
        return (screen?.bounds.width ?? 430) * (screen?.scale ?? 3)
    }
}
