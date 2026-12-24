#!/usr/bin/env bash
# Build a game's Android APK on macOS/Linux (the same steps as build_apk.ps1): cmake (NDK) -> lib<game>.so -> aapt2 ->
# zipalign -> apksigner. Needs the Android SDK (ANDROID_HOME, default ~/Library/Android/sdk) with NDK 28.2 and
# build-tools 35, Vulkan headers (VULKAN_SDK with Include/, e.g. $(brew --prefix vulkan-headers)), cmake and ninja.
# Usage: android/build_apk.sh [--game <game>] [--install]     (game: a folder under games/, default hades)
#
# A game with android/<game>/AndroidManifest.xml (wonder) gets its launcher: the Java in android/<game>/java (javac + d8),
# res/, assets/, the on-device importer android/<game>/importer -> libnximport.so, and the translated shaders
# (private/<game>/spirv -> assets/spirv.zip) in the APK. LAUNCHER_ONLY=1 builds without lib<game>.so (the UI and the
# import can be tried, Play cannot start the game). The APK carries shaders derived from the player's dump: for private
# use only. No game data, keys or dump content goes into it.
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
game=hades
install=0
while [ $# -gt 0 ]; do
    case "$1" in
        --game) game="$2"; shift 2 ;;
        --install) install=1; shift ;;
        *) echo "unknown argument: $1" >&2; exit 2 ;;
    esac
done
# Hades keeps the layout from before there were other games (private/apk, private/ba).
if [ "$game" = hades ]; then priv="$root/private"; else priv="$root/private/$game"; fi
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
ndk="$sdk/ndk/28.2.13676358"
bt="$sdk/build-tools/35.0.0"
jar="$sdk/platforms/android-35/android.jar"
out="$priv/apk"
build="$priv/ba"
host="$(uname -s | tr '[:upper:]' '[:lower:]')-x86_64"
export VULKAN_SDK="${VULKAN_SDK:-$(brew --prefix vulkan-headers 2>/dev/null || true)}"

launcher=0
la=""
if [ -f "$root/games/$game/AndroidManifest.xml" ]; then
    launcher=1
    la="$root/games/$game"
elif [ -f "$root/android/$game/AndroidManifest.xml" ]; then
    launcher=1
    la="$root/android/$game"
fi
vita_module=0
vita_host_only=0
if [ "$game" = p4g ] && [ -n "${VITA_GAME_MODULE_DIR:-}" ]; then
    vita_module=1
    skip_native=0
elif [ "$game" = p4g ] && [ "${VITA_HOST_ONLY:-0}" = 1 ]; then
    vita_host_only=1
    skip_native=1
elif [ "$launcher" = 1 ] && [ "${LAUNCHER_ONLY:-0}" = 1 ]; then
    echo "LAUNCHER_ONLY: no game library (Play will not start the game)"
    skip_native=1
else
    skip_native=0
fi
if [ "$skip_native" = 0 ] && [ "$vita_module" = 0 ] && [ ! -f "$build/build.ninja" ]; then
    cmake -S "$root" -B "$build" -G Ninja -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 -DANDROID_STL=c++_static -DNX_GAME="$game"
fi
if [ "$skip_native" = 0 ] && [ "$vita_module" = 0 ]; then cmake --build "$build" --target "$game"; fi

rm -rf "$out"
mkdir -p "$out/lib/arm64-v8a"
if [ "$game" = "p4g" ]; then
    : "${VITARECOMP_SOURCE_DIR:?VITARECOMP_SOURCE_DIR must point to the pinned vitarecomp checkout}"
    cmake -S "$root/vita" -B "$priv/vita-cli-build" \
        -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 \
        -DVITARECOMP_SOURCE_DIR="$VITARECOMP_SOURCE_DIR" \
        -DCMAKE_BUILD_TYPE=Release
    cmake --build "$priv/vita-cli-build" --target vita_recomp_cli --parallel 2
    test -s "$priv/vita-cli-build/libvita_recomp_cli.so"
    "$ndk/toolchains/llvm/prebuilt/$host/bin/llvm-strip" --strip-unneeded \
        -o "$out/lib/arm64-v8a/libvita_recomp_cli.so" "$priv/vita-cli-build/libvita_recomp_cli.so"
