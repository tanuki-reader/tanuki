package app.tanuki.features.reader.composable.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.tanuki.assets.designSystem.TanukiTheme
import app.tanuki.assets.designSystem.component.EmptyLibraryIcon
import app.tanuki.assets.designSystem.component.TanukiButton
import app.tanuki.assets.designSystem.component.TanukiButtonVariant
import app.tanuki.assets.designSystem.component.TanukiLoadingIndicator
import app.tanuki.features.reader.LocalReaderInk
import app.tanuki.features.reader.LocalPageImageLoader
import app.tanuki.features.reader.resources.Res
import app.tanuki.features.reader.resources.reader_end_subtitle
import app.tanuki.features.reader.resources.reader_end_title
import app.tanuki.features.reader.resources.reader_page_error
import app.tanuki.features.reader.resources.reader_retry
import app.tanuki.features.reader.resources.reader_transition_finished
import app.tanuki.features.reader.resources.reader_transition_swipe_hint
import app.tanuki.features.reader.resources.reader_transition_up_next
import app.tanuki.features.reader.utils.rememberPageDecodeSize
import app.tanuki.features.reader.utils.toImageRequest
import app.tanuki.features.reader.viewmodel.ReaderItem
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import me.saket.telephoto.zoomable.ZoomableContentLocation
import me.saket.telephoto.zoomable.rememberZoomableState
import me.saket.telephoto.zoomable.zoomable
import org.jetbrains.compose.resources.stringResource

/** Renders one [ReaderItem]: a chapter page image, or a chapter transition slide. The [transitionModifier]
 *  sizes the slide to its host (full screen in a pager, full viewport in the strip). [zoomable] says whether
 *  a page owns its zoom gestures — true in a pager, where a page *is* the viewport; false in the long strip,
 *  which zooms every visible page together from the [WebtoonReader] level and handles taps itself. [ratios]
 *  is the strip's memory of page proportions (see [PageAspectRatios]); a pager sizes pages by the viewport
 *  and doesn't need one. */
@Composable
internal fun ReaderItemContent(
    item: ReaderItem,
    onToggleChrome: () -> Unit,
    fillHeight: Boolean = true,
    zoomable: Boolean = true,
    ratios: PageAspectRatios? = null,
    transitionModifier: Modifier = Modifier
) {
    when (item) {
        is ReaderItem.PageItem -> {
            ReaderPageImage(item, onToggleChrome, fillHeight, zoomable, ratios)
        }

        is ReaderItem.Transition -> {
            ChapterTransition(item, onToggleChrome, transitionModifier)
        }

        ReaderItem.End -> {
            EndOfSeries(onToggleChrome, transitionModifier)
        }
    }
}

/**
 * A single page's image. Fetched through the reader's dedicated page [LocalPageImageLoader] (not the
 * singleton cover loader) from wherever the page's bytes live — the source over the network, or a
 * downloaded file on disk. Which of the two is settled upstream, in `GetReaderPages`, and everything
 * from here down is identical: see `toImageRequest`.
 *
 * When [zoomable] (the paged modes), the image is wrapped in Telephoto's [zoomable] gesture layer, so the
 * page gets pinch-to-zoom, double-tap-to-zoom, and pan. Telephoto owns the fit transform
 * ([rememberZoomableState] with `autoApplyTransformations`), so the [Image] draws at natural size
 * ([ContentScale.Inside]) and the state scales it into the viewport; the decoded page's real size is handed
 * to the state via [setContentLocation] so pan/zoom bounds hug the image. The gesture layer only consumes
 * drags while zoomed in, handing the swipe back through at rest, so paging is unaffected. A single tap
 * toggles the reader chrome (double-tap is reserved for zoom) — no ripple, since the whole surface is the
 * target.
 *
 * In the long strip [zoomable] is false: a page there is one tile of a continuous image, so zooming it
 * alone would misalign the pages around it. The strip scales all of its pages together and owns the tap and
 * pinch gestures itself, leaving the page as a plain image.
 *
 * [fillHeight] distinguishes the two hosts. A pager page fills the screen and fits within it. A strip page
 * fills the *width* — always, at any load state — and takes its height from [ratios], the reader's memory of
 * page proportions: an item that has been seen or prefetched is measured at its true height straight away,
 * so nothing resizes after the fact. Sizing the strip page with [ContentScale.FillWidth] rather than
 * [ContentScale.Inside] is what keeps a not-yet-known ratio from *shrinking* the page: `Inside` would fit a
 * tall page into a too-short placeholder slot and draw it inset, so it would sit narrower than the page
 * above it — reading as if the two pages were at different zoom levels.
 */
