#define _GNU_SOURCE
#include <libtcc.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static int host_resolve_probe(int value) { return value + 1; }

static void *resolve_host(void *opaque, const char *name) {
    (void)opaque;
    if (strcmp(name, "p4g_host_resolve_probe") == 0)
        return (void *)host_resolve_probe;
    return NULL;
}

static void on_error(void *opaque, const char *message) {
    (void)opaque;
    fprintf(stderr, "TinyCC object smoke: %s\n", message ? message : "unknown error");
}

static int compile_object(const char *source, const char *path) {
    TCCState *state = tcc_new();
    if (!state) return -1;
    tcc_set_error_func(state, NULL, on_error);
    int result = -2;
    if (tcc_set_options(state, "-nostdlib") != 0 ||
        tcc_set_output_type(state, TCC_OUTPUT_OBJ) != 0 ||
        tcc_compile_string(state, source) != 0 ||
        tcc_output_file(state, path) != 0) {
        result = -3;
    } else {
        result = 0;
    }
    tcc_delete(state);
    return result;
}

int main(void) {
    char directory[] = "/tmp/tcc-object-link-XXXXXX";
    if (!mkdtemp(directory)) return 1;
    char first[512], second[512];
    snprintf(first, sizeof(first), "%s/part-a.o", directory);
    snprintf(second, sizeof(second), "%s/part-b.o", directory);

    if (compile_object("int p4g_object_part_a(void) { return 40; }", first) != 0 ||
        compile_object("extern int p4g_object_part_a(void); "
                       "extern int p4g_host_resolve_probe(int); "
                       "int p4g_object_part_b(void) { "
                       "return p4g_object_part_a() + p4g_host_resolve_probe(1); }",
                       second) != 0) {
        unlink(first); unlink(second); rmdir(directory);
        return 2;
    }

    TCCState *link = tcc_new();
    if (!link) {
        unlink(first); unlink(second); rmdir(directory);
        return 3;
    }
    tcc_set_error_func(link, NULL, on_error);
    int result = 4;
    if (tcc_set_options(link, "-nostdlib") == 0 &&
        tcc_set_output_type(link, TCC_OUTPUT_MEMORY) == 0) {
        tcc_set_linker_resolve_func(link, NULL, resolve_host);
    }
    if (tcc_add_file(link, first) == 0 &&
        tcc_add_file(link, second) == 0 &&
        tcc_relocate(link) == 0) {
        int (*entry)(void) = (int (*)(void))tcc_get_symbol(link, "p4g_object_part_b");
        if (entry && entry() == 42) result = 0;
    }
    /*
    if (tcc_set_options(link, "-nostdlib") == 0 &&
        tcc_set_output_type(link, TCC_OUTPUT_MEMORY) == 0 &&
        tcc_add_file(link, first) == 0 &&
        tcc_add_file(link, second) == 0 &&
        tcc_relocate(link) == 0) {
        int (*entry)(void) = (int (*)(void))tcc_get_symbol(link, "p4g_object_part_b");
        if (entry && entry() == 42) result = 0;
    }
    */
    tcc_delete(link);
    unlink(first); unlink(second); rmdir(directory);
    if (result == 0) puts("PASS: TinyCC compiles bounded object units and links cross-unit calls in memory.");
    return result;
}
