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
The first runtime stop is diagnostic evidence for the next compatibility work.

## Android host without game data

CI builds a synthetic-only APK. It embeds an original Thumb function, runs it,
and checks the result. It never contains game data or generated P4G code.
