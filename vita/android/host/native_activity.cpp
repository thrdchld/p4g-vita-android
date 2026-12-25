#include <android/log.h>
#include <jni.h>
#include <android/native_activity.h>
#include <android/api-level.h>
#include <vulkan/vulkan.h>
#include "elf_preflight.h"

extern "C" {
#include "vitarecomp/cpu.h"
#include "vitarecomp/dispatch.h"
#include "vitarecomp/recomp_rt.h"
#include "vitarecomp/loader.h"
#include "vitarecomp/mem.h"
#include "vitarecomp/hle.h"
void vita_register_functions(void);
#ifdef VITA_HAS_TCC
int vita_tcc_android_smoke(void);
int vita_tcc_compile_module(const char* moduleDir, const char* tccRoot,
                            const char* vitaInclude, uint32_t* entry,
                            uint32_t* moduleGp, uint32_t* initArrayAddress,
                            uint32_t* initArrayCount, char* error,
                            size_t errorCapacity);
void vita_tcc_module_release(void);
#endif
void vita_hle_thread_enter_main(uint32_t stackBase, uint32_t stackSize, uint32_t entry);
void vita_hle_thread_leave_main(void);
void vita_hle_sysmem_reset(void);
int vita_hle_thread_smoke(uint32_t entry);
int vita_hle_thread_has_active_workers(void);
void vita_hle_thread_reset(void);
void vita_hle_io_init(const char *game_root, const char *data_root);
#ifdef VITA_RECOMP_MODULE
#include "vita_module_config.h"
#endif
#ifndef VITA_MODULE_GP_VALUE
#define VITA_MODULE_GP_VALUE 0u
#endif
#ifndef VITA_INIT_ARRAY_ADDR
#define VITA_INIT_ARRAY_ADDR 0u
#endif
#ifndef VITA_INIT_ARRAY_COUNT
#define VITA_INIT_ARRAY_COUNT 0u
#endif
}

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <new>
#include <pthread.h>
#include <string>
#include <sys/sysinfo.h>
#include <unistd.h>

