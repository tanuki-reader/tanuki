package app.tanuki.core.source

import app.tanuki.core.source.abi.SourceAbiException
import app.tanuki.core.source.abi.SourceCodec
import app.tanuki.core.source.abi.Wire
import app.tanuki.core.source.runtime.SourceHost
import app.tanuki.core.source.runtime.provideWasmEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The sandbox on the **real** engine (Chicory on the Android host test, wasmi on the iOS simulator): a
 * hand-written guest misbehaves the way a hostile or broken source could, and each call must end, promptly,
 * as an ordinary failure. The CPU budget is per engine (time on Chicory, fuel on wasmi), so the infinite
 * loop is tested where it can be shrunk: `ChicoryWasmEngineTest`, and the wasmi shim's own `cargo test`.
 */
class GuestLimitsEngineTest {
    @Test
    fun `growing memory toward 4 GiB fails as a limit - not an allocation`() {
        val module = provideWasmEngine().instantiate("limits", LIMITS_GUEST, HangingHost())

        val error = assertFailsWith<SourceAbiException> { module.call("hog", ByteArray(0)) }

        assertEquals("limit_exceeded", error.code)
        module.close()
    }

    @Test
    fun `cancelling the caller during a host HTTP call stops the guest promptly`() =
        runBlocking {
            val host = HangingHost()
            val module = provideWasmEngine().instantiate("limits", LIMITS_GUEST, host)
            val caller = Job()

            // Not a child of this runBlocking: if the call never ends, the test must fail, not wait for it.
            val call = CoroutineScope(Dispatchers.Default).async { runCatching { module.call("fetch", LIMITS_REQUEST, caller) } }
            host.entered.await()
            caller.cancel()

            // The request never answers, so only the cancellation can end this call. It must also end it
            // *there*: a guest fed an empty reply would run on into its post-request loop.
            val result = withTimeout(2.seconds) { call.await() }
            assertTrue(result.isFailure, "a cancelled call must not return a result, got $result")
            module.close()
        }
}

/**
 * The guest above, compiled from this WAT (`wasm-tools parse` + `strip -a`). The same text is the wasmi
 * shim's own test fixture (`native/wasmi-cabi/src/lib.rs`).
 *
 * ```wat
 * (module
 *   (import "tanuki" "http_request" (func $http (param i32 i32) (result i64)))
 *   (memory (export "memory") 1)
 *   (global $next (mut i32) (i32.const 1024))
 *   (func (export "tanuki_alloc") (param $size i32) (result i32)       ;; bump allocator, never frees
 *     (global.get $next)
 *     (global.set $next (i32.add (global.get $next) (local.get $size))))
 *   (func (export "tanuki_dealloc") (param i32 i32))
 *   (func (export "abi_version") (result i32) (i32.const 4))
 *   (func (export "spin") (param i32 i32) (result i64)                 ;; br_if back-edge, forever
 *     (loop $forever (br_if $forever (i32.const 1)))
 *     (i64.const 0))
 *   (func (export "hog") (param i32 i32) (result i64)                  ;; ask for 4 GiB in one go
 *     (drop (memory.grow (i32.const 65535)))
 *     (i64.const 0))
 *   (func (export "fetch") (param i32 i32) (result i64)                ;; one request, then ~5M instructions
 *     (local $reply i64) (local $n i32)
 *     (local.set $reply (call $http (local.get 0) (local.get 1)))
 *     (local.set $n (i32.const 1000000))
 *     (loop $work (br_if $work (local.tee $n (i32.sub (local.get $n) (i32.const 1)))))
 *     (local.get $reply)))
 * ```
 */
internal val LIMITS_GUEST: ByteArray =
    (
        "0061736d0100000001150460027f7f017e60017f017f60027f7f006000017f0217010674616e756b690c687474705f72" +
            "657175657374000003070601020300000005030100010607017f014180080b074d07066d656d6f727902000c74616e" +
            "756b695f616c6c6f6300010e74616e756b695f6465616c6c6f6300020b6162695f76657273696f6e00030473706" +
            "96e000403686f67000505666574636800060a50060b002300230020006a24000b02000b040041040b0b0003404101" +
            "0d000b42000b0b0041ffff0340001a42000b2202017e017f200020011000210241c0843d21030340200341016b2203" +
            "0d000b20020b"
    ).hexToByteArray()

/** A well-formed request for the guest's `fetch` export to hand the host. */
internal val LIMITS_REQUEST: ByteArray = SourceCodec.encode(Wire.HttpRequestWire(url = "https://limits.test"))

/** A host whose HTTP never answers: [entered] completes once a request is waiting on it. */
private class HangingHost : SourceHost {
    val entered = CompletableDeferred<Unit>()

    override suspend fun httpRequest(request: Wire.HttpRequestWire): Wire.HttpResponseWire {
        entered.complete(Unit)
        awaitCancellation()
    }

    override fun log(level: Wire.LogLevel, message: String) = Unit
}