fi

if [ "$game" = "p4g" ] && [ -n "${VITA_TCC_SOURCE_DIR:-}" ]; then
    python3 -m pip install --user meson ninja
    export PATH="$HOME/.local/bin:$PATH"
    bash "$root/vita/tools/build_tinycc_android.sh" \
        "$VITA_TCC_SOURCE_DIR" "$ndk" "$priv/tinycc-android-build" "$priv/tinycc-android"
    export VITA_TCC_LIBRARY="$priv/tinycc-android/libtcc.a"
    export VITA_TCC_INCLUDE_DIR="$priv/tinycc-android"
fi

if [ "$game" = "p4g" ] && [ "$vita_host_only" = 1 ]; then
    : "${VITARECOMP_SOURCE_DIR:?VITARECOMP_SOURCE_DIR must point to the pinned vitarecomp checkout}"
    cmake -S "$root/vita" -B "$priv/vita-host-build" \
        -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 \
        -DVITARECOMP_SOURCE_DIR="$VITARECOMP_SOURCE_DIR" \
        -DVITA_TCC_LIBRARY="${VITA_TCC_LIBRARY:-}" \
        -DVITA_TCC_INCLUDE_DIR="${VITA_TCC_INCLUDE_DIR:-}" \
        -DCMAKE_BUILD_TYPE=Release
    cmake --build "$priv/vita-host-build" --target vita_android_host --parallel 2
    test -s "$priv/vita-host-build/libvita_android_host.so"
    "$ndk/toolchains/llvm/prebuilt/$host/bin/llvm-strip" --strip-unneeded \
        -o "$out/lib/arm64-v8a/libp4g.so" "$priv/vita-host-build/libvita_android_host.so"
    if [ -n "${VITA_TCC_LIBRARY:-}" ]; then
        nm="$ndk/toolchains/llvm/prebuilt/$host/bin/llvm-nm"
        exports="$priv/vita-host-exports.txt"
        echo "Inspecting dynamic exports required by the in-process TinyCC linker."
        "$nm" -D --defined-only "$out/lib/arm64-v8a/libp4g.so" > "$exports"
        for symbol in vita_read32 vita_write32 vita_trap_import \
                      vita_hle_sceKernelCreateThread vita_hle_sceIoOpen \
                      vita_hle_sceIoRead vita_hle_sceIoWrite vita_hle_sceIoClose \
                      vita_hle_sceIoLseek vita_hle_sceIoLseek32 vita_hle_sceIoGetstat vita_hle_sceIoDopen \
                      vita_hle_sceIoDread vita_hle_sceIoDclose vita_hle_sceIoMkdir \
                      vita_hle_sceIoRmdir vita_hle_sceIoRemove vita_hle_sceIoRename \
                      vita_hle_sceIoGetstatByFd vita_hle_sceIoSync vita_hle_sceIoSyncByFd vita_hle_malloc vita_hle_free \
                      vita_hle___cxa_atexit vita_hle___cxa_guard_acquire \
                      vita_tcc_compile_module vita_dispatch_init r0 sp flag_n; do
            if ! grep -q "$symbol" "$exports"; then
                echo "ERROR: required dynamic symbol is missing: $symbol" >&2
                grep -E 'vita_(read|write|dispatch|trap|hle|tcc)' "$exports" | head -80 >&2 || true
                exit 1
            fi
        done
        echo "PASS: TinyCC can resolve exported Vita CPU state, dispatcher, memory, HLE and compiler symbols."
    fi
fi

