package app.tanuki.features.reader.viewmodel

import app.tanuki.core.domain.chapter.model.Chapter
import app.tanuki.core.domain.chapter.model.PageImage
import app.tanuki.core.domain.chapter.model.ReaderPage
import kotlin.uuid.Uuid

/**
 * The reader's sliding window: which chapter is being read, whose pages are held, and which fetches are
 * in flight. One value rather than three flows, because the current chapter and the page cache must never
 * be observed apart.
 *
 * The asymmetry that forces it: a cache *larger* than the window implies is harmless — that is simply a
 * window that has not been trimmed yet. A cache *smaller* than it implies is not: dropping the chapter
 * the viewport is standing in makes [items] return an empty list, which the UI renders as a "no pages"
 * empty state in the middle of a read. Holding both in one value makes that unrepresentable, since every
 * transition below leaves a consistent pair.
 *
 * ## Why a chapter id and not a position
 *
 * [currentChapterId] names the chapter being read; its *position* is resolved against a [ReaderSession]
 * only where a radius has to be measured. A position would be meaningful only against one spine, and the
 * spine is live — a background library update can insert or drop a chapter mid-read, shifting every index
 * under the reader. An id survives that untouched, and it is also what every caller already has in hand:
 * a focused page carries its own `chapterId`, so the hot path needs no lookup at all.
 *
 * ## What is retained, and when
 *
 * At most three chapters — [RADIUS] on either side of the current one, i.e. previous · current · next.
 * Two rules keep that honest:
 *
 * - **Moving and evicting are separate transitions** — this is the reader's quiet-period rule, stated
 *   once here. [movedTo] only moves; [evicted] only drops. They are split because the current chapter
 *   moves *mid-gesture*, not on settle: a pager's `currentPage` flips once a drag passes the snap halfway
 *   point, and a strip's first visible item changes throughout a fling. Evicting on the move would pull
 *   items out from above a viewport the user still has a finger on. So the ViewModel evicts only once
 *   the chapter has been quiet for `EVICT_QUIET_MS` *and* the viewport has stopped scrolling (a quiet
 *   chapter alone isn't a parked reader: a strip fling runs on through the new chapter), which also makes
 *   oscillating across a boundary free — it never drops what it is about to need again.
 * - **[withPages] ignores an insert from outside the radius.** A fetch started before the window moved
 *   on must not put the chapter back, or the window would grow by one every time the user out-ran a load.
 *
 * ## The invariant [items] depends on
 *
 * The retained chapters stay **contiguous**, which is what lets [items] recover the run by walking outward
 * from the current chapter. Loads only ever expand the run from the current chapter, and [evicted]
 * intersects a contiguous set with an interval that contains it — still contiguous. A forward crossing
 * removes the chapter behind, so item indices shift down under the viewport; the layouts hold their place
 * by item key (Compose's `PinOnReindex`, SwiftUI's re-anchor in `ReaderScreen.swift`).
 *
 * @property currentChapterId The chapter being read; `null` before anything is.
 * @property pages Fetched pages of the retained chapters, keyed by chapter id.
 * @property loading Chapters whose page fetch is in flight — so a transition slide can show a spinner
 *   and the same chapter is never fetched twice.
 */
