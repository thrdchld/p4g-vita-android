#include "elf_preflight.h"

#include <stdarg.h>
#include <stdio.h>
#include <string.h>

static uint16_t read16(const uint8_t *p) {
    return (uint16_t)(p[0] | ((uint16_t)p[1] << 8));
}
static uint32_t read32(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) |
           ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}
static int fail(char *error, size_t capacity, const char *format, ...) {
    if (error && capacity) {
        va_list args;
        va_start(args, format);
        vsnprintf(error, capacity, format, args);
        va_end(args);
    }
    return -1;
}

int vita_elf_preflight(const char *path, vita_elf_info *out,
                       char *error, size_t error_capacity) {
    if (error && error_capacity) error[0] = '\0';
    if (!path || !out) return fail(error, error_capacity, "invalid argument");
    memset(out, 0, sizeof(*out));

    FILE *file = fopen(path, "rb");
    if (!file) return fail(error, error_capacity, "cannot open ELF");
    if (fseek(file, 0, SEEK_END) != 0) {
        fclose(file);
        return fail(error, error_capacity, "cannot seek ELF");
    }
    long length = ftell(file);
    if (length < 52 || fseek(file, 0, SEEK_SET) != 0) {
        fclose(file);
        return fail(error, error_capacity, "ELF is shorter than its ELF32 header");
    }
    uint8_t header[52];
    if (fread(header, 1, sizeof(header), file) != sizeof(header)) {
        fclose(file);
        return fail(error, error_capacity, "cannot read ELF header");
    }
    if (memcmp(header, "\x7f" "ELF", 4) != 0 ||
        header[4] != 1 || header[5] != 1 || header[6] != 1) {
        fclose(file);
        return fail(error, error_capacity, "expected ELF32 little-endian");
    }
    if (read16(header + 18) != 40) {
        fclose(file);
        return fail(error, error_capacity, "ELF machine is not ARM (EM_ARM)");
    }
    if (read16(header + 40) < 52) {
        fclose(file);
        return fail(error, error_capacity, "invalid ELF header size");
    }

    const uint32_t phoff = read32(header + 28);
    const uint16_t phentsize = read16(header + 42);
    const uint16_t phnum = read16(header + 44);
    if (phentsize < 32 || phnum == 0 ||
        (uint64_t)phoff + (uint64_t)phentsize * phnum > (uint64_t)length) {
        fclose(file);
        return fail(error, error_capacity, "program-header table is out of bounds");
    }

    out->lowest = 0xFFFFFFFFu;
    for (uint32_t i = 0; i < phnum; ++i) {
        uint8_t ph[32];
        const uint64_t position = (uint64_t)phoff + (uint64_t)i * phentsize;
        if (fseek(file, (long)position, SEEK_SET) != 0 ||
            fread(ph, 1, sizeof(ph), file) != sizeof(ph)) {
            fclose(file);
            return fail(error, error_capacity, "cannot read program header %u", i);
        }
        if (read32(ph) != 1) continue; /* PT_LOAD */

        const uint32_t offset = read32(ph + 4);
        const uint32_t vaddr = read32(ph + 8);
        const uint32_t filesz = read32(ph + 16);
        const uint32_t memsz = read32(ph + 20);
        const uint32_t align = read32(ph + 28);
        if (filesz > memsz) {
            fclose(file);
            return fail(error, error_capacity, "PT_LOAD %u has filesz > memsz", i);
        }
        if ((uint64_t)offset + filesz > (uint64_t)length) {
            fclose(file);
            return fail(error, error_capacity, "PT_LOAD %u exceeds file bounds", i);
        }
        if ((uint64_t)vaddr + memsz >= 0x100000000ull) {
            fclose(file);
            return fail(error, error_capacity, "PT_LOAD %u overflows 32-bit guest address space", i);
        }
        if (align > 1 && ((align & (align - 1u)) != 0 ||
                          (offset % align) != (vaddr % align))) {
            fclose(file);
            return fail(error, error_capacity, "PT_LOAD %u has invalid p_align", i);
        }
        if (memsz == 0) continue;
        if (vaddr < out->lowest) out->lowest = vaddr;
        const uint32_t end = (uint32_t)((uint64_t)vaddr + memsz);
        if (end > out->highest) out->highest = end;
        out->segments++;
    }
    fclose(file);

    if (out->segments == 0 || out->highest <= out->lowest) {
        memset(out, 0, sizeof(*out));
        return fail(error, error_capacity, "ELF has no non-empty PT_LOAD segment");
    }
    return 0;
}
