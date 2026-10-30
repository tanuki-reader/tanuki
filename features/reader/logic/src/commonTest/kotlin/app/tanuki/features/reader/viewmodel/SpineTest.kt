package app.tanuki.features.reader.viewmodel

import app.tanuki.core.domain.chapter.model.Chapter
import app.tanuki.core.domain.chapter.model.ChapterNumber
import app.tanuki.core.domain.chapter.model.ReadingProgress
import app.tanuki.core.domain.common.model.Text
import app.tanuki.core.domain.common.model.Url
import app.tanuki.core.domain.manga.model.ReadingMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Which chapters the reader pages through, and when a spine change is worth re-projecting the session. */
class SpineTest {
    @Test
    fun `hidden groups are left out but the opened chapter is kept`() {
        val shown = numbered(1, "A")
        val hidden = numbered(2, "B")
        val opened = numbered(3, "B")
        val spine = spine(opened, hidden, shown, hidden = setOf("B"))

        assertEquals(listOf(shown, opened), spine.siblings(opened.id))
    }

    @Test
    fun `one chapter per number preferring the opened chapter then its group then the first copy`() {
        val oneA = numbered(1, "A")
        val oneB = numbered(1, "B")
        val twoA = numbered(2, "A")
        val twoB = numbered(2, "B")
        val threeC = numbered(3, "C")
        val threeD = numbered(3, "D")
        val spine = spine(oneA, oneB, twoA, twoB, threeC, threeD)

        assertEquals(listOf(oneB, twoB, threeC), spine.siblings(twoB.id))
    }

    @Test
    fun `chapters run in ascending number with the unnumbered ones last`() {
        val unnumbered = numbered(null, null)
        val two = numbered(2, null)
        val one = numbered(1, null)

        assertEquals(listOf(one, two, unnumbered), spine(unnumbered, two, one).siblings(one.id))
    }

    @Test
    fun `reading progress is not a spine change but a new chapter is`() {
        val one = numbered(1, null)
        val spine = spine(one)

        assertTrue(spine.sameAs(spine(one.copy(progress = ReadingProgress(false, 3u, alreadyRead = true)))))
        assertFalse(spine.sameAs(spine(one, numbered(2, null))))
    }
}

private fun spine(
    vararg chapters: Chapter,
    hidden: Set<String> = emptySet()
) = Spine(mangaTitle = "Berserk", readingMode = ReadingMode.RIGHT_TO_LEFT, hidden = hidden, chapters = chapters.toList())

private fun numbered(
    number: Int?,
    group: String?
): Chapter =
    Chapter(
        id = Uuid.random(),
        mangaId = SPINE_MANGA,
        chapterNumber = number?.let(::ChapterNumber),
        name = null,
        scanlator = group?.let(::Text),
        sourceChapterKey = Text("ch-$number-$group"),
        url = Url("https://example.com/chapter/$number"),
        dateUpload = null,
        dateFetch = Instant.DISTANT_PAST,
        progress = null
    )

private val SPINE_MANGA: Uuid = Uuid.random()
