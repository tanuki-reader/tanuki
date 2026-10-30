package app.tanuki.features.bookmarks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tanuki.core.domain.bookmark.model.PageBookmark
import app.tanuki.core.domain.bookmark.model.PageBookmarkEntry
import app.tanuki.core.domain.bookmark.usecase.DeletePageBookmark
import app.tanuki.core.domain.bookmark.usecase.ObserveAllPageBookmarks
import app.tanuki.core.domain.bookmark.usecase.RestorePageBookmark
import app.tanuki.core.domain.chapter.model.PageImage
import app.tanuki.core.domain.common.service.DispatcherProvider
import app.tanuki.core.domain.common.service.Logger
import app.tanuki.core.navigation.Reader
import app.tanuki.core.presentation.StateViewModel
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlin.uuid.Uuid

/**
 * Library → ⋯ → Bookmarks: every page bookmark across the library, grouped by series, newest first.
 * Opening one reads that page; deleting one is a swipe.
 */
@Inject
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
@ViewModelKey
class BookmarksViewModel(
    private val observeAllPageBookmarks: ObserveAllPageBookmarks,
    private val deletePageBookmark: DeletePageBookmark,
    private val restorePageBookmark: RestorePageBookmark,
    dispatcher: DispatcherProvider,
    logger: Logger
) : StateViewModel<BookmarksState>(dispatcher, logger, BookmarksState.Loading) {
    override val state: Flow<BookmarksState> =
        observeAllPageBookmarks().map { entries -> BookmarksState.Content(group(entries)) }

    /** Read the bookmarked page. */
    fun onOpen(row: BookmarkRow) = navigateTo(Reader(row.mangaId, row.chapterId, row.page))

    /** The bookmark [onDelete] removed, kept so [onUndoDelete] can write the same one back. */
    private var lastDeleted: PageBookmark? = null

    private val undoChannel = Channel<Unit>(Channel.BUFFERED)

    /**
     * One-shot: a bookmark was just deleted and can be undone. The host shows "Bookmark removed" with an Undo
     * action and calls [onUndoDelete] if it is tapped. A channel, not state, so a re-subscribe can't replay it.
     */
    val undoOffers: Flow<Unit> = undoChannel.receiveAsFlow()

    /** Deletes the bookmark and offers an undo ([undoOffers]); [RestorePageBookmark] writes back the same row. */
    fun onDelete(id: Uuid) {
        viewModelScope.launch {
            val removed =
                tryIo("Could not delete a bookmark") {
                    val bookmark = observeAllPageBookmarks().first().firstOrNull { it.bookmark.id == id }?.bookmark
                    deletePageBookmark(id)
                    bookmark
                }.getOrNull()
            if (removed != null) {
                lastDeleted = removed
                undoChannel.trySend(Unit)
            }
        }
    }

    /** The snackbar's Undo — put back the bookmark the last [onDelete] removed. */
    fun onUndoDelete() {
        val bookmark = lastDeleted ?: return
        lastDeleted = null
        viewModelScope.launch { tryIo("Could not restore a bookmark") { restorePageBookmark(bookmark) } }
    }
}

/**
 * Groups [entries] — newest first, as the repository returns them — by series. A series sits where its
 * newest bookmark does, and keeps its own bookmarks newest first.
 */
internal fun group(entries: List<PageBookmarkEntry>): List<BookmarkSeries> =
    entries.groupBy { it.bookmark.mangaId }.map { (mangaId, marks) ->
        val first = marks.first()
        BookmarkSeries(
            mangaId = mangaId,
            title = first.mangaTitle.value,
            coverUrl = first.cover.url?.value,
            coverHeaders = first.cover.headers,
            bookmarks =
                marks.map { entry ->
                    val image = entry.bookmark.image
                    BookmarkRow(
                        id = entry.bookmark.id,
                        mangaId = mangaId,
                        chapterId = entry.bookmark.chapterId,
                        chapterNumberLabel = entry.chapterNumber?.display,
                        chapterName = entry.chapterName?.value,
                        page = entry.bookmark.page,
                        imageUrl = (image as? PageImage.Remote)?.url?.value,
                        imageHeaders = (image as? PageImage.Remote)?.headers.orEmpty(),
                        localPath = (image as? PageImage.Local)?.path
                    )
                }
        )
    }
