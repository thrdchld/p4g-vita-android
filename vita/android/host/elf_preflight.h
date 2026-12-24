#ifndef VITA_ANDROID_ELF_PREFLIGHT_H
#define VITA_ANDROID_ELF_PREFLIGHT_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct {
    uint32_t lowest;
    uint32_t highest;
    uint32_t segments;
} vita_elf_info;

/* Strict, read-only validation before the upstream loader maps ELF segments. */
int vita_elf_preflight(const char *path, vita_elf_info *out,
                       char *error, size_t error_capacity);

#ifdef __cplusplus
}
#endif
#endif
