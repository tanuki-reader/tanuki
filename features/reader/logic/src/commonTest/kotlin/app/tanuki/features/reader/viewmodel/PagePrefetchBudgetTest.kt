package app.tanuki.features.reader.viewmodel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

/** Which pages both platforms warm around the one on screen. */
class PagePrefetchBudgetTest {
    @Test
    fun `pages ahead then behind nearest first walking past slides and leaving out the focused page`() {
        val a = Uuid.random()
        val b = Uuid.random()
        val items = listOf(pageOf(a, 0), pageOf(a, 1), slide(a, b), pageOf(b, 0), pageOf(b, 1), pageOf(b, 2))

        val warmed = PagePrefetchBudget(ahead = 2, behind = 1).pagesAround(items, focusedIndex = 1)

        assertEquals(listOf(pageOf(b, 0), pageOf(b, 1), pageOf(a, 0)), warmed)
    }

    @Test
    fun `the frugal budget keeps nothing behind`() {
        val a = Uuid.random()
        val items = List(5) { pageOf(a, it) }

        assertEquals(listOf(pageOf(a, 3), pageOf(a, 4)), PagePrefetchBudget.Frugal.pagesAround(items, focusedIndex = 2))
    }
}

private fun pageOf(
    chapterId: Uuid,
    number: Int
) = ReaderItem.PageItem(chapterId, number, pageCount = 10, imageUrl = "https://example.com/$number.png", imageHeaders = emptyMap(), localPath = null)

private fun slide(
    from: Uuid,
    to: Uuid
) = ReaderItem.Transition(ChapterRef(from, "1", null), ChapterRef(to, "2", null), loading = false)
