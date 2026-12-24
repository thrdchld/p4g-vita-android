# Vita → Android: project boundary and roadmap

## Current state

This repository began as a fork of [nxdevxz/p4g-android](https://github.com/nxdevxz/p4g-android), an Android port of the Nintendo Switch version of Persona 4 Golden.

That code is **not** a Vita port. Its existing game runtime, generated-code assumptions and graphics path target Switch AArch64/NCE and NVN. They are retained in the repository as legacy/reference material; the Vita path must be developed separately rather than changing the old build's ABI and hoping it becomes compatible.

There is currently no playable Vita build, no P4G Vita CPU recompiler integration, and no Android APK produced by the Vita workflow.

## Correct CPU architecture

The Vita guest CPU is ARMv7-A / Thumb-2. That describes the instructions in the game executable, not the CPU architecture that the Android app must target.

The intended pipeline is:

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

The Android host target should be `arm64-v8a` for modern 64-bit Android devices. Do not select `armeabi-v7a` merely because the Vita guest is ARMv7. The recompiler translates guest instructions; the NDK compiles the translated C for the host.

## Recompiler foundation

The first integration uses [sp00nznet/vitarecomp](https://github.com/sp00nznet/vitarecomp) as an external, pinned build dependency. It is not copied into this repository.

Pinned revision: `6ed4a5c59045706292c8ec03dfe5207ecc4033a4`.

The `Vita ARMv7 recompiler foundation` GitHub Actions workflow:

1. Checks out this repository.
2. Fetches the exact pinned `vitarecomp` revision.
3. Configures and builds its CMake runtime and `armrecomp` executable.
4. Runs its synthetic container, decoder, and runtime test suite with CTest.
5. Verifies that the recompiler executable was produced.\n6. Generates a synthetic Vita ELF containing a tiny Thumb function, runs `armrecomp emit`, compiles and executes the generated C on the host, then cross-compiles it with the Android NDK for `arm64-v8a`.

The upstream test suite uses synthetic fixtures. This keeps game dumps, encrypted executables, keys, and proprietary game assets out of GitHub Actions.

A successful workflow now also proves that the generated synthetic function executes correctly on the CI host, that the recompiler output cross-compiles for Android ARM64, and that the separate NativeActivity host library builds with the expected Android entry point. It does **not** prove that an APK is packaged, that the library runs on a device, that Persona 4 Golden's retail executable can be recompiled, or that the game can boot.

## Important limitations

- The upstream recompiler is still an evolving toolkit. Its README reports remaining runtime/HLE work and incomplete instruction translation.
- The upstream project explicitly does not decrypt retail NoNpDrm executables or derive keys. This project will not add key extraction or decryption bypasses.
- The Vita3K-derived GXP/SPIR-V experiment in the inherited Switch project is a shader experiment, not a Vita CPU recompiler. It is not treated as proof of CPU compatibility.
- Vita graphics and system APIs still need a game-specific host/runtime: kernel services, imports/NIDs, GXM rendering, input, audio, filesystem, and lifecycle.
- Existing Switch NVN/Vulkan code is not a substitute for Vita GXM support. Any reuse must be justified API-by-API and checked against the relevant licenses.

## Milestones

### 0. Separate the Vita path from the inherited Switch port
- Keep the existing Switch implementation intact as legacy/reference code.
- Put Vita-specific code and Android host integration in clearly separated directories.
- Keep generated game code, dumps, keys, and local build output outside version control.

### 1. Recompiler CI foundation
- Build the pinned upstream runtime and ARM recompiler on GitHub Actions.
- Run the upstream synthetic tests on every relevant change.
- Keep this stage independent of any P4G game files.

### 2. End-to-end synthetic recompilation proof
- Add a small, original ARM/Thumb fixture with known expected behavior.
- Recompile it to generated C, compile that C for Android ARM64, and compare its result with a reference execution.
- Upload only the synthetic test artifact/logs, never game-derived material.

### 3. Vita Android host
- Create an Android NDK application target for `arm64-v8a`.
- Link the recompiled code to the Vita runtime.
- Add a minimal host lifecycle and controlled HLE stubs before attempting game-specific services.

### 4. Persona 4 Golden compatibility
- Establish the exact Vita executable/module layout and supported revision using legally obtained local files.
- Measure decoder coverage and unresolved imports before estimating compatibility.
- Implement the required HLE and GXM functionality incrementally, with reproducible tests.

### 5. Device validation and packaging
- Build and package an APK through GitHub Actions.
- Test on physical Android hardware; a successful CI build is not a substitute for GPU, audio, input, performance, and gameplay validation.

## Data and repository hygiene

Never commit game dumps, `eboot.bin`, `.suprx`, VPKs, encryption keys, generated game code, game shaders, or APKs containing game-derived content. Do not upload these files to Actions artifacts. Public CI must use original synthetic fixtures only.
