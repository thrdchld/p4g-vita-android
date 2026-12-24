# Vita Android host shell

This directory is intentionally isolated from the inherited Nintendo Switch runtime.

## What exists

- A standalone Android NDK CMake target: `vita_android_host`.
- NativeActivity lifecycle, native-window, and input-queue callbacks.
- An `arm64-v8a`-only build guard.
- A CI check that the resulting shared library is AArch64 and exports Android's `ANativeActivity_onCreate` entry point.

## What does not exist yet

- A minimal NativeActivity APK is packaged by `android/build_apk.sh`; it contains only the host library and no game data.
- No Vita ELF/module loader is connected.
- No ARMv7 recompiler output is linked into this library.
- No Vita kernel/HLE services, GXM renderer, audio backend, or game input mapping exists.
- The lifecycle callbacks only log events; they do not start a game.

## Build

Use Android NDK 28.2.13676358:

```sh
cmake -S vita -B build/vita-android \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a \
  -DANDROID_PLATFORM=android-29
cmake --build build/vita-android --target vita_android_host
```

The native build output is `libvita_android_host.so`. Package it with `bash vita/android/build_apk.sh <path-to-so> <output.apk>`. The APK is signed with a temporary CI/debug key and is not a release-signed app. CI uploads it as the `vita-android-host-debug-apk` artifact for a short physical-device smoke test. Game files, generated code, keys, and private assets are not needed for this target and must not be added to public CI.