namespace {

constexpr char kTag[] = "VitaAndroidHost";
constexpr uint32_t kMaxGuestMemory = 512u * 1024u * 1024u;
constexpr uint32_t kGuestHeapBytes = 256u * 1024u * 1024u;
constexpr uint32_t kGuestStackBytes = 8u * 1024u * 1024u;
constexpr uint64_t kGuestPageMask = 0xFFFu;
bool g_guest_memory_ready = false;
#ifdef VITA_HAS_TCC
bool g_tcc_smoke_passed = false;
#endif
std::atomic<bool> g_module_load_running{false};
pthread_t g_module_load_thread{};
bool g_module_load_thread_started = false;

void log_device_profile() {
    const long cpu_count = sysconf(_SC_NPROCESSORS_ONLN);
    const long page_size = sysconf(_SC_PAGESIZE);
    __android_log_print(ANDROID_LOG_INFO, kTag,
        "DEVICE_PROFILE: Android API=%d ABI=arm64-v8a CPU cores=%ld page_size=%ld.",
        android_get_device_api_level(), cpu_count, page_size);

    struct sysinfo memory = {};
    if (sysinfo(&memory) == 0) {
        const unsigned long long total =
            static_cast<unsigned long long>(memory.totalram) * memory.mem_unit;
        const unsigned long long free =
            static_cast<unsigned long long>(memory.freeram) * memory.mem_unit;
        __android_log_print(ANDROID_LOG_INFO, kTag,
            "DEVICE_MEMORY: total=%llu MiB system_free=%llu MiB.",
            total / (1024ull * 1024ull), free / (1024ull * 1024ull));
    } else {
        __android_log_print(ANDROID_LOG_WARN, kTag,
            "DEVICE_MEMORY: sysinfo query failed.");
    }
}

void log_vulkan_profile() {
    VkApplicationInfo app = {};
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.pApplicationName = "VitaAndroidHost";
    app.applicationVersion = 1;
    app.pEngineName = "VitaRecomp";
    app.engineVersion = 1;
    app.apiVersion = VK_API_VERSION_1_0;

    VkInstanceCreateInfo create = {};
    create.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    create.pApplicationInfo = &app;

    VkInstance instance = VK_NULL_HANDLE;
    const VkResult created = vkCreateInstance(&create, nullptr, &instance);
    if (created != VK_SUCCESS || instance == VK_NULL_HANDLE) {
        __android_log_print(ANDROID_LOG_WARN, kTag,
            "VULKAN_PROFILE: unavailable; vkCreateInstance result=%d.", created);
        return;
    }

    uint32_t device_count = 0;
    VkResult result = vkEnumeratePhysicalDevices(instance, &device_count, nullptr);
    if (result != VK_SUCCESS || device_count == 0) {
        __android_log_print(ANDROID_LOG_WARN, kTag,
            "VULKAN_PROFILE: no physical device; result=%d count=%u.",
            result, device_count);
        vkDestroyInstance(instance, nullptr);
        return;
    }

    VkPhysicalDevice devices[8] = {};
    if (device_count > 8) device_count = 8;
    result = vkEnumeratePhysicalDevices(instance, &device_count, devices);
    if (result != VK_SUCCESS) {
        __android_log_print(ANDROID_LOG_WARN, kTag,
            "VULKAN_PROFILE: physical-device enumeration failed; result=%d.", result);
        vkDestroyInstance(instance, nullptr);
        return;
    }

    for (uint32_t i = 0; i < device_count; ++i) {
        VkPhysicalDeviceProperties properties = {};
        vkGetPhysicalDeviceProperties(devices[i], &properties);

        uint32_t queue_count = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(devices[i], &queue_count, nullptr);
        VkQueueFamilyProperties queues[16] = {};
        if (queue_count > 16) queue_count = 16;
        if (queue_count > 0) {
            vkGetPhysicalDeviceQueueFamilyProperties(devices[i], &queue_count, queues);
        }

        bool graphics = false;
        bool compute = false;
        for (uint32_t q = 0; q < queue_count; ++q) {
            graphics = graphics || (queues[q].queueFlags & VK_QUEUE_GRAPHICS_BIT) != 0;
            compute = compute || (queues[q].queueFlags & VK_QUEUE_COMPUTE_BIT) != 0;
        }

        uint32_t extension_count = 0;
        const VkResult ext_result =
            vkEnumerateDeviceExtensionProperties(devices[i], nullptr,
                                                  &extension_count, nullptr);
        bool swapchain = false;
        if (ext_result == VK_SUCCESS && extension_count > 0) {
            VkExtensionProperties extensions[128] = {};
            if (extension_count > 128) extension_count = 128;
            if (vkEnumerateDeviceExtensionProperties(devices[i], nullptr,
                    &extension_count, extensions) == VK_SUCCESS) {
                for (uint32_t e = 0; e < extension_count; ++e) {
                    if (std::strcmp(extensions[e].extensionName,
                                    VK_KHR_SWAPCHAIN_EXTENSION_NAME) == 0) {
                        swapchain = true;
                        break;
                    }
                }
            }
        }

        __android_log_print(ANDROID_LOG_INFO, kTag,
            "VULKAN_PROFILE: device=%s vendor=0x%04X device_id=0x%04X "
            "api=%u.%u.%u driver=%u graphics_queue=%d compute_queue=%d "
            "swapchain=%d extensions=%u.",
            properties.deviceName, properties.vendorID, properties.deviceID,
            VK_VERSION_MAJOR(properties.apiVersion),
            VK_VERSION_MINOR(properties.apiVersion),
            VK_VERSION_PATCH(properties.apiVersion), properties.driverVersion,
            graphics ? 1 : 0, compute ? 1 : 0, swapchain ? 1 : 0,
            extension_count);
    }

    vkDestroyInstance(instance, nullptr);
}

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

