package app.tanuki.features.reader.viewmodel

import app.tanuki.core.domain.common.service.ConnectionObserver.ConnectionStatus

/**
 * How many page images either side of the visible one the reader may warm into its cache.
 *
 * Not a constant, because the same seven pages cost nothing on Wi-Fi and cost the user money on a
 * tethered phone. `ReaderViewModel` derives the current budget from
 * [app.tanuki.core.domain.common.service.ConnectionObserver] and publishes it beside `uiState`; the
 * prefetch effect reads it as the limit for its forward and backward walk.
 *
 * Compose-free and outside `ReaderState.Content` on purpose: `Content`'s identity is load-bearing (an
 * equal-but-fresh instance costs the reader a full recomposition of its item list), and a network change
 * has no business rebuilding the page list.
 *
 * @property ahead pages to warm ahead of the visible one.
 * @property behind pages to keep warm behind it.
 */
data class PagePrefetchBudget(
    val ahead: Int,
    val behind: Int
) {
    /**
     * The pages to warm around [focusedIndex] in [items]: the next [ahead] pages, then the previous
     * [behind], nearest first in each direction. Transition slides are walked past without counting, so the
     * next chapter's first pages warm before the reader reaches them. The focused item itself is left out —
     * the layout is already loading it. Both platforms warm through this, so they warm the same pages.
     */
    fun pagesAround(
        items: List<ReaderItem>,
        focusedIndex: Int
    ): List<ReaderItem.PageItem> =
        items.pagesFrom(focusedIndex + 1, step = 1, limit = ahead) + items.pagesFrom(focusedIndex - 1, step = -1, limit = behind)

    companion object {
        /**
         * The unconstrained window: five ahead, two behind. Forward is larger because reading goes
         * forward; the two behind exist so turning back doesn't re-download the page that was on screen
         * a moment ago.
         */
        val Full = PagePrefetchBudget(ahead = 5, behind = 2)

        /**
         * The window on a link worth being frugal with — metered, `LOW_SPEED`, or offline. Two ahead is
         * still enough to cover a normal page turn without a visible fetch; nothing is kept behind,
         * because re-fetching a page the user chose to go back to is a cost they asked for, while
         * speculatively holding it is not.
         */
        val Frugal = PagePrefetchBudget(ahead = 2, behind = 0)

        /**
         * The window a link of this shape earns. `metered` and `LOW_SPEED` are separate axes (a 5G link is
         * expensive and fast), so either narrows it. Offline narrows it too rather than closing it: a
         * downloaded chapter is read from disk and still worth warming, and a warm of a source page is
         * refused by the fetcher before a socket opens.
         */
        internal fun of(
            status: ConnectionStatus,
            metered: Boolean
        ): PagePrefetchBudget = if (metered || status != ConnectionStatus.ONLINE) Frugal else Full
    }
}

/** The next [limit] pages walking from [start] in direction [step], skipping transition slides. */
private fun List<ReaderItem>.pagesFrom(
    start: Int,
    step: Int,
    limit: Int
): List<ReaderItem.PageItem> {
    val found = mutableListOf<ReaderItem.PageItem>()
    var index = start
    while (index in indices && found.size < limit) {
        val item = this[index]
        if (item is ReaderItem.PageItem) found += item
        index += step
    }
    return found
}
