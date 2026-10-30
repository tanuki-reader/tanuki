package app.tanuki.features.reader

import android.view.WindowInsets
import android.view.WindowInsetsController
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tanuki.assets.designSystem.TanukiTheme
import app.tanuki.assets.designSystem.component.TanukiLoadingIndicator
import app.tanuki.assets.designSystem.component.TanukiSymbols
import app.tanuki.core.navigation.NavEvent
import app.tanuki.features.reader.composable.ReaderContent
import app.tanuki.features.reader.composable.ReaderError
import app.tanuki.features.reader.resources.Res
import app.tanuki.features.reader.resources.reader_back
import app.tanuki.features.reader.viewmodel.ReaderState
import app.tanuki.features.reader.viewmodel.ReaderViewModel
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import kotlin.uuid.Uuid
import org.jetbrains.compose.resources.stringResource

/**
 * Stateful entry point for the reader. Resolves the [ReaderViewModel] from Metro — assisted with the
 * [mangaId] and [chapterId] the route carried — collects its state, and forwards its one back intent.
 *
 * The reader reads continuously across chapters *in place*: paging past the last chapter no longer
 * navigates to a fresh route, so the only screen-scoped navigation left is [NavEvent.NavBack].
 *
 * @param mangaId the series being read — so the reader can page across sibling chapters.
 * @param chapterId the chapter to open — decoded from the route by the host `NavHost`.
 * @param page the page to open at (a bookmark), or `null` to resume.
 * @param onBack invoked when navigation should pop back to the previous screen.
 */
@Composable
fun ReaderRoute(
    mangaId: Uuid,
    chapterId: Uuid,
    page: Int?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val viewModel =
        assistedMetroViewModel<ReaderViewModel, ReaderViewModel.Factory> { create(mangaId, chapterId, page) }

    LaunchedEffect(viewModel) {
        viewModel.navEvents.collect { event ->
            if (event is NavEvent.NavBack) onBack()
        }
    }

    ReaderScreen(modifier = modifier, viewModel = viewModel)
}

@Composable
private fun ReaderScreen(
    viewModel: ReaderViewModel,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val prefetchBudget by viewModel.prefetchBudget.collectAsStateWithLifecycle()

    val background = (state as? ReaderState.Content)?.background
    // `null` where there is no chrome at all: loading, the error, and a chapter with no pages.
    val chromeVisible = (state as? ReaderState.Content)?.takeIf { it.items.isNotEmpty() }?.chromeVisible
    ReaderWindowEffect(
        barsHidden = chromeVisible == false,
        // What the bars sit over: the chrome's surface while it is up, the page ground otherwise.
        barsOver = if (chromeVisible == true) MaterialTheme.colorScheme.surface else background.ground()
    )
    CompositionLocalProvider(LocalReaderInk provides background.ink()) {
    Box(modifier.fillMaxSize().background(background.ground())) {
        when (val current = state) {
            ReaderState.Loading -> {
                TanukiLoadingIndicator(Modifier.align(Alignment.Center))
            }

            ReaderState.Error -> {
                ReaderError(onRetry = viewModel::onRetry, modifier = Modifier.align(Alignment.Center))
            }

            is ReaderState.Content -> {
                ReaderContent(content = current, viewModel = viewModel, prefetchBudget = prefetchBudget)
            }
        }
        // With no chrome there is no back button but this one (system back works too).
        if (chromeVisible == null) {
            IconButton(
                onClick = viewModel::onBack,
                modifier =
                    Modifier
                        .align(Alignment.TopStart)
                        .statusBarsPadding()
                        .padding(horizontal = TanukiTheme.spacing.xs, vertical = TanukiTheme.spacing.xxs)
            ) {
                Icon(TanukiSymbols.ArrowBack, contentDescription = stringResource(Res.string.reader_back), tint = LocalReaderInk.current)
            }
        }
    }
    }
}

/**
 * The window while the reader is up: the screen stays on, the system bars hide with the chrome (a swipe
 * from the edge shows them for a moment), and their icons contrast with [barsOver]. All of it is undone
 * when the reader leaves. The app-wide bar appearance is `SystemBarsEffect` in `:shared`, which applies
 * only when the theme changes, so it never overwrites this one mid-read.
 */
@Composable
private fun ReaderWindowEffect(
    barsHidden: Boolean,
    barsOver: Color
) {
    val view = LocalView.current
    val lightBars = barsOver.luminance() > 0.5f
    val appLightBars = MaterialTheme.colorScheme.surface.luminance() > 0.5f
    DisposableEffect(view) {
        val bars = view.windowInsetsController
        val behavior = bars?.systemBarsBehavior
        view.keepScreenOn = true
        bars?.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        onDispose {
            view.keepScreenOn = false
            bars?.show(WindowInsets.Type.systemBars())
            if (behavior != null) bars.systemBarsBehavior = behavior
        }
    }
    DisposableEffect(view, barsHidden) {
        val bars = view.windowInsetsController
        if (barsHidden) bars?.hide(WindowInsets.Type.systemBars()) else bars?.show(WindowInsets.Type.systemBars())
        onDispose {}
    }
    DisposableEffect(view, lightBars, appLightBars) {
        val bars = view.windowInsetsController
        bars?.setLightBars(lightBars)
        onDispose { bars?.setLightBars(appLightBars) }
    }
}

/** "Light bars" are dark icons, for a light ground. Status and navigation bars together. */
private fun WindowInsetsController.setLightBars(light: Boolean) {
    val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
    setSystemBarsAppearance(if (light) mask else 0, mask)
}