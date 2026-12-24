#!/usr/bin/env bash
# Package the isolated NativeActivity host. This does not include or load game data.
set -euo pipefail

if [ "$#" -ne 2 ]; then
    echo "usage: build_apk.sh <libvita_android_host.so> <output.apk>" >&2
    exit 2
fi

root="$(cd "$(dirname "$0")/../.." && pwd)"
so="$(realpath "$1")"
out="$(realpath -m "$2")"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$sdk" ]; then
    echo "ANDROID_HOME or ANDROID_SDK_ROOT must point to the Android SDK" >&2
    exit 2
fi

bt="$sdk/build-tools/35.0.0"
jar="$sdk/platforms/android-35/android.jar"
for tool in "$bt/aapt2" "$bt/zipalign" "$bt/apksigner" "$bt/aapt" "$jar"; do
    test -e "$tool" || { echo "missing Android SDK component: $tool" >&2; exit 1; }
done
test -s "$so"

stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT
mkdir -p "$stage/lib/arm64-v8a" "$(dirname "$out")"
cp "$so" "$stage/lib/arm64-v8a/libvita_android_host.so"

"$bt/aapt2" link \
    -o "$stage/base.apk" \
    -I "$jar" \
    --manifest "$root/vita/android/AndroidManifest.xml" \
    --min-sdk-version 29 \
    --target-sdk-version 35

(
    cd "$stage"
    zip -q -0 base.apk lib/arm64-v8a/libvita_android_host.so
)
"$bt/zipalign" -f -p 4 "$stage/base.apk" "$stage/aligned.apk"

keystore="$stage/debug.keystore"
keytool -genkeypair -noprompt \
    -keystore "$keystore" \
    -storepass android \
    -keypass android \
    -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US"

"$bt/apksigner" sign \
    --ks "$keystore" \
    --ks-key-alias androiddebugkey \
    --ks-pass pass:android \
    --key-pass pass:android \
    --out "$out" "$stage/aligned.apk"
"$bt/apksigner" verify --verbose "$out"

"$bt/aapt" dump badging "$out" | grep -q "package: name='org.thrdchld.vitaandroidhost'"
"$bt/aapt" dump badging "$out" | grep -q "launchable-activity: name='android.app.NativeActivity'"
unzip -l "$out" | grep -q 'lib/arm64-v8a/libvita_android_host.so'
echo "PASS: signed minimal NativeActivity APK: $out"