    // The synthetic entry runs on a real host worker thread. Its stack is
    // allocated by the runtime SceLibc HLE function, which is shadowed by a
    // duplicate trap in the import archive to verify HLE-first link ordering.
#ifdef VITA_RECOMP_MODULE
    const uint32_t smokeEntry = VITA_MODULE_START_ADDR;
#else
    const uint32_t smokeEntry = 0x81000080u;
#endif
    if (vita_hle_thread_smoke(smokeEntry) == 0) {
        __android_log_print(ANDROID_LOG_INFO, kTag,
            "PASS: Vita thread create/start/wait/delete executed a synthetic guest entry (status=42).");
    } else {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "FAIL: Vita thread HLE smoke did not return the expected guest status.");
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

bool validate_module_metadata(const vita_load_info& info, uint32_t entry,
                              uint32_t gp, uint32_t initAddress,
                              uint32_t initCount, const char* source) {
    auto guest_address_valid = [&info](uint32_t address) {
        address &= ~1u;
        return address >= info.lowest && address < info.highest &&
               vita_mem_avail(address) > 0;
    };
    if (!guest_address_valid(entry)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "MODULE_METADATA_INVALID source=%s entry=0x%08X outside loaded ELF range 0x%08X-0x%08X.",
            source, entry, info.lowest, info.highest);
        return false;
    }
    // A zero GP is valid for modules that do not use a global-data anchor.
    if (gp != 0 && !guest_address_valid(gp)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "MODULE_METADATA_INVALID source=%s gp=0x%08X outside loaded ELF range 0x%08X-0x%08X.",
            source, gp, info.lowest, info.highest);
        return false;
    }
    if (initCount > 10000u) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "MODULE_METADATA_INVALID source=%s init_array_count=%u exceeds safety limit.",
            source, initCount);
        return false;
    }
    if (initCount > 0) {
        const uint64_t bytes = static_cast<uint64_t>(initCount) * sizeof(uint32_t);
        if (initAddress < info.lowest || initAddress >= info.highest ||
            bytes > static_cast<uint64_t>(info.highest) - initAddress ||
            vita_mem_avail(initAddress) < bytes) {
            __android_log_print(ANDROID_LOG_ERROR, kTag,
                "MODULE_METADATA_INVALID source=%s init_array=0x%08X count=%u outside loaded ELF range.",
                source, initAddress, initCount);
            return false;
        }
        for (uint32_t i = 0; i < initCount; ++i) {
            const uint32_t constructor = vita_read32(initAddress + i * 4u);
            if (constructor == 0 || constructor == 0xFFFFFFFFu) continue;
            if (!guest_address_valid(constructor)) {
                __android_log_print(ANDROID_LOG_ERROR, kTag,
                    "MODULE_METADATA_INVALID source=%s constructor[%u]=0x%08X outside loaded ELF range.",
                    source, i, constructor);
                return false;
            }
        }
    }
    __android_log_print(ANDROID_LOG_INFO, kTag,
        "MODULE_METADATA_VALID source=%s entry=0x%08X gp=0x%08X init_array=0x%08X count=%u.",
        source, entry, gp, initAddress, initCount);
    return true;
}

const char* data_root_for_path(const char* path,
                               const char* externalRoot,
                               const char* internalRoot) {
    if (!path || !path[0]) return nullptr;
    const char* roots[] = {externalRoot, internalRoot};
    for (const char* root : roots) {
        if (!root || !root[0]) continue;
        const size_t length = std::strlen(root);
        if (std::strncmp(path, root, length) == 0 &&
            (path[length] == '/' || path[length] == '\\0')) {
            return root;
        }
    }
    return nullptr;
}

