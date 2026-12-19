#!/usr/bin/env bash
# Builds Stockfish 11 (classical eval, no neural network) for arm64 Android.
# The binary is small (~2 MB), so the APK stays small too.
set -euo pipefail
if [ -z "${ANDROID_NDK:-}" ]; then
  echo "ANDROID_NDK env var is required"
  echo "Manual steps: install Android NDK, set ANDROID_NDK, re-run."
  exit 1
fi
TAG=sf_11
URL=https://github.com/official-stockfish/Stockfish/archive/refs/tags/${TAG}.tar.gz
curl -fL "$URL" -o /tmp/stockfish.tgz
rm -rf /tmp/sf && mkdir -p /tmp/sf
tar -xzf /tmp/stockfish.tgz -C /tmp/sf --strip-components=1
TOOLCHAIN=$(find "$ANDROID_NDK/toolchains/llvm/prebuilt" -maxdepth 1 -mindepth 1 -type d | tail -1)
CXX="$TOOLCHAIN/bin/aarch64-linux-android26-clang++"
if [ ! -x "$CXX" ]; then
  CXX="$TOOLCHAIN/bin/aarch64-linux-android24-clang++"
fi
STRIP="$TOOLCHAIN/bin/llvm-strip"
SRCS="main benchmark bitbase bitboard endgame evaluate material misc movegen movepick pawns position psqt search thread timeman tt uci ucioption syzygy/tbprobe"
COMMON="-std=c++11 -O3 -DNDEBUG -fno-exceptions -fno-rtti -fPIE -Wall -Wno-unused-result -DIS_64BIT -I/tmp/sf/src"
OBJ=/tmp/sfobj
rm -rf "$OBJ" && mkdir -p "$OBJ"
for s in $SRCS; do
  "$CXX" $COMMON -c "/tmp/sf/src/$s.cpp" -o "$OBJ/$(basename "$s").o"
done
"$CXX" $COMMON -pie -static-libstdc++ "$OBJ"/*.o -o /tmp/sf/stockfish -latomic
file /tmp/sf/stockfish | grep -q "ARM aarch64"
if [ -x "$STRIP" ]; then
  "$STRIP" --strip-unneeded /tmp/sf/stockfish || true
fi
DEST=app/src/main/jniLibs/arm64-v8a
mkdir -p "$DEST"
cp /tmp/sf/stockfish "$DEST/libstockfish.so"
chmod +x "$DEST/libstockfish.so"
echo "OK: $(ls -l "$DEST/libstockfish.so")"
