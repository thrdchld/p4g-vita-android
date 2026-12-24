# Vita → Android: project boundary and roadmap

## Current state

This repository began as a fork of [nxdevxz/p4g-android](https://github.com/nxdevxz/p4g-android), an Android port of the Nintendo Switch version of Persona 4 Golden.

That code is **not** a Vita port. Its existing game runtime, generated-code assumptions and graphics path target Switch AArch64/NCE and NVN. They remain as legacy/reference material; the Vita path is developed separately.

There is no playable Vita build and no P4G Vita module loader, HLE implementation, or GXM renderer yet.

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

## Recompiler foundation

The first integration uses [sp00nznet/vitarecomp](https://github.com/sp00nznet/vitarecomp) as an external, pinned build dependency.

Pinned revision: `6ed4a5c59045706292c8ec03dfe5207ecc4033a4`.

The `Vita ARMv7 recompiler foundation` workflow:

1. Fetches and builds the pinned recompiler.
2. Runs the upstream synthetic parser, decoder, and runtime tests.
3. Creates a synthetic Vita ELF with a small Thumb function.
4. Converts that function to C, compiles it, and executes it on the CI host to verify `r0 = 42`.
5. Cross-compiles the generated code and runtime for Android `arm64-v8a`.
6. Builds the separate Vita NativeActivity host shared library and checks its AArch64 architecture and exported entry point.

These tests use original synthetic data only. They do not prove P4G retail executable compatibility, full instruction coverage, APK packaging, or device execution.

## Architecture boundary

- Root `CMakeLists.txt`, `runtime/`, and `games/p4g/` are inherited Switch-port architecture. Do not mix Vita code into those targets.
- `vita/` is the isolated Vita Android path.
- The current `vita_android_host` target is only a NativeActivity lifecycle shell. It logs lifecycle, window, and input-queue events.
- The host does not load Vita modules, link recompiled game code, implement HLE, or render graphics.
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
- [x] Run upstream synthetic tests in CI.
- [x] Keep CI independent of P4G files.

### 2. Synthetic recompilation proof
- [x] Generate an original synthetic Thumb function.
- [x] Recompile it to C and verify its behavior on the CI host.
- [x] Cross-compile the generated C/runtime for Android ARM64.
- [ ] Execute the Android binary on a physical device or emulator.

### 3. Vita Android host
- [x] Create an isolated Android NDK NativeActivity host target for `arm64-v8a`.
- [x] Register basic lifecycle, window, and input-queue callbacks.
- [x] Package and verify a signed minimal NativeActivity APK in CI.\n- [ ] Install it and verify callbacks on a physical device.
- [ ] Connect the recompiler's generated code and runtime.
- [ ] Implement Vita module loading and controlled HLE services.

### 4. Persona 4 Golden compatibility
- [ ] Establish the supported Vita executable/module layout using legally obtained local files.
- [ ] Measure instruction translation coverage and unresolved imports.
- [ ] Implement required kernel/HLE services incrementally.
- [ ] Implement the Vita GXM graphics path.
- [ ] Add audio, input, filesystem, and lifecycle compatibility tests.

### 5. Device validation and packaging
- [ ] Build and package an APK through CI.
- [ ] Test on physical Android hardware.
- [ ] Validate GPU, audio, input, performance, and gameplay separately.

## Data and repository hygiene

Never commit game dumps, `eboot.bin`, `.suprx`, VPKs, encryption keys, generated game code, game shaders, or APKs containing game-derived content. Do not upload these files to Actions artifacts. Public CI must use original synthetic fixtures only.
