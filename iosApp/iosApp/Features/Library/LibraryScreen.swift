import Shared
import SwiftUI

/// The Library tab: a large title, system search, and a grid of the user's series. The sort & filter
/// sheet, the search text and every filter live in `LibraryViewModel` (the filter and sort persist across
/// launches); this file only draws them and forwards taps.
struct LibraryScreen: View {
    @Binding var path: [Route]
    @State private var model = ScreenModel({ $0.libraryViewModel() }, uiState: \.uiState)
    /// The search field's text buffer; every change is forwarded to the ViewModel, which owns the query.
    /// Starts empty, as the ViewModel's query does: both live exactly as long as this screen.
    @State private var searchText = ""
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        content
            .background(Color.tk.canvas)
            .navigationTitle(tr("library_title", table: .library))
            .searchable(text: $searchText, prompt: tr("library_search_hint", table: .library))
            .onChange(of: searchText) { _, query in model.vm.onSearchQueryChange(query: query) }
            // The ViewModel clears the query on its own when the filter sheet opens; clear the field with it.
            .onChange(of: searchQuery) { _, query in if query.isEmpty { searchText = "" } }
            .toolbar {
                ToolbarItemGroup(placement: .topBarTrailing) {
                    Button { model.vm.onFilterClick() } label: {
                        Image(systemName: filterActive
                            ? "line.3.horizontal.decrease.circle.fill"
                            : "line.3.horizontal.decrease")
                            .contentTransition(.symbolEffect(.replace))
                    }
                    .accessibilityLabel(tr("library_sheet_title", table: .library))
                    Menu {
                        Button(tr("library_menu_bookmarks", table: .library), systemImage: "bookmark") {
                            model.vm.onOpenBookmarks()
                        }
                    } label: {
                        Image(systemName: "ellipsis")
                    }
                    .accessibilityLabel(tr("library_more", table: .library))
                }
            }
            .sheet(isPresented: sheetPresented) {
                if case let .content(content) = onEnum(of: model.state) {
                    LibrarySheet(content: content, vm: model.vm)
                }
            }
            .task { await model.observe() }
            .navEvents(model.vm.navEvents, path: $path)
    }

    @ViewBuilder
    private var content: some View {
        switch onEnum(of: model.state) {
        case .loading:
            ProgressView()
                .frame(maxWidth: .infinity, maxHeight: .infinity)
        case let .content(content):
            // Like Android's LibraryGrid: the grid and the empty state crossfade, and covers slide to
            // their new places (and fade in or out) as a filter, sort, search or cover size changes them.
            Group {
                if let empty = content.empty {
                    emptyView(empty, query: content.searchQuery, hasSources: content.hasSources)
                        .transition(.opacity)
                } else {
                    grid(content)
                        .transition(.opacity)
                }
            }
            .animation(motion, value: content.empty)
        }
    }

    private var motion: Animation { reduceMotion ? TK.Motion.reduced : TK.Motion.enter }

    private func grid(_ content: LibraryStateContent) -> some View {
        ScrollView {
            LazyVGrid(
                columns: [GridItem(.adaptive(minimum: CGFloat(content.gridSize.minCoverWidth)), spacing: TK.Space.s2)],
                spacing: TK.Space.s2
            ) {
                ForEach(content.items, id: \.mangaId) { item in
                    Button { model.vm.onMangaClick(mangaId: item.mangaId) } label: {
                        CoverTile(
                            seed: "\(item.mangaId)",
                            title: item.title,
                            coverUrl: item.coverUrl,
                            coverHeaders: item.coverHeaders,
                            unread: Int(item.unreadCount),
                            accessibilityLabel: tr("library_cover_content_description", item.title, table: .library)
                        )
                    }
                    .buttonStyle(.plain)
                    .transition(reduceMotion ? .opacity : .scale(scale: 0.9).combined(with: .opacity))
                }
            }
            .padding(.horizontal, TK.Space.s5)
            .padding(.vertical, TK.Space.s4)
            .animation(motion, value: content.items.map(\.mangaId))
            .animation(motion, value: content.gridSize)
        }
    }

    @ViewBuilder
    private func emptyView(_ empty: LibraryEmpty, query: String, hasSources: Bool) -> some View {
        switch empty {
        case .library:
            ContentUnavailableView {
                Label(tr("library_empty_title", table: .library), systemImage: "books.vertical")
            } description: {
                Text(tr("library_empty_message", table: .library))
            } actions: {
                Button(tr(hasSources ? "library_action_browse_sources" : "library_action_add_repo", table: .library)) {
                    model.vm.onOpenSources()
                }
                .buttonStyle(.glassProminent)
                .tint(Color.tk.accent)
            }
        case .search:
            ContentUnavailableView.search(text: query)
        case .filter:
            ContentUnavailableView {
                Label(tr("library_filter_empty", table: .library), systemImage: "line.3.horizontal.decrease")
            } actions: {
                Button(tr("library_sheet_reset", table: .library)) { model.vm.onResetFilters() }
            }
        }
    }

    private var filterActive: Bool {
        if case let .content(content) = onEnum(of: model.state) { return content.filterActive }
        return false
    }

    private var searchQuery: String {
        if case let .content(content) = onEnum(of: model.state) { return content.searchQuery }
        return ""
    }

    /// State-driven only: dismissing tells the ViewModel, which closes it.
    private var sheetPresented: Binding<Bool> {
        Binding(
            get: {
                if case let .content(content) = onEnum(of: model.state) { return content.sheetOpen }
                return false
            },
            set: { if !$0 { model.vm.toLibraryState() } }
        )
    }
}

