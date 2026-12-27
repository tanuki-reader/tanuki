//! Thin C ABI shim over [wasmi](https://docs.rs/wasmi) for the Tanuki iOS WASM source engine.
//!
//! Mirrors the Android `ChicoryWasmEngine`: opaque engine/module handles, the memory ABI, and the
//! host-import bridge. Kotlin/Native reaches these via cinterop (`wasmi.def`). See
//! `docs/ios-wasmi-plan.md` for the staged buildout and `docs/wasm-abi.md` for the ABI itself.
//!
//! **Step 4 — host-import bridge:** the guest's `tanuki.log` / `tanuki.http_request` imports are bound
//! on the wasmi `Linker` and dispatched to a single C callback ([`TanukiHostCall`]) carried in the
//! store, whose `env` is an opaque pointer to a Kotlin `SourceHost`. The synchronous → suspend bridge
//! (e.g. `runBlocking` on `http_request`) lives on the Kotlin side of that callback.
//!
//! **Limits:** every module is sandboxed in CPU and memory. The engine meters fuel, and each call gets a
//! fixed budget (`fuel_per_call`); a store limiter caps linear memory (`memory_limit`) and traps a
//! `memory.grow` past it instead of returning -1. Either trap is reported as [`TanukiBuf::LIMIT`] so the
//! Kotlin side can tell "exceeded its limits" apart from an ordinary trap. Both numbers are passed in by
//! the embedder, which owns the policy.

use std::ffi::{c_char, c_void, CStr};

use wasmi::{
    Caller, Config, Engine, Extern, Instance, Linker, Module, Store, StoreLimits, StoreLimitsBuilder,
    TrapCode,
};

extern "C" {
    /// libc `free`, used to release the response buffer a [`TanukiHostCall`] allocated (with the
    /// matching system `malloc` on the Kotlin side) for an `http_request` reply.
    fn free(ptr: *mut c_void);
}

/// The single host-import callback the shim invokes when a guest calls a `tanuki.*` import.
///
/// - `env`: opaque pointer the embedder passed to [`tanuki_module_new`] (a Kotlin `SourceHost`).
/// - `kind`: `0` = http_request, `1` = log, `2` = browser (ABI 5).
/// - `arg`: per-kind scalar — the log level for `log`; unused (`0`) for `http_request` and `browser`.
/// - `in_ptr`/`in_len`: the input bytes (the request JSON for http; the UTF-8 message for log).
/// - `out_ptr`/`out_len`: for http, the callee sets these to a `malloc`'d response buffer the shim
///   reads then `free`s; for log they are left untouched.
///
/// Returns `0` on success, [`HOST_CALL_CANCELLED`] when the embedder's caller was cancelled (the shim
/// then traps the guest rather than letting it run on), any other non-zero value on failure.
pub type TanukiHostCall = extern "C" fn(
    env: *mut c_void,
    kind: i32,
    arg: i32,
    in_ptr: *const u8,
    in_len: i32,
    out_ptr: *mut *mut u8,
    out_len: *mut i32,
) -> i32;

/// What a [`TanukiHostCall`] returns when the call it serves was cancelled by the embedder.
pub const HOST_CALL_CANCELLED: i32 = 2;

/// Store data for an instantiated module: the host callback + its opaque env (read by the linker's
/// import closures via `Caller::data`), and the memory limits the store's limiter enforces.
struct HostState {
    host_call: TanukiHostCall,
    env: *mut c_void,
    limits: StoreLimits,
}

/// Opaque handle wrapping a wasmi [`Engine`]. One per process (`Engine` is `Arc`-backed).
pub struct TanukiEngine {
    engine: Engine,
}

/// Opaque handle for one instantiated source: its [`Store`] + [`Instance`], and the fuel each call gets.
pub struct TanukiModule {
    store: Store<HostState>,
    instance: Instance,
    fuel_per_call: u64,
}

/// A byte buffer the shim hands back across the ABI. Owned by Rust: the caller reads `ptr[..len]`, then
/// returns it to [`tanuki_buf_free`]. On error `len < 0` and `ptr` is null: [`TanukiBuf::LIMIT`] when the
/// guest ran out of fuel or memory, `-1` for any other failure.
#[repr(C)]
pub struct TanukiBuf {
    ptr: *mut u8,
    len: i32,
}

