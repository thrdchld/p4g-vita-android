# Persona 4 Golden — Vita to Android (experimental)

This repository is an experimental effort to investigate a **native Android port of the PlayStation Vita version** of Persona 4 Golden, using static recompilation and GitHub Actions as the build machine.

**It is not a playable Vita port yet.** The repository was forked from [nxdevxz/p4g-android](https://github.com/nxdevxz/p4g-android), which targets the Nintendo Switch release. The inherited Switch implementation remains in the tree as legacy/reference code; its AArch64 NCE and NVN runtime is not the Vita implementation.

## Architecture

The Vita uses an ARMv7-A / Thumb-2 guest CPU. The intended Android pipeline is:

```
Vita ARMv7 / Thumb-2 code
        -> static recompilation to C
        -> Android NDK / Clang
        -> native Android ARM64 (arm64-v8a)
```

The guest instruction set and Android host ABI are different concerns. A 64-bit Android device should run the generated native code as an `arm64-v8a` application; changing the app to `armeabi-v7a` is not the solution to guest ARMv7 instructions.

The initial recompiler foundation uses the external [vitarecomp](https://github.com/sp00nznet/vitarecomp) toolkit at a pinned revision. Its code is fetched during CI rather than copied into this repository.

## Current status

- [x] Repository fork created.
- [x] Initial source and workflow audit completed.
- [ ] Pinned ARMv7/Thumb-2 recompiler build and synthetic tests in GitHub Actions.
- [ ] End-to-end synthetic ARM/Thumb → C → Android ARM64 execution test.
- [ ] Vita Android host and runtime integration.
- [ ] Persona 4 Golden Vita compatibility work.
- [ ] Physical-device validation and APK packaging.

The CI workflow named **Vita ARMv7 recompiler foundation** builds the pinned toolkit and runs its synthetic test suite. A green run proves only that the toolkit builds and those tests pass. It does not prove that P4G's retail executable is supported or that the game can boot.

## Important boundaries

- The Vita CPU recompiler, Android host, and game-specific HLE/GXM runtime are separate workstreams.
- The inherited Switch NVN/Vulkan runtime and Vita3K-derived shader experiment are not evidence of Vita CPU recompilation.
- The upstream recompiler does not decrypt retail NoNpDrm executables or derive keys. This project will not implement key extraction or decryption bypasses.
- Public CI uses synthetic fixtures only. Game dumps, keys, generated game code, and game-derived assets must remain local and must never be uploaded as workflow artifacts.

## Development plan

See [docs/VITA-ANDROID-ROADMAP.md](docs/VITA-ANDROID-ROADMAP.md) for the architecture, current limitations, and staged milestones.

## License and attribution

The inherited source retains its original license and third-party notices. The external `vitarecomp` dependency retains its own repository and license; it is fetched at a fixed commit for CI. Do not assume that all code in this repository has one uniform license.

Persona 4 Golden, its characters, assets, and trademarks belong to their respective rights holders. This is an unofficial project and is not affiliated with or endorsed by ATLUS, SEGA, Sony, or Nintendo.
