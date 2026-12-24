# Vita Android host

This is the isolated Vita ARMv7-to-Android ARM64 path. It does not use the
inherited Nintendo Switch runtime.

## Prepare a local module

The input must be a legally obtained, already-decrypted ELF32 little-endian
ARM module. The tooling does not decrypt retail NoNpDrm files or derive keys. The Android APK bundles the MIT-licensed VitaSDK `db/360` NID database at pinned commit `c00157c2abd6dfa05c126e7f2f4efb29e8431ba6`; batch analysis passes it to `funcs` and `emit`, so known imports are emitted by name and can bind to real runtime HLE functions.

Build the pinned `vitarecomp` dependency and use its `armrecomp` executable:

```sh
python3 vita/tools/prepare_module.py \
  --tool /path/to/vitarecomp-build/tools/armrecomp/armrecomp \
  --elf /path/to/local/eboot.elf \
  --out /path/to/local/p4g-recompiled \
  --nid-db /path/to/local/vita-headers/db/360
```

The output directory contains `recomp_funcs.c`, `vita_module_config.h` (parsed from `.sce_module_info`), and one C source per import stub under `recomp_funcs_imports/`. Keep this directory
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
functions, the runtime, and then the generated import-stub archive. This order
is intentional: existing HLE implementations in the runtime must satisfy their
symbols before unresolved imports are filled by named trap defaults. At startup it
reserves the ELF segments plus a 48 MiB guest heap and 4 MiB guest stack,
initializes the SceLibc bump allocator and ARM stack pointer, registers the
generated guest dispatch table, runs every discovered `.init_array` constructor
in order, and then transfers control to the module's parsed `module_start`
address with zero-initialized arguments.

**This is an experimental bring-up path, not a claim that P4G boots.** The
first missing instruction or firmware import normally traps. The current
runtime still lacks broad `sceKernel`, `SceLibc`, `SceLibm`, and `SceGxm`
coverage, relocations for some module types, full NEON, and graphics/audio.
The first runtime stop is diagnostic evidence for the next compatibility work. On Android, upstream stderr traps are replaced with Android logcat diagnostics. Every fatal stop is tagged with `RUNTIME_TRAP`, a category, guest PC, and the missing instruction/import/indirect target. The host intentionally aborts at the first unsupported operation: continuing would execute with invalid guest state and produce misleading follow-up errors.

## Android host without game data

CI builds a synthetic-only APK. It embeds an original Thumb function, runs it,
and checks the result. It never contains game data or generated P4G code.

## Test the CI smoke-test APK

The GitHub Actions artifact is **synthetic-only**. Install and launch it without
game files. It verifies Android package loading and contains an original
synthetic Thumb function, not P4G:

```sh
adb install vita-android-host.apk
adb logcat -c
adb shell monkey -p org.thrdchld.vitaandroidhost 1
adb logcat -d -v threadtime -s VitaAndroidHost:I
```

Expected diagnostic: `PASS: generated Vita function executed through guest
dispatch (r0=42).` The log also states that local game loading is disabled in
this synthetic-only build.

## Build an APK for a local game module

A real module test requires generated C from the **same** local decrypted ELF
that will be loaded on the device. Keep both the ELF and generated output
outside this Git repository.

First prepare the module:

```sh
python3 vita/tools/prepare_module.py \
  --tool /path/to/vitarecomp-build/tools/armrecomp/armrecomp \
  --elf /path/to/your/decrypted/eboot.elf \
  --out /path/to/local/p4g-recompiled \
  --nid-db /path/to/local/vita-headers/db/360
```

Then build the Android host without `VITA_ENABLE_SYNTHETIC_SMOKE`:

```sh
cmake -S vita -B build-vita-android \
  -DCMAKE_TOOLCHAIN_FILE=/path/to/android-ndk/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 \
  -DVITARECOMP_SOURCE_DIR=/path/to/vitarecomp \
  -DVITA_RECOMP_MODULE_DIR=/path/to/local/p4g-recompiled \
  -DCMAKE_BUILD_TYPE=Release
cmake --build build-vita-android --target vita_android_host
bash vita/android/build_apk.sh \
  build-vita-android/libvita_android_host.so \
  p4g-vita-android-debug.apk
```

Install that locally built APK and copy the matching ELF to app-specific
external storage:

```sh
adb install -r p4g-vita-android-debug.apk
adb shell mkdir -p /sdcard/Android/data/org.thrdchld.vitaandroidhost/files/vita
adb push /path/to/your/decrypted/eboot.elf /sdcard/Android/data/org.thrdchld.vitaandroidhost/files/vita/eboot.elf
adb logcat -c
adb shell am force-stop org.thrdchld.vitaandroidhost
adb shell monkey -p org.thrdchld.vitaandroidhost 1
adb logcat -d -v threadtime -s VitaAndroidHost:I
```

If the device denies writing to `Android/data`, use an Android file manager's
app-specific storage view. The host also checks its internal app directory as
a fallback.

## Interpreting the first runtime blocker

Look for the first `RUNTIME_TRAP` line:
- `UNIMPLEMENTED_FIRMWARE_IMPORT`: implement or correctly bind the named Vita firmware function/NID.
- `UNRESOLVED_INDIRECT_CALL`: discover/recompile the missing guest function or resolve a function pointer/relocation.
- `UNIMPLEMENTED_INSTRUCTION`: add correct ARM/Thumb instruction translation.

Also retain the preceding startup lines. They show whether the ELF was found,
validated, mapped, and whether `module_start` was entered. Do not treat later
crash lines as independent bugs until the first blocker is fixed.


## Build the Vita host into the original P4G launcher

The normal public launcher APK contains the importer/recompiler UI but no game
runtime. Once the local analysis has produced `eboot.elf`, `recomp_funcs.c`,
`vita_module_config.h`, and `recomp_funcs_imports/`, a private build can
compile that module into the **original** `io.github.p4grecomp` package:

```sh
VITARECOMP_SOURCE_DIR=/path/to/vitarecomp \
VITA_GAME_MODULE_DIR=/path/to/local/analysis/latest \
bash android/build_apk.sh --game p4g
```

The build replaces the inherited Switch `libp4g.so` with the Vita host while
keeping the same launcher package, VPK data location, and Java launcher. The
host reads the analyzed ELF from
`Android/data/io.github.p4grecomp/files/vita/analysis/latest/eboot.elf`.
Do not use `LAUNCHER_ONLY=1` for this private runtime build. The output remains
private because it contains game-derived C code. It is not uploaded by CI.

The launcher only enables **Play** when both the Vita host library and analyzed
ELF are present. The source exporter backfills `vita_module_config.h` from the
already-extracted ELF when needed, so exporting an existing analysis does not
rerun the long discovery/emission pass. This first boot path is diagnostic: unsupported instructions
and imports stop with a named logcat trap. It does not imply that P4G is
playable; GXM, HLE, constructors, module loading and other runtime work remain.
