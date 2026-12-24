#include <assert.h>
#include <stdio.h>
#include "libtcc.h"

int main(void) {
    TCCState *state = tcc_new();
    assert(state != NULL);
    tcc_set_error_func(state, NULL, NULL);
    /* The smoke function is self-contained; do not ask TCC to find a host libc
       or libtcc1.a when proving in-memory relocation and execution. */
    assert(tcc_set_options(state, "-nostdlib") == 0);
    assert(tcc_set_output_type(state, TCC_OUTPUT_MEMORY) == 0);
    assert(tcc_compile_string(state,
        "int p4g_jit_probe(int value) { return value * 2 + 1; }") == 0);
    assert(tcc_relocate(state) == 0);
    int (*probe)(int) = (int (*)(int))tcc_get_symbol(state, "p4g_jit_probe");
    assert(probe != NULL);
    int result = probe(20);
    assert(result == 41);
    tcc_delete(state);
    puts("PASS: in-process C compiler emits and executes a relocated function.");
    return 0;
}
