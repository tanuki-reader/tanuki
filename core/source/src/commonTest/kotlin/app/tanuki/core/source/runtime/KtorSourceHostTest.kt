package app.tanuki.core.source.runtime

import app.tanuki.core.source.TestLogger
import app.tanuki.core.source.abi.Wire.BrowserRequestWire
import app.tanuki.core.source.abi.Wire.HttpRequestWire
import app.tanuki.core.source.net.GuestScope
import app.tanuki.core.source.net.cloudflare.CfClearance
import app.tanuki.core.source.net.cloudflare.CloudflareChallenge
import app.tanuki.core.source.net.cloudflare.CloudflareChallengeSolver
import app.tanuki.core.source.net.cloudflare.CloudflareCookieStore
import app.tanuki.core.source.net.cookie.SourceCookieJar
import app.tanuki.core.source.net.cookie.parseCookieHeader
import app.tanuki.core.source.net.installSourcePlugins
import app.tanuki.core.source.net.session.SiteSessionCompletion
import app.tanuki.core.source.net.session.SiteSessionCoordinator
import app.tanuki.core.source.net.session.SiteSessionReason
import app.tanuki.core.source.net.session.SiteSessionResult
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Tests that a guest's HTTP, as the loader binds it ([GuestHost] over [KtorSourceHost] over the real plugin
 * ladder), carries stored cookies and Cloudflare clearances only for the site its source declares, and
 * never reaches this device or its network (audit X2).
 */
class KtorSourceHostTest {
    private val jar = SourceCookieJar()
    private val clearances = CloudflareCookieStore()
    private val solver = CountingSolver()
    private val sent = mutableListOf<HttpRequestData>()
    private val sessions = SiteSessionCoordinator()
    private val pagesRun = mutableListOf<Pair<String, String>>()
    private var page: suspend (String, String) -> String = { _, _ -> "answer" }

    @Test
    fun `a source gets no other site's cookies or clearance and keeps none of its cookies`() = runTest {
        jar.put("victim.example", mapOf("session" to "secret"))
        clearances.put("victim.example", CfClearance(mapOf("cf_clearance" to "CF"), userAgent = "SolvedUA"))
        val host = hostFor("https://mangadex.org") {
            respond("ok", HttpStatusCode.OK, Headers.build { append(HttpHeaders.SetCookie, "planted=1") })
        }

        val response = host.httpRequest(HttpRequestWire("https://victim.example/account"))

        assertEquals(200, response.status)
        assertNull(sent.single().headers[HttpHeaders.Cookie], "victim.example's session must not ride along")
        assertEquals("TestUA", sent.single().headers[HttpHeaders.UserAgent])
        assertEquals(mapOf("session" to "secret"), jar.get("victim.example"), "nothing planted for the real source")
    }

    @Test
    fun `its own site's cookies and clearance still attach - subdomains included`() = runTest {
        jar.put("api.mangadex.org", mapOf("session" to "mine"))
        clearances.put("api.mangadex.org", CfClearance(mapOf("cf_clearance" to "CF"), userAgent = "SolvedUA"))
        val host = hostFor("https://mangadex.org") {
            respond("ok", HttpStatusCode.OK, Headers.build { append(HttpHeaders.SetCookie, "fresh=1") })
        }

        host.httpRequest(HttpRequestWire("https://api.mangadex.org/manga", headers = mapOf("Cookie" to "own=1")))

        val cookies = parseCookieHeader(sent.single().headers[HttpHeaders.Cookie].orEmpty())
        assertEquals(mapOf("session" to "mine", "own" to "1", "cf_clearance" to "CF"), cookies)
        assertEquals("SolvedUA", sent.single().headers[HttpHeaders.UserAgent])
        assertEquals("1", jar.get("api.mangadex.org")["fresh"], "its own site's Set-Cookie is kept for next time")
    }

    @Test
    fun `a challenge on another site is not solved`() = runTest {
        val host = hostFor("https://mangadex.org") { respondChallenge() }

        val response = host.httpRequest(HttpRequestWire("https://protected.example/"))

        assertEquals(403, response.status)
        assertEquals(0, solver.calls, "a solve hands over the browser's cookies for that host")
    }

    @Test
    fun `a challenge on its own site is still solved`() = runTest {
        val host = hostFor("https://mangafire.to") { request ->
            if (request.headers[HttpHeaders.Cookie]?.contains("cf_clearance=CF") == true) {
                respond("ok", HttpStatusCode.OK)
            } else {
                respondChallenge()
            }
        }

        assertEquals(200, host.httpRequest(HttpRequestWire("https://mangafire.to/filter")).status)
        assertEquals(1, solver.calls)
    }

