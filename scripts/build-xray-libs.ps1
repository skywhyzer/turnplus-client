# Сборка XTLS/Xray-core (third_party/xray-core/main) в ELF-бинарники libxray.so
# для Android ABI (arm64-v8a, armeabi-v7a, x86_64). Используется движком :engine-universal
# для транспортов, не поддерживаемых sing-box (прежде всего VLESS XHTTP).
param(
    [string[]]$TargetAbis = @("arm64-v8a", "armeabi-v7a", "x86_64"),
    [int]$ApiLevel = 29,
    [string]$XrayDir = ""
)

$ErrorActionPreference = "Stop"
$RootDir = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
if (-not $XrayDir) {
    $XrayDir = (Resolve-Path (Join-Path $RootDir "..\third_party\xray-core") -ErrorAction SilentlyContinue).Path
}
if (-not $XrayDir -or -not (Test-Path (Join-Path $XrayDir "main"))) {
    throw "Исходники Xray-core не найдены: ожидались в ..\third_party\xray-core (или укажите -XrayDir)."
}
$OutBase = Join-Path $RootDir "app\src\main\jniLibs"

# --- NDK ---
$NdkDir = $env:ANDROID_NDK_HOME
if (-not $NdkDir) {
    $localProps = Join-Path $RootDir "local.properties"
    if (Test-Path $localProps) {
        $sdkLine = (Get-Content $localProps | Where-Object { $_ -match '^sdk\.dir=' } | Select-Object -First 1)
        if ($sdkLine) {
            $SdkDir = (($sdkLine -replace '^sdk\.dir=', '') -replace '\\(.)', '$1').Trim()
            $SdkDir = [Environment]::ExpandEnvironmentVariables($SdkDir)
            if (Test-Path (Join-Path $SdkDir "ndk")) {
                $NdkDir = Get-ChildItem (Join-Path $SdkDir "ndk") -Directory |
                    Sort-Object { [version]$_.Name } | Select-Object -Last 1 -ExpandProperty FullName
            }
        }
    }
}
if (-not $NdkDir -and $env:ANDROID_SDK_ROOT -and (Test-Path (Join-Path $env:ANDROID_SDK_ROOT "ndk"))) {
    $NdkDir = Get-ChildItem (Join-Path $env:ANDROID_SDK_ROOT "ndk") -Directory |
        Sort-Object { [version]$_.Name } | Select-Object -Last 1 -ExpandProperty FullName
}
if (-not $NdkDir -or -not (Test-Path $NdkDir)) {
    throw "NDK не найден. Установите ANDROID_NDK_HOME или NDK в Android SDK (local.properties sdk.dir)."
}

# --- Go ---
$GoExe = (Get-Command go -ErrorAction SilentlyContinue).Source
if (-not $GoExe -and (Test-Path "C:\Program Files\Go\bin\go.exe")) { $GoExe = "C:\Program Files\Go\bin\go.exe" }
if (-not $GoExe) { throw "go не найден в PATH" }
$GoVersion = (& $GoExe version) -replace '.*go(\d+)\.(\d+).*', '$1.$2'
$major = [int]($GoVersion.Split('.')[0]); $minor = [int]($GoVersion.Split('.')[1])
$NeedsFlag = ($major -gt 1) -or ($major -eq 1 -and $minor -ge 23)

Write-Host "Xray: $XrayDir"
Write-Host "NDK : $NdkDir"
Write-Host "Go  : $(& $GoExe version)"

foreach ($abi in $TargetAbis) {
    $goarch = $null; $clangPrefix = $null; $goarm = $null
    switch ($abi) {
        "arm64-v8a"   { $goarch = "arm64"; $clangPrefix = "aarch64-linux-android" }
        "armeabi-v7a" { $goarch = "arm";   $clangPrefix = "armv7a-linux-androideabi"; $goarm = "7" }
        "x86_64"      { $goarch = "amd64"; $clangPrefix = "x86_64-linux-android" }
        default { throw "Неподдерживаемый ABI: $abi" }
    }

    $cc = Join-Path $NdkDir "toolchains\llvm\prebuilt\windows-x86_64\bin\$clangPrefix$ApiLevel-clang.cmd"
    if (-not (Test-Path $cc)) { throw "Компилятор не найден: $cc" }

    $outDir = Join-Path $OutBase $abi
    New-Item -ItemType Directory -Force -Path $outDir | Out-Null
    Write-Host "==> Сборка $abi -> $outDir\libxray.so"

    Push-Location $XrayDir
    try {
        $env:GOOS = "android"; $env:GOARCH = $goarch; $env:CGO_ENABLED = "1"; $env:CC = $cc
        if ($goarm) { $env:GOARM = $goarm } else { Remove-Item Env:GOARM -ErrorAction SilentlyContinue }
        $ldflags = if ($NeedsFlag) { "-s -w -checklinkname=0" } else { "-s -w" }
        & $GoExe build -trimpath "-ldflags=$ldflags" -o (Join-Path $outDir "libxray.so") ./main
        if ($LASTEXITCODE -ne 0) { throw "go build завершился с кодом $LASTEXITCODE ($abi)" }
    } finally {
        Remove-Item Env:GOOS, Env:GOARCH, Env:CGO_ENABLED, Env:CC, Env:GOARM -ErrorAction SilentlyContinue
        Pop-Location
    }
}

Write-Host "Готово: $OutBase"