void try_load_local_module(const char* externalRoot, const char* internalRoot) {
    if (g_guest_memory_ready) {
        __android_log_print(ANDROID_LOG_WARN, kTag,
            "A previous Vita guest runtime still owns memory; refusing a duplicate load.");
        return;
    }
    // Paths are copied from ANativeActivity before the loader is moved off the
    // UI thread. The worker must not retain an Activity pointer past onCreate.
    const char* roots[] = { externalRoot, internalRoot };
    char path[1024] = {};
    bool found = false;
    const char* relative_paths[] = {
        "vita/analysis/latest/eboot.elf",
        "vita/analysis/latest/eboot.bin",
        "vita/eboot.elf",
        "vita/eboot.bin"
    };

    for (const char* root : roots) {
        if (!root || !root[0]) continue;
        for (const char* relative : relative_paths) {
            const int written = std::snprintf(path, sizeof(path),
                "%s/%s", root, relative);
            if (written <= 0 || static_cast<size_t>(written) >= sizeof(path)) {
                __android_log_print(ANDROID_LOG_ERROR, kTag,
                    "Local module path is too long.");
                continue;
            }
            if (is_arm_elf32(path)) {
                found = true;
                break;
            }
        }
        if (found) break;
    }

    if (!found) {
        __android_log_print(ANDROID_LOG_INFO, kTag,
            "No analyzed ARM32 ELF found. Expected vita/analysis/latest/eboot.elf; run the Vita analysis once before Play.");
        return;
    }

    const char* moduleDataRoot =
        data_root_for_path(path, externalRoot, internalRoot);
    if (!moduleDataRoot) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "MODULE_DATA_ROOT_INVALID: ELF path is outside both NativeActivity data roots: %s.",
            path);
        return;
    }
    const char* compilerDataRoot =
        (externalRoot && externalRoot[0]) ? externalRoot : moduleDataRoot;
    std::string vitaRoot = std::string(moduleDataRoot) + "/vita";
    std::string gameRoot = vitaRoot + "/game";
    vita_hle_io_init(gameRoot.c_str(), vitaRoot.c_str());
    __android_log_print(ANDROID_LOG_INFO, kTag,
        "MODULE_DATA_ROOT selected=%s compiler_assets=%s.",
        moduleDataRoot, compilerDataRoot);

    __android_log_print(ANDROID_LOG_INFO, kTag,
        "Found local ARM32 ELF at %s.", path);

    vita_elf_info checked = {};
    char validationError[192] = {};
    if (vita_elf_preflight(path, &checked, validationError,
                           sizeof(validationError)) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "Rejected local ELF during strict preflight: %s.", validationError);
        return;
    }

    vita_load_info info = {};
    if (vita_probe_elf(path, &info) != 0 ||
        info.segments <= 0 || info.highest <= info.lowest ||
        info.lowest != checked.lowest || info.highest != checked.highest ||
        static_cast<uint32_t>(info.segments) != checked.segments) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "Rejected local ELF: upstream probe disagrees with strict preflight.");
        return;
    }

    const uint32_t span = info.highest - info.lowest;
    const uint64_t heapBase64 =
        (static_cast<uint64_t>(info.highest) + kGuestPageMask) & ~kGuestPageMask;
    const uint64_t stackBase64 = heapBase64 + kGuestHeapBytes;
    const uint64_t stackTop64 = stackBase64 + kGuestStackBytes;
    const uint64_t totalBytes64 = stackTop64 - info.lowest;
    if (span == 0 || totalBytes64 > kMaxGuestMemory ||
        stackTop64 > 0xFFFFFFFFull || heapBase64 > 0xFFFFFFFFull) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "Rejected local ELF: ELF + 256 MiB heap + 8 MiB stack exceeds the 512 MiB guest window.");
        return;
    }
    const uint32_t heapBase = static_cast<uint32_t>(heapBase64);
    const uint32_t stackTop = static_cast<uint32_t>(stackTop64) & ~0xFu;
    const size_t guestBytes = static_cast<size_t>(totalBytes64);

    // The ELF PT_LOAD range alone is not enough: SceLibc malloc and ARM push/pop
    // instructions need backed guest memory beyond the final segment.
    if (vita_mem_init(info.lowest, guestBytes) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "Could not reserve guest memory, heap and stack.");
        return;
    }

    if (vita_load_elf(path, &info) != 0) {
        vita_hle_sysmem_reset();
        vita_mem_free();
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "Local ELF segment loading failed; guest memory released.");
        return;
    }

    vita_heap_init(heapBase, kGuestHeapBytes);
    sp = stackTop;
    g_guest_memory_ready = true;
    __android_log_print(ANDROID_LOG_INFO, kTag,
        "Loaded %d PT_LOAD segment(s): ELF=0x%08X-0x%08X (%u bytes), heap=0x%08X+%u MiB, stack_top=0x%08X, guest_window=%zu bytes.",
        info.segments, info.lowest, info.highest, span, heapBase,
        kGuestHeapBytes / (1024u * 1024u), stackTop, guestBytes);

