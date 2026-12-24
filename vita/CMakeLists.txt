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

if(NOT DEFINED VITA_SYNTHETIC_RECOMP_SOURCE OR
   NOT EXISTS "${VITA_SYNTHETIC_RECOMP_SOURCE}")
    message(FATAL_ERROR
        "Set VITA_SYNTHETIC_RECOMP_SOURCE to the generated synthetic-recomp.c file.")
endif()

# Build the exact same upstream runtime used by the recompiler CI. The upstream
# project disables its own test targets when included as a subdirectory.
add_subdirectory("${VITARECOMP_SOURCE_DIR}" "${CMAKE_BINARY_DIR}/vitarecomp")

add_library(vita_android_host SHARED
    android/host/native_activity.cpp
    "${VITA_SYNTHETIC_RECOMP_SOURCE}"
)
target_compile_features(vita_android_host PRIVATE cxx_std_17)
target_compile_definitions(vita_android_host PRIVATE VITA_SYNTHETIC_SMOKE=1)
target_compile_options(vita_android_host PRIVATE
    -Wall
    -Wextra
    -Wpedantic
    -fvisibility=hidden
)
target_link_libraries(vita_android_host PRIVATE vitarecomp android log)
