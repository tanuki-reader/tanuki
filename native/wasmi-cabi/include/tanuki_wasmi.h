#ifndef TANUKI_WASMI_H
#define TANUKI_WASMI_H

#include <stdint.h>

/* Opaque handles owned by Rust; created/freed only through the functions below. */
typedef struct TanukiEngine TanukiEngine;
typedef struct TanukiModule TanukiModule;

/* Host-import callback. kind: 0 = http_request, 1 = log, 2 = browser. arg: log level (log) / unused (http, browser).
   in_ptr/in_len: input bytes (request JSON / log message). For http and browser, the callee sets out_ptr to a
   malloc'd reply buffer (freed by the shim) and out_len to its length; for log they are left alone.
   Returns 0 on success, TANUKI_HOST_CALL_CANCELLED when the embedder's caller was cancelled (the shim
   then traps the guest), any other non-zero value on failure. */
#define TANUKI_HOST_CALL_CANCELLED 2
typedef int32_t (*TanukiHostCall)(void *env, int32_t kind, int32_t arg,
                                  const uint8_t *in_ptr, int32_t in_len,
                                  uint8_t **out_ptr, int32_t *out_len);

/* Engine lifecycle. tanuki_engine_new never returns NULL; free with tanuki_engine_free. */
TanukiEngine *tanuki_engine_new(void);
void tanuki_engine_free(TanukiEngine *engine);

/* Compile + instantiate a module, binding the tanuki.* imports to host_call/env. Returns NULL on
   failure; free with tanuki_module_free. env must outlive the module. memory_limit caps each linear
   memory in bytes (growing past it traps); every call gets fuel_per_call fuel (running out traps). */
TanukiModule *tanuki_module_new(TanukiEngine *engine, const uint8_t *wasm, int32_t wasm_len,
                                TanukiHostCall host_call, void *env, uint64_t memory_limit,
                                uint64_t fuel_per_call);
void tanuki_module_free(TanukiModule *module);

/* The ABI version handshake export. Returns the guest's version (>= 1), or -1 on error. */
int32_t tanuki_abi_version(TanukiModule *module);

/* A shim-owned byte buffer. On success len >= 0 and ptr is valid; on error len < 0 and ptr is NULL:
   TANUKI_BUF_LIMIT if the guest ran out of fuel or memory, -1 otherwise. Read ptr[0..len], then return
   it to tanuki_buf_free. */
#define TANUKI_BUF_LIMIT (-2)
typedef struct TanukiBuf {
  uint8_t *ptr;
  int32_t len;
} TanukiBuf;

/* Calls a bytes-in/bytes-out export, performing the memory ABI through the guest's allocator. */
TanukiBuf tanuki_call(TanukiModule *module, const char *export, const uint8_t *input, int32_t input_len);
void tanuki_buf_free(TanukiBuf buf);

#endif /* TANUKI_WASMI_H */
