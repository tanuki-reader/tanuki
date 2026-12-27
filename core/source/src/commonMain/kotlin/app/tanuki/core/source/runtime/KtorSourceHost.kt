package app.tanuki.core.source.runtime

import app.tanuki.core.domain.common.service.Logger
import app.tanuki.core.domain.common.service.LogPriority
import app.tanuki.core.source.abi.Wire
import app.tanuki.core.source.abi.Wire.HttpRequestWire
import app.tanuki.core.source.abi.Wire.HttpResponseWire
import app.tanuki.core.source.net.GuestScope
import app.tanuki.core.source.net.GuestScopeAttribute
import app.tanuki.core.source.net.cookie.SourceCookieJar
import app.tanuki.core.source.net.requireRemoteTarget
import app.tanuki.core.source.net.session.SiteSessionCompletion
import app.tanuki.core.source.net.session.SiteSessionCoordinator
import app.tanuki.core.source.net.session.SiteSessionReason
import app.tanuki.core.source.net.session.SiteSessionRequest
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.ktor.client.HttpClient
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpMethod
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * [SourceHost] backed by the app's shared Ktor [HttpClient] — the single client the Cloudflare
 * interceptor and cookie jar are installed on. One instance serves all sources; which source is calling
 * arrives as a [GuestSite] on the call's context (see [GuestHost]).
 *
 * Every request is tagged with that source's [GuestScope], so it carries stored cookies and the
 * cf_clearance only for the source's own site, and is refused if it targets this device or its network.
 * The [browser] import is held to the source's own site the same way.
 */
