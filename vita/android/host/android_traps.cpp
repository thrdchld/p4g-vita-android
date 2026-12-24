#include <android/log.h>

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstdlib>

extern "C" {
#include "vitarecomp/cpu.h"
}

namespace {
constexpr char kTag[] = "VitaAndroidHost";
std::atomic<uint32_t> g_trap_count{0};

[[noreturn]] void fatal_trap(const char* category, uint32_t address,
                             const char* detail) {
    const uint32_t count = g_trap_count.fetch_add(1) + 1;
    __android_log_print(ANDROID_LOG_FATAL, kTag,
        "RUNTIME_TRAP category=%s count=%u guest_pc=0x%08X detail=%s",
        category, count, address, detail ? detail : "(none)");
    __android_log_print(ANDROID_LOG_ERROR, kTag,
        "GUEST_CPU r0=%08X r1=%08X r2=%08X r3=%08X r4=%08X r5=%08X r6=%08X r7=%08X",
        r0, r1, r2, r3, r4, r5, r6, r7);
    __android_log_print(ANDROID_LOG_ERROR, kTag,
        "GUEST_CPU r8=%08X r9=%08X r10=%08X r11=%08X r12=%08X sp=%08X lr=%08X",
        r8, r9, r10, r11, r12, sp, lr);
    __android_log_print(ANDROID_LOG_ERROR, kTag,
        "GUEST_FLAGS N=%d Z=%d C=%d V=%d", flag_n, flag_z, flag_c, flag_v);
    __android_log_print(ANDROID_LOG_ERROR, kTag,
        "TEST_DIAGNOSIS: execution stopped at the first unsupported runtime operation. "
        "The guest registers above identify the call context; capture the complete "
        "VitaAndroidHost log before changing HLE behavior.");
    std::abort();
}
}  // namespace

extern "C" {

uint32_t vita_trap_count(void) {
    return g_trap_count.load();
}

void vita_trap_unimpl(uint32_t addr, uint32_t raw, const char* what) {
    char detail[192] = {};
    std::snprintf(detail, sizeof(detail), "instruction=%s raw=0x%08X",
                  what ? what : "unknown", raw);
    fatal_trap("UNIMPLEMENTED_INSTRUCTION", addr, detail);
}

void vita_trap_indirect(uint32_t addr, uint32_t target) {
    char detail[128] = {};
    std::snprintf(detail, sizeof(detail), "unresolved_target=0x%08X", target);
    fatal_trap("UNRESOLVED_INDIRECT_CALL", addr, detail);
}

void vita_trap_import(uint32_t addr, uint32_t nid, const char* name) {
    char detail[192] = {};
    std::snprintf(detail, sizeof(detail), "function=%s nid=0x%08X",
                  name ? name : "(unknown NID)", nid);
    fatal_trap("UNIMPLEMENTED_FIRMWARE_IMPORT", addr, detail);
}

}  // extern "C"