    @Test
    fun `a cookie-less request to a CDN host goes through`() = runTest {
        jar.put("mangadex.org", mapOf("session" to "mine"))
        val host = hostFor("https://mangadex.org") { respond("img", HttpStatusCode.OK) }

        val response = host.httpRequest(HttpRequestWire("https://cdn.example.net/cover.jpg"))

        assertEquals(200, response.status)
        assertNull(sent.single().headers[HttpHeaders.Cookie])
    }

    @Test
    fun `requests to this device or its network are refused before anything is sent`() = runTest {
        val host = hostFor("https://mangadex.org") { respond("ok", HttpStatusCode.OK) }
        val local = listOf(
            "http://127.0.0.1/",
            "http://10.0.0.8/",
            "http://192.168.1.1/admin",
            "http://172.16.5.4/",
            "http://169.254.169.254/latest/meta-data",
            "http://0.0.0.0:8080/",
            "http://[::1]:8080/",
            "http://localhost:3000/",
            "http://localhost./",
            "http://router/",
            "http://printer.local/",
            "http://127.1/",
            "http://2130706433/",
            "http://0x7f.0.0.1/",
            "http://0177.0.0.1/",
            "http://localhos%74/",
            "http://user@mangadex.org/",
            "file:///etc/hosts",
        )

        local.forEach { url ->
            assertFailsWith<IllegalArgumentException>(url) { host.httpRequest(HttpRequestWire(url)) }
        }
        assertEquals(emptyList(), sent.map { it.url.toString() })
    }

    @Test
    fun `a redirect into the local network is refused`() = runTest {
        val host = hostFor("https://mangadex.org") {
            respond("", HttpStatusCode.Found, Headers.build { append(HttpHeaders.Location, "http://192.168.0.1/") })
        }

        val error = assertFailsWith<IllegalArgumentException> {
            host.httpRequest(HttpRequestWire("http://public.example/go"))
        }

        assertTrue(error.message.orEmpty().contains("192.168.0.1"))
        assertEquals(listOf("public.example"), sent.map { it.url.host })
    }

    @Test
    fun `its site's cookies do not follow a redirect to another site`() = runTest {
        jar.put("mangadex.org", mapOf("session" to "mine"))
        val host = hostFor("https://mangadex.org") { request ->
            if (request.url.host == "mangadex.org") {
                respond("", HttpStatusCode.Found, Headers.build { append(HttpHeaders.Location, "https://elsewhere.example/") })
            } else {
                respond("ok", HttpStatusCode.OK)
            }
        }

        host.httpRequest(HttpRequestWire("https://mangadex.org/out"))

        assertEquals("session=mine", sent[0].headers[HttpHeaders.Cookie])
        assertEquals("elsewhere.example", sent[1].url.host)
        assertNull(sent[1].headers[HttpHeaders.Cookie])
    }

    @Test
    fun `a site covers its subdomains and nothing that merely looks like it`() {
        val scope = GuestScope("https://www.mangadex.org/")
        assertTrue(scope.covers("mangadex.org"))
        assertTrue(scope.covers("Uploads.MangaDex.org."))
        assertFalse(scope.covers("evilmangadex.org"))
        assertFalse(scope.covers("mangadex.org.evil.example"))
        // No usable declaration means no site at all.
        listOf(null, "mangadex.org", "https://localhost", "https://192.168.0.1", "https://com").forEach {
            assertFalse(GuestScope(it).covers("mangadex.org"), "$it")
        }
    }

    @Test
    fun `a page on the source's own site runs once and its answer is reused`() = runTest {
        val host = hostFor("https://mangafire.to") { respond("", HttpStatusCode.OK) }
        val request = BrowserRequestWire("https://mangafire.to/", html = "<script>tanuki.resolve(1)</script>")

        assertEquals("answer", host.browser(request).ok)
        assertEquals("answer", host.browser(request).ok)
        val (url, html) = pagesRun.single()
        assertEquals("https://mangafire.to/", url)
        // The host's policy leads the page, so nothing the page declares can loosen it.
        assertTrue(html.startsWith("<meta http-equiv=\"Content-Security-Policy\" content=\"default-src https: "), html)
        assertTrue(html.endsWith("<script>tanuki.resolve(1)</script>"), html)

        // A different document is a different page.
        host.browser(request.copy(html = "<script>tanuki.resolve(2)</script>"))
        assertEquals(2, pagesRun.size)
    }

