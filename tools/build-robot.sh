#!/usr/bin/env bash
# Build the uinput drag robot (tools/robot.c) as a static aarch64 binary with the local Android NDK.
# Usage: tools/build-robot.sh [out]   (default: tools/robot)
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
NDK="${NDK:-$HOME/Android/Sdk/ndk/$(ls "$HOME/Android/Sdk/ndk" | sort -V | tail -1)}"
CLANG="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/clang"
OUT="$(realpath -m "${1:-$HERE/robot}")"
"$CLANG" --target=aarch64-linux-android35 -static -O2 -Wall -o "$OUT" "$HERE/robot.c"
echo "built $OUT ($(file -b "$OUT" | cut -d, -f1-2))"
