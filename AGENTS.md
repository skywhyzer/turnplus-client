# AGENTS.md — `turnplus-client`

Инструкция для AI-агентов, работающих с клиентским направлением `turnplus-client`.

## Назначение репозитория

`turnplus-client` — Android VPN-клиент (Kotlin + Jetpack Compose + `wdtt-go` + `libbox`/`libxray`). Работает в паре с независимым серверным направлением [`turnplus-server`](https://github.com/skywhyzer/turnplus-server) (`../turnplus-server`).

## Модули и ключевые файлы

- `:core` (`core/src/main/java/com/turnplus/core/`) — общие контракты `VpnEngine`, `WdttParams`, `WdttServer`, `ProxySpec`, `TunParams`.
- `:engine-wdtt` (`engine-wdtt/src/main/java/com/turnplus/engine/wdtt/`) — `WdttEngine`, `WdttParamsCodec` (в т.ч. `effectivePeer` для `56000`/`56002`/`56003`), `RawTunEngine`, `RawTunVpnService`, `TunFdBridge`, `WdttWireGuardHelper`.
- `:engine-universal` (`engine-universal/`) — `UniversalEngine` поверх `libs/libbox.aar` и `libxray.so`.
- `wdtt-go/` — Go-клиент `libwdtt.so` (TUN/WG/SOCKS, VK TURN, `WDTT-WRAP-v1`, RTP-obfs).
- `:app` (`app/src/main/java/com/turnplus/app/`):
  - `tunnel/ConnectionManager.kt` — оркестратор подключений, выбор движка, VK hash fallback.
  - `deploy/` — `SshDeployer.kt`, `ServerAdminClient.kt`, `ManagedServersStore.kt` (+ `app/src/main/assets/turnplus-deploy.sh`).
  - `ui/` — `home/HomeScreen.kt`, `deploy/DeployScreen.kt`, `settings/SettingsScreen.kt`, `diagnostics/`, `logs/`, `subscriptions/`.
  - `servers/` & `subscription/` — `ServerRegistry`, парсеры `qwdtt://` / `wdtt://` / `vless://` / `hy2://`.

## Команды сборки и тестов

```powershell
# Юнит-тесты и Debug APK
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest --no-daemon

# Обновить встроенные бинарники сервера перед сборкой APK (при наличии ../turnplus-server/dist)
powershell -ExecutionPolicy Bypass -File .\scripts\bundle-server-assets.ps1

# Пересборка libwdtt.so (только если менялся wdtt-go/)
powershell -ExecutionPolicy Bypass -File .\scripts\build-wdtt-libs.ps1

# Установка на подключённое по ADB устройство
adb install -r .\app\build\outputs\apk\debug\app-debug.apk
```

## Инварианты при правках

- Порты `WdttParamsCodec.effectivePeer`: `RAW_TUNNEL` → `rawPort` (`56003`, без `-notls`), `noDtls` → `directPort` (`56002`, с `-notls`), стандартный VPN/SOCKS → `dtls` (`56000`). `WdttEngine.testServer` (`-ping-only`) всегда ходит на DTLS-порт.
- AGP 9 использует built-in Kotlin: не добавлять `org.jetbrains.kotlin.android` в `build.gradle.kts`.
- Не коммитить `app/src/main/jniLibs/`, `app/src/main/assets/turnplus-server-linux-*`, `*.apk`, `local.properties`, реальные IP/пароли/SSH-ключи тестовых VPS и VK-хеши подписок.