impl TanukiBuf {
    /// `len` of a call that failed because the guest exceeded its fuel or memory limit.
    pub const LIMIT: i32 = -2;

    fn error() -> Self {
        Self::failed(-1)
    }

    fn failed(len: i32) -> Self {
        TanukiBuf {
            ptr: std::ptr::null_mut(),
            len,
        }
    }

    fn from_vec(bytes: Vec<u8>) -> Self {
        let boxed = bytes.into_boxed_slice();
        let len = boxed.len() as i32;
        let ptr = Box::into_raw(boxed) as *mut u8;
        TanukiBuf { ptr, len }
    }
}

/// Creates a new fuel-metering engine. Free with [`tanuki_engine_free`]. Never null.
#[no_mangle]
pub extern "C" fn tanuki_engine_new() -> *mut TanukiEngine {
    let mut config = Config::default();
    config.consume_fuel(true);
    Box::into_raw(Box::new(TanukiEngine {
        engine: Engine::new(&config),
    }))
}

/// Frees an engine from [`tanuki_engine_new`]. Null is a no-op.
#[no_mangle]
pub extern "C" fn tanuki_engine_free(engine: *mut TanukiEngine) {
    if !engine.is_null() {
        unsafe { drop(Box::from_raw(engine)) };
    }
}

/// Compiles `wasm[..wasm_len]` on `engine` and instantiates it, binding the `tanuki.*` imports to
/// `host_call`/`env`. Returns an opaque module handle, or null on invalid args / compile /
/// instantiation failure. Free with [`tanuki_module_free`]. `env` must outlive the module.
///
/// `memory_limit` caps each linear memory, in bytes (a module declaring more fails to instantiate);
/// `fuel_per_call` is the fuel every later call — and the start function — gets.
///
/// # Safety
/// `wasm` must point to at least `wasm_len` readable bytes; `engine` must be a live handle; `host_call`
/// must be a valid function pointer for the module's lifetime.
#[no_mangle]
pub extern "C" fn tanuki_module_new(
    engine: *mut TanukiEngine,
    wasm: *const u8,
    wasm_len: i32,
    host_call: TanukiHostCall,
    env: *mut c_void,
    memory_limit: u64,
    fuel_per_call: u64,
) -> *mut TanukiModule {
    if engine.is_null() || wasm.is_null() || wasm_len < 0 {
        return std::ptr::null_mut();
    }
    let engine = unsafe { &(*engine).engine };
    let bytes = unsafe { std::slice::from_raw_parts(wasm, wasm_len as usize) };

    let module = match Module::new(engine, bytes) {
        Ok(module) => module,
        Err(_) => return std::ptr::null_mut(),
    };
    let limits = StoreLimitsBuilder::new()
        .memory_size(usize::try_from(memory_limit).unwrap_or(usize::MAX))
        .trap_on_grow_failure(true)
        .build();
    let mut store = Store::new(engine, HostState { host_call, env, limits });
    store.limiter(|state| &mut state.limits);
    if store.set_fuel(fuel_per_call).is_err() {
        return std::ptr::null_mut();
    }
    let mut linker = <Linker<HostState>>::new(engine);
    if bind_host_imports(&mut linker).is_err() {
        return std::ptr::null_mut();
    }
    let instance = match linker.instantiate_and_start(&mut store, &module) {
        Ok(instance) => instance,
        Err(_) => return std::ptr::null_mut(),
    };
    Box::into_raw(Box::new(TanukiModule {
        store,
        instance,
        fuel_per_call,
    }))
}

/// Frees a module from [`tanuki_module_new`]. Null is a no-op.
#[no_mangle]
pub extern "C" fn tanuki_module_free(module: *mut TanukiModule) {
    if !module.is_null() {
        unsafe { drop(Box::from_raw(module)) };
    }
}

/// Calls the guest's `abi_version` export. Returns the version (>= 1), or -1 on error.
#[no_mangle]
pub extern "C" fn tanuki_abi_version(module: *mut TanukiModule) -> i32 {
    if module.is_null() {
        return -1;
    }
    let module = unsafe { &mut *module };
    if module.store.set_fuel(module.fuel_per_call).is_err() {
        return -1;
    }
    let func = match module
        .instance
        .get_typed_func::<(), i32>(&module.store, "abi_version")
    {
        Ok(func) => func,
        Err(_) => return -1,
    };
    func.call(&mut module.store, ()).unwrap_or(-1)
}

