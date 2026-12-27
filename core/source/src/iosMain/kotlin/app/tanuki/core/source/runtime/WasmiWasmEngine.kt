@file:OptIn(ExperimentalForeignApi::class)

package app.tanuki.core.source.runtime

import app.tanuki.core.source.abi.HttpFrame
import app.tanuki.core.source.abi.SourceCodec
import app.tanuki.core.source.abi.Wire
import cnames.structs.TanukiEngine
import cnames.structs.TanukiModule
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.convert
import kotlinx.cinterop.pointed
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import platform.posix.malloc
import platform.posix.memcpy
import wasmi.TANUKI_BUF_LIMIT
import wasmi.TANUKI_HOST_CALL_CANCELLED
import wasmi.tanuki_abi_version
import wasmi.tanuki_buf_free
import wasmi.tanuki_call
import wasmi.tanuki_engine_new
import wasmi.tanuki_module_free
import wasmi.tanuki_module_new

/**
 * iOS [WasmEngine] backed by [wasmi](https://wasmi-labs.github.io) through the `native/wasmi-cabi` C
 * shim (cinterop `wasmi`). The counterpart to Android's [ChicoryWasmEngine]; both satisfy the same
 * [WasmEngine] contract, so [app.tanuki.core.source.WasmSourceLoader] is unchanged across platforms.
 *
 * The memory ABI + import bridge live in Rust (see the shim); this class is the thin Kotlin/Native
 * binding: lifecycle, byte marshalling, and routing the guest's imports to a [SourceHost] via
 * [wasmiHostCall]. One wasmi engine is created per instance (a DI singleton, so process-lifetime) and
 * shared by every module it instantiates.
 *
 * The shim sandboxes every module: [GUEST_FUEL_PER_CALL] fuel per call and [GUEST_MEMORY_LIMIT_BYTES] of
 * linear memory, either of which traps the guest when exceeded.
 */
class WasmiWasmEngine : WasmEngine {

    private val engine: CPointer<TanukiEngine> =
        checkNotNull(tanuki_engine_new()) { "wasmi engine creation failed" }

    override fun instantiate(sourceId: String, wasmBytes: ByteArray, host: SourceHost): WasmModule {
        require(wasmBytes.isNotEmpty()) { "Empty wasm bytes for source \"$sourceId\"" }
        // The host must stay alive as long as the module can call back into it; the module owns this ref
        // and disposes it on close.
        val hostRef = StableRef.create(WasmiImports(host))
        val module = wasmBytes.usePinned { pinned ->
            tanuki_module_new(
                engine,
                pinned.addressOf(0).reinterpret(),
                wasmBytes.size,
                staticCFunction(::wasmiHostCall),
                hostRef.asCPointer(),
                GUEST_MEMORY_LIMIT_BYTES.convert(),
                GUEST_FUEL_PER_CALL.convert(),
            )
        }
        if (module == null) {
            hostRef.dispose()
            error("wasmi failed to compile/instantiate source \"$sourceId\"")
        }
        return WasmiWasmModule(sourceId, module, hostRef)
    }
}

/**
 * Fuel one call's guest code may burn on wasmi: ~25x the heaviest call measured (MangaDex walking a
 * 2000-chapter feed, 1.2 MB of JSON: 116M fuel, 0.23 s on an M-series Mac), while a runaway loop burns
 * it in ~4 s there. Fuel only burns while guest code runs, so waiting on a host import is free.
 *
 * ponytail: a cancelled caller only stops a guest at its next host import; one spinning in pure compute
 * runs on until this budget is spent. Upgrade: `call_resumable` in fuel slices, polling the caller between.
 */
private const val GUEST_FUEL_PER_CALL: Long = 3_000_000_000

/** What the shim's `env` carries: the host, and the `Job` of the call in flight for its HTTP import. */
private class WasmiImports(val host: SourceHost) {
    var caller: CoroutineContext = EmptyCoroutineContext
}

