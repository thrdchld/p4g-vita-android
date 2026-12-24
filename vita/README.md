# Vita Android host

This directory is intentionally isolated from the inherited Nintendo Switch runtime.

## What exists

- An Android NDK NativeActivity target for `arm64-v8a`.
- The pinned `vitarecomp` runtime linked into the host.
- NativeActivity lifecycle, native-window, and input-queue callbacks.
- An optional local ELF32 ARM module segment loader.
- CI tests for synthetic ELF segment mapping and BSS initialization.

## Local module input

The host checks this app-private path on startup:

```
<internalDataPath>/vita/eboot.elf
```

The file must be an already decrypted, little-endian ELF32 ARM module. This loader does not decrypt SELF/NoNpDrm files or derive keys. It probes PT_LOAD segments, refuses a guest segment span above 256 MiB, reserves guest memory, and loads segment bytes while zero-filling BSS.

The module is **not executed**. There is no relocation/import resolution, `module_start` call, kernel/HLE implementation, GXM renderer, audio backend, or game input mapping yet. A successful load only proves that the ELF's loadable segments fit and can be copied into the guest-memory abstraction.

## Build

Use Android NDK 28.2.13676358 and set `VITARECOMP_SOURCE_DIR` to a checkout of the pinned vitarecomp revision:

```sh
cmake -S vita -B build/vita-android \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a \
  -DANDROID_PLATFORM=android-29 \
  -DVITARECOMP_SOURCE_DIR=/path/to/vitarecomp
cmake --build build/vita-android --target vita_android_host
```

The native build output is `libvita_android_host.so`. Package it with `bash vita/android/build_apk.sh <path-to-so> <output.apk>`. The APK is signed with a temporary CI/debug key and is not a release-signed app. Public CI uses synthetic fixtures only; never commit game dumps, keys, generated game code, or private assets.
