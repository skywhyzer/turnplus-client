# Необязательно: встраивает скомпилированные бинарники turnplus-server в assets APK
# для полностью автономного (офлайн) деплоя с телефона.
param(
    [string]$ServerDistDir = (Join-Path $PSScriptRoot "..\..\turnplus-server\dist")
)

$ErrorActionPreference = "Stop"
$AssetsDir = (Resolve-Path (Join-Path $PSScriptRoot "..\app\src\main\assets")).Path

foreach ($arch in @("amd64", "arm64")) {
    $src = Join-Path $ServerDistDir "turnplus-server-linux-$arch"
    if (Test-Path $src) {
        Copy-Item $src (Join-Path $AssetsDir "turnplus-server-linux-$arch") -Force
        Write-Host "Copied turnplus-server-linux-$arch -> assets"
    } else {
        Write-Warning "Not found: $src"
    }
}
