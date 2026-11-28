# BUILD — сборка TURNPLUS Client

Проверенное окружение: Windows 11, JDK 17 (Temurin 17.0.21), Go 1.27.4,
Android SDK 35 + NDK r27c (27.2.12479018), Gradle 9.1.0, AGP 9.0.1.

## 1. Предпосылки

| Компонент | Версия | Примечание |
|---|---|---|
| JDK | 17 (Temurin) | `JAVA_HOME` должен указывать на него |
| Go | >= 1.26 (проверено 1.27.4) | для сборки `libwdtt.so` и `libbox.aar` |
| Android SDK | platform 35, build-tools 35.0.0 | `local.properties: sdk.dir=...` |
| Android NDK | r27c или новее | clang для CGO-сборки Go-бинарника |

`local.properties` (не в git):

```properties
sdk.dir=D\:\\Android\\Sdk
```

## 2. Сборка libwdtt.so (механизм WDTT)

Go-модуль `wdtt-go/` — оригинальный клиент qWDTT без изменений сетевой
логики. Собирается в ELF-бинарник и запускается приложением как отдельный
процесс (`nativeLibraryDir/libwdtt.so`, поэтому в манифесте
`extractNativeLibs="true"`).

```powershell
# Windows (все ABI или подмножество)
scripts\build-wdtt-libs.ps1 -TargetAbis @("arm64-v8a","armeabi-v7a","x86_64")
```

```bash
# Linux / macOS
TARGET_ABIS="arm64-v8a armeabi-v7a x86_64" scripts/build-wdtt-libs.sh
```

Результат: `app/src/main/jniLibs/<abi>/libwdtt.so` (~24 МБ на ABI —
статический Go-бинарник с wireguard-go, pion/turn, tls-client).

Нюансы:
- Флаг `-ldflags=-checklinkname=0` обязателен для Go >= 1.23.
- NDK определяется из `ANDROID_NDK_HOME` или `local.properties`.
- `go mod tidy` запускается скриптом автоматически (создаёт `go.sum`).

## 3. libbox.aar (Universal-движок)

Рабочий AAR уже в репозитории: `engine-universal/libs/libbox.aar`
(sing-box v1.15.0-alpha.15, commit `64417bc`). Пересборка нужна только при
смене версии sing-box:

```powershell
# Требует: git clone --depth 1 https://github.com/SagerNet/sing-box.git
#          (и checkout 64417bc), gomobile из golang.org/x/mobile
scripts\build-universal-libs.ps1
```

```bash
SINGBOX_REPO=/path/to/sing-box scripts/build-universal-libs.sh
```

- `gomobile bind -target=android/arm64,android/arm,android/amd64
  -androidapi 29 -ldflags="-s -w -checklinkname=0" ./experimental/libbox`
- Перед bind в репозитории sing-box должен быть добавлен
  `golang.org/x/mobile` (`go get golang.org/x/mobile@latest`).
- `ANDROID_HOME` и `ANDROID_NDK_HOME` должны быть установлены.

## 4. Сборка APK

```powershell
gradlew.bat assembleDebug
# Релиз (подпись — см. app/build.gradle.kts, local.properties: KEYSTORE_*)
gradlew.bat :app:assembleRelease
```

Артефакты: `app/build/outputs/apk/debug/app-arm64-v8a-debug.apk` и др.
(ABI-сплиты включены; universal APK собирается при 3+ ABI).

## 5. Установка на устройство

```
adb install -r app\build\outputs\apk\debug\app-arm64-v8a-debug.apk
```

## 6. AGP 9 + built-in Kotlin

Проект использует AGP 9.0.1 со встроенной поддержкой Kotlin: плагин
`org.jetbrains.kotlin.android` НЕ применяется (иначе — конфликт
«extension kotlin already registered»). Compose подключается через
`org.jetbrains.kotlin.plugin.compose` 2.1.20.
