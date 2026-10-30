package app.tanuki.features.bookmarks.viewmodel

import app.tanuki.core.domain.bookmark.model.PageBookmark
import app.tanuki.core.domain.bookmark.model.PageBookmarkEntry
import app.tanuki.core.domain.bookmark.usecase.DeletePageBookmark
import app.tanuki.core.domain.bookmark.usecase.ObserveAllPageBookmarks
import app.tanuki.core.domain.bookmark.usecase.RestorePageBookmark
import app.tanuki.core.domain.chapter.model.PageImage
import app.tanuki.core.domain.common.model.Text
import app.tanuki.core.domain.common.model.Url
import app.tanuki.core.domain.common.service.DispatcherProvider
import app.tanuki.core.domain.common.service.LogPriority
import app.tanuki.core.domain.common.service.Logger
import app.tanuki.core.domain.manga.model.MangaCover
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Delete offers an Undo, and Undo writes back the very bookmark that went (same id and creation time). */
@OptIn(ExperimentalCoroutinesApi::class)
class BookmarksViewModelTest {
    @BeforeTest
    fun setUp() = Dispatchers.setMain(StandardTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `deleting a bookmark offers an undo that restores the same bookmark`() = runTest {
        val kept = bookmark(page = 1)
        val removed = bookmark(page = 7)
        val bookmarks = MutableStateFlow(listOf(entry(kept), entry(removed)))
        val deleted = mutableListOf<Uuid>()
        val restored = mutableListOf<PageBookmark>()
        val viewModel =
            BookmarksViewModel(
                observeAllPageBookmarks =
                    object : ObserveAllPageBookmarks {
                        override fun invoke(): Flow<List<PageBookmarkEntry>> = bookmarks
                    },
                deletePageBookmark =
                    object : DeletePageBookmark {
                        override suspend fun invoke(id: Uuid) {
                            deleted += id
                        }
                    },
                restorePageBookmark =
                    object : RestorePageBookmark {
                        override suspend fun invoke(bookmark: PageBookmark) {
                            restored += bookmark
                        }
                    },
                dispatcher = ImmediateDispatchers,
                logger = SilentLogger
            )
        val offers = mutableListOf<Unit>()
        val watching = launch { viewModel.undoOffers.collect { offers += it } }
        runCurrent()

        viewModel.onDelete(removed.id)
        runCurrent()
        assertEquals(listOf(removed.id), deleted)
        assertEquals(1, offers.size)

        viewModel.onUndoDelete()
        runCurrent()
        assertEquals(listOf(removed), restored)

        viewModel.onUndoDelete()
        runCurrent()
        assertEquals(1, restored.size)
        watching.cancel()
    }

    private fun bookmark(page: Int) =
        PageBookmark(
            id = Uuid.random(),
            mangaId = MANGA_ID,
            chapterId = Uuid.random(),
            page = page,
            createdAt = Instant.fromEpochSeconds(1_700_000_000L + page),
            image = PageImage.Remote(Url("https://example.com/$page.png"), emptyMap())
        )

    private fun entry(bookmark: PageBookmark) =
        PageBookmarkEntry(
            bookmark = bookmark,
            mangaTitle = Text("Berserk"),
            cover = MangaCover(MANGA_ID, null),
            chapterNumber = null,
            chapterName = null
        )

    private companion object {
        val MANGA_ID: Uuid = Uuid.random()
    }
}

private object ImmediateDispatchers : DispatcherProvider {
    override val default: CoroutineDispatcher get() = Dispatchers.Main
    override val io: CoroutineDispatcher get() = Dispatchers.Main
    override val main: CoroutineDispatcher get() = Dispatchers.Main
}

private object SilentLogger : Logger {
    override fun log(
        priority: LogPriority,
        tag: String?,
        message: String?,
        throwable: Throwable?,
        analyticsEvent: String?,
        addToBreadcrumbs: Boolean
    ) = Unit

    override fun addReceiver(receiver: Logger.LogReceiver) = Unit

    override fun removeReceiver(receiver: Logger.LogReceiver) = Unit
}
