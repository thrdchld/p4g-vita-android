cmake_minimum_required(VERSION 3.22)
project(vita_android_host LANGUAGES C CXX)

if(NOT ANDROID)
    message(FATAL_ERROR "This host target must be built with the Android NDK toolchain.")
endif()

if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(FATAL_ERROR "The Vita Android host currently targets arm64-v8a only.")
endif()

if(NOT DEFINED VITARECOMP_SOURCE_DIR OR
   NOT EXISTS "${VITARECOMP_SOURCE_DIR}/CMakeLists.txt")
    message(FATAL_ERROR "Set VITARECOMP_SOURCE_DIR to the pinned vitarecomp checkout.")
endif()

add_subdirectory("${VITARECOMP_SOURCE_DIR}" "${CMAKE_BINARY_DIR}/vitarecomp")

# Replace upstream stderr traps with Android logcat diagnostics.
get_target_property(_vita_runtime_sources vitarecomp SOURCES)
list(FILTER _vita_runtime_sources EXCLUDE REGEX "(^|/)trap\\.c$")
set_target_properties(vitarecomp PROPERTIES SOURCES "${_vita_runtime_sources}")

find_library(VITA_VULKAN_LIBRARY vulkan REQUIRED)

set(VITA_TCC_LIBRARY "" CACHE FILEPATH "Optional ARM64 Android libtcc.a")
set(VITA_TCC_INCLUDE_DIR "" CACHE PATH "Directory containing libtcc.h and generated config.h")
if(VITA_TCC_LIBRARY OR VITA_TCC_INCLUDE_DIR)
    if(NOT EXISTS "${VITA_TCC_LIBRARY}" OR
       NOT EXISTS "${VITA_TCC_INCLUDE_DIR}/libtcc.h" OR
       NOT EXISTS "${VITA_TCC_INCLUDE_DIR}/config.h")
        message(FATAL_ERROR "VITA_TCC_LIBRARY and VITA_TCC_INCLUDE_DIR must point to the built TinyCC Android outputs.")
    endif()
    add_library(vita_tcc STATIC IMPORTED)
    set_target_properties(vita_tcc PROPERTIES IMPORTED_LOCATION "${VITA_TCC_LIBRARY}")
endif()

add_library(vita_android_host SHARED
    android/host/native_activity.cpp
    android/host/elf_preflight.c
    android/host/android_traps.cpp
    android/host/hle_thread.cpp
    android/host/hle_sysmem.cpp
    android/host/hle_io.cpp
)
target_compile_features(vita_android_host PRIVATE cxx_std_17)

if(TARGET vita_tcc)
    target_sources(vita_android_host PRIVATE android/host/tcc_runtime.c)
    target_include_directories(vita_android_host PRIVATE "${VITA_TCC_INCLUDE_DIR}")
    target_compile_definitions(vita_android_host PRIVATE VITA_HAS_TCC=1)
endif()
target_compile_options(vita_android_host PRIVATE
    -Wall -Wextra -Wpedantic
)

# Keep all three diagnostic entry points in the APK even when a synthetic
# module does not exercise every trap category (linker section GC is enabled).
target_link_options(vita_android_host PRIVATE
    # The in-process TCC linker resolves Vita runtime and HLE names at run time.
    # Keep these global symbols available to dlsym rather than letting section GC
    # discard functions that are only referenced by generated C at run time.
    "LINKER:--no-gc-sections"
    "LINKER:--undefined=vita_dispatch_init"
    "LINKER:--undefined=vita_trap_unimpl"
    "LINKER:--undefined=vita_trap_indirect"
    "LINKER:--undefined=vita_trap_import"
)

if(DEFINED VITA_SYNTHETIC_RECOMP_SOURCE)
    if(NOT EXISTS "${VITA_SYNTHETIC_RECOMP_SOURCE}")
        message(FATAL_ERROR "VITA_SYNTHETIC_RECOMP_SOURCE does not exist.")
    endif()
    target_sources(vita_android_host PRIVATE "${VITA_SYNTHETIC_RECOMP_SOURCE}")
    target_compile_definitions(vita_android_host PRIVATE VITA_SYNTHETIC_SMOKE=1)
endif()

