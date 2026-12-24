# Vita Android host

This is the isolated Vita ARMv7-to-Android ARM64 path. It does not use the
inherited Nintendo Switch runtime.

## Prepare a local module

The input must be a legally obtained, already-decrypted ELF32 little-endian
ARM module. The tooling does not decrypt retail NoNpDrm files or derive keys.

Build the pinned `vitarecomp` dependency and use its `armrecomp` executable:

```sh
python3 vita/tools/prepare_module.py \
  --tool /path/to/vitarecomp-build/tools/armrecomp/armrecomp \
  --elf /path/to/local/eboot.elf \
  --out /path/to/local/p4g-recompiled \
  --nid-db /path/to/local/vita-headers/db/360
```

The output directory contains `recomp_funcs.c`, one C source per import stub
under `recomp_funcs_imports/`, and `vita_module_config.h`. Keep this directory
outside the Git repository. It can contain large game-derived code.

Configure the Android build with:

```sh
cmake -S vita -B build-vita-android \
  -DCMAKE_TOOLCHAIN_FILE=/path/to/android-ndk/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 \
  -DVITARECOMP_SOURCE_DIR=/path/to/vitarecomp \
  -DVITA_RECOMP_MODULE_DIR=/path/to/local/p4g-recompiled
cmake --build build-vita-android --target vita_android_host
```

When a prepared module directory is supplied, the host links the generated
functions, the generated import-stub archive, and the runtime. At startup it
registers the generated guest dispatch table and transfers control to the
module's parsed `module_start` address with zero-initialized arguments.

**This is an experimental bring-up path, not a claim that P4G boots.** The
first missing instruction or firmware import normally traps. The current
runtime still lacks broad `sceKernel`, `SceLibc`, `SceLibm`, and `SceGxm`
coverage, relocations for some module types, full NEON, and graphics/audio.
The first runtime stop is diagnostic evidence for the next compatibility work. On Android, upstream stderr traps are replaced with Android logcat diagnostics. Every fatal stop is tagged with `RUNTIME_TRAP`, a category, guest PC, and the missing instruction/import/indirect target. The host intentionally aborts at the first unsupported operation: continuing would execute with invalid guest state and produce misleading follow-up errors.

## Android host without game data

CI builds a synthetic-only APK. It embeds an original Thumb function, runs it,
and checks the result. It never contains game data or generated P4G code.

## Collecting a device test log

Install the APK, then copy your own already-decrypted ELF to the app-specific
external storage path. This avoids root access and does not require changing
Android permissions. From a computer with Android platform-tools:

```sh
adb install vita-android-host.apk
adb shell mkdir -p /sdcard/Android/data/org.thrdchld.vitaandroidhost/files/vita
adb push /path/to/your/decrypted/eboot.elf /sdcard/Android/data/org.thrdchld.vitaandroidhost/files/vita/eboot.elf
adb logcat -c
adb shell am force-stop org.thrdchld.vitaandroidhost
adb shell monkey -p org.thrdchld.vitaandroidhost 1
adb logcat -d -v threadtime -s VitaAndroidHost:I
```

If the device denies writing to `Android/data`, use an Android file manager's app-specific storage view or the SAF-capable file transfer method supported by your device. The host also checks its internal app directory as a fallback.

For a complete report including startup information:

```sh
adb logcat -d -v threadtime | grep -E 'VitaAndroidHost|AndroidRuntime|DEBUG'
```

Interpret the first `RUNTIME_TRAP` line as the primary blocker:
- `UNIMPLEMENTED_FIRMWARE_IMPORT`: implement or correctly bind the named Vita firmware function/NID.
- `UNRESOLVED_INDIRECT_CALL`: discover/recompile the missing guest function or resolve a function pointer/relocation.
- `UNIMPLEMENTED_INSTRUCTION`: add correct ARM/Thumb instruction translation.

Do not use later crash lines as independent bugs until the first blocker is fixed.