if [ "$vita_module" = 1 ]; then
    : "${VITARECOMP_SOURCE_DIR:?VITARECOMP_SOURCE_DIR must point to the pinned vitarecomp checkout}"
    test -f "$VITA_GAME_MODULE_DIR/recomp_funcs.c"
    test -f "$VITA_GAME_MODULE_DIR/vita_module_config.h"
    test -d "$VITA_GAME_MODULE_DIR/recomp_funcs_imports"
    python3 "$root/vita/tools/split_recomp.py" "$VITA_GAME_MODULE_DIR"
    python3 "$root/vita/tools/audit_imports.py" \
        --module-dir "$VITA_GAME_MODULE_DIR" \
        --source-dir "$root/vita/android/host" \
        --source-dir "$VITARECOMP_SOURCE_DIR/src"

    cmake -S "$root/vita" -B "$priv/vita-game-build" \
        -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 \
        -DVITARECOMP_SOURCE_DIR="$VITARECOMP_SOURCE_DIR" \
        -DVITA_RECOMP_MODULE_DIR="$VITA_GAME_MODULE_DIR" \
        -DVITA_TCC_LIBRARY="${VITA_TCC_LIBRARY:-}" \
        -DVITA_TCC_INCLUDE_DIR="${VITA_TCC_INCLUDE_DIR:-}" \
        -DVITA_ENABLE_SYNTHETIC_SMOKE="${VITA_ENABLE_SYNTHETIC_SMOKE:-OFF}" \
        -DCMAKE_BUILD_TYPE=Release
    cmake --build "$priv/vita-game-build" --target vita_android_host --parallel 2
    test -s "$priv/vita-game-build/libvita_android_host.so"
    "$ndk/toolchains/llvm/prebuilt/$host/bin/llvm-strip" --strip-unneeded \
        -o "$out/lib/arm64-v8a/libp4g.so" "$priv/vita-game-build/libvita_android_host.so"
elif [ "$skip_native" = 0 ]; then
    "$ndk/toolchains/llvm/prebuilt/$host/bin/llvm-strip" --strip-unneeded -o "$out/lib/arm64-v8a/lib$game.so" "$build/lib$game.so"
fi

