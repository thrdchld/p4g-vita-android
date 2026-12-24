# Persona 4 Golden — Vita to Android (experimental)

This repository is an experimental effort to run the **PlayStation Vita release**
of Persona 4 Golden on Android through ARMv7/Thumb-2 static recompilation.

**It is not a playable port yet.** The inherited Android project targets the
Nintendo Switch release. Its NVN/NCE runtime is legacy/reference code, not the
Vita implementation.

## Architecture

```
Vita ARMv7-A / Thumb-2 ELF
        -> armrecomp static translation
        -> generated C + Vita import symbols
        -> Android NDK / Clang
        -> ARM64 shared library in the original P4G app
```

The Android app remains `io.github.p4grecomp`. It is not necessary or correct
to install the separate synthetic NativeActivity test package.

## Implemented foundation

- [x] VPK import, safe extraction, executable discovery and module inventory.
- [x] Sequential analysis of the main executable and inventoried `.suprx` /
  `.elf` modules, with per-module source trees and `modules.tsv`.
- [x] Pinned `sp00nznet/vitarecomp` integration and VitaSDK 3.60 NID database.
- [x] Named import generation and HLE-first static link order, so implemented
  runtime functions take precedence over fallback trap stubs.
- [x] Recovery of NID names from an existing analysis without repeating
  `cover`, `discover`, or `emit`.
- [x] ELF module metadata extraction: `module_start` and `.init_array`.
- [x] Android host path for guest PT_LOAD mapping, 256 MiB heap, 8 MiB stack,
  SceLibc allocator initialization, static constructors and `module_start`.
- [x] Private build path that compiles local generated C into `libp4g.so` in
  the **original P4G launcher package**.
- [x] Initial SceSysmem memory-block allocation, base/range lookup, info and
  free-memory query HLE, with host-side regression coverage.
- [x] Synthetic CI coverage for ARM/Thumb dispatch, module packaging and HLE
  symbol precedence.

## Not implemented or not validated yet

- Real P4G-generated C has not yet been compiled and booted on the target tablet.
- The current host reserves a 256 MiB guest heap and 8 MiB stack. Initial
SceSysmem HLE allocates from a reusable arena and coalesces freed memory-block
ranges; ordinary SceLibc malloc remains bump-allocated. The host handles the
main executable path; full multi-module loading,
  Vita relocation support and broad firmware/HLE coverage remain incomplete.
- Basic SceThreadmgr thread/synchronization and SceSysmem HLE exist, but full
  kernel services, GXM rendering, audio, controller, touch and lifecycle
  behavior are not complete.
- No physical-device boot or gameplay test has established compatibility.

A successful C translation, Android link, ELF load, or synthetic smoke test is
not proof that Persona 4 Golden is playable. The first real boot may stop at an
unsupported instruction or firmware import. That trap and its surrounding log
will define the next implementation task.

## Build and data boundaries

Public CI uses synthetic fixtures only. P4G dumps, keys, generated game C,
import stubs and APKs containing game-derived code must remain private and must
not be uploaded to this repository or its Actions artifacts.

See [vita/README.md](vita/README.md) for the original-launcher build path and
the existing-analysis import resolver. See
[docs/VITA-ANDROID-ROADMAP.md](docs/VITA-ANDROID-ROADMAP.md) for the staged
technical roadmap.

## License and attribution

The inherited source retains its original license and third-party notices.
The external `vitarecomp` dependency retains its own license and is fetched at
a fixed commit. VitaSDK's NID database is MIT-licensed. Do not assume that all
code in this repository has one uniform license.

Persona 4 Golden, its characters, assets and trademarks belong to their
respective rights holders. This is an unofficial project and is not affiliated
with or endorsed by ATLUS, SEGA, Sony or Nintendo.
