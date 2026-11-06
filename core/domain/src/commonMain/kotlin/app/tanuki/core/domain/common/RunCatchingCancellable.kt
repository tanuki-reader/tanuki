package app.tanuki.core.domain.common

import kotlin.coroutines.cancellation.CancellationException

/**
 * [runCatching] that lets a [CancellationException] through instead of turning it into a `Failure`.
 *
 * Plain `runCatching` catches everything, cancellation included — so a load cancelled by a tab switch or
 * a superseded search would fall into the `onFailure` branch and paint an error over state that has
 * already moved on. Re-throwing keeps cancellation doing what it's supposed to: unwind silently.
 *
 * Lives in `:core:domain` so use cases, the source runtime and the app shell can reach it, not only
 * ViewModels.
 */
inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
    runCatching(block).onFailure { if (it is CancellationException) throw it }
