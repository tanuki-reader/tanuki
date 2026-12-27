package app.tanuki.core.source.runtime

import app.tanuki.core.source.abi.HttpFrame
import app.tanuki.core.source.abi.SourceAbi
import app.tanuki.core.source.abi.SourceCodec
import app.tanuki.core.source.abi.Wire
import com.dylibso.chicory.runtime.ByteBufferMemory
import com.dylibso.chicory.runtime.ExecutionListener
import com.dylibso.chicory.runtime.HostFunction
import com.dylibso.chicory.runtime.Instance
import com.dylibso.chicory.runtime.MStack
import com.dylibso.chicory.runtime.Memory
import com.dylibso.chicory.runtime.Store
import com.dylibso.chicory.wasm.Parser
import com.dylibso.chicory.wasm.types.FunctionType
import com.dylibso.chicory.wasm.types.Instruction
import com.dylibso.chicory.wasm.types.MemoryLimits
import com.dylibso.chicory.wasm.types.OpCode
import com.dylibso.chicory.wasm.types.ValType
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking

/**
 * Android [WasmEngine] backed by [Chicory](https://chicory.dev) — a pure-JVM WASM interpreter, so no
 * NDK/JNI and no native artifacts. Interpreter mode only: Chicory's AOT path emits JVM bytecode that
 * Android can't load at runtime.
 *
 * This class owns the engine half of the ABI's two mechanical pieces:
 *  - **Memory ABI** — moving bytes through the guest's linear memory via its `tanuki_alloc`/`tanuki_dealloc`
 *    exports (the `(ptr,len)` ⇄ packed-`i64` dance). All of it stays below [WasmModule.call].
 *  - **Import bridge** — binding the guest's synchronous `tanuki` imports to [SourceHost]. `http_request`
 *    (and `browser`) is suspending host-side, so the handler [runBlocking]s the interpreter's worker thread for a whole
 *    HTTP round-trip. That is why [app.tanuki.core.source.WasmSourceLoader] runs the `fetch*` calls on
 *    `io` rather than `Default` — a pool meant to be blocked, instead of the CPU-sized one shared with
 *    every UI state pipeline. The WASM ABI is synchronous by design, so the blocking bridge stays. It
 *    runs under the caller's `Job`, so cancelling the caller cancels the request and unwinds the guest.
 *
 * Guests are sandboxed by a [GuestGuard] per instance (see there) and by capping linear memory at
 * [GUEST_MEMORY_LIMIT_BYTES] — a module declaring more than that up front fails to instantiate.
 *
 * @param cpuTimeLimit how long one call's guest code may run, not counting host imports.
 */
class ChicoryWasmEngine(private val cpuTimeLimit: Duration = GUEST_CPU_TIME_LIMIT) : WasmEngine {

    override fun instantiate(sourceId: String, wasmBytes: ByteArray, host: SourceHost): WasmModule {
        val module = Parser.parse(wasmBytes)
        val guard = GuestGuard(sourceId, cpuTimeLimit)
        val store = Store()
        store.addFunction(httpRequestImport(host, guard), logImport(host), browserImport(host, guard))
        val instance = store.instantiate(sourceId) { imports ->
            Instance.builder(module)
                .withImportValues(imports)
                .withMemoryFactory { declared ->
                    val max = minOf(declared.maximumPages(), GUEST_MEMORY_LIMIT_PAGES)
                    ByteBufferMemory(MemoryLimits(declared.initialPages(), max, declared.shared()))
                        .also { guard.memory = it }
                }
                .withUnsafeExecutionListener(guard)
                .build()
        }
        return ChicoryWasmModule(instance, guard)
    }

    /** `tanuki.http_request(reqPtr, reqLen) -> (packed ptr,len)` → [SourceHost.httpRequest]. */
    private fun httpRequestImport(host: SourceHost, guard: GuestGuard) = HostFunction(
        SourceAbi.Imports.MODULE,
        SourceAbi.Imports.HTTP_REQUEST,
        FunctionType.of(listOf(ValType.I32, ValType.I32), listOf(ValType.I64)),
    ) { instance, args ->
        val request = SourceCodec.decode<Wire.HttpRequestWire>(
            instance.memory().readBytes(args[0].toInt(), args[1].toInt()),
        )
        val response = guard.outsideGuest { runBlocking(guard.caller) { host.httpRequest(request) } }
        val responseBytes = HttpFrame.encode(response)
        // Response buffer is allocated via the guest's allocator; the guest frees it after reading.
        longArrayOf(packPtrLen(instance.writeToGuest(responseBytes), responseBytes.size))
    }

    /**
     * `tanuki.browser(reqPtr, reqLen) -> (packed ptr,len)` → [SourceHost.browser], ABI 5. Bound for every
     * module; one that doesn't import it never sees it.
     */
    private fun browserImport(host: SourceHost, guard: GuestGuard) = HostFunction(
        SourceAbi.Imports.MODULE,
        SourceAbi.Imports.BROWSER,
        FunctionType.of(listOf(ValType.I32, ValType.I32), listOf(ValType.I64)),
    ) { instance, args ->
        val request = SourceCodec.decode<Wire.BrowserRequestWire>(
            instance.memory().readBytes(args[0].toInt(), args[1].toInt()),
        )
        val reply = SourceCodec.encode(guard.outsideGuest { runBlocking(guard.caller) { host.browser(request) } })
        longArrayOf(packPtrLen(instance.writeToGuest(reply), reply.size))
    }

