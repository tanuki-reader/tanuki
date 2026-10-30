package app.tanuki.features.reader.composable.components

import app.tanuki.features.reader.viewmodel.ChapterRef
import app.tanuki.features.reader.viewmodel.PagePrefetchBudget
import app.tanuki.features.reader.viewmodel.ReaderItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

/** Which pages of the warm window the pager decodes; the rest are only fetched to disk. */
class NearestPagesTest {
    private val a = Uuid.random()
    private val b = Uuid.random()
    private val items =
        listOf(
            page(a, 0),
            page(a, 1),
            page(a, 2),
            ReaderItem.Transition(ChapterRef(a, "1", null), ChapterRef(b, "2", null), loading = false),
            page(b, 0),
            page(b, 1),
            page(b, 2),
            page(b, 3),
            page(b, 4)
        )

    @Test
    fun `the full budget decodes the next page past a slide and the one behind, and leaves the rest to disk`() {
        val window = PagePrefetchBudget.Full.pagesAround(items, focusedIndex = 2)
        val decoded = PagePrefetchBudget.Full.nearestPages(items, focusedIndex = 2)

        assertEquals(listOf(page(b, 0), page(a, 1)), decoded)
        assertEquals(listOf(page(b, 1), page(b, 2), page(b, 3), page(b, 4), page(a, 0)), window - decoded.toSet())
    }

    @Test
    fun `the frugal budget decodes only the next page`() {
        assertEquals(listOf(page(b, 0)), PagePrefetchBudget.Frugal.nearestPages(items, focusedIndex = 2))
    }
}

private fun page(
    chapterId: Uuid,
    number: Int
) = ReaderItem.PageItem(chapterId, number, pageCount = 10, imageUrl = "https://example.com/$number.png", imageHeaders = emptyMap(), localPath = null)
