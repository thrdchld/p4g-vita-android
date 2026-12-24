# Vita → Android: project boundary and roadmap

## Current state

This repository began as a fork of [nxdevxz/p4g-android](https://github.com/nxdevxz/p4g-android), an Android port of the Nintendo Switch version of Persona 4 Golden.

That code is **not** a Vita port. Its existing game runtime, generated-code assumptions and graphics path target Switch AArch64/NCE and NVN. They remain as legacy/reference material; the Vita path is developed separately.

There is no playable Vita build, no P4G-specific module startup, no complete HLE implementation, and no GXM renderer.

## Correct CPU architecture

The Vita guest CPU is ARMv7-A / Thumb-2. That describes instructions in the game executable, not the CPU architecture that the Android app must target.

```
Vita ARMv7-A / Thumb-2 executable
              |
              v
       ARM static recompiler
              |
              v
        generated C code
              |
              v
     Android NDK / Clang
              |
              v
       Android ARM64 app
```

The Android host target is `arm64-v8a`. Do not select `armeabi-v7a` merely because the Vita guest is ARMv7.

## Main Android app workflow

The original P4G launcher now exposes a Vita-specific workflow rather than the inherited Switch setup menus:

1. Choose one `.vpk` file.
2. Import it in a separate screen. The app copies the archive, checks its ZIP entries and free space, extracts to a staging directory, scans `sce_sys/param.sfo`, locates `eboot.bin`, and inventories ELF and `.suprx` candidates. The progress indicator reports archive-copy bytes when available, extracted bytes, and indeterminate scan stages when a precise percentage cannot be calculated.
3. Open **Analyze & recompile** as a separate action. The APK embeds the pinned `armrecomp` CLI behind JNI, analyzes the main executable first, then walks every inventoried `.suprx` and `.elf` candidate sequentially. Each module gets `info`, optional non-encrypted SELF extraction, `cover`, `funcs`, `discover`, and `emit`; encrypted SELF modules are explicitly skipped and recorded.
4. Open **Diagnostic logs** to inspect or export the import and recompilation logs.

Generated C and import stubs are saved under the app-specific `vita/analysis/latest/` directory. The main executable remains at the root of that output; additional modules receive separate subdirectories under `modules/`. `modules.tsv` records per-module status, generated size, discovered function count, trap count, and firmware import count. The combined `latest.log` retains the per-module command output. A successful `emit` means only that the static recompiler generated C source; it does not mean that source has been compiled into the app, that Vita modules have been linked or started, or that the game is playable. Encrypted SELF/PFS content is reported and stopped rather than decrypted or bypassed.

## Recompiler foundation

The first integration uses [sp00nznet/vitarecomp](https://github.com/sp00nznet/vitarecomp) as an external, pinned build dependency.

Pinned revision: `6ed4a5c59045706292c8ec03dfe5207ecc4033a4`.

CI fetches and builds that revision, runs its synthetic tests, emits a small Thumb function to C, executes the generated function on the CI host, and cross-compiles it for Android ARM64.

## Runtime and loader integration

The Android NativeActivity links the pinned `vitarecomp` runtime. Its debug smoke-test APK also contains a generated synthetic Thumb function. On application startup, NativeActivity calls that generated function and checks that it returns `r0 = 42`. This is a real call into generated C code inside the Android shared library, not a guest module boot.

The host also checks the app-private path `<internalDataPath>/vita/eboot.elf` for a **locally supplied, already decrypted ELF32 little-endian ARM module**. If valid, it probes PT_LOAD segments, refuses spans above 256 MiB, reserves guest memory, and copies the segments into that memory. BSS tails are zero-filled and guest memory is released when the activity is destroyed.

The local ELF module is still **not executed**. There is no relocation/import resolution, `module_start` call, Vita kernel/HLE implementation, or GXM renderer. A successful segment load is not evidence that P4G can boot.

CI tests ELF mapping and the generated function with original synthetic fixtures only. No game executable or private data is used.

## Architecture boundary

- Root `CMakeLists.txt`, `runtime/`, and `games/p4g/` are inherited Switch-port architecture. Do not mix Vita code into those targets.
- `vita/` is the isolated Vita Android path.
- The NativeActivity host links the Vita runtime, executes one generated synthetic function, and can map a local ARM ELF into guest memory.
- Switch NVN/Vulkan code is not a substitute for Vita GXM. Any future reuse must be justified API-by-API and checked against licenses.

## Important limitations

- The upstream recompiler is evolving; decoder coverage and runtime/HLE support are incomplete.
- The upstream project does not decrypt retail NoNpDrm executables or derive keys. This project will not add key extraction or decryption bypasses.
- Vita3K-derived GXP/SPIR-V experiments inherited from the Switch project are shader experiments, not CPU recompilation.

## Milestones

### 0. Separate Vita from Switch
- [x] Keep the inherited Switch implementation intact as reference.
- [x] Create a separate `vita/` source/build boundary.
- [x] Keep generated game code, dumps, keys, and local build output out of version control.

### 1. Recompiler CI foundation
- [x] Build the pinned upstream runtime and ARM recompiler.
- [x] Run upstream synthetic parser, decoder, and runtime tests.
- [x] Keep CI independent of P4G files.

### 2. Synthetic recompilation proof
- [x] Generate an original synthetic Thumb function.
- [x] Recompile it to C and verify its behavior on the CI host.
- [x] Cross-compile the generated C/runtime for Android ARM64.
- [ ] Execute the Android binary on a physical device or emulator.

### 3. Vita Android host
- [x] Create an isolated Android NDK NativeActivity host target for `arm64-v8a`.
- [x] Register basic lifecycle, window, and input-queue callbacks.
- [x] Package and verify a signed NativeActivity APK in CI.
- [x] Link the pinned Vita runtime into the Android host.
- [x] Map a synthetic or locally supplied ARM ELF PT_LOAD segments into guest memory.
- [x] Embed and invoke a generated synthetic Thumb function through the guest dispatch table in the Android host.
- [ ] Install the APK and verify the synthetic execution log on a physical device.
- [x] Prepare a local decrypted ELF into generated module C, import stubs, and module_start metadata.
- [x] Link generated module code and import stubs into the Android host; register and dispatch module_start.
- [ ] Implement relocation handling for supported module types and controlled HLE services.

### 4. Persona 4 Golden compatibility
- [ ] Establish the supported Vita executable/module layout using legally obtained local files.
- [x] Measure instruction translation coverage and unresolved imports for the main executable and batch-analyze all inventoried ELF/SELF modules (new pipeline; validate against the user's P4G VPK on-device).\n- [ ] Compile generated game modules to ARM64 shared objects and validate link-time imports.
- [ ] Implement required kernel/HLE services incrementally.
- [ ] Implement the Vita GXM graphics path.
- [ ] Add audio, input, filesystem, and lifecycle compatibility tests.

### 5. Device validation and packaging
- [ ] Build and package an APK through CI.
- [ ] Test on physical Android hardware.
- [ ] Validate GPU, audio, input, performance, and gameplay separately.

## Data and repository hygiene

Never commit game dumps, `eboot.bin`, `.suprx`, VPKs, encryption keys, generated game code, game shaders, or APKs containing game-derived content. Do not upload these files to Actions artifacts. Public CI must use original synthetic fixtures only.