    /** `tanuki.log(level, msgPtr, msgLen)` → [SourceHost.log]; no return. */
    private fun logImport(host: SourceHost) = HostFunction(
        SourceAbi.Imports.MODULE,
        SourceAbi.Imports.LOG,
        FunctionType.of(listOf(ValType.I32, ValType.I32, ValType.I32), emptyList()),
    ) { instance, args ->
        val level = Wire.LogLevel.entries.getOrElse(args[0].toInt()) { Wire.LogLevel.INFO }
        host.log(level, instance.memory().readString(args[1].toInt(), args[2].toInt()))
        null
    }
}

/** A single instantiated Chicory module. Performs the memory ABI for every export call. */
private class ChicoryWasmModule(private val instance: Instance, private val guard: GuestGuard) : WasmModule {

    override fun call(export: String, input: ByteArray, caller: CoroutineContext): ByteArray {
        guard.begin(caller)
        val inputPtr = instance.writeToGuest(input)
        val packed = instance.export(export).apply(inputPtr.toLong(), input.size.toLong())[0]
        val outPtr = unpackPtr(packed)
        val outLen = unpackLen(packed)
        val result = instance.memory().readBytes(outPtr, outLen)
        // Free both regions: the input we allocated, and the result the guest allocated for us.
        instance.guestDealloc(inputPtr, input.size)
        instance.guestDealloc(outPtr, outLen)
        return result
    }

    override fun callReturningI32(export: String): Int {
        guard.begin(EmptyCoroutineContext)
        return instance.export(export).apply()[0].toInt()
    }

    // Chicory instances need no teardown (plain JVM objects, GC-managed).
    override fun close() = Unit
}

/**
 * Bounds one instance's guest code. Chicory runs [onExecution] before every instruction, which is what
 * makes this airtight: Chicory's own thread-interrupt check sits on calls and `br` only, so a loop closed
 * by `br_if` never reaches it. Every [CHECK_INTERVAL] instructions it stops the guest if the caller was
 * cancelled (throwing its `CancellationException`) or the call's guest time ran out; and it traps a
 * `memory.grow` past the cap (where the memory itself would answer -1) so that reads as a limit too.
 */
private class GuestGuard(private val sourceId: String, private val cpuTimeLimit: Duration) : ExecutionListener {
    /** The current call's `Job` alone — never its dispatcher, which `runBlocking` would dispatch onto. */
    var caller: CoroutineContext = EmptyCoroutineContext
        private set

    /** Set by the memory factory as the instance is built; null for a guest without one. */
    var memory: Memory? = null

    private var deadline = 0L
    private var countdown = CHECK_INTERVAL

    init {
        begin(EmptyCoroutineContext) // Instantiation may run a start function.
    }

    /** Starts a call's budget. */
    fun begin(context: CoroutineContext) {
        caller = context[Job] ?: EmptyCoroutineContext
        deadline = System.nanoTime() + cpuTimeLimit.inWholeNanoseconds
    }

    /** Runs a host import. Its time is the host's, not the guest's, so the deadline moves past it. */
    fun <T> outsideGuest(block: () -> T): T {
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            deadline += System.nanoTime() - start
        }
    }

    override fun onExecution(instruction: Instruction, stack: MStack) {
        if (instruction.opcode() == OpCode.MEMORY_GROW) {
            val pages = memory?.pages() ?: 0
            // The operand is an unsigned page count; top of stack until the instruction pops it.
            if (pages + (stack.peek() and 0xFFFFFFFFL) > GUEST_MEMORY_LIMIT_PAGES) throw guestLimitExceeded(sourceId)
        }
        if (--countdown > 0) return
        countdown = CHECK_INTERVAL
        caller[Job]?.ensureActive()
        if (System.nanoTime() - deadline > 0) throw guestLimitExceeded(sourceId)
    }
}

/**
 * Guest time one call may use on Chicory, host imports excluded. The heaviest call measured — MangaDex
 * walking a 2000-chapter feed, 1.2 MB of JSON, 122M instructions — takes ~2 s on an M-series Mac, and a
 * slow phone runs this interpreter several times slower; 30 s leaves it room there and still ends a
 * runaway guest. (Time, not an instruction count, because that device spread is what the limit is for.)
 */
private val GUEST_CPU_TIME_LIMIT: Duration = 30.seconds

/** Instructions between [GuestGuard]'s clock/cancellation checks: ~a millisecond of guest code. */
private const val CHECK_INTERVAL = 1 shl 16

/** [GUEST_MEMORY_LIMIT_BYTES] in 64 KiB WASM pages. */
private const val GUEST_MEMORY_LIMIT_PAGES = (GUEST_MEMORY_LIMIT_BYTES / 65_536).toInt()

// --- Memory ABI helpers (engine-internal; never surfaced above WasmModule.call) -----------------

/** Allocates [bytes].size in the guest via `tanuki_alloc`, writes them, and returns the pointer. */
private fun Instance.writeToGuest(bytes: ByteArray): Int {
    val ptr = export(SourceAbi.Memory.ALLOC).apply(bytes.size.toLong())[0].toInt()
    memory().write(ptr, bytes)
    return ptr
}

/** Frees a guest region previously obtained from `tanuki_alloc`. */
private fun Instance.guestDealloc(ptr: Int, size: Int) {
    export(SourceAbi.Memory.DEALLOC).apply(ptr.toLong(), size.toLong())
}

/** Packs a `(ptr, len)` pair into the `i64` the ABI returns: high 32 bits ptr, low 32 bits len. */
private fun packPtrLen(ptr: Int, len: Int): Long = (ptr.toLong() shl 32) or (len.toLong() and 0xFFFFFFFFL)

private fun unpackPtr(packed: Long): Int = (packed ushr 32).toInt()

private fun unpackLen(packed: Long): Int = (packed and 0xFFFFFFFFL).toInt()