package app.tanuki.features.reader.viewmodel

import androidx.lifecycle.viewModelScope
import app.tanuki.core.domain.bookmark.model.PageBookmark
import app.tanuki.core.domain.bookmark.usecase.ObservePageBookmarks
import app.tanuki.core.domain.bookmark.usecase.TogglePageBookmark
import app.tanuki.core.domain.chapter.model.PageImage
import app.tanuki.core.domain.chapter.model.ReaderPage
import app.tanuki.core.domain.chapter.usecase.GetReaderPages
import app.tanuki.core.domain.chapter.usecase.ObserveChapters
import app.tanuki.core.domain.chapter.usecase.UpdateReadingProgress
import app.tanuki.core.domain.common.model.Url
import app.tanuki.core.domain.common.service.ConnectionObserver
import app.tanuki.core.domain.common.service.DispatcherProvider
import app.tanuki.core.domain.common.service.Logger
import app.tanuki.core.domain.common.service.debug
import app.tanuki.core.domain.common.service.warn
import app.tanuki.core.domain.download.usecase.ObserveChapterDownloads
import app.tanuki.core.domain.manga.model.ReadingMode
import app.tanuki.core.domain.manga.model.ReadingMode.RIGHT_TO_LEFT
import app.tanuki.core.domain.manga.usecase.ObserveManga
import app.tanuki.core.domain.manga.usecase.SetReadingMode
import app.tanuki.core.domain.settings.model.ReaderBackground
import app.tanuki.core.domain.settings.usecase.ObserveReaderBackground
import app.tanuki.core.domain.settings.usecase.SetReaderBackground
import app.tanuki.core.navigation.Reader
import app.tanuki.core.presentation.TanukiViewModel
import app.tanuki.core.domain.common.runCatchingCancellable
import app.tanuki.features.reader.viewmodel.ReaderItem.PageItem
import app.tanuki.features.reader.viewmodel.ReaderState.Content
import app.tanuki.features.reader.viewmodel.ReaderState.Error
import app.tanuki.features.reader.viewmodel.ReaderState.Loading
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlin.uuid.Uuid