@Composable
private fun ReaderPageImage(
    page: ReaderItem.PageItem,
    onToggleChrome: () -> Unit,
    fillHeight: Boolean = true,
    zoomable: Boolean = true,
    ratios: PageAspectRatios? = null
) {
    val context = LocalPlatformContext.current
    val decodeSize = rememberPageDecodeSize()
    val request = remember(context, page, decodeSize) { page.toImageRequest(context, decodeSize) }
    val painter =
        rememberAsyncImagePainter(model = request, imageLoader = LocalPageImageLoader.current)
    val zoomState = rememberZoomableState()

    val painterState by painter.state.collectAsState()
    // The page's size is read from the decoded result, never from `painter.intrinsicSize`: until the load
    // succeeds the painter is whatever the item was showing before (these items are recycled), so its
    // intrinsic size belongs to the previous page. Only the success result is unambiguously *this* page.
    // These are the decoded dimensions, not the source's — the page may have been downsampled to
    // `rememberPageDecodeSize` — but downsampling scales both axes by one multiplier, so the ratio the
    // strip measures with is the page's true one either way.
    val decoded: Size? =
        (painterState as? AsyncImagePainter.State.Success)
            ?.result
            ?.image
            ?.let { Size(it.width.toFloat(), it.height.toFloat()) }
            ?.takeIf { it.width > 0f && it.height > 0f }
    LaunchedEffect(decoded, zoomable) {
        if (decoded == null) return@LaunchedEffect
        ratios?.record(page.key, decoded.width, decoded.height)
        if (zoomable) {
            zoomState.setContentLocation(ZoomableContentLocation.scaledInsideAndCenterAligned(decoded))
        }
    }

    if (fillHeight) {
        Box(contentAlignment = Alignment.Center) {
            Image(
                painter = painter,
                contentDescription = null,
                modifier =
                    Modifier
                        .fillMaxSize()
                        .let { if (zoomable) it.zoomable(zoomState, onClick = { onToggleChrome() }) else it },
                contentScale = ContentScale.Inside,
                alignment = Alignment.Center
            )
            PageStatus(painterState, page.pageNumber, painter::restart)
        }
        return
    }

    val ratio =
        decoded?.let { it.width / it.height }
            ?: ratios?.of(page.key)
            ?: DEFAULT_PAGE_ASPECT_RATIO
    Box(contentAlignment = Alignment.Center) {
        Image(
            painter = painter,
            contentDescription = null,
            modifier = Modifier.fillMaxWidth().aspectRatio(ratio).clipToBounds(),
            contentScale = ContentScale.FillWidth,
            alignment = Alignment.TopCenter
        )
        PageStatus(painterState, page.pageNumber, painter::restart)
    }
}

/**
 * What a page shows over its image until the image is in: a loader, or why it failed and a retry of that
 * page alone ([onRetry] re-runs its request). Nothing once it has loaded. Text sits on the reader's ground.
 */
@Composable
private fun PageStatus(
    state: AsyncImagePainter.State,
    pageNumber: Int,
    onRetry: () -> Unit
) {
    when (state) {
        is AsyncImagePainter.State.Success -> Unit
        is AsyncImagePainter.State.Error -> {
            Column(
                modifier = Modifier.padding(TanukiTheme.spacing.x3l),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(TanukiTheme.spacing.lg)
            ) {
                Text(
                    text = stringResource(Res.string.reader_page_error, pageNumber + 1),
                    style = TanukiTheme.typography.body,
                    color = LocalReaderInk.current,
                    textAlign = TextAlign.Center
                )
                TanukiButton(
                    text = stringResource(Res.string.reader_retry),
                    onClick = onRetry,
                    variant = TanukiButtonVariant.Tonal
                )
            }
        }
        else -> TanukiLoadingIndicator()
    }
}