if(DEFINED VITA_RECOMP_MODULE_DIR)
    set(_module_c "${VITA_RECOMP_MODULE_DIR}/recomp_funcs.c")
    set(_module_h "${VITA_RECOMP_MODULE_DIR}/vita_module_config.h")
    set(_imports_dir "${VITA_RECOMP_MODULE_DIR}/recomp_funcs_imports")
    if(NOT EXISTS "${_module_c}" OR NOT EXISTS "${_module_h}" OR
       NOT IS_DIRECTORY "${_imports_dir}")
        message(FATAL_ERROR
            "VITA_RECOMP_MODULE_DIR must contain recomp_funcs.c, "
            "vita_module_config.h, and recomp_funcs_imports/.")
    endif()

    file(GLOB _vita_import_sources CONFIGURE_DEPENDS "${_imports_dir}/*.c")
    if(_vita_import_sources)
        add_library(vita_generated_imports STATIC ${_vita_import_sources})
        target_include_directories(vita_generated_imports PRIVATE
            "${VITARECOMP_SOURCE_DIR}/include")
        target_compile_features(vita_generated_imports PRIVATE c_std_11)
    endif()

    # Large games can emit tens of thousands of translated functions. Compile
    # bounded translation units instead of asking clang to hold the entire game
    # in one enormous C file. Keep the original single-file path as a fallback.
    set(_module_parts_dir "${VITA_RECOMP_MODULE_DIR}/recomp_funcs_parts")
    set(_module_dispatch "${VITA_RECOMP_MODULE_DIR}/recomp_funcs_dispatch.c")
    if(IS_DIRECTORY "${_module_parts_dir}" AND EXISTS "${_module_dispatch}")
        file(GLOB _module_part_sources CONFIGURE_DEPENDS "${_module_parts_dir}/*.c")
        if(NOT _module_part_sources)
            message(FATAL_ERROR "recomp_funcs_parts exists but contains no C files.")
        endif()
        list(APPEND _module_part_sources "${_module_dispatch}")
        target_sources(vita_android_host PRIVATE ${_module_part_sources})
        message(STATUS "Using split Vita module sources: ${_module_part_sources}")
    else()
        target_sources(vita_android_host PRIVATE "${_module_c}")
    endif()
    target_include_directories(vita_android_host PRIVATE "${VITA_RECOMP_MODULE_DIR}")
    target_compile_definitions(vita_android_host PRIVATE VITA_RECOMP_MODULE=1)
    target_compile_options(vita_android_host PRIVATE -O1)
    option(VITA_ENABLE_SYNTHETIC_SMOKE "Run the original synthetic module_start at app startup" OFF)
    if(VITA_ENABLE_SYNTHETIC_SMOKE)
        target_compile_definitions(vita_android_host PRIVATE VITA_SYNTHETIC_SMOKE=1)
    endif()
endif()

if(TARGET vita_generated_imports)
    # Resolve implemented HLE symbols from the runtime first. Only imports
    # still undefined after that should pull their named trap defaults.
    target_link_libraries(vita_android_host PRIVATE
        vitarecomp vita_generated_imports android log ${VITA_VULKAN_LIBRARY})
else()
    target_link_libraries(vita_android_host PRIVATE vitarecomp android log ${VITA_VULKAN_LIBRARY})
endif()

if(TARGET vita_tcc)
    target_link_libraries(vita_android_host PRIVATE vita_tcc dl m)
endif()

# On-device static recompilation CLI. The upstream command-line entry point is
# embedded behind JNI so no shell or executable-permission workaround is needed.
set(_armrecomp_dir "${VITARECOMP_SOURCE_DIR}/tools/armrecomp")
add_library(vita_recomp_cli SHARED
    android/host/armrecomp_jni.c
    "${_armrecomp_dir}/container.c"
    "${_armrecomp_dir}/inflate.c"
    "${_armrecomp_dir}/decode.c"
    "${_armrecomp_dir}/module.c"
    "${_armrecomp_dir}/analyze.c"
    "${_armrecomp_dir}/emit.c"
    "${_armrecomp_dir}/nids.c"
)
target_include_directories(vita_recomp_cli PRIVATE "${_armrecomp_dir}")
target_compile_features(vita_recomp_cli PRIVATE c_std_11)
target_compile_options(vita_recomp_cli PRIVATE -Wall -Wextra -Wno-unused-parameter -fvisibility=hidden)
