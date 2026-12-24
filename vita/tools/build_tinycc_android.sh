#!/usr/bin/env bash
# Build the pinned TinyCC ARM64 in-process compiler for Android.
set -euo pipefail
if [ "$#" -ne 4 ]; then
  echo "usage: $0 <tinycc-source> <android-ndk> <build-dir> <output-dir>" >&2
  exit 2
fi
src="$(cd "$1" && pwd)"
ndk="$(cd "$2" && pwd)"
build="$3"
out="$4"
host="$(uname -s | tr '[:upper:]' '[:lower:]')-x86_64"
tool="$ndk/toolchains/llvm/prebuilt/$host/bin"
test -f "$src/meson.build"
test -x "$tool/aarch64-linux-android29-clang"
command -v meson >/dev/null
command -v ninja >/dev/null
rm -rf "$build"
mkdir -p "$build" "$out"
cat > "$build/android-aarch64.ini" <<EOF
[binaries]
c = '$tool/aarch64-linux-android29-clang'
ar = '$tool/llvm-ar'
strip = '$tool/llvm-strip'
[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'aarch64'
endian = 'little'
[properties]
sys_root = '$ndk/toolchains/llvm/prebuilt/$host/sysroot'
needs_exe_wrapper = true
[built-in options]
c_args = ['--target=aarch64-linux-android29']
c_link_args = ['--target=aarch64-linux-android29']
EOF
meson setup "$build" "$src" --cross-file "$build/android-aarch64.ini" \
  --buildtype=release -Ddefault_library=static --prefix="$out/install"
ninja -C "$build"
archive="$(find "$build" -name libtcc.a -type f -print -quit)"
test -s "$archive"
"$tool/llvm-ar" t "$archive" | grep -q 'arm64-gen'
cp "$archive" "$out/libtcc.a"
cp "$src/libtcc.h" "$out/libtcc.h"
cp "$build/config.h" "$out/config.h"
echo "TinyCC ARM64 Android library: $out/libtcc.a"