internal data class ReaderWindow(
    val currentChapterId: Uuid?,
    val pages: Map<Uuid, List<ReaderPage>>,
    val loading: Set<Uuid>
) {
    /** Whether this chapter's pages are held right now. */
    fun holds(chapterId: Uuid): Boolean = pages.containsKey(chapterId)

    /** Moves onto another chapter. Deliberately does **not** evict — see the class KDoc. */
    fun movedTo(chapterId: Uuid): ReaderWindow =
        if (chapterId == currentChapterId) this else copy(currentChapterId = chapterId)

    fun loadingStarted(chapterId: Uuid): ReaderWindow =
        if (chapterId in loading) this else copy(loading = loading + chapterId)

    /** Runs unconditionally, so a result dropped by [withPages] never strands its spinner. */
    fun loadingFinished(chapterId: Uuid): ReaderWindow =
        if (chapterId !in loading) this else copy(loading = loading - chapterId)

    /** Takes a completed fetch, unless the window has moved on past that chapter in the meantime. */
    fun withPages(
        session: ReaderSession,
        chapterId: Uuid,
        pages: List<ReaderPage>
    ): ReaderWindow =
        if (chapterId in retainedIds(session)) copy(pages = this.pages + (chapterId to pages)) else this

    /**
     * Drops every chapter that has fallen outside the radius. Returns `this` when nothing goes, so the
     * `MutableStateFlow` holding it conflates the no-op and the content pipeline does not re-run.
     */
    fun evicted(session: ReaderSession): ReaderWindow {
        val retained = retainedIds(session)
        if (retained.isEmpty()) return this
        val kept = pages.filterKeys { it in retained }
        return if (kept.size == pages.size) this else copy(pages = kept)
    }

    /**
     * The ids the window may hold. Empty when [currentChapterId] isn't part of [session]'s spine — a
     * window with no anchor has nothing to measure a radius from, and evicting against it would drop the
     * chapter on screen. That is also the state a spine change lands in when it removes the chapter being
     * read, so returning "retain everything" here is what keeps that case harmless.
     */
    private fun retainedIds(session: ReaderSession): Set<Uuid> {
        val index = session.positionOf(currentChapterId)
        if (index < 0) return emptySet()
        val siblings = session.siblings
        val lo = (index - RADIUS).coerceAtLeast(0)
        val hi = (index + RADIUS).coerceAtMost(siblings.lastIndex)
        return (lo..hi).mapTo(HashSet(hi - lo + 1)) { siblings[it].id }
    }

    /**
     * Flattens the contiguous run of held chapters around the current one into the reader's item list:
     * each held chapter's pages, with a transition slide at every boundary. Boundaries to a not-yet-held
     * sibling (at the two ends of the run) also get a slide, standing alone with a spinner while that
     * neighbour's pages are in flight — so the pages simply appear after it once fetched. The last chapter
     * of the series ends on [ReaderItem.End] instead.
     *
     * Walking outward from the current chapter recovers the run because the held chapters stay contiguous
     * (see the class KDoc). Empty while the current chapter's own pages aren't held.
     */
    fun items(session: ReaderSession): List<ReaderItem> {
        val siblings = session.siblings
        val currentIndex = session.positionOf(currentChapterId)
        if (currentIndex !in siblings.indices || !holds(siblings[currentIndex].id)) return emptyList()

        var lo = currentIndex
        while (lo - 1 >= 0 && holds(siblings[lo - 1].id)) lo--
        var hi = currentIndex
        while (hi + 1 <= siblings.lastIndex && holds(siblings[hi + 1].id)) hi++

        val result = ArrayList<ReaderItem>()
        if (lo - 1 >= 0) result.add(boundary(siblings[lo - 1], siblings[lo], pending = siblings[lo - 1].id))
        for (index in lo..hi) {
            val chapter = siblings[index]
            val chapterPages = pages.getValue(chapter.id)
            chapterPages.forEachIndexed { page, source -> result.add(source.toPageItem(chapter.id, page, chapterPages.size)) }
            if (index < hi) result.add(boundary(chapter, siblings[index + 1], pending = null))
        }
        result.add(if (hi + 1 <= siblings.lastIndex) boundary(siblings[hi], siblings[hi + 1], pending = siblings[hi + 1].id) else ReaderItem.End)
        return result
    }

    /** The slide between [from] and [to]; it spins while [pending] — the side not held yet — is loading. */
    private fun boundary(
        from: Chapter,
        to: Chapter,
        pending: Uuid?
    ) = ReaderItem.Transition(from.ref(), to.ref(), loading = pending != null && !holds(pending) && pending in loading)

    internal companion object {
        /** Nothing read yet — what the window resets to on a (re)load. */
        val EMPTY = ReaderWindow(currentChapterId = null, pages = emptyMap(), loading = emptySet())

        /** Chapters kept on each side of the current one: one back, one forward, so three in all. */
        const val RADIUS = 1
    }
}

private fun Chapter.ref() = ChapterRef(id, chapterNumber?.display, name?.value)

private fun ReaderPage.toPageItem(
    chapterId: Uuid,
    page: Int,
    pageCount: Int
): ReaderItem.PageItem =
    when (val source = image) {
        is PageImage.Remote -> ReaderItem.PageItem(chapterId, page, pageCount, source.url.value, source.headers, localPath = null)
        is PageImage.Local -> ReaderItem.PageItem(chapterId, page, pageCount, imageUrl = null, emptyMap(), source.path)
    }
