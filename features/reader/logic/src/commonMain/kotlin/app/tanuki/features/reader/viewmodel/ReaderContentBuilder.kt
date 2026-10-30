package app.tanuki.features.reader.viewmodel

import app.tanuki.core.domain.bookmark.model.PageBookmark
import app.tanuki.core.domain.chapter.model.PageImage
import app.tanuki.core.domain.settings.model.ReaderBackground
import app.tanuki.features.reader.viewmodel.ReaderState.Content
import kotlin.uuid.Uuid

/**
 * One window state and the item list derived from it — one value, so the two can never be combined out of
 * step. Pipeline plumbing, not screen state: the UI only ever sees the [Content] built from it.
 */
internal data class Frame(
    val window: ReaderWindow,
    val items: List<ReaderItem>
) {
    companion object {
        /** The `scan` seed; dropped before anything downstream sees it. */
        val EMPTY = Frame(ReaderWindow.EMPTY, emptyList())
    }
}

/**
 * The reader's chrome: the bars, the sheet over them, and what holds them open. One value, so the auto-hide
 * timer and the screen read the same thing.
 *
 * @property visible Whether the top/bottom bars are shown; toggled by tapping the page area.
 * @property sheet The sheet open over the reader, if any.
 * @property chaptersTab Which list the Chapters sheet shows.
 * @property scrubbing Whether a finger is on the scrubber, which holds the bars open.
 */
internal data class Chrome(
    val visible: Boolean = true,
    val sheet: ReaderSheet? = null,
    val chaptersTab: ReaderChaptersTab = ReaderChaptersTab.Chapters,
    val scrubbing: Boolean = false
) {
    /** Whether the bars should fade on their own: shown, with nothing holding them open. */
    val autoHides: Boolean get() = visible && sheet == null && !scrubbing
}

/** Everything [Content] shows besides the pages and the chrome: the background, the bookmarks, the marks. */
internal data class Extras(
    val background: ReaderBackground,
    val bookmarks: List<PageBookmark>,
    /** Read and downloaded marks for the Chapters sheet; `null` while that sheet is closed. */
    val chapterState: ChapterState?
)

internal data class ChapterState(
    val readIds: Set<Uuid>,
    val downloadedIds: Set<Uuid>
)

/**
 * Builds the [Content] for one combination of the reader's inputs. Pure: everything it reads is a
 * parameter, so the pipeline can run it as often as the inputs change.
 */
internal fun buildContent(
    session: ReaderSession,
    frame: Frame,
    pageInChapter: Int,
    chrome: Chrome,
    extras: Extras
): Content {
    val siblings = session.siblings
    val index = session.positionOf(frame.window.currentChapterId)
    val curr = siblings[index]
    val pageCount = frame.window.pages[curr.id]?.size ?: 0
    val currentPage = pageInChapter.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
    val byChapter = extras.bookmarks.groupingBy { it.chapterId }.eachCount()
    return Content(
        mangaTitle = session.mangaTitle,
        chapterUrl = curr.url.value,
        background = extras.background,
        sheet = chrome.sheet,
        chaptersTab = chrome.chaptersTab,
        isCurrentPageBookmarked = extras.bookmarks.any { it.chapterId == curr.id && it.page == currentPage },
        chapters =
            extras.chapterState?.let { state ->
                siblings.asReversed().map { chapter ->
                    ReaderChapterItem(
                        id = chapter.id,
                        numberLabel = chapter.chapterNumber?.display,
                        name = chapter.name?.value,
                        scanlator = chapter.scanlator?.value,
                        isRead = chapter.id in state.readIds,
                        isDownloaded = chapter.id in state.downloadedIds,
                        isCurrent = chapter.id == curr.id,
                        bookmarkCount = byChapter[chapter.id] ?: 0
                    )
                }
            }.orEmpty(),
        bookmarks =
            if (chrome.sheet != ReaderSheet.Chapters) {
                emptyList()
            } else {
                extras.bookmarks.map { bookmark ->
                    val chapter = siblings.getOrNull(session.positionOf(bookmark.chapterId))
                    ReaderBookmarkItem(
                        id = bookmark.id,
                        chapterId = bookmark.chapterId,
                        chapterNumberLabel = chapter?.chapterNumber?.display,
                        chapterName = chapter?.name?.value,
                        page = bookmark.page,
                        imageUrl = (bookmark.image as? PageImage.Remote)?.url?.value,
                        imageHeaders = (bookmark.image as? PageImage.Remote)?.headers.orEmpty(),
                        localPath = (bookmark.image as? PageImage.Local)?.path
                    )
                }
            },
        items = frame.items,
        initialItemKey = session.initialItemKey,
        initialItemIndex = frame.items.indexOfFirst { it.key == session.initialItemKey }.coerceAtLeast(0),
        readingMode = session.readingMode,
        chromeVisible = chrome.visible,
        currentChapterId = curr.id,
        currentPage = currentPage,
        currentPageCount = pageCount,
        chapterNumberLabel = curr.chapterNumber?.display,
        chapterName = curr.name?.value,
        hasPreviousChapter = index > 0,
        hasNextChapter = index < siblings.lastIndex
    )
}