/// Calls a bytes-in/bytes-out export, performing the memory ABI (alloc + write input, `export(ptr,len)
/// -> i64`, read packed result, free both guest regions). Returns a shim-owned [`TanukiBuf`] — copy it
/// out then call [`tanuki_buf_free`]; [`TanukiBuf::error`] on failure.
///
/// # Safety
/// `export` must be a valid NUL-terminated C string; `input` must point to `input_len` readable bytes
/// (or be null when `input_len == 0`); `module` must be a live handle.
#[no_mangle]
pub extern "C" fn tanuki_call(
    module: *mut TanukiModule,
    export: *const c_char,
    input: *const u8,
    input_len: i32,
) -> TanukiBuf {
    if module.is_null() || export.is_null() || input_len < 0 {
        return TanukiBuf::error();
    }
    let module = unsafe { &mut *module };
    let export = match unsafe { CStr::from_ptr(export) }.to_str() {
        Ok(name) => name,
        Err(_) => return TanukiBuf::error(),
    };
    let input: &[u8] = if input.is_null() || input_len == 0 {
        &[]
    } else {
        unsafe { std::slice::from_raw_parts(input, input_len as usize) }
    };

    match call_export(module, export, input) {
        Ok(out) => TanukiBuf::from_vec(out),
        Err(len) => TanukiBuf::failed(len),
    }
}

/// Frees a [`TanukiBuf`] returned by [`tanuki_call`]. A null/error buffer is a no-op.
///
/// # Safety
/// `buf` must be a buffer previously returned by [`tanuki_call`] and not already freed.
#[no_mangle]
pub extern "C" fn tanuki_buf_free(buf: TanukiBuf) {
    // len == 0 still owns a (zero-size) boxed slice from `from_vec`; only the error buf (len < 0) is null.
    if !buf.ptr.is_null() && buf.len >= 0 {
        unsafe {
            let slice = std::slice::from_raw_parts_mut(buf.ptr, buf.len as usize);
            drop(Box::from_raw(slice as *mut [u8]));
        }
    }
}

/// Registers the `tanuki.log` and `tanuki.http_request` imports, each forwarding to the store's
/// [`TanukiHostCall`]. Extra definitions are harmless for guests that import nothing.
fn bind_host_imports(linker: &mut Linker<HostState>) -> Result<(), ()> {
    linker
        .func_wrap(
            "tanuki",
            "log",
            |caller: Caller<HostState>, level: i32, ptr: i32, len: i32| {
                let Some(memory) = caller.get_export("memory").and_then(Extern::into_memory) else {
                    return;
                };
                let mut msg = vec![0u8; len.max(0) as usize];
                if memory.read(&caller, ptr as usize, &mut msg).is_err() {
                    return;
                }
                let (host_call, env) = {
                    let state = caller.data();
                    (state.host_call, state.env)
                };
                let mut out_ptr: *mut u8 = std::ptr::null_mut();
                let mut out_len: i32 = 0;
                host_call(env, 1, level, msg.as_ptr(), msg.len() as i32, &mut out_ptr, &mut out_len);
                // log has no reply; release anything the callee allocated defensively.
                if !out_ptr.is_null() {
                    unsafe { free(out_ptr as *mut c_void) };
                }
            },
        )
        .map_err(|_| ())?;

    linker
        .func_wrap("tanuki", "http_request", |caller: Caller<HostState>, ptr: i32, len: i32| {
            bytes_import(caller, 0, ptr, len)
        })
        .map_err(|_| ())?;

    // Bound for every module, like the rest: one that doesn't import it never sees it.
    linker
        .func_wrap("tanuki", "browser", |caller: Caller<HostState>, ptr: i32, len: i32| {
            bytes_import(caller, 2, ptr, len)
        })
        .map_err(|_| ())?;

    Ok(())
}

