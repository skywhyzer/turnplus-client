# BUILD — сборка TURNPLUS Client

Проверенное окружение: Windows 11, JDK 17 (Temurin 17.0.21), Go >= 1.26 (проверено 1.27.4),
Android SDK 35 + NDK r27c (27.2.12479018), Gradle 9.1.0, AGP 9.0.1.

## 1. Предпосылки

| Компонент | Версия | Примечание |
|---|---|---|
| JDK | 17 (Temurin) | `JAVA_HOME` должен указывать на него |
| Go | >= 1.26 | для сборки `libwdtt.so`, `libxray.so`, `libbox.aar` и `turnplus-server` |
| Android SDK | platform 35, build-tools 35.0.0 | `local.properties: sdk.dir=...` |
| Android NDK | r27c или новее | clang для CGO-сборки Go-бинарников |

`local.properties` (не в git):

```properties
sdk.dir=D\:\\Android\\Sdk
```

## 2. Сборка libwdtt.so (механизм WDTT)

Go-модуль `wdtt-go/` собирается в ELF-бинарник и запускается приложением как отдельный процесс (`nativeLibraryDir/libwdtt.so`, `extractNativeLibs="true"`).

```powershell
# Windows (все ABI или подмножество)
powershell -ExecutionPolicy Bypass -File .\scripts\build-wdtt-libs.ps1 -TargetAbis @("arm64-v8a","armeabi-v7a","x86_64")
```

```bash
# Linux / macOS
TARGET_ABIS="arm64-v8a armeabi-v7a x86_64" scripts/build-wdtt-libs.sh
```

Результат: `app/src/main/jniLibs/<abi>/libwdtt.so` (в `.gitignore`, в git не хранится).

Нюансы:
- Флаг `-ldflags=-checklinkname=0` обязателен для Go >= 1.23.
- NDK определяется из `ANDROID_NDK_HOME` или `local.properties`.

## 3. libbox.aar и libxray.so (Universal-движок)

- `engine-universal/libs/libbox.aar` уже находится в репозитории; пересборка при необходимости — `scripts/build-universal-libs.(ps1|sh)`.
- `libxray.so` (мост VLESS XHTTP) собирается скриптом `scripts/build-xray-libs.(ps1|sh)` из `../third_party/xray-core`.

## 4. Вложение бинарников `turnplus-server` для встроенного деплоя

Для офлайн-деплоя на VPS прямо с телефона приложение ищет в `app/src/main/assets/` бинарники `turnplus-server-linux-amd64` и `turnplus-server-linux-arm64` (в `.gitignore`; если их нет, клиент скачивает релиз с GitHub `skywhyzer/turnplus-server`).

```powershell
# 1) Собрать бинарники в соседнем репозитории turnplus-server
cd ..\turnplus-server
powershell -ExecutionPolicy Bypass -File .\scripts\build-linux.ps1

# 2) Скопировать их в app/src/main/assets/
cd ..\turnplus-client
powershell -ExecutionPolicy Bypass -File .\scripts\bundle-server-assets.ps1
```

## 5. Сборка APK и юнит-тесты

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest --no-daemon
# Релиз (подпись — см. app/build.gradle.kts, local.properties: KEYSTORE_*)
.\gradlew.bat :app:assembleRelease --no-daemon
```

Артефакт: `app/build/outputs/apk/debug/app-debug.apk`.

## 6. Установка на устройство

```powershell
adb install -r .\app\build\outputs\apk\debug\app-debug.apk
```

## 7. AGP 9 + built-in Kotlin

Проект использует AGP 9.0.1 со встроенной поддержкой Kotlin: плагин `org.jetbrains.kotlin.android` НЕ применяется (иначе — конфликт «extension kotlin already registered»). Compose подключается через `org.jetbrains.kotlin.plugin.compose`.
