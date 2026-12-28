#!/usr/bin/env bash
set -euo pipefail

# Cross-compiles ../smartshare-core for Android arm64-v8a using cargo-ndk and generates UniFFI Kotlin bindings.
# Pass `--all-abis` to also build x86_64 (emulators).
# Defaults CARGO_BUILD_JOBS=2 to stay friendly on low-RAM laptops.

CORE_DIR="$(cd "$(dirname "$0")/../../smartshare-core" && pwd)"
APP_DIR="$(cd "$(dirname "$0")/.." && pwd)"
OUT_DIR="$APP_DIR/app/src/main/jniLibs"
KOTLIN_OUT="$APP_DIR/app/src/main/java"

export CARGO_BUILD_JOBS="${CARGO_BUILD_JOBS:-2}"

ABIS=(-t arm64-v8a)
if [[ "${1:-}" == "--all-abis" ]]; then
  ABIS=(-t arm64-v8a -t x86_64)
fi

mkdir -p "$OUT_DIR"
cargo ndk "${ABIS[@]}" -o "$OUT_DIR" \
  build --manifest-path "$CORE_DIR/Cargo.toml" --features uniffi --release

# Build host cdylib once for uniffi-bindgen metadata extraction, then emit Kotlin bindings.
cargo build --manifest-path "$CORE_DIR/Cargo.toml" --features uniffi --release
cargo run --manifest-path "$CORE_DIR/Cargo.toml" --features uniffi-cli --bin uniffi-bindgen -- \
  generate --library "$CORE_DIR/target/release/libsmartshare_core.so" \
  --language kotlin \
  --out-dir "$KOTLIN_OUT"

echo "Built native libraries into $OUT_DIR and UniFFI bindings into $KOTLIN_OUT"