/**
 * The full-surface slide between two chapters: [ReaderItem.Transition.from] just finished, and
 * [ReaderItem.Transition.to] is up next. It is purely a boundary marker — the next chapter's pages sit
 * right after it, so the reader continues with one more swipe (a spinner shows while those pages are
 * still loading). Tapping toggles the chrome like a page does, so nothing on this slide can trigger an
 * accidental chapter jump.
 */
@Composable
private fun ChapterTransition(
    item: ReaderItem.Transition,
    onToggleChrome: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier =
            modifier
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onToggleChrome
                ).padding(TanukiTheme.spacing.x3l),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(TanukiTheme.spacing.lg, Alignment.CenterVertically)
    ) {
        TransitionSection(
            label = stringResource(Res.string.reader_transition_finished),
            title = chapterTitle(item.from.numberLabel, item.from.name),
            emphasized = false
        )
        TransitionSection(
            label = stringResource(Res.string.reader_transition_up_next),
            title = chapterTitle(item.to.numberLabel, item.to.name),
            emphasized = true
        )
        Spacer(Modifier.height(TanukiTheme.spacing.xs))
        if (item.loading) {
            TanukiLoadingIndicator()
        } else {
            Text(
                text = stringResource(Res.string.reader_transition_swipe_hint),
                style = TanukiTheme.typography.caption,
                color = LocalReaderInk.current.copy(alpha = FAINT_INK),
                textAlign = TextAlign.Center
            )
        }
    }
}

/**
 * The terminal slide after the last page of the last chapter: an open-book mark over a "no more chapters"
 * message, reassuring the reader they've reached the end of everything available rather than hitting a
 * silent dead-end. There is nothing to swipe into past it. Tapping toggles the chrome like a page.
 */
@Composable
private fun EndOfSeries(
    onToggleChrome: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier =
            modifier
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onToggleChrome
                ).padding(TanukiTheme.spacing.x3l),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(TanukiTheme.spacing.md, Alignment.CenterVertically)
    ) {
        EmptyLibraryIcon(tint = LocalReaderInk.current.copy(alpha = FAINT_INK), size = 56.dp)
        Text(
            text = stringResource(Res.string.reader_end_title),
            style = TanukiTheme.typography.headline,
            color = LocalReaderInk.current,
            textAlign = TextAlign.Center
        )
        Text(
            text = stringResource(Res.string.reader_end_subtitle),
            style = TanukiTheme.typography.caption,
            color = LocalReaderInk.current.copy(alpha = FAINT_INK),
            textAlign = TextAlign.Center
        )
    }
}

/**
 * A labelled chapter reference on a [ChapterTransition] slide: a small overline over the chapter title.
 * [emphasized] marks the chapter being moved *toward* (accent overline, bright title); the un-emphasized
 * form dims the chapter being left behind so the eye lands on where reading continues.
 */
@Composable
private fun TransitionSection(
    label: String,
    title: String,
    emphasized: Boolean
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(TanukiTheme.spacing.xxs)
    ) {
        Text(
            text = label,
            style = TanukiTheme.typography.overline,
            color = if (emphasized) TanukiTheme.colors.accent else LocalReaderInk.current.copy(alpha = FAINT_INK),
            textAlign = TextAlign.Center
        )
        Text(
            text = title,
            style = if (emphasized) TanukiTheme.typography.headline else TanukiTheme.typography.titleL,
            color = if (emphasized) LocalReaderInk.current else LocalReaderInk.current.copy(alpha = 0.6f),
            textAlign = TextAlign.Center
        )
    }
}

/** Secondary text on the reader's ground. */
private const val FAINT_INK = 0.55f
