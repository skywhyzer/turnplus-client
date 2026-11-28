#!/usr/bin/env bash
# Сборка WDTT Go-клиента (wdtt-go/) в ELF-бинарники libwdtt.so для Android ABI.
# Бинарник запускается приложением как отдельный процесс (ProcessBuilder из
# nativeLibraryDir) — тот же механизм, что в исходном qWDTT.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GO_DIR="$ROOT_DIR/wdtt-go"
OUT_BASE="$ROOT_DIR/app/src/main/jniLibs"
ABIS="${TARGET_ABIS:-arm64-v8a armeabi-v7a x86_64}"
API_LEVEL="${ANDROID_NATIVE_API_LEVEL:-29}"

case "$(uname -s)" in
  Linux*)  HOST_TAG="linux-x86_64" ;;
  Darwin*) HOST_TAG="darwin-x86_64" ;;
  *) echo "Unsupported host: $(uname -s)" >&2; exit 1 ;;
esac

NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "$NDK_DIR" && -f "$ROOT_DIR/local.properties" ]]; then
  SDK_DIR="$(grep -E '^sdk\.dir=' "$ROOT_DIR/local.properties" | head -n1 | cut -d= -f2- || true)"
  SDK_DIR="${SDK_DIR//\\//}"
  if [[ -n "$SDK_DIR" ]]; then
    NDK_DIR="$(find "$SDK_DIR/ndk" -maxdepth 1 -mindepth 1 -type d 2>/dev/null | sort -V | tail -n1 || true)"
  fi
fi
if [[ -z "$NDK_DIR" && -n "${ANDROID_SDK_ROOT:-}" ]]; then
  NDK_DIR="$(find "$ANDROID_SDK_ROOT/ndk" -maxdepth 1 -mindepth 1 -type d 2>/dev/null | sort -V | tail -n1 || true)"
fi
if [[ -z "$NDK_DIR" ]]; then
  echo "NDK не найден. Установите ANDROID_NDK_HOME или NDK в Android SDK." >&2
  exit 1
fi

command -v go >/dev/null 2>&1 || { echo "go не найден в PATH" >&2; exit 1; }
GO_VERSION="$(go version | awk '{print $3}' | sed 's/^go//')"
major="${GO_VERSION%%.*}"; minor="${GO_VERSION#*.}"; minor="${minor%%.*}"
NEEDS_CHECKLINKNAME=0
if [[ "$major" -gt 1 || ( "$major" -eq 1 && "$minor" -ge 23 ) ]]; then
  NEEDS_CHECKLINKNAME=1
fi

(
  cd "$GO_DIR"
  go mod tidy -e
)

build_one() {
  local abi="$1"
  local goarch clang_prefix
  case "$abi" in
    arm64-v8a)    goarch="arm64";  clang_prefix="aarch64-linux-android" ;;
    armeabi-v7a)  goarch="arm";    clang_prefix="armv7a-linux-androideabi" ;;
    x86_64)       goarch="amd64";  clang_prefix="x86_64-linux-android" ;;
    *) echo "Неподдерживаемый ABI: $abi" >&2; return 1 ;;
  esac

  local cc="$NDK_DIR/toolchains/llvm/prebuilt/$HOST_TAG/bin/${clang_prefix}${API_LEVEL}-clang"
  [[ -x "$cc" ]] || { echo "Компилятор не найден: $cc" >&2; exit 1; }

  local out_dir="$OUT_BASE/$abi"
  mkdir -p "$out_dir"
  echo "==> Сборка $abi -> $out_dir/libwdtt.so"
  (
    cd "$GO_DIR"
    if [[ "$NEEDS_CHECKLINKNAME" -eq 1 ]]; then
      GOOS=android GOARCH="$goarch" CGO_ENABLED=1 CC="$cc" \
        go build -trimpath -ldflags=-checklinkname=0 -o "$out_dir/libwdtt.so" .
    else
      GOOS=android GOARCH="$goarch" CGO_ENABLED=1 CC="$cc" \
        go build -trimpath -o "$out_dir/libwdtt.so" .
    fi
  )
}

for abi in $ABIS; do
  build_one "$abi"
done

echo "Готово: $OUT_BASE"
