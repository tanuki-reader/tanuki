package app.tanuki.platform

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
import android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView

/**
 * Keeps the system-bar icon colors readable against the current theme: light glyphs on a dark app,
 * dark glyphs on a light app. Because the app draws edge-to-edge (its content sits *behind* the status
 * bar), the platform default won't always contrast — this drives it explicitly from the resolved theme.
 *
 * Updates the window's insets controller (status **and** navigation bars). Call once near the app root with
 * the same `darkTheme` value the theme uses. It applies when the theme changes, not on every recomposition,
 * so a screen that sets its own bars over a different ground (the reader's `ReaderWindowEffect`) keeps them.
 *
 * @param darkTheme whether the app is currently rendering its dark dialect.
 */
@Composable
fun SystemBarsEffect(darkTheme: Boolean) {
    val view = LocalView.current
    if (view.isInEditMode) return
    val window = view.context.findActivity()?.window ?: return
    DisposableEffect(window, darkTheme) {
        // "Light bars" = dark glyphs, for a light app; clear the bits for dark. Covers status + nav.
        val lightBars = APPEARANCE_LIGHT_STATUS_BARS or APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (darkTheme) 0 else lightBars, lightBars)
        onDispose {}
    }
}

private tailrec fun Context.findActivity(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }
