# Vita Android bring-up

This path adapts the existing **P4G Android launcher** to load a Vita static
recompilation. The user-facing package remains `io.github.p4grecomp`; the
separate `org.thrdchld.vitaandroidhost` APK is a synthetic CI test target only
and must not be installed as the game launcher.

## Current pipeline

- The original launcher imports the VPK and stores its game files under its
  app-specific `files/vita/game` directory.
- Batch analysis handles the main executable and inventoried `.suprx`/`.elf`
  modules sequentially. It extracts plaintext SELF modules only; encrypted
  retail modules are skipped rather than bypassed.
- The APK bundles the MIT-licensed VitaSDK `db/360` NID map at pinned commit
  `c00157c2abd6dfa05c126e7f2f4efb29e8431ba6`. `funcs` and `emit` use it so
  known firmware imports receive names such as `vita_hle_memcpy`.
- The original launcher APK includes an ARM64 TinyCC compiler and a versioned
  private bundle of TinyCC, Android NDK, and Vita runtime headers. It does not
  include P4G-derived C code.
- When Play is pressed, the app splits the existing generated C into bounded
  1,000-function units, installs the compiler headers into app storage, and
  compiles each unit to an ARM64 object on-device. TinyCC then links the
  dispatch table and filtered import stubs in memory and retains the compiler
  state while guest code executes.
- Implemented HLE functions win during import resolution; only imports without
  a host implementation retain named trap stubs. The runtime writes
  `vita_hle_coverage.tsv` beside the analyzed module.
- The host reserves the ELF segment span plus a 256 MiB guest heap and 8 MiB
  guest stack, initializes the SceLibc allocator and ARM stack pointer, runs
  the ELF's `.init_array` constructors, then enters `module_start`.
- Initial SceSysmem HLE allocates memory blocks from a dedicated guest arena,
  supports base/range/info queries and coalesces freed ranges. Ordinary SceLibc
  malloc remains bump-allocated. Host tests cover memory-block reuse.
- Initial SceThreadMgr HLE supports guest thread create/start/exit/wait, thread
  information queries, delays, mutexes, semaphores and event flags. Thread
  teardown destroys synchronization objects only after guest workers finish.
- Initial SceIo HLE maps app0, ux0, savedata0, temp0 and cache0 and supports
  file read/write/seek/stat, directory enumeration, directory creation/removal,
  file rename/removal, and descriptor sync. These are compatibility
  foundations, not a complete Vita filesystem implementation.
- ELF mapping and `module_start` execute on a dedicated host worker, not the
  Android UI thread. Teardown retains guest memory while initialization or
  guest workers are still active, avoiding use-after-free.
- The launcher enables **Play** only when the original package contains the
  Vita host library and the analyzed `eboot.elf`, generated C, module config,
  and import stubs are present. Before starting the native activity, it
  verifies/splits the generated source and installs the TinyCC header bundle.

## Existing analysis: resolve import names without repeating discovery

An older analysis may have generated numeric symbols such as
`vita_hle_nid_XXXXXXXX` before the NID database was bundled. The
**Pulihkan nama import tanpa analisis ulang** action runs only `armrecomp funcs`
for each existing module and safely renames uniquely resolved symbols in the
already-generated C and import stubs. It does not rerun `cover`, `discover`,
or `emit`.

The source exporter also creates `vita_module_config.h` from the already
extracted `eboot.elf` when that header is missing. It adds `imports.tsv` by
reading the existing import stubs, so the firmware API inventory can be reviewed
without rerunning analysis or sharing the full C bundle.

## Default on-device recompilation path

The normal workflow does not require exporting the generated C or building a
new APK for every game-source update:

1. Import the VPK and run the analysis once in the original launcher.
2. The analysis output remains under
   `Android/data/io.github.p4grecomp/files/vita/analysis/latest/`.
3. Press **Play**. The app validates the module metadata, creates the bounded
   source units, and installs the pinned compiler/header bundle if needed.
4. The native worker maps `eboot.elf`, allocates guest memory, compiles the
   generated C with ARM64 TinyCC, resolves implemented HLE functions, retains
   fallback traps for missing imports, registers the dispatch table, and calls
   `module_start`.
5. If startup stops, use Diagnostic Logs to export the runtime logcat snapshot,
   `latest.log`, generated sources, import coverage, and module manifests.
   This export does not rerun VPK analysis and excludes original game binaries.

The APK build itself is public and contains no game-derived code. Public CI
uses synthetic fixtures only. The target is the original package
`io.github.p4grecomp`, not the synthetic NativeActivity test package.

## Optional private build of the original launcher with a game module

For offline experiments, the private build path can still compile a local
analysis into `libp4g.so`. The directory must contain:

- `recomp_funcs.c`
- `vita_module_config.h`
- `recomp_funcs_imports/`

Keep the matching analyzed `eboot.elf` in the app's existing data directory:
`Android/data/io.github.p4grecomp/files/vita/analysis/latest/eboot.elf`.

With Android SDK/NDK and the pinned `vitarecomp` checkout available locally:

```sh
VITARECOMP_SOURCE_DIR=/path/to/vitarecomp \
VITA_GAME_MODULE_DIR=/path/to/exported/analysis/latest \
bash android/build_apk.sh --game p4g
```

Do not set `LAUNCHER_ONLY=1` for this build. The script splits the large
generated C file into bounded translation units, audits imports, builds the
Vita host and packages it as `lib/arm64-v8a/libp4g.so` in the original
`io.github.p4grecomp` APK. Keep generated C and the resulting game-specific
APK private; never upload them to this public repository or its CI.

A successful build is not proof of playability. The current runtime starts
only the main analyzed module; dynamic loading of all dependent modules,
complete HLE coverage, Vita GXM graphics, audio, and full input behavior are
still incomplete. The first real-device boot attempt is intended to reveal
the earliest concrete runtime trap, not to claim a playable game.
 
## Synthetic CI target

CI also builds a separate synthetic-only NativeActivity APK to test generated
Thumb dispatch and HLE link ordering. Its package is
`org.thrdchld.vitaandroidhost`; it contains no P4G code and is **not** the
application to install for playing P4G.

## References

- [sp00nznet/vitarecomp](https://github.com/sp00nznet/vitarecomp), pinned
  runtime/recompiler source.
- [vitasdk/vita-headers](https://github.com/vitasdk/vita-headers), pinned
  MIT-licensed NID database.
- [Vita HLE design notes](https://github.com/sp00nznet/vitarecomp/blob/6ed4a5c59045706292c8ec03dfe5207ecc4033a4/docs/HLE.md).


## Persistent APK signing

GitHub-hosted runners do not guarantee that a debug signing key survives between
builds. To make a new APK install over an already-installed build, create one
private keystore and configure these repository Actions secrets:
`P4G_SIGNING_KEYSTORE_B64`, `P4G_SIGNING_KEYSTORE_PASSWORD`,
`P4G_SIGNING_KEY_ALIAS`, and `P4G_SIGNING_KEY_PASSWORD`. The workflow uses
that key when present; otherwise it falls back to the temporary runner debug
key. Never commit the keystore or its passwords. A key change still requires a
one-time reinstall, so back up the app's `files/vita` directory before
migrating an existing installation.
