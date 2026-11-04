#!/usr/bin/env bash
# Builds libkuantum_ffi.so for Android and generates its Kotlin bindings.
#
#   scripts/build-android.sh [OUT_DIR]      (default: target/android)
#
# Produces OUT_DIR/jniLibs/<abi>/libkuantum_ffi.so and OUT_DIR/kotlin/app/kuantum/crypto/*.kt
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-$ROOT/target/android}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
cd "$ROOT"

# minSdk 26 (Android 8.0). x86_64 is for the emulator.
cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 --platform 26 -o "$OUT/jniLibs" \
    build --release -p kuantum-ffi

# Bindings are generated from an unstripped host build (release builds strip UniFFI metadata).
cargo build -q -p kuantum-ffi
rm -rf "$OUT/kotlin"
cargo run -q -p kuantum-ffi --bin uniffi-bindgen -- generate \
    --library target/debug/libkuantum_ffi.so --language kotlin --out-dir "$OUT/kotlin" --no-format

echo "Native libraries:"; find "$OUT/jniLibs" -name '*.so' -exec ls -lh {} \; | awk '{print "  " $5 "  " $9}'
echo "Kotlin bindings:";  find "$OUT/kotlin" -name '*.kt' | sed 's/^/  /'
