# Vita → Android: project boundary and roadmap

## Current state

This is a Vita static-recompilation path inside the original P4G Android
launcher, package `io.github.p4grecomp`. The inherited Switch runtime is not
used as a substitute for Vita CPU or GXM support.

**There is no playable P4G build yet.** The repository now has a real module
startup path and a private build route, but the user's game-derived C has not
been compiled into a device-tested P4G library.

## CPU and build architecture

The Vita guest is ARMv7-A / Thumb-2. Android remains an ARM64 host:

```
Vita ELF32 / ARMv7
       |
       v
armrecomp: cover -> funcs -> discover -> emit
       |
       v
generated C + named import symbols
       |
       v
Android NDK / Clang
       |
       v
libp4g.so in the original io.github.p4grecomp APK
```

Changing the APK ABI to `armeabi-v7a` is not the solution. The guest
instruction set and host ABI are separate concerns.

## Main app workflow

1. Import one VPK through the original P4G launcher.
2. The importer checks ZIP paths and size, extracts to staging, reads
   `param.sfo`, identifies `eboot.bin`, and inventories ELF / SELF modules.
3. Batch analysis processes the main executable first, then inventoried
   `.suprx` and `.elf` modules sequentially. Encrypted SELF modules are
   recorded and skipped; this project does not bypass encryption or DRM.
4. Each analyzed module receives its own output folder. `modules.tsv` records
   status, source size, discovered functions, trapped instructions and import
   counts. The combined log is stored under
   `Android/data/io.github.p4grecomp/files/vita/analysis/latest/`.
5. Diagnostic Logs can export generated C, headers, import stubs and manifests.
   Original game binaries and logs are excluded from the source archive.

## Import naming without repeating analysis

The APK bundles the MIT-licensed VitaSDK `db/360` NID map at pinned commit
`c00157c2abd6dfa05c126e7f2f4efb29e8431ba6`. New analysis passes it to
`funcs` and `emit`, allowing known imports to be named
`vita_hle_functionName`.

Older analysis output may still contain `vita_hle_nid_XXXXXXXX` symbols. The
**Pulihkan nama import tanpa analisis ulang** action runs only `armrecomp funcs`
for existing ELF modules and renames uniquely resolved symbols in generated C
and import stub files. It does not repeat `cover`, `discover`, or `emit`.
Ambiguous or unresolved NIDs remain numeric to avoid incorrect symbol binding.

The exporter also backfills `vita_module_config.h` from the existing
`eboot.elf`, including the parsed `module_start` address and `.init_array`
metadata. This does not require rerunning the full analyzer.

## Runtime bring-up path

The private build path in [vita/README.md](../vita/README.md) compiles the local
module C and import stubs into `libp4g.so` in the original
`io.github.p4grecomp` package. The public CI build uses only synthetic modules;
no P4G-derived source or binary is uploaded.

The Android host currently:

- maps ELF32 ARM PT_LOAD segments into guest memory;
- reserves a 192 MiB guest heap and 8 MiB guest stack beyond the loaded segments;
- initializes the upstream SceLibc bump allocator and guest stack pointer;
- registers the generated dispatch table;
- runs the parsed `.init_array` constructors in order;
- calls the parsed `module_start` entry with zero-initialized arguments;
- links the runtime archive before generated import trap defaults, so existing
  HLE implementations such as the upstream SceLibc subset win over traps.

CI includes a synthetic duplicate `vita_hle_malloc` trap stub to verify that
the real runtime HLE implementation wins at link time. This is a link-order
regression test, not a P4G boot test.

## Remaining runtime work

- **Multi-module loading:** the analyzer inventories and translates modules,
  but complete runtime loading, relocation, dependency ordering and unloading
  for the full module set are not implemented.
- **Kernel/HLE:** the upstream runtime provides a limited SceLibc HLE subset.
  A first cooperative SceThreadmgr layer now handles user-thread create/start/
  wait/delete/exit/delay and time queries. Mutexes, semaphores, event flags,
  memory blocks, module services and other imported libraries still need
  implementations based on actual import diagnostics.
- **Graphics:** no Vita GXM renderer or shader/pipeline translation is complete.
  Switch NVN/Vulkan code and Vita3K-derived shader experiments are not evidence
  of a working GXM path.
- **Audio/input:** audio output, controller, touch, timing and lifecycle need
  their own compatibility work.
- **Device validation:** the host and generated game module have not yet been
  booted on the target tablet. A successful CI build does not establish
  performance or compatibility.

The first real `RUNTIME_TRAP` is the next reliable implementation target.
Subsequent failures may be consequences of the first trap, so diagnose the
earliest failure first.

## Milestones

### 0. Separate Vita from Switch
- [x] Keep inherited Switch implementation intact as reference.
- [x] Establish isolated `vita/` source and build boundary.
- [x] Keep game dumps, keys and generated game code out of version control.

### 1. Recompiler and analysis
- [x] Pin and build upstream ARMv7/Thumb-2 recompiler.
- [x] Run upstream synthetic parser, decoder and runtime tests.
- [x] Import and inventory VPK files safely.
- [x] Batch-analyze main ELF and inventoried modules.
- [x] Bundle VitaSDK NID database and recover old import names without full reanalysis.

### 2. Module startup foundation
- [x] Parse `.sce_module_info` and `module_start`.
- [x] Parse `.init_array` and expose constructor metadata.
- [x] Reserve guest heap and stack and initialize SceLibc allocator.
- [x] Add original-launcher private build path for generated module C.
- [x] Add synthetic tests for dispatch and HLE-first link order.
- [ ] Compile the user's real P4G module source and validate the resulting APK.
- [ ] Boot the real module on physical Android hardware and inspect first trap.

### 3. Compatibility
- [x] Add initial SceThreadmgr create/start/wait/delete/exit/delay HLE and a synthetic worker-thread test.
- [ ] Implement mutexes, semaphores, event flags and remaining SceKernel services.
- [ ] Implement remaining firmware imports based on P4G's resolved import list.
- [ ] Add multi-module dependency loading and required relocations.
- [ ] Implement Vita GXM graphics and shader translation.
- [ ] Implement audio, controller, touch, filesystem and lifecycle behavior.

### 4. Gameplay and performance
- [ ] Reach title screen and validate input.
- [ ] Validate save/load, audio and rendering.
- [ ] Profile frame pacing and memory use on target hardware.
- [ ] Establish repeatable gameplay compatibility.

## Repository and data hygiene

Never commit VPKs, `eboot.bin`, SELF/ELF modules, encryption keys, generated
P4G C, import stubs, game shaders, or APKs containing game-derived content.
Public CI must use original synthetic fixtures only.
