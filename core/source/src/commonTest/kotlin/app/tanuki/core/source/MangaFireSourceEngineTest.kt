package app.tanuki.core.source

import app.tanuki.core.source.abi.SourceAbi
import app.tanuki.core.source.abi.SourceAbiException
import app.tanuki.core.source.abi.SourceCodec
import app.tanuki.core.source.abi.Wire
import app.tanuki.core.source.fixture.MANGAFIRE_WASM
import app.tanuki.core.source.runtime.SourceHost
import app.tanuki.core.source.runtime.provideWasmEngine
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Runs the real `mangafire.wasm` on both engines (Chicory / wasmi) against a [MangaFireHost] that plays
 * the site: a homepage naming the signing script and the server's time, the `browser` import answering
 * with that script's keys, and API replies captured from mangafire.to on 2026-12-27 (one of them still
 * encrypted). So the whole path is exercised offline: read keys → sign → decrypt → parse, and the
 * recoveries from a stale clock, rotated keys and a captcha.
 *
 * The tokens asserted are the ones the site accepts for those requests at that time (same keys as the
 * crate's own tests, which check one against a token the site itself made).
 *
 * Skips itself when [MANGAFIRE_WASM] is empty (no Rust toolchain at build time).
 */
class MangaFireSourceEngineTest {
    @Test
    fun `source_meta describes the source - on ABI 5`() {
        if (MANGAFIRE_WASM.isEmpty()) return
        val module = provideWasmEngine().instantiate("mangafire", MANGAFIRE_WASM, MangaFireHost())

        val meta = SourceCodec.decode<Wire.SourceMetaWire>(module.call(SourceAbi.Exports.SOURCE_META, ByteArray(0)))

        assertEquals("mangafire", meta.id)
        assertEquals("MangaFire", meta.name)
        assertEquals("en", meta.lang)
        assertEquals("https://mangafire.to", meta.baseUrl)
        assertTrue(meta.listings.containsAll(listOf("popular", "latest", "new")))
        // It imports `browser`, so it needs a host from ABI 5 on.
        assertEquals(5, module.callReturningI32(SourceAbi.Exports.ABI_VERSION))
        module.close()
    }

    @Test
    fun `manga_list reads the keys - signs the request and decrypts the reply`() {
        if (MANGAFIRE_WASM.isEmpty()) return
        val host = MangaFireHost(Reply(200, TITLES_ENCRYPTED, mapOf("Date" to DATE, "X-Enc" to "1")))
        val module = provideWasmEngine().instantiate("mangafire", MANGAFIRE_WASM, host)

        val request = SourceCodec.encode(Wire.MangaListRequest(listing = "popular", page = 1))
        val page = SourceCodec.decodeEnvelope<Wire.MangaPageWire>(module.call(SourceAbi.Exports.MANGA_LIST, request))

        assertEquals(
            listOf(
                "https://mangafire.to/api/v2/titles?languages%5B%5D=en&order%5Bviews_30d%5D=desc" +
                    "&content_ratings%5B%5D=safe&content_ratings%5B%5D=suggestive&page=1&limit=50" +
                    "&vrf=je9.1s8rh.9CrpOQr1UVItyIDs",
            ),
            host.urls,
        )
        // The keys page runs at the site's origin and imports the script the homepage names.
        val keysPage = host.pages.single()
        assertEquals("https://mangafire.to/", keysPage.url)
        assertTrue(SCRIPT in keysPage.html.orEmpty(), "the page imports the homepage's script")

        assertEquals(listOf("yqwpx", "dkw"), page.entries.map { it.key })
        val first = page.entries.first()
        assertEquals("Overgeared", first.title)
        assertEquals("https://mangafire.to/title/yqwpx-overgeared", first.url)
        assertEquals("https://s.mfcdn.nl/images/poster/6/e6/6e6cd1659213affb55e4993269fc39ac.webp", first.coverUrl)
        assertEquals(1_797_603_020_000, first.updatedAt)
        assertTrue(page.hasNextPage)
        module.close()
    }

    @Test
    fun `the default catalog is A to Z and hides erotica unless allowed`() {
        if (MANGAFIRE_WASM.isEmpty()) return
        val host = MangaFireHost(json(EMPTY_LIST))
        val module = provideWasmEngine().instantiate("mangafire", MANGAFIRE_WASM, host)

        module.call(SourceAbi.Exports.MANGA_LIST, SourceCodec.encode(Wire.MangaListRequest(page = 1)))
        assertTrue("order%5Btitle%5D=asc&content_ratings%5B%5D=safe" in host.urls.last(), host.urls.last())

        module.call(
            SourceAbi.Exports.MANGA_LIST,
            SourceCodec.encode(Wire.MangaListRequest(listing = "new", page = 2, allowSensitive = true)),
        )
        assertTrue("order%5Bcreated_at%5D=desc&page=2" in host.urls.last(), host.urls.last())
        assertTrue("content_ratings" !in host.urls.last(), host.urls.last())
        module.close()
    }

    @Test
    fun `a token from a stale clock is signed again on the server's time`() {
        if (MANGAFIRE_WASM.isEmpty()) return
        val host = MangaFireHost(
            json("""{"message":"Token expired.","code":"token_expired"}""", status = 403, date = LATER),
            json(DETAILS),
        )
        val module = provideWasmEngine().instantiate("mangafire", MANGAFIRE_WASM, host)

        val manga = SourceCodec.decodeEnvelope<Wire.MangaWire>(
            module.call(SourceAbi.Exports.MANGA_DETAILS, SourceCodec.encode(Wire.MangaDetailsRequest(mangaKey = "dkw"))),
        )

        assertEquals(
            listOf(
                "https://mangafire.to/api/v2/titles/dkw?vrf=je9.1s8rh.qnR8pncGhu524rYD",
                "https://mangafire.to/api/v2/titles/dkw?vrf=je9.1s8rj.5fXZWCaOrlm2KsMQ",
            ),
            host.urls,
        )
        assertEquals("One Piece", manga.title)
        assertEquals(30013L, manga.anilistId)
        assertEquals(13L, manga.malId)
        assertEquals("a1c7c817-4e59-43b7-9365-09675a149a6f", manga.mangadexId)
        assertEquals("ongoing", manga.status)
        module.close()
    }

    @Test
    fun `retired keys are read again past the host's memory of the page`() {
        if (MANGAFIRE_WASM.isEmpty()) return
        val host = MangaFireHost(
            json("""{"message":"This page is out of date. Reload it.","code":"key_retired"}""", status = 403),
            json(DETAILS),
        )
        val module = provideWasmEngine().instantiate("mangafire", MANGAFIRE_WASM, host)

        module.call(SourceAbi.Exports.MANGA_DETAILS, SourceCodec.encode(Wire.MangaDetailsRequest(mangaKey = "dkw")))

        assertEquals(2, host.pages.size)
        assertTrue("$SCRIPT'" in host.pages[0].html.orEmpty())
        assertTrue("$SCRIPT?fresh=1'" in host.pages[1].html.orEmpty(), "a different page, so it runs again")
        module.close()
    }

    @Test
    fun `a captcha is put to the user - then the request goes through`() {
        if (MANGAFIRE_WASM.isEmpty()) return
        val host = MangaFireHost(json("""{"error":"captcha_required"}""", status = 403), json(DETAILS))
        val module = provideWasmEngine().instantiate("mangafire", MANGAFIRE_WASM, host)

        val manga = SourceCodec.decodeEnvelope<Wire.MangaWire>(
            module.call(SourceAbi.Exports.MANGA_DETAILS, SourceCodec.encode(Wire.MangaDetailsRequest(mangaKey = "dkw"))),
        )

        val check = host.pages.last()
        assertEquals("https://mangafire.to/@waf/challenge?return=/", check.url)
        assertEquals("waf_pass", check.cookie)
        assertEquals("One Piece", manga.title)
        module.close()
    }

    @Test
    fun `a captcha with no one to pass it fails the call`() {
        if (MANGAFIRE_WASM.isEmpty()) return
        val host = MangaFireHost(json("""{"error":"captcha_required"}""", status = 403))
        host.check = Wire.Envelope(error = Wire.AbiError("No one is there to pass the check.", "unavailable"))
        val module = provideWasmEngine().instantiate("mangafire", MANGAFIRE_WASM, host)

        val failure = assertFailsWith<SourceAbiException> {
            SourceCodec.decodeEnvelope<Wire.MangaWire>(
                module.call(SourceAbi.Exports.MANGA_DETAILS, SourceCodec.encode(Wire.MangaDetailsRequest(mangaKey = "dkw"))),
            )
        }
        assertEquals("captcha", failure.code)
        module.close()
    }

    @Test
    fun `chapter_pages returns image urls carrying the referer header`() {
        if (MANGAFIRE_WASM.isEmpty()) return
        val host = MangaFireHost(json(PAGES))
        val module = provideWasmEngine().instantiate("mangafire", MANGAFIRE_WASM, host)

        val pages = SourceCodec.decodeEnvelope<List<Wire.PageWire>>(
            module.call(SourceAbi.Exports.CHAPTER_PAGES, SourceCodec.encode(Wire.ChapterPagesRequest(chapterKey = "k36d2wk"))),
        )

        assertTrue(host.urls.last().startsWith("https://mangafire.to/api/v2/chapters/k36d2wk?vrf=je9."), host.urls.last())
        assertEquals(listOf("https://cdn.mangafire.to/1.jpg", "https://cdn.mangafire.to/2.jpg"), pages.map { it.imageUrl })
        assertEquals("https://mangafire.to/", pages.first().headers["Referer"])
        module.close()
    }

    @Test
    fun `a chapter from the old site asks for a refresh instead of a request`() {
        if (MANGAFIRE_WASM.isEmpty()) return
        val host = MangaFireHost(json(PAGES))
        val module = provideWasmEngine().instantiate("mangafire", MANGAFIRE_WASM, host)

        val failure = assertFailsWith<SourceAbiException> {
            SourceCodec.decodeEnvelope<List<Wire.PageWire>>(
                module.call(SourceAbi.Exports.CHAPTER_PAGES, SourceCodec.encode(Wire.ChapterPagesRequest(chapterKey = "12345"))),
            )
        }
        assertTrue("Refresh the series" in failure.message.orEmpty(), failure.message)
        assertEquals(emptyList(), host.urls)
        module.close()
    }
}

private class Reply(val status: Int, val body: ByteArray, val headers: Map<String, String>)

private fun json(body: String, status: Int = 200, date: String = DATE) =
    Reply(status, body.encodeToByteArray(), mapOf("Date" to date, "Content-Type" to "application/json"))

/**
 * Plays mangafire.to: the homepage, then [api]'s replies in turn (the last one repeating), and the
 * `browser` import: the keys for a page, [check] for a captcha. [urls] records the API requests.
 */
private class MangaFireHost(vararg api: Reply) : SourceHost {
    private val replies = api.toMutableList()
    val urls = mutableListOf<String>()
    val pages = mutableListOf<Wire.BrowserRequestWire>()
    var check: Wire.Envelope<String> = Wire.Envelope(ok = "PASSED")

    override suspend fun httpRequest(request: Wire.HttpRequestWire): Wire.HttpResponseWire {
        if (request.url == "https://mangafire.to/") {
            return Wire.HttpResponseWire(200, mapOf("Date" to DATE), HOMEPAGE.encodeToByteArray())
        }
        urls += request.url
        val reply = if (replies.size > 1) replies.removeAt(0) else replies.first()
        return Wire.HttpResponseWire(reply.status, reply.headers, reply.body)
    }

    override suspend fun browser(request: Wire.BrowserRequestWire): Wire.Envelope<String> {
        pages += request
        return if (request.cookie != null) check else Wire.Envelope(ok = KEYS)
    }

    override fun log(level: Wire.LogLevel, message: String) = Unit
}

/** The server's time on every reply, and 25 minutes on (two signing periods later). */
private const val DATE = "Sun, 27 Dec 2026 20:50:25 GMT"
private const val LATER = "Sun, 27 Dec 2026 21:15:25 GMT"

private const val SCRIPT = "https://s.mfcdn.nl/build/mf24/assets/polyfill-my57isbdD9ymL-WQ.js"

/** The homepage, down to what the source reads. */
private const val HOMEPAGE = """<!doctype html><html><head>
<link rel="modulepreload" crossorigin href="$SCRIPT">
<script type="module" crossorigin src="https://s.mfcdn.nl/build/mf24/assets/app-x1.js"></script>
</head><body></body></html>"""

/** What the keys page reported on 2026-12-27. */
private const val KEYS =
    """{"prefix":"je9","sign":"11212a696c71ddca7f42d67482976d37bcbfbb5179bbf1df0a15df4f71d1b33a",""" +
        """"data":"8079d222dce5a747cd023c14663da27ef226bc8647390521f4c7cf730b7782f5"}"""

/** A two-title catalog page exactly as served: IV, then AES-256-GCM over deflated JSON. */
@OptIn(ExperimentalEncodingApi::class)
private val TITLES_ENCRYPTED: ByteArray = Base64.decode(
    "NmDo0wjfdj0pbVLWC5u+j85qnyYghpfsgyUKghtVEfPJkiuYG8LTKXkun7FsYOVVOx61qul44Uu1Kk+sximg7ZlWbEKEZ0IvnQPzuggNjYlx4nOdE2u4i8ZzVTnK07dXjUHbpLaRa1KK5I2jb7JKn1b/UIaZ788O+h52rqbBQTBNjqyV/+gNinD43J+xXO/ECStO+qz2+V9IJuTwADzLAgLVNxT24qZsWVLBBaYo/vcG68a2mAvItmShCOgiQ84h/+ANXHxTnOzITiRcmhBVvN8QDVNaqx5hbsV5nLAAp+LPHezI1iq5JadvqIKQtj4z9D1ny5Gf4/EKEEpsv6S33WmAZiVyUj13OSDNbmFfI37U+ZyZKPV1yPWYYEGPatDqtkQQVKslumuX6yB05jZkdtCmk7EpFBtl6tNKAbh0Nc5cn49PoL4PsFFlk+M+IraC2IHqhDGAqpmOWOjO/wXwXK0aW1xv6n/aoYHeq5HC/sBNMz9N+WEZ5jrgTbcKYMS0tJkmdkq2uh1FKVl3YMyiBRzAnH8N8agG+lny1uX3Lg==",
)

private const val EMPTY_LIST = """{"data":[],"meta":{"page":1,"limit":50,"has_more":false}}"""

/** A details reply, trimmed to the fields the source reads. */
private const val DETAILS = """{"data":{"id":"dkw","slug":"one-piece","title":"One Piece","status":"releasing",
 "anilist_id":"30013","mal_id":"13",
 "links":[{"site":"mal","url":"https://myanimelist.net/manga/13/"},
          {"site":"md","url":"https://mangadex.org/title/a1c7c817-4e59-43b7-9365-09675a149a6f"}]}}"""

private const val PAGES =
    """{"data":{"pages":{"items":[{"url":"https://cdn.mangafire.to/1.jpg"},{"url":"https://cdn.mangafire.to/2.jpg"}]}}}"""
