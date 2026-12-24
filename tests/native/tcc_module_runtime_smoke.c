#define _GNU_SOURCE
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <stdarg.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#include "vitarecomp/dispatch.h"

#define STRESS_PARTS 12
#define FUNCTIONS_PER_PART 1000
#define STRESS_FUNCTIONS (STRESS_PARTS * FUNCTIONS_PER_PART)
#define FIRST_FUNCTION_ADDR 0x81000080u
#define HLE_FUNCTION_ADDR 0x8F000000u
#define MISSING_FUNCTION_ADDR 0x8F000010u

extern int vita_tcc_compile_module(const char *, const char *, const char *,
    uint32_t *, uint32_t *, uint32_t *, uint32_t *, char *, size_t);
extern void vita_tcc_module_release(void);

uint32_t r0, r1, r2, r3, r4, r5, r6, r7, r8, r9, r10, r11, r12, sp, lr;
int flag_n, flag_z, flag_c, flag_v;

static const vita_dispatch_entry *g_table;
static uint32_t g_count;
static uint32_t g_traps;

int __android_log_print(int priority, const char *tag, const char *format, ...) {
    (void)priority;
    fprintf(stderr, "[%s] ", tag ? tag : "test");
    va_list args;
    va_start(args, format);
    int result = vfprintf(stderr, format, args);
    va_end(args);
    fputc('\n', stderr);
    return result;
}

void vita_dispatch_init(const vita_dispatch_entry *table, uint32_t count) {
    g_table = table;
    g_count = count;
}
void vita_dispatch(uint32_t from, uint32_t address) {
    (void)from;
    address &= ~1u;
    for (uint32_t i = 0; i < g_count; ++i) {
        if (g_table[i].addr == address) {
            g_table[i].fn();
            return;
        }
    }
    fprintf(stderr, "dispatch miss: 0x%08X\n", address);
    abort();
}
uint32_t vita_dispatch_hits(void) { return 0; }
uint32_t vita_dispatch_misses(void) { return 0; }
uint32_t vita_read32(uint32_t address) { (void)address; return 0; }
void vita_write32(uint32_t address, uint32_t value) { (void)address; (void)value; }
void vita_trap_import(uint32_t address, uint32_t nid, const char *name) {
    fprintf(stderr, "import trap: address=0x%08X nid=0x%08X name=%s\n",
            address, nid, name ? name : "(unknown)");
    ++g_traps;
}
void vita_hle_sceKernelGetProcessId(void) { r0 = 77; }

static void make_dir(const char *path) {
    if (mkdir(path, 0700) != 0) { perror(path); exit(2); }
}
static void make_path(char *out, size_t size, const char *root, const char *tail) {
    int n = snprintf(out, size, "%s/%s", root, tail);
    if (n <= 0 || (size_t)n >= size) abort();
}
static FILE *open_output(const char *path) {
    FILE *file = fopen(path, "w");
    if (!file) { perror(path); exit(2); }
    return file;
}
static void write_module_sources(const char *module, const char *parts,
                                 const char *imports) {
    char path[1024];
    for (int part = 0; part < STRESS_PARTS; ++part) {
        char filename[64];
        snprintf(filename, sizeof(filename), "recomp_funcs_%03d.c", part);
        make_path(path, sizeof(path), parts, filename);
        FILE *source = open_output(path);
        fputs("#include \"vitarecomp/cpu.h\"\n", source);
        for (int local = 0; local < FUNCTIONS_PER_PART; ++local) {
            const uint32_t index = (uint32_t)(part * FUNCTIONS_PER_PART + local);
            const uint32_t address = FIRST_FUNCTION_ADDR + index * 4u;
            const uint32_t value = index == 0 ? 42u : index;
            fprintf(source, "void vita_func_%08X(void) { r0 = %uu; }\n",
                    address, value);
        }
        if (fclose(source) != 0) { perror(path); exit(2); }
    }

    make_path(path, sizeof(path), module, "recomp_funcs_dispatch.c");
    FILE *dispatch = open_output(path);
    fputs("#include \"vitarecomp/dispatch.h\"\n", dispatch);
    for (uint32_t i = 0; i < STRESS_FUNCTIONS; ++i) {
        const uint32_t address = FIRST_FUNCTION_ADDR + i * 4u;
        fprintf(dispatch, "extern void vita_func_%08X(void);\n", address);
    }
    fputs("extern void vita_hle_sceKernelGetProcessId(void);\n"
          "extern void vita_hle_nid_DEADBEEF(void);\n"
          "static const vita_dispatch_entry vita_functions[] = {\n", dispatch);
    for (uint32_t i = 0; i < STRESS_FUNCTIONS; ++i) {
        const uint32_t address = FIRST_FUNCTION_ADDR + i * 4u;
        fprintf(dispatch, " { 0x%08Xu, vita_func_%08X },\n", address, address);
    }
    fprintf(dispatch, " { 0x%08Xu, vita_hle_sceKernelGetProcessId },\n",
            HLE_FUNCTION_ADDR);
    fprintf(dispatch, " { 0x%08Xu, vita_hle_nid_DEADBEEF },\n",
            MISSING_FUNCTION_ADDR);
    fputs("};\nvoid vita_register_functions(void) {\n"
          " vita_dispatch_init(vita_functions, ", dispatch);
    fprintf(dispatch, "%u", STRESS_FUNCTIONS + 2u);
    fputs(");\n}\n", dispatch);
    if (fclose(dispatch) != 0) { perror(path); exit(2); }

    make_path(path, sizeof(path), imports, "vita_hle_sceKernelGetProcessId.c");
    FILE *stub = open_output(path);
    fputs("#include \"vitarecomp/recomp_rt.h\"\n"
          "void vita_hle_sceKernelGetProcessId(void) { "
          "vita_trap_import(0x8F000000, 1, \"duplicate\"); }\n", stub);
    if (fclose(stub) != 0) { perror(path); exit(2); }
    make_path(path, sizeof(path), imports, "vita_hle_nid_DEADBEEF.c");
    stub = open_output(path);
    fputs("#include \"vitarecomp/recomp_rt.h\"\n"
          "void vita_hle_nid_DEADBEEF(void) { "
          "vita_trap_import(0x8F000010, 0xDEADBEEF, \"missing import\"); }\n", stub);
    if (fclose(stub) != 0) { perror(path); exit(2); }
}