@OptIn(ExperimentalEncodingApi::class)
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class KtorSourceHost(
    private val client: HttpClient,
    private val logger: Logger,
    private val pages: PageScriptRunner,
    private val sessions: SiteSessionCoordinator,
    private val cookieJar: SourceCookieJar,
    private val pageTimeout: Duration = 30.seconds,
    private val clock: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) : SourceHost {
    private class Answer(val reply: Wire.Envelope<String>, val until: ComparableTimeMark)

    /**
     * Recent page replies by (url, html): what lets a source with no memory of its own afford a page. A
     * failure is remembered too, briefly, so callers queued behind a page that won't answer don't each
     * wait out the timeout again.
     */
    private val answers = LinkedHashMap<Pair<String, String>, Answer>()

    // ponytail: one page at a time for every source, which also makes a second identical request wait for
    // the first's answer instead of running it twice. Upgrade: a lock per (url, html) if pages pile up.
    private val pageTurn = Mutex()

    override suspend fun httpRequest(request: HttpRequestWire): HttpResponseWire {
        val scope = GuestScope(currentCoroutineContext()[GuestSite]?.baseUrl)
        val response: HttpResponse = client.request(request.url) {
            // Checked here too, not only per hop in the cookie plugin, so a refusal fails at once rather
            // than after the client's retries.
            requireRemoteTarget(url)
            attributes.put(GuestScopeAttribute, scope)
            method = HttpMethod.parse(request.method)
            request.headers.forEach { (name, value) -> headers.append(name, value) }
            request.bodyBase64?.let { setBody(Base64.decode(it)) }
        }
        return HttpResponseWire(
            status = response.status.value,
            headers = response.headers.entries().associate { (name, values) -> name to values.joinToString(", ") },
            body = response.readRawBytes(),
        )
    }

    override suspend fun browser(request: Wire.BrowserRequestWire): Wire.Envelope<String> {
        val scope = GuestScope(currentCoroutineContext()[GuestSite]?.baseUrl)
        val url = runCatching { URLBuilder(request.url).also(::requireRemoteTarget) }.getOrNull()
        if (url == null || url.protocol != URLProtocol.HTTPS || !scope.covers(url.host)) {
            return failure("Sources may only open pages on their own site, over HTTPS.", "refused")
        }
        val html = request.html
        val cookie = request.cookie
        return when {
            html != null && cookie == null -> runPage(request.url, html)
            cookie != null && html == null -> passCheck(request.url, url.host, cookie)
            else -> failure("A browser request needs exactly one of html and cookie.", "refused")
        }
    }

    private suspend fun runPage(url: String, html: String): Wire.Envelope<String> = pageTurn.withLock {
        val key = url to html
        answers[key]?.takeIf { it.until.hasNotPassedNow() }?.let { return it.reply }
        val reply = try {
            val value = withTimeoutOrNull(pageTimeout) { pages.run(url, PAGE_POLICY + html) }
            when {
                value == null -> failure("The page didn't answer in time.", "timeout")
                value.length > MAX_PAGE_ANSWER -> failure("The page's answer is too large.", "refused")
                else -> Wire.Envelope(ok = value)
            }
        } catch (rejected: PageScriptRejected) {
            failure("The page failed: ${rejected.message}", "rejected")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            logger.log(LogPriority.WARN, TAG, "Page run failed: ${failure.message}", null, null, addToBreadcrumbs = false)
            failure("Couldn't run the page: ${failure.message}", "unavailable")
        }
        val keep = if (reply.ok != null) PAGE_ANSWER_TTL else PAGE_FAILURE_TTL
        answers.remove(key)
        answers[key] = Answer(reply, clock.markNow() + keep)
        while (answers.size > MAX_PAGE_ANSWERS) answers.remove(answers.keys.first())
        reply
    }

    /** Puts [url] in front of the user until [cookie] changes, then keeps it for the source's requests. */
    private suspend fun passCheck(url: String, host: String, cookie: String): Wire.Envelope<String> {
        val session = SiteSessionRequest(
            url = url,
            host = host,
            completion = SiteSessionCompletion.WhenCookieSet(cookie),
            reason = SiteSessionReason.VERIFICATION,
        )
        val value = sessions.request(session)?.cookies?.get(cookie)
            ?: return if (sessions.isAttached) {
                failure("The check was closed before it was passed.", "dismissed")
            } else {
                failure("No one is there to pass the check.", "unavailable")
            }
        cookieJar.put(host, mapOf(cookie to value))
        return Wire.Envelope(ok = value)
    }

    private fun failure(message: String, code: String) = Wire.Envelope<String>(error = Wire.AbiError(message, code))

    /**
     * Routes a source's own diagnostics through the app logger, tagged so they're attributable to a source.
     *
     * A source's `ERROR` is logged as a warning. The text is written by a third party, so it must not
     * become a crash report: it could carry anything, and one noisy source would spend the whole
     * reporting quota. For the same reason none of it is recorded as a breadcrumb.
     */
    override fun log(level: Wire.LogLevel, message: String) {
        val priority = when (level) {
            Wire.LogLevel.DEBUG -> LogPriority.DEBUG
            Wire.LogLevel.INFO -> LogPriority.INFO
            Wire.LogLevel.WARN -> LogPriority.WARN
            Wire.LogLevel.ERROR -> LogPriority.WARN
        }
        logger.log(priority, TAG, message, throwable = null, analyticsEvent = null, addToBreadcrumbs = false)
    }

    private companion object {
        const val TAG = "Source"

        /**
         * How long a page's answer is reused. MangaFire's keys change with its site script, whose URL is in
         * the page, so a new build misses on its own; this bounds a rotation that keeps the URL.
         */
        val PAGE_ANSWER_TTL = 1.hours
        val PAGE_FAILURE_TTL = 1.minutes
        const val MAX_PAGE_ANSWERS = 16

        /**
         * Put ahead of every page: it may load only over HTTPS (inline and eval'd script allowed, which a
         * site's own scripts need) and submit no forms. With certificate checks, HTTPS-only is what keeps a
         * page off this device and its network, which no public certificate names, as [requireRemoteTarget]
         * does for a source's own requests. Each platform's runner also refuses to navigate. A later policy
         * can only tighten this one, so nothing in the page undoes it.
         */
        const val PAGE_POLICY =
            "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src https: data: blob: " +
                "'unsafe-inline' 'unsafe-eval' 'wasm-unsafe-eval'; form-action 'none'\">"

        /** A page answers with a value, not a payload: well past MangaFire's ~200 bytes. */
        const val MAX_PAGE_ANSWER = 64 * 1024
    }
}