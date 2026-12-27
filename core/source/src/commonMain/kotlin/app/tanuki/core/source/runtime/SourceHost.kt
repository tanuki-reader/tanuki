package app.tanuki.core.source.runtime

import app.tanuki.core.source.abi.Wire
import app.tanuki.core.source.abi.Wire.HttpRequestWire
import app.tanuki.core.source.abi.Wire.HttpResponseWire
import kotlin.concurrent.Volatile
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.withContext

/**
 * The host capabilities a guest source can call back into — the other half of the ABI from
 * [WasmEngine]'s exports (see [app.tanuki.core.source.abi.SourceAbi.Imports]). An implementation is
 * bound to a module's imports at [WasmEngine.instantiate] time.
 *
 * **Threading contract:** these methods are `suspend`, but the WASM import a guest calls is *synchronous*
 * (core-WASM calls don't await). Bridging the two is the **engine binding's** responsibility: when the
 * guest invokes an import, the engine blocks its own worker thread on the corresponding suspend call
 * here. Implementations therefore stay clean and suspend-based; only the per-platform engine deals with
 * the blocking bridge. (The loader already runs all engine work off the caller thread, on
 * [app.tanuki.core.domain.common.service.DispatcherProvider.default].)
 *
 * Routing source HTTP through this seam — rather than letting the guest open its own sockets — is what
 * makes the Cloudflare bypass uniform: every request shares the host's one Ktor client and its
 * cf_clearance cookie for the source's own site (CLAUDE.md → "Cloudflare Bypass"). The interceptor stays
 * a host concern, fully independent of the WASM runtime.
 */
interface SourceHost {
    /** Performs an HTTP request on the source's behalf and returns the host's response. */
    suspend fun httpRequest(request: HttpRequestWire): HttpResponseWire

    /** Emits a diagnostic [message] from the source at [level]. */
    fun log(level: Wire.LogLevel, message: String)

    /**
     * Runs [request] in a browser on the source's behalf (see [Wire.BrowserRequestWire]). Never throws
     * but for cancellation: a failure is the envelope's error, with a code the guest can branch on
     * (`refused`, `unavailable`, `dismissed`, `timeout`, `rejected`). A host without one says so.
     */
    suspend fun browser(request: Wire.BrowserRequestWire): Wire.Envelope<String> =
        Wire.Envelope(error = Wire.AbiError("This host has no browser.", "unavailable"))
}

/**
 * The calling source's declared site (its `SOURCE_META` base URL), carried on a host call's coroutine
 * context so [KtorSourceHost] can scope the request ([app.tanuki.core.source.net.GuestScope]). A call
 * without one gets no stored credentials anywhere: the safe default if a host is ever bound unwrapped.
 */
internal class GuestSite(val baseUrl: String?) : AbstractCoroutineContextElement(GuestSite) {
    companion object Key : CoroutineContext.Key<GuestSite>
}

/**
 * The [SourceHost] one module instance is bound to: [host], told which site the calling source declares.
 * The loader sets [baseUrl] right after instantiating, before the instance serves a call, because only a
 * running guest can say what its site is. The engines pass only the caller's `Job` down to a host call,
 * so the site travels on the context from here rather than from the loader's call.
 */
internal class GuestHost(private val host: SourceHost) : SourceHost {
    @Volatile
    var baseUrl: String? = null

    override suspend fun httpRequest(request: HttpRequestWire): HttpResponseWire =
        withContext(GuestSite(baseUrl)) { host.httpRequest(request) }

    override fun log(level: Wire.LogLevel, message: String) = host.log(level, message)

    override suspend fun browser(request: Wire.BrowserRequestWire): Wire.Envelope<String> =
        withContext(GuestSite(baseUrl)) { host.browser(request) }
}
