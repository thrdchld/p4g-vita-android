# Persona 4 Golden — Vita to Android (experimental)

This repository is an experimental effort to investigate a **native Android port of the PlayStation Vita version** of Persona 4 Golden, using static recompilation and GitHub Actions as the build machine.

**It is not a playable Vita port yet.** The repository was forked from [nxdevxz/p4g-android](https://github.com/nxdevxz/p4g-android), which targets the Nintendo Switch release. The inherited Switch implementation remains as legacy/reference code; its AArch64 NCE and NVN runtime is not the Vita implementation.

## Architecture

The Vita uses an ARMv7-A / Thumb-2 guest CPU. The intended Android pipeline is:

```
Vita ARMv7 / Thumb-2 code
        -> static recompilation to C
        -> Android NDK / Clang
        -> native Android ARM64 (arm64-v8a)
```

The guest instruction set and Android host ABI are different concerns. A 64-bit Android device should run the generated native code as an `arm64-v8a` application; changing the app to `armeabi-v7a` is not the solution to guest ARMv7 instructions.

The initial recompiler foundation uses the external [vitarecomp](https://github.com/sp00nznet/vitarecomp) toolkit at a pinned revision. CI fetches it at a fixed commit and builds the runtime as part of the Android host.

## Current status

- [x] Pinned ARMv7/Thumb-2 recompiler build and upstream synthetic tests in GitHub Actions.
- [x] Synthetic ARM/Thumb → C host execution and Android ARM64 cross-compilation test.
- [x] Isolated Android ARM64 NativeActivity host linked to the Vita runtime.
- [x] Native host maps PT_LOAD segments from a local decrypted ARM ELF into guest memory.
- [x] Synthetic ELF loader test verifies segment bytes and zero-filled BSS.
- [x] Android host embeds and invokes generated synthetic Thumb code (`r0 = 42`) at startup.
- [x] Package a debug APK containing the synthetic execution smoke test.
- [ ] Install the APK and verify the execution log on a physical device.
- [x] Analyze the main executable and every inventoried `.suprx` / `.elf` module sequentially on-device; emit a per-module source tree and TSV manifest (new batch pipeline, pending physical-device rerun).\n- [ ] Compile generated P4G modules into ARM64 shared objects and integrate a relocatable module loader.\n- [ ] Implement Vita module startup, HLE, and GXM rendering.
- [ ] Establish Persona 4 Golden compatibility.

The original P4G app now batch-analyzes the main executable first, then every inventoried `.suprx` and `.elf` candidate. Each accepted module receives its own `cover`, `funcs`, `discover`, and `emit` pass; encrypted SELF modules are recorded and skipped. Outputs stay in app-private storage under `vita/analysis/latest/`, with `modules.tsv` and a combined diagnostic log. This is still source generation, not a P4G runtime: generated game C is not yet compiled into an Android library or executed. The separate NativeActivity remains a synthetic/runtime research host and is not the APK users should install.

## Important boundaries

- The Vita CPU recompiler, Android host, and game-specific HLE/GXM runtime are separate workstreams.
- The inherited Switch NVN/Vulkan runtime and Vita3K-derived shader experiment are not evidence of Vita CPU recompilation.
- The upstream recompiler does not decrypt retail NoNpDrm executables or derive keys. This project will not implement key extraction or decryption bypasses.
- Public CI uses synthetic fixtures only. Game dumps, keys, generated game code, and game-derived assets must remain local and must never be uploaded as workflow artifacts.

## Development plan

See [docs/VITA-ANDROID-ROADMAP.md](docs/VITA-ANDROID-ROADMAP.md) for architecture, limitations, and staged milestones.

See [vita/README.md](vita/README.md) for host build instructions and the local ELF loading boundary.

## License and attribution

The inherited source retains its original license and third-party notices. The external `vitarecomp` dependency retains its own repository and license; it is fetched at a fixed commit for CI. Do not assume that all code in this repository has one uniform license.

Persona 4 Golden, its characters, assets, and trademarks belong to their respective rights holders. This is an unofficial project and is not affiliated with or endorsed by ATLUS, SEGA, Sony, or Nintendo.
