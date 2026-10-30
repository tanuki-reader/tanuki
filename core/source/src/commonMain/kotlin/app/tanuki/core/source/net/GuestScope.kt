package app.tanuki.core.source.net

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.util.AttributeKey

/**
 * Which stored credentials a guest source's request may carry: the cookie jar's cookies and Cloudflare
 * clearances only for hosts of the site the source declares itself for.
 *
 * Both stores are keyed by host and shared by every source. Unscoped, that let a third-party source
 * request *another* site and read the response with that site's session and `cf_clearance` attached
 * (audit X2). The site is the source's `SOURCE_META` base URL: its host minus a leading `www.`, plus every
 * subdomain, which is how real sources split a site (`api.`/`uploads.mangadex.org` under `mangadex.org`,
 * `api2.manhastro.net`, `supabase.nexusmangas.com`). Requests elsewhere still go out, without stored
 * credentials, so a source's own CDN keeps working.
 *
 * [app.tanuki.core.source.runtime.KtorSourceHost] attaches one to every guest request. A request without
 * one is the app's own (covers, pages, repo fetches) and keeps the stores' full reach.
 *
 * ponytail: subdomain match on the declared host, no Public Suffix List, so a source declaring a suffix
 * (`https://com.br`) is "for" every site under it. Upgrade: match on a PSL-registrable domain.
 *
 * @param baseUrl the source's declared base URL; `null` or unusable means no site, so no stored credentials.
 */
class GuestScope(baseUrl: String?) {
    private val site: String? =
        baseUrl
            ?.let { runCatching { Url(it) }.getOrNull() }
            ?.takeIf { it.protocol.name == "http" || it.protocol.name == "https" }
            ?.host
            ?.normalizedHost()
            ?.removePrefix("www.")
            ?.takeUnless(::isLocalHost)

    /** Whether [host] is the source's site or under it, so may carry what is stored for it. */
    fun covers(host: String): Boolean {
        val name = host.normalizedHost()
        return site != null && (name == site || name.endsWith(".$site"))
    }
}

internal val GuestScopeAttribute = AttributeKey<GuestScope>("GuestScope")

/** The guest scope of this request, or `null` for the app's own traffic. */
internal fun HttpRequestBuilder.guestScope(): GuestScope? = attributes.getOrNull(GuestScopeAttribute)

/**
 * Refuses a guest request aimed at this device or its network (loopback, private, link-local, `localhost`,
 * mDNS names) before anything is sent. Run on every hop, so a public URL redirecting inward is refused too.
 *
 * Userinfo is refused as well: no source needs it, and `user@host` is where URL parsers disagree on which
 * part is the host.
 *
 * ponytail: decided on the URL alone, names are not resolved, so a public name that resolves (or
 * rebinds) to a private address gets through. Upgrade: an OkHttp `Dns` filter (no NSURLSession hook).
 */
internal fun requireRemoteTarget(url: URLBuilder) {
    require(url.protocol.name == "http" || url.protocol.name == "https") {
        "Sources may only make HTTP(S) requests, not '${url.protocol.name}'"
    }
    require(url.encodedUser == null && url.encodedPassword == null) { "Sources may not put credentials in a URL" }
    require(!isLocalHost(url.host)) { "Sources may not reach this device or its local network: '${url.host}'" }
}

/**
 * Whether [host] names this device or its network, or is too odd to tell. Only a plain DNS name or a
 * public IPv4 address passes.
 */
internal fun isLocalHost(host: String): Boolean {
    val name = host.normalizedHost()
    // Brackets and colons (IPv6), %-escapes and non-ASCII are refused outright: engines percent-decode and
    // IDNA-map hosts, so `localhos%74` or fullwidth digits would reach a local address past a text check.
    // ponytail: every IPv6 literal is refused, local or not; no real source addresses a host that way.
    if (name.isEmpty() || name.any { it !in 'a'..'z' && it !in '0'..'9' && it != '.' && it != '-' && it != '_' }) {
        return true
    }
    // One label is `localhost`, a LAN name resolved by search domain (`router`), or `2130706433`.
    if ('.' !in name) return true
    if (LOCAL_SUFFIXES.any(name::endsWith)) return true
    // A numeric last label makes the whole host an IPv4 address to every resolver, short forms included.
    if (name.substringAfterLast('.').isIpv4Number()) return ipv4(name)?.let(::isLocalIpv4) ?: true
    return false
}

private fun String.normalizedHost(): String = lowercase().trimEnd('.')

/** Names that resolve on-device or on the LAN: RFC 6761 `localhost`, mDNS, RFC 8375, ICANN private use. */
private val LOCAL_SUFFIXES = listOf(".localhost", ".local", ".home.arpa", ".internal")

private fun String.isIpv4Number(): Boolean =
    isNotEmpty() && (all(Char::isDigit) || (startsWith("0x") && drop(2).all { it.isDigit() || it in 'a'..'f' }))

/**
 * Parses [name] the way `inet_aton` and the WHATWG URL spec do (`127.1`, `0x7f.0.0.1`, `0177.0.0.1` are
 * all loopback), or returns `null` if it is not a valid address.
 */
private fun ipv4(name: String): Long? {
    val parts = name.split('.')
    if (parts.size > 4) return null
    val numbers = parts.map { part ->
        if (!part.isIpv4Number()) return null
        when {
            part.startsWith("0x") -> if (part.length == 2) 0L else part.drop(2).toLongOrNull(16)
            part.length > 1 && part.startsWith('0') -> part.drop(1).toLongOrNull(8)
            else -> part.toLongOrNull()
        } ?: return null
    }
    if (numbers.dropLast(1).any { it > 255 }) return null
    // The last part fills every byte the others left.
    if (numbers.last() >= 1L shl (8 * (5 - numbers.size))) return null
    return numbers.dropLast(1).foldIndexed(numbers.last()) { index, address, byte -> address + (byte shl (8 * (3 - index))) }
}

private fun isLocalIpv4(address: Long): Boolean =
    LOCAL_IPV4.any { (network, bits) -> address ushr (32 - bits) == network ushr (32 - bits) }

private val LOCAL_IPV4 = listOf(
    0x00000000L to 8, // "this network": 0.0.0.0 reaches the device itself
    0x0A000000L to 8, // private
    0x64400000L to 10, // carrier-grade NAT
    0x7F000000L to 8, // loopback
    0xA9FE0000L to 16, // link-local, including cloud metadata
    0xAC100000L to 12, // private
    0xC0A80000L to 16, // private
    0xE0000000L to 3, // multicast, reserved, broadcast
)
