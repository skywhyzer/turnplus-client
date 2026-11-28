#!/usr/bin/env bash
# Сборка libbox.aar (sing-box) для Universal-движка TURNPLUS.
# Требования: Go >= 1.26, JDK 17, Android SDK + NDK, gomobile.
# См. подробности в build-universal-libs.ps1 (Windows) и BUILD.md.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SINGBOX_REPO="${SINGBOX_REPO:-$ROOT_DIR/../third_party/sing-box}"
OUT_AAR="$ROOT_DIR/engine-universal/libs/libbox.aar"

if [[ ! -d "$SINGBOX_REPO" ]]; then
  echo "Клонируйте sing-box: git clone --depth 1 https://github.com/SagerNet/sing-box.git $SINGBOX_REPO" >&2
  echo "Для версии, используемой TURNPLUS: git checkout 64417bc (v1.15.0-alpha.15)" >&2
  exit 1
fi

export ANDROID_HOME="${ANDROID_HOME:-$(dirname "$(dirname "$(command -v adb)")")}"
[[ -n "${ANDROID_NDK_HOME:-}" ]] || ANDROID_NDK_HOME="$(find "$ANDROID_HOME/ndk" -maxdepth 1 -mindepth 1 -type d | sort -V | tail -n1)"
export ANDROID_NDK_HOME
export GOPATH="${GOPATH:-$HOME/go}"
export PATH="$GOPATH/bin:$PATH"

mkdir -p "$(dirname "$OUT_AAR")"
(
  cd "$SINGBOX_REPO"
  go get golang.org/x/mobile@latest
  gomobile bind -target=android/arm64,android/arm,android/amd64 \
    -androidapi 29 \
    -tags "with_quic,with_wireguard,with_utls,with_clash_api,badlinkname,tfogo_checklinkname0" \
    -ldflags="-s -w -checklinkname=0" \
    -o "$OUT_AAR" ./experimental/libbox
)

echo "Готово: $OUT_AAR"