/// A `(ptr,len) -> (ptr,len)` import: hands the guest's request bytes to the host as `kind` and writes the
/// host's reply back into the guest. An empty reply (`0`) on any failure, which the guest reports as an
/// error; a trap when the embedder's caller was cancelled, so the guest stops here instead of running on.
fn bytes_import(mut caller: Caller<HostState>, kind: i32, req_ptr: i32, req_len: i32) -> Result<i64, wasmi::Error> {
    let Some(memory) = caller.get_export("memory").and_then(Extern::into_memory) else {
        return Ok(0);
    };
    let mut req = vec![0u8; req_len.max(0) as usize];
    if memory.read(&caller, req_ptr as usize, &mut req).is_err() {
        return Ok(0);
    }
    let (host_call, env) = {
        let state = caller.data();
        (state.host_call, state.env)
    };
    let mut out_ptr: *mut u8 = std::ptr::null_mut();
    let mut out_len: i32 = 0;
    let rc = host_call(env, kind, 0, req.as_ptr(), req.len() as i32, &mut out_ptr, &mut out_len);
    if rc == HOST_CALL_CANCELLED {
        return Err(wasmi::Error::new("host call cancelled"));
    }
    if rc != 0 || out_ptr.is_null() || out_len < 0 {
        return Ok(0);
    }
    let resp = unsafe { std::slice::from_raw_parts(out_ptr, out_len as usize) }.to_vec();
    unsafe { free(out_ptr as *mut c_void) };
    Ok(write_to_guest(&mut caller, &resp).unwrap_or(0))
}

/// Writes `bytes` into the guest via its `tanuki_alloc` export and returns the packed `(ptr,len)` i64.
fn write_to_guest(caller: &mut Caller<HostState>, bytes: &[u8]) -> Result<i64, ()> {
    let alloc = caller
        .get_export("tanuki_alloc")
        .and_then(Extern::into_func)
        .ok_or(())?;
    let alloc = alloc.typed::<i32, i32>(&*caller).map_err(|_| ())?;
    let ptr = alloc.call(&mut *caller, bytes.len() as i32).map_err(|_| ())?;
    let memory = caller
        .get_export("memory")
        .and_then(Extern::into_memory)
        .ok_or(())?;
    memory.write(&mut *caller, ptr as usize, bytes).map_err(|_| ())?;
    Ok((((ptr as u64) << 32) | (bytes.len() as u64)) as i64)
}

/// The memory ABI for an export call, in safe wasmi terms, on a fresh fuel budget. `Err` carries the
/// [`TanukiBuf`] `len` to report: [`TanukiBuf::LIMIT`] if the guest ran out of fuel or memory, else `-1`.
fn call_export(module: &mut TanukiModule, export: &str, input: &[u8]) -> Result<Vec<u8>, i32> {
    module.store.set_fuel(module.fuel_per_call).map_err(|_| -1)?;
    let memory = module
        .instance
        .get_memory(&module.store, "memory")
        .ok_or(-1)?;
    let alloc = module
        .instance
        .get_typed_func::<i32, i32>(&module.store, "tanuki_alloc")
        .map_err(|_| -1)?;
    let dealloc = module
        .instance
        .get_typed_func::<(i32, i32), ()>(&module.store, "tanuki_dealloc")
        .map_err(|_| -1)?;
    let func = module
        .instance
        .get_typed_func::<(i32, i32), i64>(&module.store, export)
        .map_err(|_| -1)?;

    let in_len = input.len() as i32;
    let in_ptr = alloc.call(&mut module.store, in_len).map_err(trap_len)?;
    memory
        .write(&mut module.store, in_ptr as usize, input)
        .map_err(|_| -1)?;

    let packed = func.call(&mut module.store, (in_ptr, in_len)).map_err(trap_len)? as u64;
    let out_ptr = (packed >> 32) as usize;
    let out_len = (packed & 0xFFFF_FFFF) as usize;

    let mut out = vec![0u8; out_len];
    memory.read(&module.store, out_ptr, &mut out).map_err(|_| -1)?;

    let _ = dealloc.call(&mut module.store, (in_ptr, in_len));
    let _ = dealloc.call(&mut module.store, (out_ptr as i32, out_len as i32));

    Ok(out)
}