#ifdef VITA_RECOMP_MODULE
    if (!validate_module_metadata(info, VITA_MODULE_START_ADDR,
            VITA_MODULE_GP_VALUE, VITA_INIT_ARRAY_ADDR,
            VITA_INIT_ARRAY_COUNT, "statically-linked")) {
        vita_hle_sysmem_reset();
        vita_mem_free();
        g_guest_memory_ready = false;
        return;
    }
    vita_register_functions();
    r9 = VITA_MODULE_GP_VALUE;
    vita_hle_thread_enter_main(stackTop - kGuestStackBytes, kGuestStackBytes,
                               VITA_MODULE_START_ADDR);
    __android_log_print(ANDROID_LOG_INFO, kTag,
        "Vita module GP register initialized to 0x%08X.", r9);
    if (VITA_INIT_ARRAY_COUNT > 0) {
        __android_log_print(ANDROID_LOG_INFO, kTag,
            "Running %u static constructor(s) from .init_array at 0x%08X.",
            VITA_INIT_ARRAY_COUNT, VITA_INIT_ARRAY_ADDR);
        for (uint32_t i = 0; i < VITA_INIT_ARRAY_COUNT; ++i) {
            uint32_t constructor = vita_read32(VITA_INIT_ARRAY_ADDR + i * 4u);
            if (constructor == 0 || constructor == 0xFFFFFFFFu) continue;
            r0 = 0;
            r1 = 0;
            vita_dispatch(0, constructor);
        }
    } else {
        __android_log_print(ANDROID_LOG_INFO, kTag,
            "No .init_array section was found; continuing to module_start.");
    }
    r0 = 0;  // module_start argument size
    r1 = 0;  // module_start argument pointer
    __android_log_print(ANDROID_LOG_INFO, kTag,
        "Entering %s module_start at 0x%08X.", VITA_MODULE_NAME,
        VITA_MODULE_START_ADDR);
    vita_dispatch(0, VITA_MODULE_START_ADDR);
    const uint32_t moduleStartResult = r0;
    const uint32_t moduleStartHits = vita_dispatch_hits();
    const uint32_t moduleStartMisses = vita_dispatch_misses();
    const uint32_t moduleStartTraps = vita_trap_count();
    vita_hle_thread_leave_main();
    __android_log_print(ANDROID_LOG_INFO, kTag,
        "module_start returned r0=%u; dispatch hits=%u misses=%u traps=%u.",
        moduleStartResult, moduleStartHits, moduleStartMisses, moduleStartTraps);
