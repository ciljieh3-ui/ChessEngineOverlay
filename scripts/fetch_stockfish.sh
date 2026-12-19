#!/usr/bin/env bash
set -euo pipefail
if [ -z "${ANDROID_NDK:-}" ]; then
  echo "ANDROID_NDK env var is required"
  echo "Manual steps: install Android NDK, set ANDROID_NDK, re-run."
  exit 1
fi
TAG=sf_17.1
URL=https://github.com/official-stockfish/Stockfish/archive/refs/tags/${TAG}.tar.gz
curl -fL "$URL" -o /tmp/stockfish.tgz
rm -rf /tmp/sf && mkdir -p /tmp/sf
tar -xzf /tmp/stockfish.tgz -C /tmp/sf --strip-components=1
TOOLCHAIN=$(find "$ANDROID_NDK/toolchains/llvm/prebuilt" -maxdepth 1 -type d | tail -1)
export CC="$TOOLCHAIN/bin/aarch64-linux-android26-clang"
export CXX="$TOOLCHAIN/bin/aarch64-linux-android26-clang++"
export EXTRACXXFLAGS="-static-libstdc++"
make -C /tmp/sf/src -j build ARCH=armv8 COMP=ndk OS=Android COMPCXX="$CXX"
OUT=/tmp/sf/src/stockfish
file "$OUT" | grep -q "ARM aarch64"
DEST=app/src/main/jniLibs/arm64-v8a
mkdir -p "$DEST"
cp "$OUT" "$DEST/libstockfish.so"
chmod +x "$DEST/libstockfish.so"
echo "OK: $(ls -l "$DEST/libstockfish.so")"
echo "Fallback: download any trusted arm64 Stockfish binary, rename to libstockfish.so, verify SHA256, place at $DEST."
