#define _GNU_SOURCE
#include <android/log.h>
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#include "libtcc.h"

#define TCC_TAG "P4GTinyCC"
#define MAX_TCC_SOURCES 128

static TCCState *g_module_state;
static char g_tcc_error[512];
static void *g_host_handle;
static int g_host_lookup_initialized;
static void *g_libc_handle;
static void *g_libm_handle;

static void tcc_log_error(void *opaque, const char *message) {
    (void)opaque;
    snprintf(g_tcc_error, sizeof(g_tcc_error), "%s",
             message ? message : "unknown TinyCC error");
    __android_log_print(ANDROID_LOG_ERROR, TCC_TAG, "%s", g_tcc_error);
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

static int ends_with_c(const char *name) {
    size_t n = strlen(name);
    return n > 2 && name[n - 2] == '.' && name[n - 1] == 'c';
}

static int compare_strings(const void *a, const void *b) {
    const char *const *x = (const char *const *)a;
    const char *const *y = (const char *const *)b;
    return strcmp(*x, *y);
}

static int collect_sources(const char *directory, char **paths, int capacity) {
    DIR *dir = opendir(directory);
    if (!dir) return -1;
    int count = 0;
    int failure = 0;
    struct dirent *entry;
    while ((entry = readdir(dir)) != NULL) {
        if (!ends_with_c(entry->d_name)) continue;
        if (count >= capacity) {
            failure = -2;
            break;
        }
        char path[PATH_MAX];
        int n = snprintf(path, sizeof(path), "%s/%s", directory, entry->d_name);
        if (n <= 0 || (size_t)n >= sizeof(path)) {
            failure = -3;
            break;
        }
        struct stat info;
        if (lstat(path, &info) != 0 || !S_ISREG(info.st_mode) || info.st_size <= 0) {
            failure = -5;
            break;
        }
        paths[count] = strdup(path);
        if (!paths[count]) {
            failure = -4;
            break;
        }
        count++;
    }
    closedir(dir);
    if (failure != 0) {
        for (int i = 0; i < count; ++i) {
            free(paths[i]);
            paths[i] = NULL;
        }
        return failure;
    }
    qsort(paths, (size_t)count, sizeof(paths[0]), compare_strings);
    return count;
}

static int hle_stub_definition(const char *line, char *symbol, size_t capacity) {
    const char *p = line;
    while (*p == ' ' || *p == '\t') ++p;
    if (strncmp(p, "void vita_hle_", 14) != 0) return 0;
    p += 5; /* skip "void " */
    size_t n = 0;
    while ((*p == '_' || (*p >= 'a' && *p <= 'z') ||
            (*p >= 'A' && *p <= 'Z') || (*p >= '0' && *p <= '9')) &&
           n + 1 < capacity) {
        symbol[n++] = *p++;
    }
    symbol[n] = 0;
    if (n == 0 || *p != '(') return 0;
    while (*p && *p != ')') ++p;
    if (*p != ')') return 0;
    ++p;
    while (*p == ' ' || *p == '\t') ++p;
    return *p == '{';
}

static void *resolve_host_symbol(void *opaque, const char *name);

/* armrecomp emits one fallback C file per firmware import. The dispatch
 * table references every vita_hle_* symbol, so those fallback objects must be
 * linked too. Keep a fallback only when the Android host has no implementation;
 * otherwise the host HLE symbol must win without a duplicate definition. */
static int filter_imports(const char *directory, const char *filtered,
                          const char *report_path, int *fallback_count,
                          int *host_count) {
    DIR *dir = opendir(directory);
    if (!dir) return -1;
    FILE *out = fopen(filtered, "w");
    if (!out) { closedir(dir); return -2; }
    if (fputs("#include \"vitarecomp/recomp_rt.h\"\n", out) == EOF) {
        fclose(out); closedir(dir); return -3;
    }
    FILE *report = fopen(report_path, "w");
    if (!report) { fclose(out); closedir(dir); return -3; }
    if (fputs("symbol\tstub_file\tstatus\n", report) == EOF) {
        fclose(report); fclose(out); closedir(dir); return -3;
    }
    int fallbacks = 0, implemented = 0, result = 0;
    struct dirent *entry;
    while ((entry = readdir(dir)) != NULL) {
        if (!ends_with_c(entry->d_name)) continue;
        char path[PATH_MAX];
        int n = snprintf(path, sizeof(path), "%s/%s", directory, entry->d_name);
        if (n <= 0 || (size_t)n >= sizeof(path)) { result = -4; break; }
        FILE *in = fopen(path, "r");
        if (!in) { result = -5; break; }
        char *line = NULL;
        size_t capacity = 0;
        ssize_t length;
        char symbol[160] = {0};
        int found = 0;
        while ((length = getline(&line, &capacity, in)) >= 0) {
            (void)length;
            if (hle_stub_definition(line, symbol, sizeof(symbol))) {
                found = 1;
                break;
            }
        }
        free(line);
        fclose(in);
        if (!found) {
            __android_log_print(ANDROID_LOG_ERROR, TCC_TAG,
                "Malformed generated import stub: %s", entry->d_name);
            result = -6;
            break;
        }
        if (resolve_host_symbol(NULL, symbol)) {
            if (fprintf(report, "%s\t%s\tIMPLEMENTED_HOST\n",
                        symbol, entry->d_name) < 0) { result = -11; break; }
            implemented++;
            continue;
        }
        if (fprintf(report, "%s\t%s\tFALLBACK_TRAP\n",
                    symbol, entry->d_name) < 0) { result = -11; break; }
        in = fopen(path, "r");
        if (!in) { result = -7; break; }
        char buffer[8192];
        size_t bytes;
        while ((bytes = fread(buffer, 1, sizeof(buffer), in)) > 0) {
            if (fwrite(buffer, 1, bytes, out) != bytes) { result = -8; break; }
        }
        if (ferror(in) && result == 0) result = -9;
        fclose(in);
        if (result != 0) break;
        fallbacks++;
    }
    closedir(dir);
    if (fclose(out) != 0 && result == 0) result = -10;
    if (fclose(report) != 0 && result == 0) result = -12;
    if (fallback_count) *fallback_count = fallbacks;
    if (host_count) *host_count = implemented;
    __android_log_print(result == 0 ? ANDROID_LOG_INFO : ANDROID_LOG_ERROR,
        TCC_TAG, "TCC_IMPORT_STUBS fallback=%d host_implemented=%d result=%d report=%s",
        fallbacks, implemented, result, report_path);
    return result;
}

static int configure_compiler(TCCState *state, const char *tcc_root,
                              const char *vita_include) {
    char tcc_include[PATH_MAX];
    int n = snprintf(tcc_include, sizeof(tcc_include), "%s/include", tcc_root);
    if (n <= 0 || (size_t)n >= sizeof(tcc_include)) return -1;
    tcc_set_error_func(state, NULL, tcc_log_error);
    tcc_set_lib_path(state, tcc_root);
    if (tcc_set_options(state, "-nostdlib -nostdinc -fPIC") != 0) return -3;
    if (tcc_add_sysinclude_path(state, tcc_include) != 0) return -4;
    char android_include[PATH_MAX], android_target_include[PATH_MAX];
    n = snprintf(android_include, sizeof(android_include), "%s/android-include", tcc_root);
    if (n <= 0 || (size_t)n >= sizeof(android_include)) return -5;
    n = snprintf(android_target_include, sizeof(android_target_include),
                 "%s/android-target-include", tcc_root);
    if (n <= 0 || (size_t)n >= sizeof(android_target_include)) return -6;
    if (tcc_add_sysinclude_path(state, android_target_include) != 0) return -7;
    if (tcc_add_sysinclude_path(state, android_include) != 0) return -8;
    if (tcc_add_include_path(state, vita_include) != 0) return -9;
    return 0;
}

static int compile_object(const char *source, const char *object,
                          const char *tcc_root, const char *vita_include) {
    TCCState *state = tcc_new();
    if (!state) return -1;
    int result = configure_compiler(state, tcc_root, vita_include);
    if (result == 0 && tcc_set_output_type(state, TCC_OUTPUT_OBJ) != 0) result = -2;
    if (result == 0 && tcc_add_file(state, source) != 0) result = -3;
    if (result == 0 && tcc_output_file(state, object) != 0) result = -4;
    tcc_delete(state);
    return result;
}

static void *resolve_host_symbol(void *opaque, const char *name) {
    (void)opaque;
    if (!g_host_lookup_initialized) {
        g_host_lookup_initialized = 1;
        Dl_info info;
        if (dladdr((void *)&g_module_state, &info) != 0 &&
            info.dli_fname && info.dli_fname[0]) {
            g_host_handle = dlopen(info.dli_fname, RTLD_NOW | RTLD_LOCAL);
            if (!g_host_handle) {
                __android_log_print(ANDROID_LOG_WARN, TCC_TAG,
                    "Could not reopen host library for symbol lookup: %s", dlerror());
            }
        }
    }
    void *symbol = dlsym(RTLD_DEFAULT, name);
    if (!symbol && g_host_handle) symbol = dlsym(g_host_handle, name);
    if (!symbol && g_libc_handle) symbol = dlsym(g_libc_handle, name);
    if (!symbol && g_libm_handle) symbol = dlsym(g_libm_handle, name);
    return symbol;
}

static int verify_runtime_exports(char *error, size_t capacity) {
    static const char *required[] = {
        "r0", "sp", "flag_n", "vita_dispatch_init",
        "vita_read32", "vita_write32", "vita_trap_import"
    };
    for (size_t i = 0; i < sizeof(required) / sizeof(required[0]); ++i) {
        if (!resolve_host_symbol(NULL, required[i])) {
            snprintf(error, capacity, "Required Vita runtime symbol is not exported: %s",
                     required[i]);
            return -1;
        }
    }
    return 0;
}

static int read_module_config(const char *module_dir, uint32_t *entry,
                              uint32_t *gp_value, uint32_t *init_addr,
                              uint32_t *init_count) {
    char path[PATH_MAX];
    int n = snprintf(path, sizeof(path), "%s/vita_module_config.h", module_dir);
    if (n <= 0 || (size_t)n >= sizeof(path)) return -1;
    FILE *file = fopen(path, "r");
    if (!file) return -2;
    int have_entry = 0, have_gp = 0;
    char line[512];
    while (fgets(line, sizeof(line), file)) {
        unsigned value;
        if (sscanf(line, "#define VITA_MODULE_START_ADDR 0x%xu", &value) == 1) {
            *entry = value; have_entry = 1;
        } else if (sscanf(line, "#define VITA_MODULE_GP_VALUE 0x%xu", &value) == 1) {
            *gp_value = value; have_gp = 1;
        } else if (sscanf(line, "#define VITA_INIT_ARRAY_ADDR 0x%xu", &value) == 1) {
            *init_addr = value;
        } else if (sscanf(line, "#define VITA_INIT_ARRAY_COUNT %uu", &value) == 1) {
            *init_count = value;
        }
    }
    fclose(file);
    if (!have_entry || !have_gp || *entry == 0 || *init_count > 10000) return -3;
    return 0;
}

static void cleanup_objects(char **objects, int count, const char *filtered,
                            const char *directory) {
    for (int i = 0; i < count; ++i) {
        if (objects[i]) { unlink(objects[i]); free(objects[i]); }
    }
    if (filtered) unlink(filtered);
    if (directory) rmdir(directory);
}

int vita_tcc_compile_module(const char *module_dir, const char *tcc_root,
                            const char *vita_include, uint32_t *entry,
                            uint32_t *gp_value, uint32_t *init_addr,
                            uint32_t *init_count,
                            char *error, size_t error_capacity) {
    if (!module_dir || !tcc_root || !vita_include || !entry ||
        !gp_value || !init_addr || !init_count || !error || error_capacity == 0)
        return -10;
    error[0] = 0;
    if (g_module_state) {
        snprintf(error, error_capacity, "A TCC module is already loaded.");
        return -11;
    }
    g_tcc_error[0] = 0;
    *entry = *gp_value = *init_addr = *init_count = 0;
    if (verify_runtime_exports(error, error_capacity) != 0) return -24;
    int config_result = read_module_config(module_dir, entry, gp_value, init_addr, init_count);
    if (config_result != 0) {
        snprintf(error, error_capacity, "Invalid Vita module config (%d).", config_result);
        return -12;
    }

    char parts_dir[PATH_MAX], dispatch_path[PATH_MAX];
    char imports_dir[PATH_MAX], temp_template[PATH_MAX];
    int n1 = snprintf(parts_dir, sizeof(parts_dir), "%s/recomp_funcs_parts", module_dir);
    int n2 = snprintf(dispatch_path, sizeof(dispatch_path), "%s/recomp_funcs_dispatch.c", module_dir);
    int n3 = snprintf(imports_dir, sizeof(imports_dir), "%s/recomp_funcs_imports", module_dir);
    int n4 = snprintf(temp_template, sizeof(temp_template), "%s/.tcc-objects-XXXXXX", module_dir);
    if (n1 <= 0 || (size_t)n1 >= sizeof(parts_dir) ||
        n2 <= 0 || (size_t)n2 >= sizeof(dispatch_path) ||
        n3 <= 0 || (size_t)n3 >= sizeof(imports_dir) ||
        n4 <= 0 || (size_t)n4 >= sizeof(temp_template)) {
        snprintf(error, error_capacity, "Module source path is too long.");
        return -13;
    }
    char *directory = mkdtemp(temp_template);
    if (!directory) {
        snprintf(error, error_capacity, "Cannot create object directory: %s", strerror(errno));
        return -14;
    }

    char *sources[MAX_TCC_SOURCES] = {0};
    char *objects[MAX_TCC_SOURCES + 2] = {0};
    int source_count = collect_sources(parts_dir, sources, MAX_TCC_SOURCES);
    if (source_count <= 0 || access(dispatch_path, R_OK) != 0) {
        const char *reason = source_count == -1 ? "source directory cannot be opened"
            : source_count == -2 ? "source unit count exceeds the configured safety limit"
            : source_count == -3 ? "source path exceeds PATH_MAX"
            : source_count == -4 ? "source path allocation failed"
            : source_count == -5 ? "source unit is not a non-empty regular file"
            : "split C source or dispatch file is missing";
        snprintf(error, error_capacity, "Generated module preflight failed: %s.", reason);
        rmdir(directory);
        return -15;
    }
    uint64_t source_bytes = 0;
    for (int i = 0; i < source_count; ++i) {
        struct stat info;
        if (stat(sources[i], &info) != 0 || info.st_size <= 0) {
            snprintf(error, error_capacity, "Generated source changed during preflight: %s",
                     sources[i]);
            for (int j = 0; j < source_count; ++j) free(sources[j]);
            rmdir(directory);
            return -15;
        }
        source_bytes += (uint64_t)info.st_size;
    }
    __android_log_print(ANDROID_LOG_INFO, TCC_TAG,
        "TCC_SOURCE_PREFLIGHT units=%d bytes=%llu max_units=%d dispatch=%s",
        source_count, (unsigned long long)source_bytes, MAX_TCC_SOURCES,
        dispatch_path);

    char filtered_imports[PATH_MAX], import_report[PATH_MAX];
    n1 = snprintf(filtered_imports, sizeof(filtered_imports),
                  "%s/imports.filtered.c", directory);
    int n_report = snprintf(import_report, sizeof(import_report),
                            "%s/vita_hle_coverage.tsv", module_dir);
    if (n1 <= 0 || (size_t)n1 >= sizeof(filtered_imports) ||
        n_report <= 0 || (size_t)n_report >= sizeof(import_report)) {
        snprintf(error, error_capacity, "Import filter path is too long.");
        for (int i=0;i<source_count;i++) free(sources[i]);
        rmdir(directory);
        return -16;
    }
    int fallback_imports = 0, host_imports = 0;
    if (filter_imports(imports_dir, filtered_imports, import_report,
                       &fallback_imports, &host_imports) != 0) {
        snprintf(error, error_capacity, "Could not prepare generated Vita import stubs.");
        for (int i=0;i<source_count;i++) free(sources[i]);
        unlink(filtered_imports); rmdir(directory);
        return -16;
    }

    int object_count = 0;
    int result = 0;
    for (int i = 0; i < source_count + 2; ++i) {
        const char *source = i < source_count ? sources[i]
            : (i == source_count ? dispatch_path : filtered_imports);
        char object_path[PATH_MAX];
        n1 = snprintf(object_path, sizeof(object_path), "%s/unit_%03d.o", directory, i);
        if (n1 <= 0 || (size_t)n1 >= sizeof(object_path)) { result = -17; break; }
        objects[object_count] = strdup(object_path);
        if (!objects[object_count]) { result = -18; break; }
        object_count++;
        __android_log_print(ANDROID_LOG_INFO, TCC_TAG,
            "TCC_OBJECT_COMPILE_START index=%d/%d file=%s",
            i + 1, source_count + 2,
            i < source_count ? "recomp_funcs_part"
                : (i == source_count ? "dispatch" : "import_stubs"));
        result = compile_object(source, object_path, tcc_root, vita_include);
        if (result != 0) {
            __android_log_print(ANDROID_LOG_ERROR, TCC_TAG,
                "TCC_OBJECT_COMPILE_FAILED index=%d source=%s result=%d compiler=%s",
                i + 1, i < source_count ? sources[i] :
                    (i == source_count ? dispatch_path : "filtered_imports"),
                result, g_tcc_error[0] ? g_tcc_error : "no compiler detail");
            break;
        }
    }
    for (int i=0;i<source_count;i++) free(sources[i]);

    TCCState *link = NULL;
    if (result == 0) {
        link = tcc_new();
        if (!link) result = -19;
    }
    if (result == 0) result = configure_compiler(link, tcc_root, vita_include);
    if (result == 0 && tcc_set_output_type(link, TCC_OUTPUT_MEMORY) != 0) result = -20;
    if (result == 0) {
        if (!g_libc_handle) g_libc_handle = dlopen("libc.so", RTLD_NOW | RTLD_LOCAL);
        if (!g_libm_handle) g_libm_handle = dlopen("libm.so", RTLD_NOW | RTLD_LOCAL);
        tcc_set_linker_resolve_func(link, NULL, resolve_host_symbol);
        for (int i=0;i<object_count;i++) {
            if (tcc_add_file(link, objects[i]) != 0) {
                __android_log_print(ANDROID_LOG_ERROR, TCC_TAG,
                    "TCC_OBJECT_LINK_FAILED index=%d path=%s compiler=%s",
                    i + 1, objects[i],
                    g_tcc_error[0] ? g_tcc_error : "no linker detail");
                result = -21;
                break;
            }
        }
    }
    if (result == 0 && tcc_relocate(link) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, TCC_TAG,
            "TCC_RELOCATION_FAILED compiler=%s",
            g_tcc_error[0] ? g_tcc_error : "no relocation detail");
        result = -22;
    }
    if (result == 0) {
        void (*register_functions)(void) =
            (void (*)(void))tcc_get_symbol(link, "vita_register_functions");
        if (!register_functions) result = -23;
        else {
            register_functions();
            g_module_state = link;
            link = NULL;
            __android_log_print(ANDROID_LOG_INFO, TCC_TAG,
                "TCC_MODULE_READY entry=0x%08X gp=0x%08X init_array=0x%08X count=%u units=%d objects=%d imports_fallback=%d imports_host=%d",
                *entry, *gp_value, *init_addr, *init_count, source_count, object_count,
                fallback_imports, host_imports);
        }
    }
    if (link) tcc_delete(link);
    if (result != 0) {
        snprintf(error, error_capacity, "TCC module build failed at stage %d: %s",
                 result, g_tcc_error[0] ? g_tcc_error : "see logcat");
    }
    cleanup_objects(objects, object_count, filtered_imports, directory);
    return result;
}

void vita_tcc_module_release(void) {
    if (g_module_state) {
        tcc_delete(g_module_state);
        g_module_state = NULL;
        __android_log_print(ANDROID_LOG_INFO, TCC_TAG, "TCC_MODULE_RELEASED");
    }
}