/**
 * Presentation logic for the reader, shared by the Compose and SwiftUI screens. Compose-free: state is a
 * [StateFlow] of [ReaderState], and the only imperative output is a [ReaderCommand.Jump].
 *
 * The reader reads *across* chapters without reloading: a sliding [ReaderWindow] holds at most three
 * chapters (previous · current · next), flattened into one item list with a transition slide at each
 * boundary. This class is the wiring; the logic it wires is pure and tested on its own:
 *
 * - [Spine] → [ReaderSession] — which chapters exist, in reading order. Live: re-projected when the
 *   chapter list changes under the reader (see [reproject]).
 * - [ReaderWindow] — which of them is being read, whose pages are held, and when the rest is evicted.
 * - [ReaderWindow.items] and [buildContent] — what the screen shows.
 *
 * What stays here: the inputs, the per-session pipelines ([runSession]), fetching ([loadChapter]), jumps
 * ([jumpTo]), progress, and the action handlers. `docs/design-reader.md` has the architecture and why
 * each piece is shaped the way it is.
 *
 * It extends [TanukiViewModel] rather than `StateViewModel` because `asState` doesn't fit: its hop to
 * [DispatcherProvider.default] would race [focusedItemKey]/[pendingJump], which the main thread writes too;
 * a jump must be sent *after* the list it names is published, which nothing upstream of `stateIn` can do;
 * and `WhileSubscribed` would reseed [frames]' memoizing `scan` on a screen that never leaves the
 * foreground. All state is mutated on the main-dispatched [viewModelScope]; only fetches hop to IO.
 *
 * Assisted-injected with what the [Reader] route carried; the UI resolves it with
 * `assistedMetroViewModel { create(mangaId, chapterId, page) }`.
 *
 * **Known gap:** a progress write still inside [PROGRESS_PERSIST_DEBOUNCE_MS] when the reader closes is
 * lost — the debounce rides on [viewModelScope]. Fixing it needs an application-scoped writer.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@AssistedInject
class ReaderViewModel(
    @Assisted private val mangaId: Uuid,
    @Assisted private val initialChapterId: Uuid,
    @Assisted private val initialPage: Int?,
    private val getReaderPages: GetReaderPages,
    private val updateReadingProgress: UpdateReadingProgress,
    private val observeChapters: ObserveChapters,
    private val observeManga: ObserveManga,
    private val observeChapterDownloads: ObserveChapterDownloads,
    private val observePageBookmarks: ObservePageBookmarks,
    private val togglePageBookmark: TogglePageBookmark,
    private val setReadingMode: SetReadingMode,
    private val observeReaderBackground: ObserveReaderBackground,
    private val setReaderBackground: SetReaderBackground,
    connectionObserver: ConnectionObserver,
    dispatcher: DispatcherProvider,
    logger: Logger
) : TanukiViewModel(dispatcher, logger) {
    val uiState: StateFlow<ReaderState>
        field = MutableStateFlow<ReaderState>(Loading)

    /** Explicit jumps the UI must apply, each sent after the list it names is in [uiState]. */
    private val _commands = Channel<ReaderCommand>(Channel.BUFFERED)
    val commands: Flow<ReaderCommand> = _commands.receiveAsFlow()

    /**
     * How far ahead and behind the UI may warm page images, as the connection currently allows (see
     * [PagePrefetchBudget.of]). Beside [uiState] rather than in [Content]: [Content]'s identity is what lets
     * the reader skip recomposing an unchanged item list, and a network change has nothing to say about it.
     * Seeded from the synchronous status reads, so the first composition already has the right window.
     */
    val prefetchBudget: StateFlow<PagePrefetchBudget> =
        combine(connectionObserver.connectivity, connectionObserver.metered, PagePrefetchBudget::of)
            .distinctUntilChanged()
            .asState(PagePrefetchBudget.of(connectionObserver.status, connectionObserver.isMetered))

    /**
     * How far the reader has got resolving what it needs. Each stage *is* one [ReaderState], and a ready
     * session is what [runSession] runs on — so the screen is fully derived from this and the inputs below.
     */
    private val bootstrap = MutableStateFlow<Bootstrap>(Bootstrap.Resolving)

    /** The resolved session, or `null` while bootstrapping or failed — what the action handlers read. */
    private val session: ReaderSession?
        get() = (bootstrap.value as? Bootstrap.Ready)?.session

    /** The chapter being read, the pages held for it and its neighbours, and the fetches in flight. */
    private val window = MutableStateFlow(ReaderWindow.EMPTY)

    /** Zero-based index of the visible page within the current chapter (drives the scrubber). */
    private val currentPageInChapter = MutableStateFlow(0)

    /** The bars, the sheet over them, and what holds them open. */
    private val chrome = MutableStateFlow(Chrome())

    /** Whether the viewport is moving, as the layout reports it; eviction waits for it to stop. */
    private val scrolling = MutableStateFlow(false)

    /**
     * This series' page bookmarks. Small, and read on every page turn (is *this* page bookmarked?), so it
     * is held for the reader's life rather than only while the sheet is open.
     */
    private val bookmarks: StateFlow<List<PageBookmark>> = observePageBookmarks(mangaId).asState(emptyList())

    /** Key of the item the viewport is on; a reading-mode switch parks the new layout on it. */
    private var focusedItemKey: String? = null

    /** A jump waiting for its chapter's pages (see [jumpTo]). */
    private var pendingJump: PendingJump? = null

    /** Progress writes waiting to be persisted. Only the newest matters — each supersedes the last. */
    private val pendingProgress =
        MutableSharedFlow<ProgressWrite>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    init {
        // Everything that reads a session runs inside it, so a retry or a re-projected spine stops all of it
        // together and starts it again on the new one.
        viewModelScope.launch {
            bootstrap.collectLatest { stage ->
                when (stage) {
                    Bootstrap.Resolving -> uiState.value = Loading
                    Bootstrap.Failed -> uiState.value = Error
                    is Bootstrap.Ready -> runSession(stage.session)
                }
            }
        }

        // One write per quiet period, so a fast swipe through a chapter writes once.
        pendingProgress
            .debounce(PROGRESS_PERSIST_DEBOUNCE_MS)
            .onEach { persistNow(it.chapterId, it.page, it.read) }
            .launchIn(viewModelScope)

        // The chapter list can change under an open reader — a library update lands a chapter, or prunes one
        // the source delisted — so the session is re-projected onto it rather than read once.
        spines()
            .onEach(::reproject)
            .launchIn(viewModelScope)

        // Shown chrome fades after [CHROME_HIDE_MS] untouched, unless a sheet is open or the scrubber held.
        // `collectLatest` restarts the wait on every change, so a tap or a sheet resets it.
        viewModelScope.launch {
            chrome.collectLatest {
                if (it.autoHides) {
                    delay(CHROME_HIDE_MS)
                    chrome.update { shown -> shown.copy(visible = false) }
                }
            }
        }

        load()
    }

    /**
     * The three pipelines of a ready session, cancelled together when it is replaced. The content pipeline
     * runs inline, so it subscribes first.
     */
    private suspend fun runSession(session: ReaderSession) =
        coroutineScope {
            // Fetch: every chapter change warms the current chapter and its successor.
            launch { window.currentChapters().collect { warm(session, it) } }

            // Evict once the reader has settled — the chapter quiet for [EVICT_QUIET_MS] *and* the viewport
            // still (see [ReaderWindow] for why both) — and warm the previous chapter on the same beat: its
            // pages land above the viewport, which the layouts only hold their place across while nothing moves.
            launch {
                combine(window.currentChapters(), scrolling) { _, moving -> moving }
                    .debounce(EVICT_QUIET_MS)
                    .filter { moving -> !moving }
                    .collect { settle(session) }
            }

            combine(session.frames(), currentPageInChapter, chrome, extras()) { frame, page, chrome, extras ->
                buildContent(session, frame, page, chrome, extras)
            }.collect { content ->
                // State first, then the jump it may complete: a jump's key is only valid against this list.
                uiState.value = content
                resolvePendingJump(content.items)
            }
        }

    /**
     * Resolves the spine and the opened chapter's pages, seeds the window, then publishes the
     * [ReaderSession] that starts [runSession].
     *
     * The **one-shot** half of the reader's bootstrap: it fetches pages, computes the resume page and
     * records the open, none of which may run twice. It starts from the first emission of [spines], the same
     * definition [reproject] keeps following, so "what chapters exist" is stated once. A failure to fetch the
     * *first* chapter resolves to [Error] with a retry; a neighbour's failure only leaves its slide empty.
     */
    private fun load() {
        bootstrap.value = Bootstrap.Resolving
        window.value = ReaderWindow.EMPTY
        focusedItemKey = null
        pendingJump = null

        viewModelScope.launch {
            // Cancellable, not plain `runCatching`: a reader closed while this resolves must unwind silently
            // rather than fall through to the failure branch and paint [Error] over a closing screen.
            val spine = runCatchingCancellable { spines().first() }.getOrNull()
            val siblings = spine?.siblings(initialChapterId).orEmpty()
            val startIndex = siblings.indexOfFirst { it.id == initialChapterId }
            val pages = if (startIndex < 0) null else fetchPages(initialChapterId)
            if (spine == null || pages == null) {
                bootstrap.value = Bootstrap.Failed
                return@launch
            }

            // Resume where the user left off — unless the chapter is finished, which reopens at its start. A
            // page the route asked for (a bookmark) wins over both. Clamped in case the count shrank.
            val progress = siblings[startIndex].progress
            val resumePage =
                (initialPage ?: if (progress?.alreadyRead == true) 0 else progress?.lastPageRead?.toInt() ?: 0)
                    .coerceIn(0, (pages.size - 1).coerceAtLeast(0))

            // Park on the resume page by key, shifted past the leading slide when a previous chapter exists
            // (its pages aren't loaded yet, so the slide is the first item). Seeded before the session is
            // published, so the first [Content] already parks there.
            val unparked = ReaderSession(siblings, spine.mangaTitle, spine.readingMode, initialItemKey = null)
            val seeded = ReaderWindow(initialChapterId, mapOf(initialChapterId to pages), emptySet())
            val parkKey = seeded.items(unparked).getOrNull((if (startIndex > 0) 1 else 0) + resumePage)?.key
            window.value = seeded
            currentPageInChapter.value = resumePage
            focusedItemKey = parkKey

            // Record the open itself: a chapter read on its only page never fires a page change, so without
            // this it would be missing from history. Marks it read only when that page is already the last.
            persistNow(initialChapterId, resumePage, read = pages.isNotEmpty() && resumePage >= pages.lastIndex)

            // The next chapter is warmed by [runSession]; the previous one only once the reader settles, since
            // prepending it now would shove the just-opened page down mid-layout.
            bootstrap.value = Bootstrap.Ready(unparked.copy(initialItemKey = parkKey))
        }
    }

    /** The reader failed to load the first chapter and the user tapped retry. */
    fun onRetry() = load()

    /** Tapping the page area toggles the reader chrome (top/bottom bars). */
    fun onToggleChrome() {
        chrome.update { it.copy(visible = !it.visible) }
    }

    /**
     * The viewport settled on the item keyed [key] (a page swipe/scroll, or the result of a command).
     * Updates the chrome, persists progress, slides the window if the page belongs to a neighbouring
     * chapter, and kicks off any loading a transition slide implies.
     *
     * By key, not index: the UI may still be drawing the list before the one in [uiState] (a chapter was
     * just prepended or evicted), and an index from that list resolved against this one names an item N
     * positions away. A key names the same item in both; one that is no longer held is ignored.
     */
    fun onItemFocused(key: String) {
        val item = (uiState.value as? Content)?.items?.firstOrNull { it.key == key } ?: return
        focusedItemKey = key
        when (item) {
            is PageItem -> onPageFocused(item)

            is ReaderItem.Transition -> onTransitionFocused(item)

            // The terminal slide carries no chapter of its own; the last page already recorded progress.
            ReaderItem.End -> Unit
        }
    }

    private fun onPageFocused(item: PageItem) {
        currentPageInChapter.value = item.pageNumber
        // The page names its own chapter, so the hot path needs no lookup. Moving the window re-points the
        // chrome and warms the new neighbour; a move to the chapter already current is a no-op the flow
        // conflates, so an in-chapter page turn costs nothing here.
        moveTo(item.chapterId, via = item.key)
        persistDebounced(item.chapterId, item.pageNumber, read = item.pageNumber >= item.pageCount - 1)
    }

    private fun onTransitionFocused(item: ReaderItem.Transition) {
        val active = session ?: return
        val current = window.value
        val fromIndex = active.positionOf(item.from.id)
        val toIndex = active.positionOf(item.to.id)

        // Anchor the window on this boundary *before* loading anything. Both sides held means an interior
        // boundary and the current chapter is already right (clamped, because a flung strip can skip the
        // pages that would have moved it); one side held means an end of the window, and the held side is
        // the one we came from. Without this, reaching the leading slide of `{i-1, i, i+1}` would ask for
        // `i-2`, which the window drops as out of range — and paging back would dead-end for good.
        val anchor =
            when {
                current.holds(item.from.id) && current.holds(item.to.id) ->
                    active.positionOf(current.currentChapterId).coerceIn(fromIndex, toIndex)

                current.holds(item.from.id) -> fromIndex

                else -> toIndex
            }
        active.siblings.getOrNull(anchor)?.let { moveTo(it.id, via = item.key) }

        // Load whichever side isn't held yet, so swiping past this slide continues seamlessly.
        when {
            !current.holds(item.from.id) -> loadChapter(item.from.id)
            !current.holds(item.to.id) -> loadChapter(item.to.id)
        }

        // A trailing boundary means the user just finished [from] — mark it read. A leading slide, entered
        // by paging *back*, anchors on [to] instead and so doesn't falsely mark its predecessor read.
        if (fromIndex == anchor) {
            current.pages[item.from.id]?.let { p -> persistDebounced(item.from.id, p.lastIndex.coerceAtLeast(0), read = true) }
        }
    }

    /** Moves the window onto [chapterId], logging real moves: several in a row with no swipe between them
     *  is the signature of a layout reporting focus it shouldn't (e.g. collapsed page placeholders). */
    private fun moveTo(
        chapterId: Uuid,
        via: String
    ) {
        val before = window.getAndUpdate { it.movedTo(chapterId) }.currentChapterId
        if (before != chapterId) logger.debug(tag, "Reader moved to chapter $chapterId via $via")
    }

    /** Scrub to page [page] of the current chapter (from the bottom-chrome slider). */
    fun onScrubToPage(page: Int) {
        val content = uiState.value as? Content ?: return
        val key = pageKey(content.currentChapterId, page)
        if (content.items.any { it.key == key }) _commands.trySend(ReaderCommand.Jump(key))
    }

    /** Jump to the start of the next chapter (bottom-chrome button). */
    fun onNextChapter() {
        val active = session ?: return
        active.siblings.getOrNull(active.positionOf(window.value.currentChapterId) + 1)?.let { jumpTo(it.id, page = 0) }
    }

    /** Jump to the start of the previous chapter (bottom-chrome button). */
    fun onPreviousChapter() {
        val active = session ?: return
        val position = active.positionOf(window.value.currentChapterId)
        if (position > 0) jumpTo(active.siblings[position - 1].id, page = 0)
    }

    /** Open any chapter of the series at its first page (the chapter list); closes the sheet. */
    fun onChapterSelected(chapterId: Uuid) {
        chrome.update { it.copy(sheet = null) }
        jumpTo(chapterId, page = 0)
    }

    /** Open a bookmarked page (the Bookmarks list); closes the sheet. */
    fun onBookmarkSelected(bookmarkId: Uuid) {
        val bookmark = bookmarks.value.firstOrNull { it.id == bookmarkId } ?: return
        chrome.update { it.copy(sheet = null) }
        jumpTo(bookmark.chapterId, bookmark.page)
    }

    fun onOpenSheet(sheet: ReaderSheet) {
        chrome.update { it.copy(sheet = sheet) }
    }

    fun onDismissSheet() {
        chrome.update { it.copy(sheet = null) }
    }

    fun onChaptersTabChange(tab: ReaderChaptersTab) {
        chrome.update { it.copy(chaptersTab = tab) }
    }

    /** The viewport started or stopped moving (a drag, a fling, a page settling); eviction waits for it. */
    fun onScrollingChange(scrolling: Boolean) {
        this.scrolling.value = scrolling
    }

    /** The scrubber was grabbed or let go; the chrome stays up while it is held. */
    fun onScrubbingChange(active: Boolean) {
        chrome.update { it.copy(scrubbing = active) }
    }

    /**
     * Bookmark the page on screen, or remove its bookmark. The page's image goes with it, for the
     * bookmark's thumbnail.
     */
    fun onToggleBookmark() {
        val content = uiState.value as? Content ?: return
        val chapterId = content.currentChapterId
        val page = content.currentPage
        val item = content.items.firstOrNull { it.key == pageKey(chapterId, page) } as? PageItem
        val image =
            item?.localPath?.let(PageImage::Local)
                ?: item?.imageUrl?.let { PageImage.Remote(Url(it), item.imageHeaders) }
        viewModelScope.launch {
            tryIo("Could not toggle a bookmark") { togglePageBookmark(mangaId, chapterId, page, image) }
        }
    }

    /**
     * Lay the series out another way. Saved on the series as the user's choice, which suggestions never
     * override; [reproject] picks it up and the layout switches in place, on the same page.
     */
    fun onReadingModeChange(mode: ReadingMode) {
        viewModelScope.launch { tryIo("Could not change the reading mode") { setReadingMode(mangaId, mode) } }
    }

    fun onBackgroundChange(background: ReaderBackground) {
        viewModelScope.launch { tryIo("Could not change the reader background") { setReaderBackground(background) } }
    }

    /** The back affordance was tapped. */
    fun onBack() {
        navigateBack()
    }

    /**
     * Lands the reader on [page] of [chapterId], from wherever it is. A held chapter is jumped to at once;
     * any other is fetched first, and the jump lands with its pages (see [loadChapter]) — unless the reader
     * has moved to another chapter by then, which says the user has moved on.
     */
    private fun jumpTo(
        chapterId: Uuid,
        page: Int
    ) {
        val active = session ?: return
        if (active.positionOf(chapterId) < 0) return
        val current = window.value
        current.pages[chapterId]?.let { pages ->
            pendingJump = null
            _commands.trySend(ReaderCommand.Jump(pageKey(chapterId, page.coerceIn(0, pages.lastIndex.coerceAtLeast(0)))))
            return
        }
        pendingJump = PendingJump(chapterId, page, from = current.currentChapterId)
        loadChapter(chapterId)
    }

    /**
     * Fetches [chapterId]'s pages into the window, unless they are held or already on their way — the one
     * path every fetch after the first takes. The result lands in **one** write, and only if the chapter is
     * still inside the window ([ReaderWindow.withPages]): a user who out-ran a slow fetch has moved on. The
     * spinner is cleared either way.
     *
     * A pending jump to this chapter lands here too, whichever caller started the fetch. It is dropped if
     * the fetch failed or the reader moved to another chapter since it was armed. Otherwise, if the window
     * won't take the pages (the target is further than a neighbour), it is reseated on the target in that
     * same write — the old pages stay on screen until then, so the reader never shows an empty list.
     */
    private fun loadChapter(chapterId: Uuid) {
        val current = window.value
        if (current.holds(chapterId) || chapterId in current.loading) return
        window.update { it.loadingStarted(chapterId) }

        viewModelScope.launch {
            val pages = fetchPages(chapterId)
            val active = session
            val jump = pendingJump?.takeIf { it.chapterId == chapterId }
            val follow = jump != null && pages != null && window.value.currentChapterId == jump.from
            if (jump != null && !follow) pendingJump = null
            window.update { held ->
                val cleared = held.loadingFinished(chapterId)
                if (pages == null || active == null) return@update cleared
                val inserted = cleared.withPages(active, chapterId, pages)
                if (follow && !inserted.holds(chapterId)) {
                    cleared.movedTo(chapterId).withPages(active, chapterId, pages).evicted(active)
                } else {
                    inserted
                }
            }
        }
    }

    private suspend fun fetchPages(chapterId: Uuid): List<ReaderPage>? =
        tryIo("Failed to load pages for chapter $chapterId", reportAs = PAGES_UNAVAILABLE) {
            getReaderPages(chapterId)
        }.getOrNull()

    /**
     * Completes the pending jump once its chapter's pages are in [items]. Runs after each new [Content] is
     * published, so the jump names an item of the list now in [uiState].
     */
    private fun resolvePendingJump(items: List<ReaderItem>) {
        val target = pendingJump ?: return
        val pages = items.filterIsInstance<PageItem>().filter { it.chapterId == target.chapterId }
        if (pages.isEmpty()) return
        pendingJump = null
        _commands.trySend(ReaderCommand.Jump(pageKey(target.chapterId, target.page.coerceIn(0, pages.lastIndex))))
    }

    /** Warms the current chapter and its successor so crossing the trailing boundary is seamless. */
    private fun warm(
        session: ReaderSession,
        chapterId: Uuid?
    ) {
        val index = session.positionOf(chapterId)
        if (index < 0) return
        loadChapter(session.siblings[index].id)
        session.siblings.getOrNull(index + 1)?.let { loadChapter(it.id) }
    }

    /** The reader has settled: drop what fell outside the window, and warm the previous chapter. */
    private fun settle(session: ReaderSession) {
        val evicted = window.updateAndGet { it.evicted(session) }
        logger.debug(tag, "Reader window holds ${evicted.pages.size} chapters")
        session.siblings.getOrNull(session.positionOf(evicted.currentChapterId) - 1)?.let { loadChapter(it.id) }
    }

    /**
     * The facts a [ReaderSession] is projected from, live.
     *
     * The gate is the whole design. Both queries are invalidated by the reader's own progress writes, so
     * an ungated subscription would re-project the session several times a chapter and fight the user's
     * paging; [Spine.sameAs] ignores progress, so a page turn is not a spine change.
     *
     * **Accepted cost:** the manga query is a six-table projection, re-running on each of our own progress
     * writes only to be discarded here. A narrow "reading mode and scanlator filter" read would fix that.
     */
    private fun spines(): Flow<Spine> =
        combine(observeManga(mangaId), observeChapters(mangaId)) { manga, chapters ->
            Spine(
                mangaTitle = manga?.title?.value.orEmpty(),
                readingMode = manga?.readingMode ?: RIGHT_TO_LEFT,
                hidden = manga?.filteredScanlators.orEmpty(),
                chapters = chapters
            )
        }.distinctUntilChanged { old, new -> old.sameAs(new) }

    /**
     * Rebuilds the session on a spine that has changed under the reader.
     *
     * One rule: **a spine change that removes the chapter being read is ignored** — ripping the page list
     * out from under someone mid-chapter is worse than showing a chapter the source has since delisted.
     * Everything else needs no care, since [ReaderWindow] names its chapter by id.
     *
     * A new reading mode means a new layout, which parks on [ReaderSession.initialItemKey] when it is first
     * composed — so that key moves to the page on screen, and the switch keeps the page.
     */
    private fun reproject(spine: Spine) {
        val current = session ?: return
        val reading = window.value.currentChapterId ?: return
        val siblings = spine.siblings(initialChapterId)
        if (siblings.none { it.id == reading }) return
        val initialItemKey =
            if (spine.readingMode == current.readingMode) current.initialItemKey else focusedItemKey ?: current.initialItemKey
        val next = ReaderSession(siblings, spine.mangaTitle, spine.readingMode, initialItemKey)
        if (next != current) bootstrap.value = Bootstrap.Ready(next)
    }

    /**
     * Everything [Content] shows besides the pages and the chrome. The Chapters sheet's read and downloaded
     * marks come from live queries — the session's chapters ignore progress (see [Spine.sameAs]) — which
     * run only while that sheet is open, so a page turn never wakes them.
     */
    private fun extras(): Flow<Extras> {
        val chapterState =
            chrome
                .map { it.sheet == ReaderSheet.Chapters }
                .distinctUntilChanged()
                .flatMapLatest { open ->
                    if (!open) {
                        flowOf(null)
                    } else {
                        combine(observeChapters(mangaId), observeChapterDownloads(mangaId)) { chapters, downloads ->
                            ChapterState(
                                readIds = chapters.filter { it.progress?.alreadyRead == true }.mapTo(HashSet()) { it.id },
                                downloadedIds = downloads.filterValues { it.isComplete }.keys
                            )
                        }
                    }
                }
        return combine(observeReaderBackground(), bookmarks, chapterState, ::Extras)
    }

    /**
     * The window paired with the item list built from it, rebuilt only when [window] changes — a page turn
     * inside a chapter never writes it, and the chrome doesn't reach this flow.
     *
     * A chapter crossing does write it but builds a structurally identical list; the `scan` hands the
     * **previous instance** forward then, because Compose skips on equality of a stable type and
     * `Content.items` is what the whole page tree hangs off. Building a list to throw it away is cheap;
     * handing the UI a new reference for an unchanged list is what costs a recomposition.
     */
    private fun ReaderSession.frames(): Flow<Frame> =
        window
            .scan(Frame.EMPTY) { previous, held ->
                val rebuilt = held.items(this)
                Frame(held, if (rebuilt == previous.items) previous.items else rebuilt)
            }.drop(1)

    /** The chapter being read, changing only when the reader actually moves between chapters. */
    private fun StateFlow<ReaderWindow>.currentChapters(): Flow<Uuid?> = map { it.currentChapterId }.distinctUntilChanged()

    private fun persistDebounced(
        chapterId: Uuid,
        page: Int,
        read: Boolean
    ) {
        pendingProgress.tryEmit(ProgressWrite(chapterId, page, read))
    }

    private suspend fun persistNow(
        chapterId: Uuid,
        page: Int,
        read: Boolean
    ) {
        // Cancellable so a write abandoned with the reader isn't logged as a failure — it didn't fail,
        // it was dropped, and the next open resumes from whatever did land.
        runCatchingCancellable { updateReadingProgress(chapterId, page.toUInt(), read = read) }
            .onFailure { logger.warn(tag, "Failed to persist progress for chapter $chapterId", it) }
    }

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ManualViewModelAssistedFactory {
        fun create(
            mangaId: Uuid,
            initialChapterId: Uuid,
            initialPage: Int?
        ): ReaderViewModel
    }

    /**
     * How far the reader has got resolving what it needs to render. A sealed stage rather than a nullable
     * session so [Loading] and [Error] are derived like everything else.
     */
    private sealed interface Bootstrap {
        /** Opening, or reloading after a retry. */
        data object Resolving : Bootstrap

        /** The chapter or its pages could not be resolved; the UI offers a retry. */
        data object Failed : Bootstrap

        /** Ready to read. */
        data class Ready(val session: ReaderSession) : Bootstrap
    }

    /**
     * A jump waiting for its chapter's pages: [page] is clamped to the chapter once they land, and [from]
     * is the chapter being read when it was asked for — reading on into another one cancels it.
     */
    private data class PendingJump(
        val chapterId: Uuid,
        val page: Int,
        val from: Uuid?
    )

    /** One pending progress write, queued through [pendingProgress]. */
    private data class ProgressWrite(
        val chapterId: Uuid,
        val page: Int,
        val read: Boolean
    )

    internal companion object {
        /** Crash-reporting label for a chapter whose page list could not be resolved. */
        const val PAGES_UNAVAILABLE = "reader.pages_unavailable"

        /** Wait this long after the last page change before writing, so a fast swipe writes once. */
        const val PROGRESS_PERSIST_DEBOUNCE_MS = 400L

        /** How long the current chapter must hold still before eviction; see [ReaderWindow] for why. */
        const val EVICT_QUIET_MS = 750L

        /** How long the chrome stays up untouched before it fades. */
        const val CHROME_HIDE_MS = 3_000L
    }
}
