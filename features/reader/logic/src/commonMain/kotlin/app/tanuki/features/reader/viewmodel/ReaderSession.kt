package app.tanuki.features.reader.viewmodel

import app.tanuki.core.domain.chapter.model.Chapter
import app.tanuki.core.domain.chapter.model.isHiddenBy
import app.tanuki.core.domain.manga.model.ReadingMode
import kotlin.uuid.Uuid

/**
 * The chapter spine the reader pages along, plus the facts that describe how to render it.
 *
 * Paired with [ReaderWindow]: this is *what chapters exist and in what order*, the window is *which of
 * them is being read and whose pages are held*. Keeping them apart is what lets the spine change — a
 * background library update landing a chapter — without disturbing the window, since the window names
 * its chapter by id rather than by position.
 *
 * @property siblings All sibling chapters the reader may page through, ascending by number, with the
 *   scanlator groups the user filtered out already removed (see [Spine.siblings]).
 * @property mangaTitle The series' title, for the chrome.
 * @property readingMode How pages are laid out.
 * @property initialItemKey The item a layout parks on when it is first composed: the resume page (or, after
 *   a reading-mode switch, the page that was on screen). A key rather than an index because the list can
 *   change before a layout parks — the previous chapter warmed in above it — and an index taken against
 *   the first list would then name a page of the wrong chapter. `Content.initialItemIndex` resolves it
 *   against the list being shown.
 */
internal data class ReaderSession(
    val siblings: List<Chapter>,
    val mangaTitle: String,
    val readingMode: ReadingMode,
    val initialItemKey: String?
) {
    /**
     * Sibling position by chapter id. Built once with the session rather than scanned per event: every
     * page focus, every transition and every eviction needs this lookup, and `siblings` is uncapped —
     * a long-running series is hundreds of chapters, which a linear scan would walk on each page turn.
     *
     * Derived, so it is declared in the body rather than as a constructor parameter: it cannot drift from
     * [siblings], and `equals` still compares only the spine itself.
     */
    private val positionById: Map<Uuid, Int> =
        siblings.withIndex().associate { (index, chapter) -> chapter.id to index }

    /** [chapterId]'s position in [siblings], or `-1` when it isn't part of this spine (or is `null`). */
    fun positionOf(chapterId: Uuid?): Int = chapterId?.let { positionById[it] } ?: -1
}

/**
 * What a [ReaderSession] is projected from: the layout, the scanlator filter, and the raw chapter list as
 * the database holds it (unsorted and unfiltered — [siblings] does that).
 */
internal data class Spine(
    val mangaTitle: String,
    val readingMode: ReadingMode,
    val hidden: Set<String>,
    val chapters: List<Chapter>
) {
    /**
     * Whether [other] would project the same session. Deliberately field-by-field rather than `equals`:
     * [Chapter] carries `progress`, which the reader rewrites on every page turn and which no session
     * reads — comparing it would re-project the session on the reader's own progress writes.
     */
    fun sameAs(other: Spine): Boolean {
        if (readingMode != other.readingMode || hidden != other.hidden || mangaTitle != other.mangaTitle) return false
        if (chapters.size != other.chapters.size) return false
        return chapters.indices.all { index ->
            val a = chapters[index]
            val b = other.chapters[index]
            a.id == b.id && a.chapterNumber == b.chapterNumber && a.name == b.name && a.scanlator == b.scanlator
        }
    }

    /**
     * The chapters the reader pages through, ascending by number: the ones the detail screen shows (the
     * groups the user filtered out are hidden), one per chapter number.
     *
     * The [opened] chapter is always kept — the user navigated straight to it (from history, say), even if
     * its group is hidden. Two groups releasing the same number would otherwise sit side by side, so
     * "previous" from 12 (group B) was 12 (group A) and "next" walked into a copy of the chapter just read;
     * for each number the opened chapter wins, then its group, then the first in source order.
     */
    fun siblings(opened: Uuid): List<Chapter> {
        val shown =
            chapters
                .filter { it.id == opened || !it.isHiddenBy(hidden) }
                .sortedWith(compareBy(nullsLast()) { it.chapterNumber })
        val group = chapters.firstOrNull { it.id == opened }?.scanlator
        return shown
            .groupBy { it.chapterNumber }
            .flatMap { (number, copies) ->
                if (number == null || copies.size == 1) {
                    copies
                } else {
                    listOf(copies.firstOrNull { it.id == opened } ?: copies.firstOrNull { it.scanlator == group } ?: copies.first())
                }
            }
    }
}
