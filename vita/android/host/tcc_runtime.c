#include <android/log.h>
#include <stdint.h>
#include "libtcc.h"

#define TCC_TAG "P4GTinyCC"

static void tcc_log_error(void *opaque, const char *message) {
    (void)opaque;
    __android_log_print(ANDROID_LOG_ERROR, TCC_TAG, "%s",
                        message ? message : "unknown TinyCC error");
}

int vita_tcc_android_smoke(void) {
    TCCState *state = tcc_new();
    if (!state) {
        __android_log_print(ANDROID_LOG_ERROR, TCC_TAG, "TCC_CREATE_FAILED");
        return -1;
    }
    tcc_set_error_func(state, NULL, tcc_log_error);
    int result = -2;
    if (tcc_set_options(state, "-nostdlib") != 0 ||
        tcc_set_output_type(state, TCC_OUTPUT_MEMORY) != 0 ||
        tcc_compile_string(state,
            "int p4g_android_jit_probe(int x) { return x * 2 + 1; }") != 0) {
        result = -3;
        goto done;
    }
    if (tcc_relocate(state) != 0) {
        result = -4;
        goto done;
    }
    {
        int (*probe)(int) =
            (int (*)(int))tcc_get_symbol(state, "p4g_android_jit_probe");
        if (!probe) {
            result = -5;
            goto done;
        }
        result = probe(20) == 41 ? 0 : -6;
    }
done:
    __android_log_print(result == 0 ? ANDROID_LOG_INFO : ANDROID_LOG_ERROR,
        TCC_TAG, "TCC_ANDROID_JIT_SMOKE result=%d", result);
    tcc_delete(state);
    return result;
}
