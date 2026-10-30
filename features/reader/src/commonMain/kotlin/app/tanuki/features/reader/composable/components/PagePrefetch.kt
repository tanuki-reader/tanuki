package app.tanuki.features.reader.composable.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import app.tanuki.features.reader.LocalPageImageLoader
import app.tanuki.features.reader.utils.rememberPageDecodeSize
import app.tanuki.features.reader.utils.toImageRequest
import app.tanuki.features.reader.viewmodel.PagePrefetchBudget
import app.tanuki.features.reader.viewmodel.ReaderItem
import coil3.Canvas
import coil3.Image
import coil3.compose.LocalPlatformContext
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.request.CachePolicy

/**
 * Enqueues the pages around the focused item into the page cache, so paging forward hits a warm cache and
 * scrolling back doesn't refetch what just left the screen. Walks past transition slides and across chapter
 * boundaries, so the first pages of the next chapter warm up before the reader reaches them. A prefetch that
 * doesn't finish before the user arrives simply becomes a normal load.
 *
 * Warming a page also teaches [ratios] its proportions before it is ever composed, so the long strip can
 * reserve the right height the first time an item appears instead of correcting it once the image lands.
 * The size is picked up from the request's own success callback rather than by awaiting the load, so the
 * warm is not tied to the lifetime of the effect that started it.
 *
 * ## How much is warmed
 *
 * [budget] rather than a constant: `ReaderViewModel` derives it from the connection, so a metered hotspot
 * or a `LOW_SPEED` link narrows the window to two pages ahead and none behind. A budget change does **not**
 * discard what is already warm — it only changes how far the next walk reaches.
 *
 * ## What is decoded
 *
 * Only what will still be in the memory cache when the reader gets there. The page cache holds three or
 * four decoded pages (15 % of the app's memory class, ~38 MB on a 256 MB phone, against 7–13 MB a page),
 * so decoding the whole window just evicts the next page to make room for the far ones, and it is decoded
 * again from disk as the user turns to it. Without [ratios] (the pager, which sizes a page by the viewport)
 * only [nearestPages] are decoded, and the rest of the window is fetched into the disk cache and left
 * encoded. The strip passes [ratios] and still decodes its whole window: there, a far page's height is
 * worth the decode.
 *
 * The decoding warmer is scoped to the pages it decodes, so a page that leaves that range and comes back
 * (turning back, or forward again) is enqueued again: a memory-cache hit that renews its place in the LRU,
 * or a decode from disk if it was evicted, done while the user is still on the page before it.
 *
 * ## What is cancelled
 *
 * A warm whose page has left the window is **called off**, not left to finish. Fire-and-forget warming
 * meant a fast scroll enqueued and then fully downloaded every page it flew past, on a screen the user was
 * already well beyond. The one exception is the page at [focusedIndex] itself: focus advancing by one moves
 * the visible page out of the *warm* window, and cancelling that download is exactly backwards, so its key
 * is always retained. Leaving the composition cancels everything, so the reader's downloads don't outlive
 * the reader.
 *
 * **Only pages that actually entered the window are enqueued.** Focus moves one item at a time, so re-running
 * the whole window on every move would hand the loader the same requests over and over — each one a fresh
 * job, a cache probe, and on a miss a redundant HTTP call, which costs radio wake-ups more than it costs
 * CPU. [PageWarmer] remembers what has already been handed over so a focus change enqueues at most the
 * pages that just came into range, and forgets a warm that failed or was cancelled so it can be retried the
 * next time focus passes it. A page warmed to disk is never fetched twice: the page loader de-duplicates
 * concurrent downloads, so its decode warm (or the page itself) waits for the one in flight.
 *
 * The warmers are trimmed to the live item list on every window slide, so they stay bounded as the reader's
 * chapter window moves rather than accumulating one entry per page ever read.
 */
@Composable
internal fun PagePrefetch(
    items: List<ReaderItem>,
    focusedIndex: Int,
    budget: PagePrefetchBudget,
    ratios: PageAspectRatios? = null
) {
    val imageLoader = LocalPageImageLoader.current
    val context = LocalPlatformContext.current
    val decodeSize = rememberPageDecodeSize()
    // Keyed on the decode size as well as the loader: a resize or rotation means a different bitmap to warm,
    // so everything becomes worth enqueuing again. Deliberately not keyed on [budget] — a network change
    // must not throw away pages that are already warm.
    val warmer = remember(imageLoader, decodeSize) { PageWarmer() }
    // The bytes on disk don't depend on the decode size.
    val diskWarmer = remember(imageLoader) { PageWarmer() }

    // Pages that left the item list can never be enqueued from here again. Keyed on [items] alone, not on
    // the focus: this is a window-scoped trim, and the reader hands the same list instance back on a page
    // turn, so it runs when the chapter window slides rather than per turn.
    LaunchedEffect(items) {
        val keys = items.mapTo(HashSet(items.size)) { it.key }
        warmer.retain(keys)
        diskWarmer.retain(keys)
    }

    DisposableEffect(warmer, diskWarmer) {
        onDispose {
            warmer.cancelAll()
            diskWarmer.cancelAll()
        }
    }

    LaunchedEffect(focusedIndex, items, decodeSize, budget) {
        val window = budget.pagesAround(items, focusedIndex)
        val decoded = if (ratios != null) window else budget.nearestPages(items, focusedIndex)

        val focused = listOfNotNull(items.getOrNull(focusedIndex)?.key)
        warmer.retain(decoded.mapTo(HashSet()) { it.key } + focused)
        diskWarmer.cancelOutside(window.mapTo(HashSet()) { it.key } + focused)

        for (item in window) {
            val decode = item in decoded
            val target = if (decode) warmer else diskWarmer
            target.warm(item.key) {
                val request =
                    item
                        .toImageRequest(context, decodeSize)
                        .newBuilder()
                        .apply {
                            // Memory cache off as well: its key ignores the decoder, so the stand-in image
                            // would otherwise be served for this page.
                            if (!decode) decoderFactory(FetchOnly).memoryCachePolicy(CachePolicy.DISABLED)
                        }.listener(
                            onSuccess = { _, result ->
                                ratios?.record(
                                    key = item.key,
                                    width = result.image.width.toFloat(),
                                    height = result.image.height.toFloat()
                                )
                                target.settled(item.key)
                            },
                            onError = { _, _ -> target.forget(item.key) }
                        ).build()
                val disposable = imageLoader.enqueue(request)
                WarmHandle { disposable.dispose() }
            }
        }
    }
}

/**
 * The pages around [focusedIndex] worth decoding ahead of time when nothing needs their size: the nearest
 * one each way, within this budget. The next page is decoded right after the user lands on a page, so it
 * is the newest entry in the memory cache when they turn to it; anything farther would be evicted by the
 * pages decoded after it before the reader got there.
 */
internal fun PagePrefetchBudget.nearestPages(
    items: List<ReaderItem>,
    focusedIndex: Int
): List<ReaderItem.PageItem> = PagePrefetchBudget(ahead = minOf(ahead, 1), behind = minOf(behind, 1)).pagesAround(items, focusedIndex)

/** Stops a request once its bytes are in the disk cache (Coil writes them before decoding), without
 *  reading or decoding them. */
private val FetchOnly = Decoder.Factory { _, _, _ -> Decoder { DecodeResult(image = NoImage, isSampled = false) } }

/** What [FetchOnly] hands back. Never drawn: a warm has no target. */
private object NoImage : Image {
    override val size: Long = 0
    override val width: Int = -1
    override val height: Int = -1
    override val shareable: Boolean = true

    override fun draw(canvas: Canvas) = Unit
}
