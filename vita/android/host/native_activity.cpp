#include <android/log.h>
#include <android/native_activity.h>

extern "C" {
#include "vitarecomp/cpu.h"
#include "vitarecomp/dispatch.h"
#include "vitarecomp/recomp_rt.h"
#include "vitarecomp/loader.h"
#include "vitarecomp/mem.h"
void vita_register_functions(void);
#ifdef VITA_RECOMP_MODULE
#include "vita_module_config.h"
#endif
}

#include <cstdint>
#include <cstdio>

namespace {

constexpr char kTag[] = "VitaAndroidHost";
constexpr uint32_t kMaxGuestMemory = 256u * 1024u * 1024u;
bool g_guest_memory_ready = false;

void run_synthetic_recomp_smoke() {
#ifdef VITA_SYNTHETIC_SMOKE
    r0 = 0;
    vita_register_functions();
    r0 = 0;
    r1 = 0;
#ifdef VITA_RECOMP_MODULE
    vita_dispatch(0, VITA_MODULE_START_ADDR);
#else
    vita_dispatch(0, 0x81000080u);
#endif
    if (r0 == 42) {
        __android_log_print(ANDROID_LOG_INFO, kTag,
            "PASS: generated Vita function executed through guest dispatch (r0=42).");
    } else {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "FAIL: generated Vita function returned r0=%u, expected 42.", r0);
    }
#else
    __android_log_print(ANDROID_LOG_WARN, kTag,
        "Synthetic execution smoke test is not included in this build.");
#endif
}

bool is_arm_elf32(const char* path) {
    FILE* file = std::fopen(path, "rb");
    if (!file) return false;

    uint8_t header[20] = {};
    const size_t read = std::fread(header, 1, sizeof(header), file);
    std::fclose(file);

    if (read != sizeof(header)) return false;
    if (header[0] != 0x7F || header[1] != 'E' ||
        header[2] != 'L' || header[3] != 'F') return false;

    // ELFCLASS32, little-endian, current ident version, EM_ARM.
    const uint16_t machine = static_cast<uint16_t>(header[18]) |
                             (static_cast<uint16_t>(header[19]) << 8);
    return header[4] == 1 && header[5] == 1 && header[6] == 1 &&
           machine == 40;
}

void try_load_local_module(ANativeActivity* activity) {
    if (!activity) return;
    const char* data_path = activity->externalDataPath
        ? activity->externalDataPath : activity->internalDataPath;
    if (!data_path) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "No app data directory is available; cannot locate the local ELF.");
        return;
    }

    char path[1024] = {};
    const int written = std::snprintf(path, sizeof(path),
        "%s/vita/eboot.elf", data_path);
    if (written <= 0 || static_cast<size_t>(written) >= sizeof(path)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "Local module path is too long.");
        return;
    }

    if (!is_arm_elf32(path)) {
        __android_log_print(ANDROID_LOG_INFO, kTag,
            "No local decrypted ARM32 ELF found at %s; no game module loaded.", path);
        return;
    }

    vita_load_info info = {};
    if (vita_probe_elf(path, &info) != 0 ||
        info.segments <= 0 || info.highest <= info.lowest) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "Rejected local ELF: segment probe failed.");
        return;
    }

    const uint32_t span = info.highest - info.lowest;
    if (span == 0 || span > kMaxGuestMemory) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "Rejected local ELF: guest segment span is outside the 256 MiB limit.");
        return;
    }

    if (vita_mem_init(info.lowest, span) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "Could not reserve guest memory for local ELF.");
        return;
    }

    if (vita_load_elf(path, &info) != 0) {
        vita_mem_free();
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "Local ELF segment loading failed; guest memory released.");
        return;
    }

    g_guest_memory_ready = true;
    __android_log_print(ANDROID_LOG_INFO, kTag,
        "Loaded %d PT_LOAD segment(s) into guest memory: 0x%08X-0x%08X (%u bytes).",
        info.segments, info.lowest, info.highest, span);

#ifdef VITA_RECOMP_MODULE
    vita_register_functions();
    r0 = 0;  // module_start argument size
    r1 = 0;  // module_start argument pointer
    __android_log_print(ANDROID_LOG_INFO, kTag,
        "Entering %s module_start at 0x%08X.", VITA_MODULE_NAME,
        VITA_MODULE_START_ADDR);
    vita_dispatch(0, VITA_MODULE_START_ADDR);
    __android_log_print(ANDROID_LOG_INFO, kTag,
        "module_start returned r0=%u; dispatch hits=%u misses=%u traps=%u.",
        r0, vita_dispatch_hits(), vita_dispatch_misses(), vita_trap_count());
#else
    __android_log_print(ANDROID_LOG_WARN, kTag,
        "ELF mapped, but no generated module is linked; execution skipped.");
#endif
}

void on_start(ANativeActivity*) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "NativeActivity started.");
}

void on_resume(ANativeActivity*) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "NativeActivity resumed.");
}

void on_pause(ANativeActivity*) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "NativeActivity paused.");
}

void on_stop(ANativeActivity*) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "NativeActivity stopped.");
}

void on_destroy(ANativeActivity*) {
    if (g_guest_memory_ready) {
        vita_mem_free();
        g_guest_memory_ready = false;
        __android_log_print(ANDROID_LOG_INFO, kTag,
                            "Guest memory released.");
    }
    __android_log_print(ANDROID_LOG_INFO, kTag, "NativeActivity destroyed.");
}

void on_window_created(ANativeActivity*, ANativeWindow*) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "Native window created.");
}

void on_window_destroyed(ANativeActivity*, ANativeWindow*) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "Native window destroyed.");
}

void on_input_created(ANativeActivity*, AInputQueue*) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "Input queue created.");
}

void on_input_destroyed(ANativeActivity*, AInputQueue*) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "Input queue destroyed.");
}

}  // namespace

extern "C" __attribute__((visibility("default")))
void ANativeActivity_onCreate(ANativeActivity* activity, void*, size_t) {
    if (!activity || !activity->callbacks) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "Invalid NativeActivity initialization.");
        return;
    }

    activity->callbacks->onStart = on_start;
    activity->callbacks->onResume = on_resume;
    activity->callbacks->onPause = on_pause;
    activity->callbacks->onStop = on_stop;
    activity->callbacks->onDestroy = on_destroy;
    activity->callbacks->onNativeWindowCreated = on_window_created;
    activity->callbacks->onNativeWindowDestroyed = on_window_destroyed;
    activity->callbacks->onInputQueueCreated = on_input_created;
    activity->callbacks->onInputQueueDestroyed = on_input_destroyed;

    __android_log_print(ANDROID_LOG_INFO, kTag,
                        "Vita Android host shell loaded (arm64-v8a).");
    run_synthetic_recomp_smoke();
    try_load_local_module(activity);
}
