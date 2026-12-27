package app.tanuki.core.source.runtime

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [PageScriptRunner] on a `WebView` that is never attached to a window: JavaScript runs in one all the
 * same, and nothing is drawn. One view per page, destroyed when it answers or the caller gives up.
 *
 * What the page may load is the host's policy, at the head of the page it hands over; this only keeps the
 * page from navigating anywhere. The page shares the app's `CookieManager` with the session browser
 * (Android's WebView has one cookie store per process), but it only ever runs on the calling source's own
 * site, whose cookies that source's requests carry anyway.
 */
class WebViewPageScriptRunner(private val context: Context) : PageScriptRunner {

    @SuppressLint("SetJavaScriptEnabled")
    override suspend fun run(url: String, html: String): String = withContext(Dispatchers.Main) {
        val answer = CompletableDeferred<String>()
        val view = WebView(context.applicationContext)
        try {
            view.settings.apply {
                javaScriptEnabled = true
                allowFileAccess = false
                allowContentAccess = false
            }
            view.webViewClient = StayOnPage
            // Called on the WebView's own JavaBridge thread; completing a deferred is safe from there.
            view.addJavascriptInterface(
                object {
                    @JavascriptInterface
                    fun resolve(value: String?) {
                        answer.complete(value.orEmpty())
                    }

                    @JavascriptInterface
                    fun reject(reason: String?) {
                        answer.completeExceptionally(PageScriptRejected(reason.orEmpty()))
                    }
                },
                "tanuki",
            )
            view.loadDataWithBaseURL(url, html, "text/html", "utf-8", null)
            answer.await()
        } finally {
            view.stopLoading()
            view.destroy()
        }
    }
}

/** Lets the page load what its policy allows, but never navigate away (or a frame of it). */
private object StayOnPage : WebViewClient() {
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
}
