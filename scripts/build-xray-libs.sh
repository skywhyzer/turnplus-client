#!/usr/bin/env bash
# Сборка XTLS/Xray-core (../third_party/xray-core/main) в ELF-бинарники libxray.so
# для Android ABI (arm64-v8a, armeabi-v7a, x86_64).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
XRAY_DIR="${XRAY_DIR:-$(cd "$ROOT_DIR/../third_party/xray-core" && pwd)}"
OUT_BASE="$ROOT_DIR/app/src/main/jniLibs"
API_LEVEL="${API_LEVEL:-29}"

if [[ ! -d "$XRAY_DIR/main" ]]; then
  echo "Xray-core sources not found at $XRAY_DIR" >&2
  exit 1
fi

NDK_DIR="${ANDROID_NDK_HOME:-}"
if [[ -z "$NDK_DIR" && -f "$ROOT_DIR/local.properties" ]]; then
  SDK_DIR="$(grep -E '^sdk\.dir=' "$ROOT_DIR/local.properties" | head -n1 | cut -d= -f2- | sed 's/\\\(.\)/\1/g')"
  if [[ -d "$SDK_DIR/ndk" ]]; then
    NDK_DIR="$(ls -1d "$SDK_DIR/ndk"/* | sort -V | tail -n1)"
  fi
fi
if [[ -z "$NDK_DIR" ]]; then
  echo "ANDROID_NDK_HOME not set and NDK not found in local.properties" >&2
  exit 1
fi

HOST_OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
HOST_ARCH="$(uname -m)"
PREBUILT="$NDK_DIR/toolchains/llvm/prebuilt/${HOST_OS}-${HOST_ARCH}"
if [[ ! -d "$PREBUILT" ]]; then
  PREBUILT="$(ls -1d "$NDK_DIR/toolchains/llvm/prebuilt"/* | head -n1)"
fi

TARGET_ABIS=("${@:-arm64-v8a armeabi-v7a x86_64}")
if [[ $# -eq 0 ]]; then
  TARGET_ABIS=(arm64-v8a armeabi-v7a x86_64)
fi

for ABI in "${TARGET_ABIS[@]}"; do
  GOARM_VAL=""
  case "$ABI" in
    arm64-v8a)   GOARCH=arm64; PREFIX=aarch64-linux-android ;;
    armeabi-v7a) GOARCH=arm;   PREFIX=armv7a-linux-androideabi; GOARM_VAL=7 ;;
    x86_64)      GOARCH=amd64; PREFIX=x86_64-linux-android ;;
    *) echo "Unsupported ABI: $ABI" >&2; exit 1 ;;
  esac

  CC="$PREBUILT/bin/${PREFIX}${API_LEVEL}-clang"
  OUT_DIR="$OUT_BASE/$ABI"
  mkdir -p "$OUT_DIR"
  echo "==> Building $ABI -> $OUT_DIR/libxray.so"
  (
    cd "$XRAY_DIR"
    GOOS=android GOARCH="$GOARCH" GOARM="$GOARM_VAL" CGO_ENABLED=1 CC="$CC" \
      go build -trimpath -ldflags="-s -w -checklinkname=0" -o "$OUT_DIR/libxray.so" ./main
  )
done

echo "Done: $OUT_BASE"
