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
- The runtime archive is linked before generated import defaults. Implemented
  HLE functions therefore win; only still-unimplemented imports resolve to
  named trap stubs.
- The host reserves the ELF segment span plus a 256 MiB guest heap and 8 MiB
  guest stack, initializes the SceLibc allocator and ARM stack pointer, runs
  the ELF's `.init_array` constructors, then enters `module_start`.
- Initial SceSysmem HLE allocates memory blocks from a dedicated guest arena,
  supports base/range/info queries and coalesces freed ranges. Ordinary SceLibc
  malloc remains bump-allocated. Host tests cover memory-block reuse.
- Initial SceThreadMgr HLE supports guest thread create/start/exit/wait, thread
  information queries, delays, mutexes, semaphores and event flags. Thread
  teardown destroys synchronization objects only after guest workers finish.
- ELF mapping and `module_start` execute on a dedicated host worker, not the
  Android UI thread. Teardown retains guest memory while initialization or
  guest workers are still active, avoiding use-after-free.
- The launcher enables **Play** only when the original package contains the
  Vita host library and the analyzed `eboot.elf` is present.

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

## Private build of the original launcher with the game module

The regular public launcher APK contains the importer and recompiler UI, but
not P4G-derived C code. To build a private APK that includes a particular local
analysis, export the generated source from the app and extract it outside this
repository. The directory must contain:

- `recomp_funcs.c`
- `vita_module_config.h`
- `recomp_funcs_imports/`

Keep the matching analyzed `eboot.elf` in the app's existing data directory:
`Android/data/io.github.p4grecomp/files/vita/analysis/latest/eboot.elf`.

With Android SDK/NDK, the pinned `vitarecomp` checkout, and the VitaSDK NID
database available locally, build the **original P4G package**:

```sh
VITARECOMP_SOURCE_DIR=/path/to/vitarecomp \
VITA_GAME_MODULE_DIR=/path/to/exported/analysis/latest \
VITA_NID_DB_DIR=/path/to/vita-headers/db/360 \
bash android/build_apk.sh --game p4g
```

Do not set `LAUNCHER_ONLY=1` for this build. The script automatically splits
the large generated C file into 1,000-function translation units and keeps the
dispatch table separate, reducing peak compiler memory. It then builds the Vita
host and packages it as `lib/arm64-v8a/libp4g.so` in the existing
`io.github.p4grecomp` APK. It does not create a second game app. The generated
C is game-derived material: keep the export and resulting APK private, and do
not upload them to this public repository or its CI.

The APK build is a diagnostic bring-up, not proof of playability. A successful
compile/link only proves the generated module and host fit together. Missing
instructions, HLE imports, relocations, graphics, audio, or input can still
stop startup. The first `RUNTIME_TRAP` in logcat is the next concrete work item;
later errors after a trap are usually consequences, not independent bugs.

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