/// The [`TanukiBuf`] `len` for a trapped guest call: [`TanukiBuf::LIMIT`] when it hit its fuel or memory
/// limit, `-1` for any other trap.
fn trap_len(error: wasmi::Error) -> i32 {
    match error.as_trap_code() {
        Some(TrapCode::OutOfFuel | TrapCode::GrowthOperationLimited) => TanukiBuf::LIMIT,
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::ffi::CString;

    /// The smallest guest the memory ABI can call (a bump allocator), with one export per way to misbehave.
    /// Same module as `GuestLimitsEngineTest`'s fixture on the Kotlin side.
    const GUEST: &str = r#"
        (module
          (import "tanuki" "http_request" (func $http (param i32 i32) (result i64)))
          (memory (export "memory") 1)
          (global $next (mut i32) (i32.const 1024))
          (func (export "tanuki_alloc") (param $size i32) (result i32)
            (global.get $next)
            (global.set $next (i32.add (global.get $next) (local.get $size))))
          (func (export "tanuki_dealloc") (param i32 i32))
          (func (export "abi_version") (result i32) (i32.const 4))
          (func (export "spin") (param i32 i32) (result i64)
            (loop $forever (br_if $forever (i32.const 1)))
            (i64.const 0))
          (func (export "hog") (param i32 i32) (result i64)
            (drop (memory.grow (i32.const 65535)))
            (i64.const 0))
          (func (export "fetch") (param i32 i32) (result i64)
            (local $reply i64) (local $n i32)
            (local.set $reply (call $http (local.get 0) (local.get 1)))
            (local.set $n (i32.const 1000000))
            (loop $work (br_if $work (local.tee $n (i32.sub (local.get $n) (i32.const 1)))))
            (local.get $reply)))
    "#;

    /// A host whose caller has been cancelled: every HTTP request answers [`HOST_CALL_CANCELLED`].
    extern "C" fn cancelled_host(
        _env: *mut c_void,
        kind: i32,
        _arg: i32,
        _in_ptr: *const u8,
        _in_len: i32,
        _out_ptr: *mut *mut u8,
        _out_len: *mut i32,
    ) -> i32 {
        if kind == 0 {
            HOST_CALL_CANCELLED
        } else {
            0
        }
    }

    /// Instantiates [`GUEST`] with a 1 MiB memory limit and `fuel` per call, and runs `f` on it.
    fn with_guest<R>(fuel: u64, f: impl FnOnce(*mut TanukiModule) -> R) -> R {
        let engine = tanuki_engine_new();
        let module = tanuki_module_new(
            engine,
            GUEST.as_ptr(),
            GUEST.len() as i32,
            cancelled_host,
            std::ptr::null_mut(),
            1 << 20,
            fuel,
        );
        assert!(!module.is_null(), "guest failed to instantiate");
        let result = f(module);
        tanuki_module_free(module);
        tanuki_engine_free(engine);
        result
    }

    /// Calls `export` with no input and returns the buffer's `len` (negative on failure).
    fn call_len(export: &str, fuel: u64) -> i32 {
        with_guest(fuel, |module| {
            let name = CString::new(export).unwrap();
            let buf = tanuki_call(module, name.as_ptr(), std::ptr::null(), 0);
            let len = buf.len;
            tanuki_buf_free(buf);
            len
        })
    }

    #[test]
    fn calls_still_run_with_fuel_metering_on() {
        // The store starts with no fuel, so a call the shim forgot to refuel would fail outright.
        assert_eq!(with_guest(1_000_000, |module| tanuki_abi_version(module)), 4);
    }

    #[test]
    fn an_infinite_loop_runs_out_of_fuel() {
        assert_eq!(call_len("spin", 1_000_000), TanukiBuf::LIMIT);
    }

    #[test]
    fn growing_memory_past_the_limit_is_a_limit_trap() {
        assert_eq!(call_len("hog", 1_000_000), TanukiBuf::LIMIT);
    }

    #[test]
    fn a_cancelled_host_call_stops_the_guest_at_the_import() {
        // `fetch` loops ~4M fuel after its request, far past this budget: a guest that ran on with an empty
        // reply would end as LIMIT. Trapping at the import ends it as an ordinary failure instead.
        assert_eq!(call_len("fetch", 1_000_000), -1);
    }
}
