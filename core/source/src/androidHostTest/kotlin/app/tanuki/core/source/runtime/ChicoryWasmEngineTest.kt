package app.tanuki.core.source.runtime

import app.tanuki.core.source.LIMITS_GUEST
import app.tanuki.core.source.LIMITS_REQUEST
import app.tanuki.core.source.abi.SourceAbiException
import app.tanuki.core.source.abi.Wire
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay

/**
 * Chicory's CPU budget is guest *time*, so it is tested here, where the engine can be built with a short
 * one (the cross-engine sandbox tests are `GuestLimitsEngineTest`).
 */
class ChicoryWasmEngineTest {
    @Test
    fun `an infinite br_if loop is stopped at the time limit`() {
        // br_if, not br: Chicory's own interrupt check sits on calls and `br` only, so this loop never meets it.
        val module = ChicoryWasmEngine(cpuTimeLimit = 200.milliseconds).instantiate("limits", LIMITS_GUEST, SlowHost(Duration.ZERO))

        // On a thread of its own, so a guest that is never stopped fails the test rather than hanging it.
        var outcome: Result<ByteArray>? = null
        thread(isDaemon = true) { outcome = runCatching { module.call("spin", ByteArray(0)) } }.join(2.seconds.inWholeMilliseconds)

        val error = outcome?.exceptionOrNull() ?: fail("the guest was not stopped: $outcome")
        assertEquals("limit_exceeded", (error as? SourceAbiException)?.code, "stopped by $error")
    }

    @Test
    fun `time spent waiting on a host import does not count against the limit`() {
        // The request alone outlasts the whole budget; the guest's own ~5M instructions after it don't.
        val module = ChicoryWasmEngine(cpuTimeLimit = 1.seconds).instantiate("limits", LIMITS_GUEST, SlowHost(1500.milliseconds))

        module.call("fetch", LIMITS_REQUEST)
    }
}

/** A host whose every request takes [latency] to answer. */
private class SlowHost(private val latency: Duration) : SourceHost {
    override suspend fun httpRequest(request: Wire.HttpRequestWire): Wire.HttpResponseWire {
        delay(latency)
        return Wire.HttpResponseWire(status = 200, body = ByteArray(0))
    }

    override fun log(level: Wire.LogLevel, message: String) = Unit
}