#elif defined(VITA_HAS_TCC)
    if (!g_tcc_smoke_passed) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "TCC_MODULE_BUILD_BLOCKED: the ARM64 in-memory execution smoke test failed.");
        vita_hle_sysmem_reset();
        vita_mem_free();
        g_guest_memory_ready = false;
        return;
    }
    char moduleDir[1024] = {};
    char tccRoot[1024] = {};
    char vitaInclude[1024] = {};
    const char* dataRoot = compilerDataRoot;
    const char* slash = std::strrchr(path, '/');
    if (!dataRoot || !slash || slash == path) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "TCC module paths are unavailable; cannot compile generated source.");
        vita_hle_sysmem_reset();
        vita_mem_free();
        g_guest_memory_ready = false;
        return;
    }
    const size_t moduleDirLength = static_cast<size_t>(slash - path);
    if (moduleDirLength >= sizeof(moduleDir)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "TCC module directory path is too long.");
        vita_hle_sysmem_reset();
        vita_mem_free();
        g_guest_memory_ready = false;
        return;
    }
    std::memcpy(moduleDir, path, moduleDirLength);
    moduleDir[moduleDirLength] = 0;
    const int tccLength = std::snprintf(tccRoot, sizeof(tccRoot),
        "%s/vita/tcc-headers/tcc", dataRoot);
    const int vitaLength = std::snprintf(vitaInclude, sizeof(vitaInclude),
        "%s/vita/tcc-headers", dataRoot);
    if (tccLength <= 0 || static_cast<size_t>(tccLength) >= sizeof(tccRoot) ||
        vitaLength <= 0 || static_cast<size_t>(vitaLength) >= sizeof(vitaInclude)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "TCC header directory path is too long.");
        vita_hle_sysmem_reset();
        vita_mem_free();
        g_guest_memory_ready = false;
        return;
    }

    uint32_t moduleStart = 0, moduleGp = 0;
    uint32_t initArrayAddress = 0, initArrayCount = 0;
    char compileError[512] = {};
    __android_log_print(ANDROID_LOG_INFO, kTag,
        "TCC_MODULE_BUILD_START: compiling generated C in bounded object units.");
    if (vita_tcc_compile_module(moduleDir, tccRoot, vitaInclude,
            &moduleStart, &moduleGp, &initArrayAddress, &initArrayCount,
            compileError, sizeof(compileError)) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "TCC_MODULE_BUILD_FAILED: %s", compileError);
        vita_tcc_module_release();
        vita_hle_sysmem_reset();
        vita_mem_free();
        g_guest_memory_ready = false;
        return;
    }

    if (!validate_module_metadata(info, moduleStart, moduleGp,
            initArrayAddress, initArrayCount, "TinyCC")) {
        vita_tcc_module_release();
        vita_hle_sysmem_reset();
        vita_mem_free();
        g_guest_memory_ready = false;
        return;
    }
    r9 = moduleGp;
    vita_hle_thread_enter_main(stackTop - kGuestStackBytes, kGuestStackBytes,
                               moduleStart);
    __android_log_print(ANDROID_LOG_INFO, kTag,
        "Vita module GP register initialized to 0x%08X.", r9);
    if (initArrayCount > 0) {
        __android_log_print(ANDROID_LOG_INFO, kTag,
            "Running %u static constructor(s) from .init_array at 0x%08X.",
            initArrayCount, initArrayAddress);
        for (uint32_t i = 0; i < initArrayCount; ++i) {
            uint32_t constructor = vita_read32(initArrayAddress + i * 4u);
            if (constructor == 0 || constructor == 0xFFFFFFFFu) continue;
            r0 = 0;
            r1 = 0;
            vita_dispatch(0, constructor);
        }
    } else {
        __android_log_print(ANDROID_LOG_INFO, kTag,
            "No .init_array entries; continuing to module_start.");
    }
    r0 = 0;
    r1 = 0;
    __android_log_print(ANDROID_LOG_INFO, kTag,
        "Entering dynamically compiled module_start at 0x%08X.", moduleStart);
    vita_dispatch(0, moduleStart);
    const uint32_t moduleStartResult = r0;
    const uint32_t moduleStartHits = vita_dispatch_hits();
    const uint32_t moduleStartMisses = vita_dispatch_misses();
    const uint32_t moduleStartTraps = vita_trap_count();
    vita_hle_thread_leave_main();
    __android_log_print(ANDROID_LOG_INFO, kTag,
        "TCC module_start returned r0=%u; dispatch hits=%u misses=%u traps=%u.",
        moduleStartResult, moduleStartHits, moduleStartMisses, moduleStartTraps);
#else
    __android_log_print(ANDROID_LOG_WARN, kTag,
        "ELF mapped, but no generated module is linked; execution skipped.");
#endif
}

struct ModuleLoadContext {
    std::string externalRoot;
    std::string internalRoot;
};

void* module_load_worker(void* opaque) {
    std::unique_ptr<ModuleLoadContext> context(
        static_cast<ModuleLoadContext*>(opaque));
    __android_log_print(ANDROID_LOG_INFO, kTag,
        "MODULE_LOADER_THREAD_START: ELF mapping and module_start run off the UI thread.");
    try_load_local_module(context->externalRoot.c_str(),
                          context->internalRoot.c_str());
    g_module_load_running.store(false, std::memory_order_release);
    __android_log_print(ANDROID_LOG_INFO, kTag,
        "MODULE_LOADER_THREAD_END: local module initialization returned.");
    return nullptr;
}

