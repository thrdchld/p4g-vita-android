# Vita → Android: project boundary and roadmap

## Current state

This is a Vita static-recompilation path inside the original P4G Android
launcher, package `io.github.p4grecomp`. The inherited Switch runtime is not
used as a substitute for Vita CPU or GXM support.

**There is no device-verified P4G boot yet.** The public launcher APK now
contains the ARM64 TinyCC compiler, Vita runtime, and a private header bundle.
At Play time the app splits the existing generated C, installs the headers,
maps the original ARM32 ELF, compiles the C in bounded object units, links
imports, and calls the generated `module_start`. The real P4G output has not
yet been compiled and executed on the target tablet.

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
ARM64 TinyCC embedded in libp4g.so
       |
       v
bounded ARM64 object files + dispatch/import link
       |
       v
guest-address dispatch in the original io.github.p4grecomp APK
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

The normal launcher APK contains the ARM64 host and TinyCC compiler, not
game-derived code. At launch, `VitaTccAssets` unpacks a versioned private
header bundle into app storage. A source-shard manifest binds the split files
to the exact generated C size, timestamp, function count and shard count;
stale or incomplete shards are regenerated instead of silently reused. The
native worker preflights the source files, compiles
`recomp_funcs_parts/*.c` into bounded object files, compiles the dispatch
table and filtered import stubs, links them in memory, registers the dispatch
table, and retains the TinyCC state while guest code runs. The
optional private build path in [vita/README.md](../vita/README.md) can still
build a game-specific native library offline. Public CI uses synthetic modules
and synthetic generated C only; no P4G-derived source or binary is uploaded.

The Android host currently:

- maps ELF32 ARM PT_LOAD segments into guest memory;
- reserves a 256 MiB guest heap and 8 MiB guest stack beyond the loaded segments;
- initializes the upstream SceLibc bump allocator and guest stack pointer;
- registers the generated dispatch table;
- validates `module_start`, GP and every non-null `.init_array` constructor
  against the mapped ELF range before guest dispatch;
- runs the parsed `.init_array` constructors in order;
- calls the parsed `module_start` entry with zero-initialized arguments;
- resolves implemented HLE functions before retaining generated fallback
  import traps, and writes `vita_hle_coverage.tsv` for the actual module.

The runtime currently has initial ThreadMgr synchronization primitives,
memory-block services, and app0/ux0/savedata0/temp0/cache0 file I/O. CI
compiles a synthetic 12,000-function module split across 12 object units,
then compiles and executes a separate module emitted by the actual
`armrecomp` pipeline through the same TinyCC linker. It also checks HLE
override versus fallback traps and verifies the Android launcher contains the
ARM64 compiler and headers. These are integration checks, not a real P4G boot
test.

## Remaining runtime work

- **Multi-module loading:** the analyzer inventories and translates modules,
  but complete runtime loading, relocation, dependency ordering and unloading
  for the full module set are not implemented.
- **Kernel/HLE:** initial thread create/start/wait/delete/exit/delay, mutex,
  semaphore, event-flag, memory-block, and file-I/O operations exist. This is
  not full Vita kernel behavior; priority scheduling, callback semantics,
  module services, and other firmware imports still need validation against
  the actual P4G import manifest and first runtime traps.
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
- [x] Package ARM64 TinyCC and a private Vita/Android header bundle in the original launcher.
- [x] Compile/link a 12,000-function synthetic module through the same in-app TCC path.
- [x] Compile and execute C emitted by the actual pinned armrecomp pipeline through the in-app TinyCC linker.
- [x] Validate source-shard manifests and rebuild stale/incomplete generated units.
- [x] Preflight module entry point, GP and constructor addresses against the loaded ELF.
- [ ] Compile the user's existing P4G module source on the target device and verify the first module_start call.
- [ ] Complete one real-device boot attempt and inspect the earliest runtime trap.

### 3. Compatibility
- [x] Add initial SceThreadmgr create/start/wait/delete/exit/delay HLE and a synthetic worker-thread test.
- [x] Add initial mutex, semaphore, event-flag, memory-block, and file-I/O HLE paths.
- [ ] Validate their ABI/semantics against the P4G import manifest and runtime behavior.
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