if [ "$launcher" = 1 ]; then
    llvm="$ndk/toolchains/llvm/prebuilt/$host/bin"
    pkg="$(sed -n 's/.*package="\([^"]*\)".*/\1/p' "$la/AndroidManifest.xml" | head -n 1)"
    [ -n "$pkg" ] || { echo "Could not read package name from $la/AndroidManifest.xml" >&2; exit 1; }
    st="$out/stage"
    mkdir -p "$st/gen" "$st/classes" "$st/assets"
    if [ "$game" = "p4g" ] && [ -n "${VITA_NID_DB_DIR:-}" ]; then
        python3 -I - "$VITA_NID_DB_DIR" "$st/assets/vita-nids-360.zip" <<'PY'
import pathlib, sys, zipfile
src, dst = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
files = sorted(p for p in src.iterdir() if p.is_file() and p.suffix == ".yml")
if len(files) < 100:
    raise SystemExit(f"Vita NID database is incomplete: {len(files)} YAML files")
with zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
    for path in files:
        archive.write(path, path.name)
print(f"Packaged VitaSDK NID database: {len(files)} YAML files, {dst.stat().st_size} bytes")
PY
    fi
    # Vita launcher-only builds deliberately omit the Switch NSP/XCI importer.
    if [ "$skip_native" = 0 ] && [ -f "$la/importer/nximport_jni.cpp" ]; then
        "$llvm/clang++" --target=aarch64-linux-android30 -std=c++17 -O2 -fPIC -shared -static-libstdc++ \
            -fvisibility=hidden -Wl,-z,max-page-size=16384 -Wl,--gc-sections -ffunction-sections \
            -o "$out/lib/arm64-v8a/libnximport.so" "$la/importer/nximport_jni.cpp" "$la/importer/nximport.cpp" \
            "$la/importer/nxcrypto.cpp" -llog
        "$llvm/llvm-strip" --strip-unneeded "$out/lib/arm64-v8a/libnximport.so"
    fi
    # Assets are optional for games whose launcher resources live in the shared android/res tree.
    if [ -d "$la/assets" ]; then cp -R "$la/assets/." "$st/assets/"; fi
    if [ "$game" = "p4g" ] && [ -n "${VITA_TCC_SOURCE_DIR:-}" ]; then
        : "${VITARECOMP_SOURCE_DIR:?VITARECOMP_SOURCE_DIR must point to the pinned vitarecomp checkout}"
        python3 -I - "$VITA_TCC_SOURCE_DIR" "$VITARECOMP_SOURCE_DIR/include/vitarecomp" \
    "$ndk/toolchains/llvm/prebuilt/$host/sysroot/usr/include" \
    "$st/assets/p4g-tcc-headers.zip" <<'PY'
import pathlib, sys, zipfile
tcc, vita, android_include, output = map(pathlib.Path, sys.argv[1:])
android_target = android_include / "aarch64-linux-android"
if not (tcc / "include").is_dir() or not (vita / "recomp_rt.h").is_file() or not (android_include / "math.h").is_file():
    raise SystemExit("TinyCC, Vita runtime, or Android NDK headers are incomplete")
output.parent.mkdir(parents=True, exist_ok=True)
with zipfile.ZipFile(output, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
    for path in sorted((tcc / "include").rglob("*")):
        if path.is_file():
            archive.write(path, pathlib.PurePosixPath("tcc/include") / path.relative_to(tcc / "include"))
    archive.write(tcc / "tcclib.h", "tcc/tcclib.h")
    for path in sorted(vita.rglob("*.h")):
        archive.write(path, pathlib.PurePosixPath("vitarecomp") / path.relative_to(vita))
    for path in sorted(android_include.rglob("*")):
        relative = path.relative_to(android_include)
        if path.is_file() and "aarch64-linux-android" not in relative.parts:
            archive.write(path, pathlib.PurePosixPath("tcc/android-include") / relative)
    if android_target.is_dir():
        for path in sorted(android_target.rglob("*")):
            if path.is_file():
                archive.write(path, pathlib.PurePosixPath("tcc/android-target-include") / path.relative_to(android_target))
    archive.writestr("version.txt", "tinycc-257aef9acafb23674d92ddef49299d394ce97740\n")
print(f"Packaged TinyCC/Vita C headers: {output.stat().st_size} bytes")
PY
    fi
    spirv="$priv/spirv"
    if [ -f "$spirv/results.tsv" ]; then
        python3 -I - "$spirv" "$st/assets/spirv.zip" "$st/assets/spirv.id" <<'PY'
import hashlib, os, sys, zipfile
src, dst, idf = sys.argv[1:4]
names = sorted(n for n in os.listdir(src) if n.endswith('.spv') or n == 'results.tsv')
h = hashlib.sha256()
with zipfile.ZipFile(dst, 'w', zipfile.ZIP_DEFLATED, compresslevel=6) as z:
    for n in names:
        data = open(os.path.join(src, n), 'rb').read()
        h.update(n.encode() + b'\0' + data)
        z.writestr(n, data)
open(idf, 'w').write(h.hexdigest()[:16] + '\n')
print(f'spirv.zip: {len(names)} files, {os.path.getsize(dst) / 1e6:.1f} MB, id {h.hexdigest()[:16]}')
PY
    elif [ "$game" = "p4g" ] && { [ "$vita_host_only" = 1 ] || [ "$vita_module" = 1 ]; }; then
        echo "INFO: NVN SPIR-V shaders are not part of the Vita path. Vita GXM-to-Vulkan rendering is not implemented yet; this build targets module execution diagnostics, not visible gameplay."
    else
        echo "WARNING: no $spirv/results.tsv: the NVN game path has no shaders (the game will not start; docs/nvn/TRANSLATOR.md)"
    fi
    resdir="$root/android/res"
    [ -d "$la/res" ] && resdir="$la/res"
    "$bt/aapt2" compile --dir "$resdir" -o "$st/res.zip"
    "$bt/aapt2" link -o "$out/base.apk" -I "$jar" --manifest "$la/AndroidManifest.xml" --java "$st/gen" -A "$st/assets" \
        --min-sdk-version 29 --target-sdk-version 35 "$st/res.zip"
    find "$la/java" "$st/gen" -name '*.java' > "$st/sources.txt"
    javac -nowarn -encoding UTF-8 --release 11 -cp "$jar" -d "$st/classes" @"$st/sources.txt"
    (cd "$st/classes" && find . -name '*.class' > ../classes.txt && "$bt/d8" --release --min-api 29 --lib "$jar" --output .. @../classes.txt)
    (cd "$st" && zip -q -j "$out/base.apk" classes.dex)
    if find "$out/lib" -type f -print -quit | grep -q .; then (cd "$out" && zip -q -r -9 base.apk lib); fi
    "$bt/zipalign" -f -p 4 "$out/base.apk" "$out/aligned.apk"
    if [ -n "${P4G_SIGNING_KEYSTORE:-}" ]; then
        test -f "$P4G_SIGNING_KEYSTORE"
        : "${P4G_SIGNING_KEYSTORE_PASSWORD:?P4G_SIGNING_KEYSTORE_PASSWORD is required with P4G_SIGNING_KEYSTORE}"
        : "${P4G_SIGNING_KEY_ALIAS:?P4G_SIGNING_KEY_ALIAS is required with P4G_SIGNING_KEYSTORE}"
        : "${P4G_SIGNING_KEY_PASSWORD:?P4G_SIGNING_KEY_PASSWORD is required with P4G_SIGNING_KEYSTORE}"
        "$bt/apksigner" sign --ks "$P4G_SIGNING_KEYSTORE" \
            --ks-pass "pass:$P4G_SIGNING_KEYSTORE_PASSWORD" \
            --key-pass "pass:$P4G_SIGNING_KEY_PASSWORD" \
            --ks-key-alias "$P4G_SIGNING_KEY_ALIAS" \
            --out "$out/$game.apk" "$out/aligned.apk"
    else
        mkdir -p "$HOME/.android"
        if [ ! -f "$HOME/.android/debug.keystore" ]; then
            keytool -genkeypair -noprompt -keystore "$HOME/.android/debug.keystore" -storepass android \
                -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
                -dname "CN=Android Debug,O=Android,C=US"
        fi
        "$bt/apksigner" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android --key-pass pass:android \
            --out "$out/$game.apk" "$out/aligned.apk"
    fi
    "$bt/apksigner" verify "$out/$game.apk"
    echo "APK: $out/$game.apk ($(du -h "$out/$game.apk" | cut -f1))"
    if [ "$install" = 1 ]; then "$sdk/platform-tools/adb" install -r "$out/$game.apk"; fi
    exit 0
fi

"$bt/aapt2" compile --dir "$root/android/res" -o "$out/res.zip"
"$bt/aapt2" link -o "$out/base.apk" -I "$jar" --manifest "$root/games/$game/AndroidManifest.xml" "$out/res.zip"
(cd "$out" && zip -q -9 base.apk "lib/arm64-v8a/lib$game.so")
"$bt/zipalign" -f -p 4 "$out/base.apk" "$out/aligned.apk"
"$bt/apksigner" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android --key-pass pass:android \
    --out "$out/$game.apk" "$out/aligned.apk"
echo "APK: $out/$game.apk ($(du -h "$out/$game.apk" | cut -f1))"

if [ "$install" = 1 ]; then "$sdk/platform-tools/adb" install -r "$out/$game.apk"; fi

        echo "PASS: TinyCC can resolve exported Vita CPU state, dispatcher, memory, HLE and compiler symbols."
    fi
fi

if [ "$vita_module" = 1 ]; then
    : "${VITARECOMP_SOURCE_DIR:?VITARECOMP_SOURCE_DIR must point to the pinned vitarecomp checkout}"
    test -f "$VITA_GAME_MODULE_DIR/recomp_funcs.c"
    test -f "$VITA_GAME_MODULE_DIR/vita_module_config.h"
    test -d "$VITA_GAME_MODULE_DIR/recomp_funcs_imports"
    python3 "$root/vita/tools/split_recomp.py" "$VITA_GAME_MODULE_DIR"
    python3 "$root/vita/tools/audit_imports.py" \
        --module-dir "$VITA_GAME_MODULE_DIR" \
        --source-dir "$root/vita/android/host" \
        --source-dir "$VITARECOMP_SOURCE_DIR/src"

    cmake -S "$root/vita" -B "$priv/vita-game-build" \
        -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 \
        -DVITARECOMP_SOURCE_DIR="$VITARECOMP_SOURCE_DIR" \
        -DVITA_RECOMP_MODULE_DIR="$VITA_GAME_MODULE_DIR" \
        -DVITA_TCC_LIBRARY="${VITA_TCC_LIBRARY:-}" \
        -DVITA_TCC_INCLUDE_DIR="${VITA_TCC_INCLUDE_DIR:-}" \
        -DVITA_ENABLE_SYNTHETIC_SMOKE="${VITA_ENABLE_SYNTHETIC_SMOKE:-OFF}" \
        -DCMAKE_BUILD_TYPE=Release
    cmake --build "$priv/vita-game-build" --target vita_android_host --parallel 2
    test -s "$priv/vita-game-build/libvita_android_host.so"
    "$ndk/toolchains/llvm/prebuilt/$host/bin/llvm-strip" --strip-unneeded \
        -o "$out/lib/arm64-v8a/libp4g.so" "$priv/vita-game-build/libvita_android_host.so"
elif [ "$skip_native" = 0 ]; then
    "$ndk/toolchains/llvm/prebuilt/$host/bin/llvm-strip" --strip-unneeded -o "$out/lib/arm64-v8a/lib$game.so" "$build/lib$game.so"
fi

if [ "$launcher" = 1 ]; then
    llvm="$ndk/toolchains/llvm/prebuilt/$host/bin"
    pkg="$(sed -n 's/.*package="\([^"]*\)".*/\1/p' "$la/AndroidManifest.xml" | head -n 1)"
    [ -n "$pkg" ] || { echo "Could not read package name from $la/AndroidManifest.xml" >&2; exit 1; }
    st="$out/stage"
    mkdir -p "$st/gen" "$st/classes" "$st/assets"
    if [ "$game" = "p4g" ] && [ -n "${VITA_NID_DB_DIR:-}" ]; then
        python3 -I - "$VITA_NID_DB_DIR" "$st/assets/vita-nids-360.zip" <<'PY'
import pathlib, sys, zipfile
src, dst = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
files = sorted(p for p in src.iterdir() if p.is_file() and p.suffix == ".yml")
if len(files) < 100:
    raise SystemExit(f"Vita NID database is incomplete: {len(files)} YAML files")
with zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
    for path in files:
        archive.write(path, path.name)
print(f"Packaged VitaSDK NID database: {len(files)} YAML files, {dst.stat().st_size} bytes")
PY
    fi
    # Vita launcher-only builds deliberately omit the Switch NSP/XCI importer.
    if [ "$skip_native" = 0 ] && [ -f "$la/importer/nximport_jni.cpp" ]; then
        "$llvm/clang++" --target=aarch64-linux-android30 -std=c++17 -O2 -fPIC -shared -static-libstdc++ \
            -fvisibility=hidden -Wl,-z,max-page-size=16384 -Wl,--gc-sections -ffunction-sections \
            -o "$out/lib/arm64-v8a/libnximport.so" "$la/importer/nximport_jni.cpp" "$la/importer/nximport.cpp" \
            "$la/importer/nxcrypto.cpp" -llog
        "$llvm/llvm-strip" --strip-unneeded "$out/lib/arm64-v8a/libnximport.so"
    fi
    # Assets are optional for games whose launcher resources live in the shared android/res tree.
    if [ -d "$la/assets" ]; then cp -R "$la/assets/." "$st/assets/"; fi
    if [ "$game" = "p4g" ] && [ -n "${VITA_TCC_SOURCE_DIR:-}" ]; then
        : "${VITARECOMP_SOURCE_DIR:?VITARECOMP_SOURCE_DIR must point to the pinned vitarecomp checkout}"
        python3 -I - "$VITA_TCC_SOURCE_DIR" "$VITARECOMP_SOURCE_DIR/include/vitarecomp" \
    "$ndk/toolchains/llvm/prebuilt/$host/sysroot/usr/include" \
    "$st/assets/p4g-tcc-headers.zip" <<'PY'
import pathlib, sys, zipfile
tcc, vita, android_include, output = map(pathlib.Path, sys.argv[1:])
android_target = android_include / "aarch64-linux-android"
if not (tcc / "include").is_dir() or not (vita / "recomp_rt.h").is_file() or not (android_include / "math.h").is_file():
    raise SystemExit("TinyCC, Vita runtime, or Android NDK headers are incomplete")
output.parent.mkdir(parents=True, exist_ok=True)
with zipfile.ZipFile(output, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
    for path in sorted((tcc / "include").rglob("*")):
        if path.is_file():
            archive.write(path, pathlib.PurePosixPath("tcc/include") / path.relative_to(tcc / "include"))
    archive.write(tcc / "tcclib.h", "tcc/tcclib.h")
    for path in sorted(vita.rglob("*.h")):
        archive.write(path, pathlib.PurePosixPath("vitarecomp") / path.relative_to(vita))
    for path in sorted(android_include.rglob("*")):
        relative = path.relative_to(android_include)
        if path.is_file() and "aarch64-linux-android" not in relative.parts:
            archive.write(path, pathlib.PurePosixPath("tcc/android-include") / relative)
    if android_target.is_dir():
        for path in sorted(android_target.rglob("*")):
            if path.is_file():
                archive.write(path, pathlib.PurePosixPath("tcc/android-target-include") / path.relative_to(android_target))
    archive.writestr("version.txt", "tinycc-257aef9acafb23674d92ddef49299d394ce97740\n")
print(f"Packaged TinyCC/Vita C headers: {output.stat().st_size} bytes")
PY
    fi
    spirv="$priv/spirv"
    if [ -f "$spirv/results.tsv" ]; then
        python3 -I - "$spirv" "$st/assets/spirv.zip" "$st/assets/spirv.id" <<'PY'
import hashlib, os, sys, zipfile
src, dst, idf = sys.argv[1:4]
names = sorted(n for n in os.listdir(src) if n.endswith('.spv') or n == 'results.tsv')
h = hashlib.sha256()
with zipfile.ZipFile(dst, 'w', zipfile.ZIP_DEFLATED, compresslevel=6) as z:
    for n in names:
        data = open(os.path.join(src, n), 'rb').read()
        h.update(n.encode() + b'\0' + data)
        z.writestr(n, data)
open(idf, 'w').write(h.hexdigest()[:16] + '\n')
print(f'spirv.zip: {len(names)} files, {os.path.getsize(dst) / 1e6:.1f} MB, id {h.hexdigest()[:16]}')
PY
    else
        echo "WARNING: no $spirv/results.tsv: the APK has no shaders (the game will not start; docs/nvn/TRANSLATOR.md)"
    fi
    resdir="$root/android/res"
    [ -d "$la/res" ] && resdir="$la/res"
    "$bt/aapt2" compile --dir "$resdir" -o "$st/res.zip"
    "$bt/aapt2" link -o "$out/base.apk" -I "$jar" --manifest "$la/AndroidManifest.xml" --java "$st/gen" -A "$st/assets" \
        --min-sdk-version 29 --target-sdk-version 35 "$st/res.zip"
    find "$la/java" "$st/gen" -name '*.java' > "$st/sources.txt"
    javac -nowarn -encoding UTF-8 --release 11 -cp "$jar" -d "$st/classes" @"$st/sources.txt"
    (cd "$st/classes" && find . -name '*.class' > ../classes.txt && "$bt/d8" --release --min-api 29 --lib "$jar" --output .. @../classes.txt)
    (cd "$st" && zip -q -j "$out/base.apk" classes.dex)
    if find "$out/lib" -type f -print -quit | grep -q .; then (cd "$out" && zip -q -r -9 base.apk lib); fi
    "$bt/zipalign" -f -p 4 "$out/base.apk" "$out/aligned.apk"
    if [ -n "${P4G_SIGNING_KEYSTORE:-}" ]; then
        test -f "$P4G_SIGNING_KEYSTORE"
        : "${P4G_SIGNING_KEYSTORE_PASSWORD:?P4G_SIGNING_KEYSTORE_PASSWORD is required with P4G_SIGNING_KEYSTORE}"
        : "${P4G_SIGNING_KEY_ALIAS:?P4G_SIGNING_KEY_ALIAS is required with P4G_SIGNING_KEYSTORE}"
        : "${P4G_SIGNING_KEY_PASSWORD:?P4G_SIGNING_KEY_PASSWORD is required with P4G_SIGNING_KEYSTORE}"
        "$bt/apksigner" sign --ks "$P4G_SIGNING_KEYSTORE" \
            --ks-pass "pass:$P4G_SIGNING_KEYSTORE_PASSWORD" \
            --key-pass "pass:$P4G_SIGNING_KEY_PASSWORD" \
            --ks-key-alias "$P4G_SIGNING_KEY_ALIAS" \
            --out "$out/$game.apk" "$out/aligned.apk"
    else
        mkdir -p "$HOME/.android"
        if [ ! -f "$HOME/.android/debug.keystore" ]; then
            keytool -genkeypair -noprompt -keystore "$HOME/.android/debug.keystore" -storepass android \
                -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
                -dname "CN=Android Debug,O=Android,C=US"
        fi
        "$bt/apksigner" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android --key-pass pass:android \
            --out "$out/$game.apk" "$out/aligned.apk"
    fi
    "$bt/apksigner" verify "$out/$game.apk"
    echo "APK: $out/$game.apk ($(du -h "$out/$game.apk" | cut -f1))"
    if [ "$install" = 1 ]; then "$sdk/platform-tools/adb" install -r "$out/$game.apk"; fi
    exit 0
fi

"$bt/aapt2" compile --dir "$root/android/res" -o "$out/res.zip"
"$bt/aapt2" link -o "$out/base.apk" -I "$jar" --manifest "$root/games/$game/AndroidManifest.xml" "$out/res.zip"
(cd "$out" && zip -q -9 base.apk "lib/arm64-v8a/lib$game.so")
"$bt/zipalign" -f -p 4 "$out/base.apk" "$out/aligned.apk"
"$bt/apksigner" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android --key-pass pass:android \
    --out "$out/$game.apk" "$out/aligned.apk"
echo "APK: $out/$game.apk ($(du -h "$out/$game.apk" | cut -f1))"

if [ "$install" = 1 ]; then "$sdk/platform-tools/adb" install -r "$out/$game.apk"; fi
