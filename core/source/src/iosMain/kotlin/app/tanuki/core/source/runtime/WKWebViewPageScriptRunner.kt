@file:OptIn(ExperimentalForeignApi::class)

package app.tanuki.core.source.runtime

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.CoreGraphics.CGRectZero
import platform.Foundation.NSURL
import platform.WebKit.WKNavigationAction
import platform.WebKit.WKNavigationActionPolicy
import platform.WebKit.WKNavigationDelegateProtocol
import platform.WebKit.WKScriptMessage
import platform.WebKit.WKScriptMessageHandlerProtocol
import platform.WebKit.WKUserContentController
import platform.WebKit.WKUserScript
import platform.WebKit.WKUserScriptInjectionTime
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.WebKit.WKWebsiteDataStore
import platform.darwin.NSObject

/**
 * [PageScriptRunner] on a `WKWebView` that is never put in a window: WebKit runs a page's script in one
 * all the same, and nothing is drawn. One view per page, on a data store of its own that is thrown away
 * with it, so the page never sees the session browser's cookies.
 *
 * What the page may load is the host's policy, at the head of the page it hands over; this only keeps the
 * page from navigating anywhere after its own load.
 */
class WKWebViewPageScriptRunner : PageScriptRunner {

    override suspend fun run(url: String, html: String): String = withContext(Dispatchers.Main) {
        val answer = CompletableDeferred<String>()
        val handler = AnswerHandler(answer)
        val configuration = WKWebViewConfiguration().apply {
            websiteDataStore = WKWebsiteDataStore.nonPersistentDataStore()
            userContentController.addUserScript(
                WKUserScript(BRIDGE, WKUserScriptInjectionTime.WKUserScriptInjectionTimeAtDocumentStart, true),
            )
            userContentController.addScriptMessageHandler(handler, HANDLER)
        }
        val view = WKWebView(CGRectZero.readValue(), configuration)
        // The view holds its delegate weakly; this local keeps it alive until the page is done.
        val stayOnPage = StayOnPage()
        view.navigationDelegate = stayOnPage
        try {
            view.loadHTMLString(html, NSURL(string = url))
            answer.await()
        } finally {
            view.stopLoading()
            view.navigationDelegate = null
            // The controller holds the handler strongly; let both go with the view.
            configuration.userContentController.removeScriptMessageHandlerForName(HANDLER)
        }
    }
}

private class AnswerHandler(private val answer: CompletableDeferred<String>) : NSObject(), WKScriptMessageHandlerProtocol {
    override fun userContentController(userContentController: WKUserContentController, didReceiveScriptMessage: WKScriptMessage) {
        val body = didReceiveScriptMessage.body as? Map<*, *> ?: return
        val ok = body["ok"] as? String
        if (ok != null) answer.complete(ok) else answer.completeExceptionally(PageScriptRejected(body["error"] as? String ?: ""))
    }
}

/** Allows the page's own load, then no navigation of it or its frames. */
private class StayOnPage : NSObject(), WKNavigationDelegateProtocol {
    private var loaded = false

    override fun webView(
        webView: WKWebView,
        decidePolicyForNavigationAction: WKNavigationAction,
        decisionHandler: (WKNavigationActionPolicy) -> Unit,
    ) {
        val first = !loaded
        loaded = true
        decisionHandler(if (first) WKNavigationActionPolicy.WKNavigationActionPolicyAllow else WKNavigationActionPolicy.WKNavigationActionPolicyCancel)
    }
}

private const val HANDLER = "tanuki"

/** The page's `tanuki` global, over the message handler. */
private const val BRIDGE = """
window.tanuki = Object.freeze({
  resolve: (value) => webkit.messageHandlers.tanuki.postMessage({ ok: String(value) }),
  reject: (reason) => webkit.messageHandlers.tanuki.postMessage({ error: String(reason) }),
});
"""
