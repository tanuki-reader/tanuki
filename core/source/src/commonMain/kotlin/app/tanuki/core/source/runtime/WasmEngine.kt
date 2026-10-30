package app.tanuki.core.source.runtime

import app.tanuki.core.source.abi.SourceAbiException
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The embedded WebAssembly runtime, abstracted so the *concrete* engine can be chosen per platform
 * (Chicory on Android, wasmi on iOS) behind a single `expect`/`actual` binding — see [provideWasmEngine].
 * This is the lower of the two source seams:
 *
 * - [app.tanuki.core.domain.source.SourceLoader] is the *app-facing* seam — runtime-agnostic, the only
 *   thing UI/domain code sees. It MUST NOT mention anything in this package.
 * - [WasmEngine] / [WasmModule] are the *runtime-facing* seam — WASM-aware, but still engine-agnostic.
 *   Only [app.tanuki.core.source.WasmSourceLoader] (which bridges the two) is allowed to touch them.
 */
interface WasmEngine {
    /**
     * Instantiates a WASM module from its raw bytes, binding [host] to the module's imports
     * (see [app.tanuki.core.source.abi.SourceAbi.Imports]), ready to have its exports called.
     *
     * @param sourceId source-native id the bytes belong to (e.g. `"mangadex"`); used only for
     *   diagnostics/caching — the engine does not interpret it.
     * @param wasmBytes the complete `.wasm` bundle.
     * @param host the host capabilities (HTTP, log) the guest may call back into. The engine bridges
     *   the guest's synchronous imports onto [host]'s suspend calls — see [SourceHost].
     */
    fun instantiate(sourceId: String, wasmBytes: ByteArray, host: SourceHost): WasmModule
}

/**
 * A single instantiated WASM module. **Not re-entrant**: one instance runs one call at a time, and the
 * loader guarantees it by giving each concurrent call an instance of its own.
 *
 * Every call is **sandboxed**: the guest gets a per-call CPU budget (each engine meters it its own way)
 * and at most [GUEST_MEMORY_LIMIT_BYTES] of linear memory, and one that exceeds either fails with
 * [guestLimitExceeded]. A call that throws may have stopped the guest mid-flight, so the instance must not
 * be called again — close it.
 *
 * So one source may be running in several instances at once, and any instance may be closed and replaced
 * by a fresh one between two calls (the loader's cache is bounded). A guest therefore must not rely on
 * state surviving from one call to the next — anything it needs again it recomputes or asks the host for.
 *
 * The call shape is a named export taking one byte buffer and returning one byte buffer. Below this
 * call the engine performs the memory ABI (`tanuki_alloc`/`tanuki_dealloc`, the `(ptr,len)` ⇄ packed
 * `i64` dance); none of that — pointers, lengths, linear memory — is visible here.
 */
interface WasmModule : AutoCloseable {
    /**
     * Invokes an exported function by [export] name, passing [input] and returning the raw result
     * bytes. Caller (the loader) owns serializing [input] and deserializing the result per the ABI.
     *
     * @param caller the calling coroutine's context. Its `Job` bounds the call: the guest's HTTP import
     *   runs under it, and once it is cancelled the engine stops the guest and this throws.
     */
    fun call(export: String, input: ByteArray, caller: CoroutineContext = EmptyCoroutineContext): ByteArray

    /**
     * Invokes an export that takes no arguments and returns a bare `i32` — only the ABI version
     * handshake ([app.tanuki.core.source.abi.SourceAbi.Exports.ABI_VERSION]) uses this shape, as it must
     * be callable before any payload marshalling is trusted.
     */
    fun callReturningI32(export: String): Int
}

/**
 * Placeholder [WasmEngine] for a platform that has no concrete engine wired yet. It instantiates
 * nothing — [instantiate] fails loudly — so the DI graph still resolves while making it unmistakable
 * that no source can run on that platform. Kept for parity/diagnostics; both current platforms bind a
 * real engine.
 *
 * @param platform short platform label for the error message (e.g. `"Android"`, `"iOS"`).
 */
class UnavailableWasmEngine(private val platform: String) : WasmEngine {
    override fun instantiate(sourceId: String, wasmBytes: ByteArray, host: SourceHost): WasmModule =
        throw NotImplementedError(
            "No WASM engine is wired for $platform yet. Provide one from provideWasmEngine(). " +
                "Attempted to instantiate source \"$sourceId\".",
        )
}

/**
 * The most linear memory one guest instance may hold: 256 MiB. The heaviest call measured (MangaDex
 * walking a 2000-chapter feed) peaks at 2.5 MiB, and two instances per source at this cap stay well short
 * of what gets the app killed (OOM on Android, jetsam on iOS) — uncapped, `memory.grow` reaches 4 GiB.
 */
const val GUEST_MEMORY_LIMIT_BYTES: Long = 256L * 1024 * 1024

/** What a call fails with when its guest runs past its CPU budget or [GUEST_MEMORY_LIMIT_BYTES]. */
internal fun guestLimitExceeded(sourceId: String) =
    SourceAbiException("Source \"$sourceId\" exceeded its time/memory limit", code = "limit_exceeded")
