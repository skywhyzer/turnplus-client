# Сборка WDTT Go-клиента (wdtt-go/) в ELF-бинарники libwdtt.so для Android ABI.
# Windows-вариант scripts/build-wdtt-libs.sh (clang из NDK идёт как .cmd).
param(
    [string[]]$TargetAbis = @("arm64-v8a"),
    [int]$ApiLevel = 29
)

$ErrorActionPreference = "Stop"
$RootDir = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$GoDir = Join-Path $RootDir "wdtt-go"
$OutBase = Join-Path $RootDir "app\src\main\jniLibs"

# --- NDK ---
$NdkDir = $env:ANDROID_NDK_HOME
if (-not $NdkDir) {
    $localProps = Join-Path $RootDir "local.properties"
    if (Test-Path $localProps) {
        $sdkLine = (Get-Content $localProps | Where-Object { $_ -match '^sdk\.dir=' } | Select-Object -First 1)
        if ($sdkLine) {
            # Java-properties экранирование: \: -> :, \\ -> \ (пары "\X" -> "X")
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
# -checklinkname=0 нужен для Go >= 1.23
$major = [int]($GoVersion.Split('.')[0]); $minor = [int]($GoVersion.Split('.')[1])
$NeedsFlag = ($major -gt 1) -or ($major -eq 1 -and $minor -ge 23)

Write-Host "NDK: $NdkDir"
Write-Host "Go : $(& $GoExe version)"

Push-Location $GoDir
try {
    & $GoExe mod tidy -e 2>&1 | Out-Null
} finally { Pop-Location }

foreach ($abi in $TargetAbis) {
    $goarch = $null; $clangPrefix = $null
    switch ($abi) {
        "arm64-v8a"   { $goarch = "arm64"; $clangPrefix = "aarch64-linux-android" }
        "armeabi-v7a" { $goarch = "arm";   $clangPrefix = "armv7a-linux-androideabi" }
        "x86_64"      { $goarch = "amd64"; $clangPrefix = "x86_64-linux-android" }
        default { throw "Неподдерживаемый ABI: $abi" }
    }

    $cc = Join-Path $NdkDir "toolchains\llvm\prebuilt\windows-x86_64\bin\$clangPrefix$ApiLevel-clang.cmd"
    if (-not (Test-Path $cc)) { throw "Компилятор не найден: $cc" }

    $outDir = Join-Path $OutBase $abi
    New-Item -ItemType Directory -Force -Path $outDir | Out-Null
    Write-Host "==> Сборка $abi -> $outDir\libwdtt.so"

    Push-Location $GoDir
    try {
        $env:GOOS = "android"; $env:GOARCH = $goarch; $env:CGO_ENABLED = "1"; $env:CC = $cc
        if ($NeedsFlag) {
            & $GoExe build -trimpath -ldflags=-checklinkname=0 -o (Join-Path $outDir "libwdtt.so") .
        } else {
            & $GoExe build -trimpath -o (Join-Path $outDir "libwdtt.so") .
        }
        if ($LASTEXITCODE -ne 0) { throw "go build завершился с кодом $LASTEXITCODE ($abi)" }
    } finally {
        Remove-Item Env:GOOS, Env:GOARCH, Env:CGO_ENABLED, Env:CC -ErrorAction SilentlyContinue
        Pop-Location
    }
}

Write-Host "Готово: $OutBase"