/** A single instantiated wasmi module behind the shim's opaque handle. */
private class WasmiWasmModule(
    private val sourceId: String,
    private val module: CPointer<TanukiModule>,
    private val hostRef: StableRef<WasmiImports>,
) : WasmModule {

    override fun call(export: String, input: ByteArray, caller: CoroutineContext): ByteArray {
        // Only the Job: a dispatcher in here would have runBlocking dispatch onto it, then block on it.
        hostRef.get().caller = caller[Job] ?: EmptyCoroutineContext
        // addressOf(0) traps on an empty array, so pass a null/0 buffer for no-input exports.
        val buf = if (input.isEmpty()) {
            tanuki_call(module, export, null, 0)
        } else {
            input.usePinned { pinned ->
                tanuki_call(module, export, pinned.addressOf(0).reinterpret(), input.size)
            }
        }
        return try {
            buf.useContents {
                if (len == TANUKI_BUF_LIMIT) throw guestLimitExceeded(sourceId)
                check(len >= 0 && ptr != null) { "wasmi call to export '$export' failed" }
                ptr!!.reinterpret<ByteVar>().readBytes(len)
            }
        } finally {
            tanuki_buf_free(buf)
        }
    }

    override fun callReturningI32(export: String): Int {
        // The shim's scalar call is specialized to the ABI version handshake (the only bare-i32 export).
        val value = tanuki_abi_version(module)
        check(value >= 0) { "wasmi scalar call to export '$export' failed" }
        return value
    }

    override fun close() {
        tanuki_module_free(module)
        hostRef.dispose()
    }
}

/**
 * The host-import callback wasmi invokes when a guest calls a `tanuki.*` import (the iOS analogue of
 * Chicory's import handlers). Must be top-level/capture-free to become a `staticCFunction`; the
 * [SourceHost] travels through [env] as a [StableRef]. `http_request` and `browser` are driven synchronously via
 * `runBlocking` under the calling coroutine's `Job` — the suspend→blocking bridge — and the reply is
 * returned in a `malloc`'d buffer the Rust shim copies out then frees. A request cancelled with its caller
 * returns [TANUKI_HOST_CALL_CANCELLED], on which the shim traps the guest rather than let it run on.
 *
 * That bridge blocks the calling thread for a whole HTTP round-trip, which is why
 * [app.tanuki.core.source.WasmSourceLoader] runs the `fetch*` calls on `io` rather than `Default`.
 *
 * **Nothing may be thrown out of here.** This is a `staticCFunction` invoked by Rust, and a Kotlin
 * exception crossing that frame doesn't unwind — Kotlin/Native terminates the process. So every failure
 * (an unreachable host offline, a TLS error, a malformed request) is caught and reported as a non-zero
 * return code, which the shim turns into a `0` packed pointer; the guest sees an empty reply and returns
 * an ordinary ABI error, which reaches the caller of [WasmModule.call] as a normal exception.
 */
internal fun wasmiHostCall(
    env: COpaquePointer?,
    kind: Int,
    arg: Int,
    inPtr: CPointer<UByteVar>?,
    inLen: Int,
    outPtr: CPointer<CPointerVar<UByteVar>>?,
    outLen: CPointer<IntVar>?,
): Int {
    val imports = env!!.asStableRef<WasmiImports>().get()
    val host = imports.host
    return try {
        when (kind) {
            1 -> { // log
                val message = inPtr?.reinterpret<ByteVar>()?.readBytes(inLen)?.decodeToString() ?: ""
                host.log(Wire.LogLevel.entries.getOrElse(arg) { Wire.LogLevel.INFO }, message)
                0
            }

            0 -> { // http_request
                val request = SourceCodec.decode<Wire.HttpRequestWire>(inPtr!!.reinterpret<ByteVar>().readBytes(inLen))
                reply(HttpFrame.encode(runBlocking(imports.caller) { host.httpRequest(request) }), outPtr, outLen)
            }

            2 -> { // browser
                val request = SourceCodec.decode<Wire.BrowserRequestWire>(inPtr!!.reinterpret<ByteVar>().readBytes(inLen))
                reply(SourceCodec.encode(runBlocking(imports.caller) { host.browser(request) }), outPtr, outLen)
            }

            else -> -1
        }
    } catch (_: CancellationException) {
        TANUKI_HOST_CALL_CANCELLED
    } catch (failure: Throwable) {
        // Reported through the host's own logger rather than swallowed: this return code reaches the
        // guest as "empty reply", which loses the reason entirely, and an offline device is by far the
        // likeliest way to get here.
        runCatching { host.log(Wire.LogLevel.ERROR, "Host call $kind failed: ${failure.message}") }
        -1
    }
}

/** Hands [bytes] to the shim in a `malloc`'d buffer, which it copies into the guest and frees. */
private fun reply(bytes: ByteArray, outPtr: CPointer<CPointerVar<UByteVar>>?, outLen: CPointer<IntVar>?): Int {
    val buffer = malloc(bytes.size.convert())!!.reinterpret<UByteVar>()
    if (bytes.isNotEmpty()) bytes.usePinned { pinned -> memcpy(buffer, pinned.addressOf(0), bytes.size.convert()) }
    outPtr!!.pointed.value = buffer
    outLen!!.pointed.value = bytes.size
    return 0
}