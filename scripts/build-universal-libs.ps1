# Сборка libbox.aar (sing-box) для Universal-движка TURNPLUS.
# Требования: Go >= 1.26, JDK 17, Android SDK + NDK, golang.org/x/mobile (gomobile).
#
# Сборка проверена на: Go 1.27.4, JDK Temurin 17.0.21, NDK r27c (27.2.12479018),
# sing-box v1.15.0-alpha.15 (commit 64417bc) — версия, используемая эталонным
# приложением SagerNet/sing-box-for-android.
#
# ВАЖНО: флаг -checklinkname=0 обязателен для Go >= 1.23 (изменение в checkname
# линковке os-интерфейсов ломает c-shared без него).
param(
    [string]$SingBoxRepo = "D:\_PROJECTS\TurnApp\third_party\sing-box",
    [string]$OutAar = "engine-universal\libs\libbox.aar"
)

$ErrorActionPreference = "Stop"
$RootDir = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path

$env:ANDROID_HOME = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "D:\Android\Sdk" }
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
if (-not $env:ANDROID_NDK_HOME) {
    $env:ANDROID_NDK_HOME = (Get-ChildItem (Join-Path $env:ANDROID_HOME "ndk") -Directory |
        Sort-Object { [version]$_.Name } | Select-Object -Last 1).FullName
}

$jdk = (Get-ChildItem "C:\Program Files\Eclipse Adoptium" -Directory | Where-Object Name -like "jdk-17*" | Select-Object -First 1).FullName
$env:PATH = "$jdk\bin;C:\Program Files\Go\bin;$env:USERPROFILE\go\bin;$env:PATH"
$env:GOPATH = "$env:USERPROFILE\go"

if (-not (Test-Path $SingBoxRepo)) {
    throw "Клонируйте sing-box: git clone --depth 1 https://github.com/SagerNet/sing-box.git $SingBoxRepo (для точной версии: git checkout 64417bc)"
}

Push-Location $SingBoxRepo
try {
    & go get golang.org/x/mobile@latest
    if ($LASTEXITCODE -ne 0) { throw "go get x/mobile failed" }
    & gomobile bind "-target=android/arm64,android/arm,android/amd64" -androidapi 29 -tags "with_quic,with_wireguard,with_utls,with_clash_api,badlinkname,tfogo_checklinkname0" -ldflags="-s -w -checklinkname=0" -o (Join-Path $RootDir $OutAar) ./experimental/libbox
    if ($LASTEXITCODE -ne 0) { throw "gomobile bind failed ($LASTEXITCODE)" }
} finally {
    Pop-Location
}

Write-Host "Готово: $OutAar"
