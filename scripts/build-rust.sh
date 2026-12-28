#!/usr/bin/env bash
set -euo pipefail

# Cross-compiles ../smartshare-core for Android ABIs using cargo-ndk.
# Requires: Android NDK, `rustup target add aarch64-linux-android x86_64-linux-android`, `cargo install cargo-ndk`.

CORE_DIR="$(cd "$(dirname "$0")/../../smartshare-core" && pwd)"
OUT_DIR="$(cd "$(dirname "$0")/.." && pwd)/app/src/main/jniLibs"

mkdir -p "$OUT_DIR"
cargo ndk -t arm64-v8a -t x86_64 -o "$OUT_DIR" \
  build --manifest-path "$CORE_DIR/Cargo.toml" --release
echo "Built native libraries into $OUT_DIR"