static void write_module_config(const char *module) {
    char path[1024];
    make_path(path, sizeof(path), module, "vita_module_config.h");
    FILE *file = open_output(path);
    fputs("#define VITA_MODULE_START_ADDR 0x81000080u\n"
          "#define VITA_MODULE_GP_VALUE 0x81000010u\n"
          "#define VITA_INIT_ARRAY_ADDR 0x00000000u\n"
          "#define VITA_INIT_ARRAY_COUNT 0u\n", file);
    if (fclose(file) != 0) { perror(path); exit(2); }
}

int main(int argc, char **argv) {
    if (argc == 5 && strcmp(argv[1], "--module") == 0) {
        const char *module = argv[4];
        uint32_t entry = 0, gp_value = 0, init_address = 0, init_count = 0;
        char error[512] = {0};
        int result = vita_tcc_compile_module(module, argv[2], argv[3],
            &entry, &gp_value, &init_address, &init_count, error, sizeof(error));
        if (result != 0) {
            fprintf(stderr, "armrecomp module compile failed: %d %s\\n", result, error);
            return 1;
        }
        if (entry == 0 || !g_table || g_count == 0) {
            fprintf(stderr, "armrecomp module metadata/dispatch registration is empty\\n");
            return 1;
        }
        r0 = 0;
        vita_dispatch(0, entry);
        if (r0 != 42) {
            fprintf(stderr, "armrecomp-generated module_start returned %u, expected 42\\n", r0);
            return 1;
        }
        vita_tcc_module_release();
        puts("PASS: TinyCC compiled and executed the actual armrecomp-generated synthetic module_start (r0=42).");
        return 0;
    }
    if (argc != 3) {
        fprintf(stderr, "usage: %s <tcc-root> <vita-include>\n", argv[0]);
        return 2;
    }
    char template[] = "/tmp/p4g-tcc-runtime-XXXXXX";
    char *root = mkdtemp(template);
    if (!root) { perror("mkdtemp"); return 2; }
    char path[1024], module[1024], parts[1024], imports[1024];
    make_path(module, sizeof(module), root, "module"); make_dir(module);
    make_path(parts, sizeof(parts), module, "recomp_funcs_parts"); make_dir(parts);
    make_path(imports, sizeof(imports), module, "recomp_funcs_imports"); make_dir(imports);
    write_module_sources(module, parts, imports);
    write_module_config(module);

    uint32_t entry = 0, gp_value = 0, init_address = 0, init_count = 0;
    char error[512] = {0};
    int result = vita_tcc_compile_module(module, argv[1], argv[2],
        &entry, &gp_value, &init_address, &init_count, error, sizeof(error));
    if (result != 0) {
        fprintf(stderr, "module compile failed: %d %s\n", result, error);
        return 1;
    }
    if (entry != FIRST_FUNCTION_ADDR || gp_value != 0x81000010u ||
        init_address != 0 || init_count != 0 ||
        !g_table || g_count != STRESS_FUNCTIONS + 2u) {
        fprintf(stderr, "module metadata/dispatch registration mismatch\n");
        return 1;
    }
    make_path(path, sizeof(path), module, "vita_hle_coverage.tsv");
    FILE *coverage = fopen(path, "r");
    if (!coverage) { perror("vita_hle_coverage.tsv"); return 1; }
    char coverage_text[2048] = {0};
    size_t coverage_bytes = fread(coverage_text, 1, sizeof(coverage_text) - 1, coverage);
    fclose(coverage);
    if (coverage_bytes == 0 ||
        !strstr(coverage_text, "vita_hle_sceKernelGetProcessId\t") ||
        !strstr(coverage_text, "IMPLEMENTED_HOST") ||
        !strstr(coverage_text, "vita_hle_nid_DEADBEEF") ||
        !strstr(coverage_text, "FALLBACK_TRAP")) {
        fprintf(stderr, "HLE coverage report is incomplete\n");
        return 1;
    }
    r0 = 0; vita_dispatch(0, entry);
    if (r0 != 42) { fprintf(stderr, "translated function returned %u\n", r0); return 1; }
    r0 = 0; vita_dispatch(0, HLE_FUNCTION_ADDR);
    if (r0 != 77) { fprintf(stderr, "host HLE override did not win: %u\n", r0); return 1; }
    vita_dispatch(0, MISSING_FUNCTION_ADDR);
    if (g_traps != 1) { fprintf(stderr, "missing import fallback did not trap exactly once\n"); return 1; }

    vita_tcc_module_release();
    char command[1200];
    snprintf(command, sizeof(command), "rm -rf '%s'", root);
    if (system(command) != 0) return 1;
    puts("PASS: TinyCC compiled 12,000 functions across 12 source units, linked the dispatch table and import stubs, preferred host HLE, and executed guest functions.");
    return 0;
}
