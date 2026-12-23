#!/usr/bin/env bash
# Copyright © 2026 Starlight
# SPDX-License-Identifier: Apache-2.0
# Rebuilds libblizko_tsnet.so (embedded Tailscale tsnet userspace bridge) and its C header
# for the Android ABIs the app ships.
#
# Usage: tools/build-tailscale.sh [arm64-v8a] [x86_64]
# Needs: go (1.25+), ANDROID_HOME (or ANDROID_SDK_ROOT) with an NDK. An NDK version can be
# chosen with ANDROID_NDK_VERSION (default: 27.3.13750724 or newest installed).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
if [[ -z "$SDK" || ! -d "$SDK/ndk" ]]; then
  echo "Set ANDROID_HOME to an Android SDK that has an NDK installed." >&2
  exit 1
fi
if [[ -n "${ANDROID_NDK_VERSION:-}" ]]; then
  NDK_VERSION="$ANDROID_NDK_VERSION"
elif [[ -d "$SDK/ndk/27.3.13750724" ]]; then
  NDK_VERSION="27.3.13750724"
else
  NDK_VERSION="$(ls "$SDK/ndk" | sort -V | tail -1)"
fi
NDK="$SDK/ndk/$NDK_VERSION/toolchains/llvm/prebuilt"
HOST_TOOLCHAIN="$(ls -d "$NDK"/* | head -1)"
BIN="$HOST_TOOLCHAIN/bin"
API=28

ABIS=("$@")
if [[ ${#ABIS[@]} -eq 0 ]]; then ABIS=(arm64-v8a x86_64); fi

OMIT_TAGS=(
  ts_omit_aws
  ts_omit_bird
  ts_omit_capture
  ts_omit_clientupdate
  ts_omit_cloud
  ts_omit_completion
  ts_omit_dbus
  ts_omit_desktop_sessions
  ts_omit_drive
  ts_omit_iptables
  ts_omit_kube
  ts_omit_linuxdnsfight
  ts_omit_logtail
  ts_omit_netlog
  ts_omit_networkmanager
  ts_omit_portlist
  ts_omit_posture
  ts_omit_qrcodes
  ts_omit_relayserver
  ts_omit_resolved
  ts_omit_sdnotify
  ts_omit_ssh
  ts_omit_synology
  ts_omit_syspolicy
  ts_omit_systray
  ts_omit_taildrop
  ts_omit_tap
  ts_omit_webclient
  ts_omit_webbrowser
)
TAGS="$(IFS=,; echo "${OMIT_TAGS[*]}")"

cd "$ROOT/tailscale-go"
mkdir -p "$ROOT/app/src/main/cpp/tsnet"

for ABI in "${ABIS[@]}"; do
  case "$ABI" in
    arm64-v8a) GOARCH=arm64; TARGET=aarch64-linux-android;;
    x86_64)    GOARCH=amd64; TARGET=x86_64-linux-android;;
    *) echo "Unsupported ABI: $ABI" >&2; exit 1;;
  esac
  DEST="$ROOT/app/src/main/jniLibs/$ABI"
  mkdir -p "$DEST"
  OUT_SO="$DEST/libblizko_tsnet.so"
  echo "Building libblizko_tsnet.so for $ABI ($GOARCH)..."
  CGO_ENABLED=1 \
  GOOS=android \
  GOARCH="$GOARCH" \
  CC="$BIN/${TARGET}${API}-clang" \
  CGO_LDFLAGS="-Wl,-z,max-page-size=16384 -Wl,-soname,libblizko_tsnet.so" \
  go build \
    -buildmode=c-shared \
    -trimpath \
    -tags "$TAGS" \
    -ldflags="-s -w" \
    -o "$OUT_SO" \
    .
  mv "$DEST/libblizko_tsnet.h" "$ROOT/app/src/main/cpp/tsnet/libblizko_tsnet.h"
  ls -lh "$OUT_SO"
done
