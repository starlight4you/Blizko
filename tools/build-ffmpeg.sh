#!/usr/bin/env bash
# Copyright © 2026 Starlight
# SPDX-License-Identifier: Apache-2.0
# Rebuilds the FFmpeg static libraries (LGPL-2.1+, HEVC and H.264 decoders only) that
# libblizko_decoder.so links into, for the Android ABIs the app ships.
#
# Usage: tools/build-ffmpeg.sh [arm64-v8a] [x86_64]
# Needs: ANDROID_HOME (or ANDROID_SDK_ROOT) with an NDK, curl, tar, make. An NDK version can be
# chosen with ANDROID_NDK_VERSION (default: the newest installed under $ANDROID_HOME/ndk).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$SDK" || ! -d "$SDK/ndk" ]]; then
  echo "Set ANDROID_HOME to an Android SDK that has an NDK installed." >&2
  exit 1
fi
NDK_VERSION="${ANDROID_NDK_VERSION:-$(ls "$SDK/ndk" | sort -V | tail -1)}"
NDK="$SDK/ndk/$NDK_VERSION/toolchains/llvm/prebuilt"
HOST_TOOLCHAIN="$(ls -d "$NDK"/* | head -1)"
BIN="$HOST_TOOLCHAIN/bin"
API=28
FFMPEG_VERSION=7.1
WORK="${TMPDIR:-/tmp}/blizko-ffmpeg-build"
ABIS=("$@")
if [[ ${#ABIS[@]} -eq 0 ]]; then ABIS=(arm64-v8a x86_64); fi

mkdir -p "$WORK"
cd "$WORK"
if [[ ! -f "ffmpeg-$FFMPEG_VERSION.tar.xz" ]]; then
  curl -L --fail --retry 3 -o "ffmpeg-$FFMPEG_VERSION.tar.xz" \
    "https://ffmpeg.org/releases/ffmpeg-$FFMPEG_VERSION.tar.xz"
fi
if [[ ! -d "ffmpeg-$FFMPEG_VERSION" ]]; then
  tar xf "ffmpeg-$FFMPEG_VERSION.tar.xz"
fi

for ABI in "${ABIS[@]}"; do
  case "$ABI" in
    arm64-v8a) ARCH=arm64; CPU=armv8-a; TARGET=aarch64-linux-android;;
    x86_64)    ARCH=x86_64; CPU=x86-64;  TARGET=x86_64-linux-android;;
    *) echo "Unsupported ABI: $ABI" >&2; exit 1;;
  esac
  BUILD="$WORK/build-$ABI"
  OUT="$WORK/out-$ABI"
  rm -rf "$BUILD" "$OUT"
  mkdir -p "$BUILD" "$OUT"
  cd "$BUILD"
  PATH="$BIN:$PATH" "$WORK/ffmpeg-$FFMPEG_VERSION/configure" \
    --prefix="$OUT" \
    --enable-cross-compile --arch="$ARCH" --cpu="$CPU" --target-os=android \
    --cc="$BIN/$TARGET$API-clang" --cxx="$BIN/$TARGET$API-clang++" \
    --ar="$BIN/llvm-ar" --ranlib="$BIN/llvm-ranlib" --strip="$BIN/llvm-strip" --nm="$BIN/llvm-nm" \
    --enable-static --disable-shared --enable-pic --disable-programs --disable-doc --disable-debug \
    --disable-avdevice --disable-avformat --disable-avfilter --disable-postproc --disable-swresample --disable-network \
    --disable-everything --enable-decoder=hevc,h264 --enable-parser=hevc,h264 \
    --disable-gpl --disable-nonfree --disable-version3 --disable-symver \
    --extra-cflags="-O3 -fPIC -DANDROID -ffunction-sections -fdata-sections -fno-math-errno" \
    --extra-ldflags="-Wl,--gc-sections" > configure.log 2>&1
  make -j"$(sysctl -n hw.ncpu 2>/dev/null || nproc)" > build.log 2>&1
  make install > install.log 2>&1
  DEST="$ROOT/app/src/main/cpp/ffmpeg/$ABI"
  rm -rf "$DEST"
  mkdir -p "$DEST/lib"
  cp -R "$OUT/include" "$DEST/"
  cp "$OUT/lib/libavcodec.a" "$OUT/lib/libavutil.a" "$OUT/lib/libswscale.a" "$DEST/lib/"
  echo "Installed FFmpeg $FFMPEG_VERSION for $ABI into $DEST"
done
cp "$WORK/ffmpeg-$FFMPEG_VERSION/COPYING.LGPLv2.1" "$ROOT/app/src/main/cpp/ffmpeg/COPYING.LGPLv2.1"
