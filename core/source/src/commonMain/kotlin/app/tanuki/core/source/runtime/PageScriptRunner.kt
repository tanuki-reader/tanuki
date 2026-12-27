package app.tanuki.core.source.runtime

/**
 * Runs a document out of sight in the platform's browser engine, as if served from a URL, and returns
 * what its script reports. The engine half of the `browser` import's page mode ([KtorSourceHost.browser]);
 * Android's is a `WebView`, iOS's a `WKWebView`, neither ever on screen.
 *
 * The page gets a `tanuki` global: `tanuki.resolve(value)` answers, `tanuki.reject(reason)` fails with
 * [PageScriptRejected]. A page that does neither runs until the caller's timeout cancels it. What it may
 * load is the policy the host puts at its head (`KtorSourceHost.PAGE_POLICY`); a runner only has to keep
 * it from navigating.
 */
fun interface PageScriptRunner {
    suspend fun run(url: String, html: String): String
}

/** The page called `tanuki.reject(reason)`. */
class PageScriptRejected(reason: String) : Exception(reason)
