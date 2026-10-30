package app.tanuki.core.metadata

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/** The platform's Ktor engine (OkHttp / Darwin) with no source plugins: these are plain APIs. */
internal expect fun metadataHttpClient(): HttpClient

/** Give up on a host that doesn't accept the connection in this long. */
private const val CONNECT_TIMEOUT_MS = 15_000L

/** Longest silence mid-response; a stalled provider must not park enrichment. */
private const val SOCKET_TIMEOUT_MS = 30_000L

/** Whole-call ceiling: these are small JSON calls, and there is no interactive step to outwait. */
private const val REQUEST_TIMEOUT_MS = 60_000L

/** Applied by each platform's [metadataHttpClient] so neither engine's (absent or lax) defaults apply. */
internal fun HttpClientConfig<*>.installMetadataTimeouts() {
    install(HttpTimeout) {
        connectTimeoutMillis = CONNECT_TIMEOUT_MS
        socketTimeoutMillis = SOCKET_TIMEOUT_MS
        requestTimeoutMillis = REQUEST_TIMEOUT_MS
    }
}

/**
 * Spaces calls at least [interval] apart — under a provider's rate limit (AniList allows 90 a minute).
 * ponytail: one global spacing, not a token bucket; enrichment runs one series at a time, so bursts
 * never happen. Use a bucket if bulk enrichment (e.g. a library-wide refresh) is ever added.
 */
internal class RateLimiter(
    private val interval: Duration
) {
    private val mutex = Mutex()
    private var last = Instant.DISTANT_PAST

    suspend fun <T> run(block: suspend () -> T): T {
        mutex.withLock {
            val wait = interval - (Clock.System.now() - last)
            if (wait.isPositive()) delay(wait)
            last = Clock.System.now()
        }
        return block()
    }
}

private val TAG = Regex("<[^>]+>")
private val BLANK_LINES = Regex("\n{3,}")

/** Provider text arrives with `<br>`s and entities; this is the plain text a page shows. */
internal fun String.stripHtml(): String =
    replace(Regex("(?i)<br\\s*/?>"), "\n")
        .replace(TAG, "")
        .replace("&amp;", "&").replace("&quot;", "\"").replace("&#039;", "'").replace("&lt;", "<").replace("&gt;", ">")
        .replace(BLANK_LINES, "\n\n")
        .trim()