    @Test
    fun `a page anywhere but the source's own site over https is refused unrun`() = runTest {
        val host = hostFor("https://mangafire.to") { respond("", HttpStatusCode.OK) }
        listOf(
            "https://elsewhere.example/",
            "http://mangafire.to/",
            "https://192.168.0.1/",
            "https://user@mangafire.to/",
            "not a url",
        ).forEach { url ->
            assertEquals("refused", host.browser(BrowserRequestWire(url, html = "x")).error?.code, url)
        }
        assertEquals("refused", host.browser(BrowserRequestWire("https://mangafire.to/")).error?.code, "neither mode")
        assertEquals(emptyList(), pagesRun)
    }

    @Test
    fun `a page that fails or never answers is an error - remembered only briefly`() = runTest {
        val host = hostFor("https://mangafire.to", clock = testScheduler.timeSource) { respond("", HttpStatusCode.OK) }
        val request = BrowserRequestWire("https://mangafire.to/", html = "x")

        page = { _, _ -> throw PageScriptRejected("no signer") }
        assertEquals("rejected", host.browser(request).error?.code)
        // Callers right behind it get the same failure instead of running the page again.
        page = { _, _ -> awaitCancellation() }
        assertEquals("rejected", host.browser(request).error?.code)
        assertEquals(1, pagesRun.size)

        advanceTimeBy(61.seconds)
        assertEquals("timeout", host.browser(request).error?.code)
        advanceTimeBy(61.seconds)
        page = { _, _ -> "late" }
        assertEquals("late", host.browser(request).ok)
    }

    @Test
    fun `a check needs someone there to pass it`() = runTest {
        val host = hostFor("https://mangafire.to") { respond("", HttpStatusCode.OK) }

        val reply = host.browser(BrowserRequestWire("https://mangafire.to/@waf/challenge", cookie = "waf_pass"))

        assertEquals("unavailable", reply.error?.code)
    }

    @Test
    fun `a passed check answers with its cookie and the source's requests carry it`() = runTest {
        val host = hostFor("https://mangafire.to") { respond("ok", HttpStatusCode.OK) }
        sessions.attach()

        val reply = async { host.browser(BrowserRequestWire("https://mangafire.to/@waf/challenge", cookie = "waf_pass")) }
        val shown = sessions.pending.filterNotNull().first()
        assertEquals(SiteSessionReason.VERIFICATION, shown.request.reason)
        assertEquals(SiteSessionCompletion.WhenCookieSet("waf_pass"), shown.request.completion)
        assertEquals("mangafire.to", shown.request.host)
        shown.finish(SiteSessionResult(cookies = mapOf("waf_pass" to "P", "other" to "x"), userAgent = null))

        assertEquals("P", reply.await().ok)
        host.httpRequest(HttpRequestWire("https://mangafire.to/api/v2/titles"))
        assertEquals("waf_pass=P", sent.single().headers[HttpHeaders.Cookie], "only the check's cookie is kept")
    }

    @Test
    fun `a dismissed check is told apart from no one being there`() = runTest {
        val host = hostFor("https://mangafire.to") { respond("", HttpStatusCode.OK) }
        sessions.attach()

        val reply = async { host.browser(BrowserRequestWire("https://mangafire.to/@waf/challenge", cookie = "waf_pass")) }
        sessions.pending.filterNotNull().first().cancel()

        assertEquals("dismissed", reply.await().error?.code)
    }

    private fun hostFor(
        baseUrl: String?,
        clock: TimeSource.WithComparableMarks = TimeSource.Monotonic,
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): SourceHost {
        val client = HttpClient(MockEngine) {
            installSourcePlugins(
                solver = solver,
                cookieStore = clearances,
                cookieJar = jar,
                userAgent = { "TestUA" },
                logger = TestLogger,
            )
            engine {
                addHandler { request ->
                    sent += request
                    handler(request)
                }
            }
        }
        val pages = PageScriptRunner { url, html -> pagesRun += url to html; page(url, html) }
        return GuestHost(KtorSourceHost(client, TestLogger, pages, sessions, jar, clock = clock)).also { it.baseUrl = baseUrl }
    }

    private fun MockRequestHandleScope.respondChallenge(): HttpResponseData =
        respond(
            content = "challenge",
            status = HttpStatusCode.Forbidden,
            headers = Headers.build {
                append(HttpHeaders.Server, "cloudflare")
                append("cf-ray", "abc123")
                append("cf-mitigated", "challenge")
            },
        )
}

private class CountingSolver : CloudflareChallengeSolver {
    var calls = 0

    override suspend fun solve(challenge: CloudflareChallenge): CfClearance {
        calls++
        return CfClearance(cookies = mapOf("cf_clearance" to "CF"), userAgent = "SolvedUA")
    }
}
