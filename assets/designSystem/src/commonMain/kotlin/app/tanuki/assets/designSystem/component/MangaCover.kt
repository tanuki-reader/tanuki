package app.tanuki.assets.designSystem.component

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.tanuki.assets.designSystem.TanukiRadii
import app.tanuki.assets.designSystem.TanukiTheme
import app.tanuki.assets.designSystem.coverGround
import app.tanuki.assets.designSystem.resources.Res
import app.tanuki.assets.designSystem.resources.ds_downloaded
import app.tanuki.assets.designSystem.resources.ds_unread_count
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

private val DOWNLOADED_CHIP_SIZE = 20.dp
private val DOWNLOADED_GLYPH_SIZE = 16.dp

/**
 * The single manga-cover primitive for the whole app — the Library grid, the Activity leaderboard, and
 * the MangaDetail hero all render this, so cover framing lives in exactly one place (ported from the iOS
 * `MangaCoverView`).
 *
 * Fixed at a 2:3 aspect ratio; the caller sizes it via [modifier] (`Modifier.width(...)` — height
 * follows). Rounded corners and a hairline stroke frame the art. Optional unread / downloaded badges
 * overlay it for library/browse contexts.
 *
 * **Image-loader-agnostic by design.** The design system does not depend on an image library: pass the
 * decoded art via [image] (the feature layer supplies e.g., a Coil `AsyncImage` routed through the shared
 * Cloudflare-aware cover pipeline). When [image] is `null` — no cover, loading, or failure — the
 * fallback [coverGround] from [seed] shows instead. The title caption *below* a grid cover is tile
 * chrome, not part of the cover; it belongs to the library card that composes this.
 *
 * @param seed stable key (the manga id) that picks the fallback ground, so a series keeps one colour.
 * @param image optional art slot filling the cover; `null` renders the fallback ground.
 */
@Composable
fun MangaCover(
    seed: String,
    modifier: Modifier = Modifier,
    unread: UInt = 0u,
    downloaded: Boolean = false,
    cornerRadius: Dp = TanukiRadii.cover,
    image: (@Composable BoxScope.() -> Unit)? = null
) {
    val shape = RoundedCornerShape(cornerRadius)
    val colors = TanukiTheme.colors
    Box(
        modifier =
            modifier
                .aspectRatio(COVER_ASPECT)
                .clip(shape)
                .background(coverGround(seed))
                .border(0.5.dp, colors.line, shape)
    ) {
        image?.invoke(this)

        if (downloaded) {
            // The check glyph sits on a surface chip so it stays legible over any cover art, and is named
            // for TalkBack (a bare coloured dot said nothing to anyone).
            val downloadedLabel = stringResource(Res.string.ds_downloaded)
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(TanukiTheme.spacing.lg)
                        .size(DOWNLOADED_CHIP_SIZE)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surface)
                        .semantics { contentDescription = downloadedLabel }
            ) {
                DownloadedIcon(tint = colors.success, size = DOWNLOADED_GLYPH_SIZE)
            }
        }

        if (unread > 0u) {
            UnreadBadge(
                count = unread,
                modifier = Modifier.align(Alignment.TopEnd).padding(TanukiTheme.spacing.lg)
            )
        }
    }
}

/** The design system's `cover-ratio` (width / height, ~5:7); every cover surface crops to it. */
private const val COVER_ASPECT = 0.7f

@Composable
private fun UnreadBadge(
    count: UInt,
    modifier: Modifier = Modifier
) {
    val colors = TanukiTheme.colors
    val label = pluralStringResource(Res.plurals.ds_unread_count, count.toInt(), count.toInt())
    Text(
        text = count.toString(),
        style = TanukiTheme.typography.numeric,
        color = MaterialTheme.colorScheme.onPrimary,
        modifier =
            modifier
                .clearAndSetSemantics { contentDescription = label }
                .clip(TanukiRadii.pillShape)
                .background(colors.unread)
                .padding(horizontal = 6.dp, vertical = 3.dp)
    )
}

@Composable
@Preview
private fun MangaCoverPreview() {
    MangaCover(seed = "123", unread = 1u)
}

@Composable
@Preview
private fun MangaCoverPreviewDownloaded() {
    MangaCover(seed = "1234", unread = 1u, downloaded = true)
}

@Composable
@Preview
private fun MangaCoverPreviewNoImage() {
    MangaCover(seed = "12345")
}