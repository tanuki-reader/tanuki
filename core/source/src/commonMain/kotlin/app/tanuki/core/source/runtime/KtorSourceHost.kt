package app.tanuki.core.source.runtime

import app.tanuki.core.domain.common.service.Logger
import app.tanuki.core.domain.common.service.LogPriority
import app.tanuki.core.source.abi.Wire
import app.tanuki.core.source.abi.Wire.HttpRequestWire
import app.tanuki.core.source.abi.Wire.HttpResponseWire
import app.tanuki.core.source.net.GuestScope
import app.tanuki.core.source.net.GuestScopeAttribute
import app.tanuki.core.source.net.requireRemoteTarget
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
import kotlinx.coroutines.currentCoroutineContext
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * [SourceHost] backed by the app's shared Ktor [HttpClient] — the single client the Cloudflare
 * interceptor and cookie jar are installed on. One instance serves all sources; which source is calling
 * arrives as a [GuestSite] on the call's context (see [GuestHost]).
 *
 * Every request is tagged with that source's [GuestScope], so it carries stored cookies and the
 * cf_clearance only for the source's own site, and is refused if it targets this device or its network.
 */
@OptIn(ExperimentalEncodingApi::class)
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class KtorSourceHost(
    private val client: HttpClient,
    private val logger: Logger,
) : SourceHost {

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
    }
}