void start_module_loader(ANativeActivity* activity) {
    if (!activity) return;
    if (g_module_load_thread_started &&
        !g_module_load_running.load(std::memory_order_acquire)) {
        pthread_join(g_module_load_thread, nullptr);
        g_module_load_thread_started = false;
    }
    bool expected = false;
    if (!g_module_load_running.compare_exchange_strong(
            expected, true, std::memory_order_acq_rel)) {
        __android_log_print(ANDROID_LOG_WARN, kTag,
            "A Vita module loader is already active; duplicate start skipped.");
        return;
    }
    auto* context = new (std::nothrow) ModuleLoadContext{
        activity->externalDataPath ? activity->externalDataPath : "",
        activity->internalDataPath ? activity->internalDataPath : ""
    };
    if (!context) {
        g_module_load_running.store(false, std::memory_order_release);
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "Could not allocate module-loader context.");
        return;
    }
    // TinyCC parses and links thousands of generated functions on this
    // worker. Android's default pthread stack can be too small for compiler
    // parser/relocation depth, so reserve a bounded 4 MiB stack explicitly.
    pthread_attr_t attributes;
    int attr_rc = pthread_attr_init(&attributes);
    if (attr_rc == 0) {
        attr_rc = pthread_attr_setstacksize(&attributes, 4u * 1024u * 1024u);
        if (attr_rc != 0) pthread_attr_destroy(&attributes);
    }
    if (attr_rc != 0) {
        delete context;
        g_module_load_running.store(false, std::memory_order_release);
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "Could not configure module-loader worker stack: pthread attr rc=%d.", attr_rc);
        return;
    }
    const int rc = pthread_create(&g_module_load_thread, &attributes,
                                  module_load_worker, context);
    pthread_attr_destroy(&attributes);
    if (rc != 0) {
        delete context;
        g_module_load_running.store(false, std::memory_order_release);
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "Could not start module-loader worker: pthread_create rc=%d.", rc);
        return;
    }
    g_module_load_thread_started = true;
    __android_log_print(ANDROID_LOG_INFO, kTag,
        "Module loading scheduled on a worker; NativeActivity UI thread is free.");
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
    const bool loaderRunning =
        g_module_load_running.load(std::memory_order_acquire);
    if (g_module_load_thread_started && !loaderRunning) {
        pthread_join(g_module_load_thread, nullptr);
        g_module_load_thread_started = false;
    }
    if (loaderRunning) {
        __android_log_print(ANDROID_LOG_WARN, kTag,
            "Vita module initialization is still running; guest memory is retained to avoid use-after-free.");
    } else if (g_guest_memory_ready) {
        if (vita_hle_thread_has_active_workers()) {
            __android_log_print(ANDROID_LOG_WARN, kTag,
                "Guest workers are still active; retaining guest memory to avoid use-after-free. Force-stop the app to terminate them.");
        } else {
            vita_hle_thread_reset();
#ifdef VITA_HAS_TCC
            vita_tcc_module_release();
#endif
            vita_hle_sysmem_reset();
            vita_mem_free();
            g_guest_memory_ready = false;
            __android_log_print(ANDROID_LOG_INFO, kTag,
                                "Guest memory released.");
        }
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
    log_device_profile();
    log_vulkan_profile();
#ifdef VITA_HAS_TCC
    const int tccSmokeResult = vita_tcc_android_smoke();
    g_tcc_smoke_passed = tccSmokeResult == 0;
    if (!g_tcc_smoke_passed) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
            "TINYCC_NOT_READY: module execution will be blocked (smoke=%d).",
            tccSmokeResult);
    }
#else
    __android_log_print(ANDROID_LOG_WARN, kTag,
        "TINYCC_UNAVAILABLE: APK was built without the in-process ARM64 compiler.");
#endif
    run_synthetic_recomp_smoke();
#ifdef VITA_SYNTHETIC_SMOKE
    __android_log_print(ANDROID_LOG_INFO, kTag,
        "SYNTHETIC_ONLY: local game ELF loading is intentionally disabled in this CI APK.");
#else
    start_module_loader(activity);
#endif
}

// The original Java launcher reads this counter for its performance overlay.
// Vita bring-up has no frame presentation yet, so report zero instead of crashing
// with UnsatisfiedLinkError while the runtime is still being developed.
extern "C" JNIEXPORT jlong JNICALL
Java_io_github_p4grecomp_GameActivity_nativeFrames(JNIEnv*, jclass) {
    return 0;
}
