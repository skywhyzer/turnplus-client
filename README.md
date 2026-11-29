# TURNPLUS Client

Android-клиент в экосистеме **TurnApp** (**два независимых направления**: [`turnplus-client`](https://github.com/skywhyzer/turnplus-client) и [`turnplus-server`](https://github.com/skywhyzer/turnplus-server)) с двумя VPN-движками, встроенным деплоем собственного сервера и тёмным интерфейсом на Compose Material 3 (Android 10+ / API 29–35).

> **Связанное направление**: Независимый Go-движок сервера [`turnplus-server`](https://github.com/skywhyzer/turnplus-server) (DTLS + WG, Direct no-DTLS, Raw-IP TUN, HTTPS Admin API).

## Скриншоты

| Главная (WDTT) | Главная (Universal) | Логи событий |
| :---: | :---: | :---: |
| <img src="docs/screenshots/home_wdtt.png" width="230" alt="Главная — WDTT" /> | <img src="docs/screenshots/home_universal.png" width="230" alt="Главная — Universal" /> | <img src="docs/screenshots/logs.png" width="230" alt="Лог событий" /> |

| Диагностика серверов | Настройки |
| :---: | :---: |
| <img src="docs/screenshots/diagnostics.png" width="230" alt="Диагностика" /> | <img src="docs/screenshots/settings.png" width="230" alt="Настройки" /> |

## Режимы работы

### Режим A. TURNPLUS / WDTT

Механизм WDTT, перенесённый из qWDTT (GPL-3.0, см. [NOTICE](NOTICE)): трафик шифруется (`WDTT-WRAP-v1`, ChaCha20-Poly1305 AEAD в RTP-заголовках OPUS/Video) и идёт через TURN-инфраструктуру звонков VK на сервер `turnplus-server` (или любой совместимый WDTT-сервер).

- Go-клиент `wdtt-go/` собирается в бинарник `libwdtt.so` и запускается отдельным процессом.
- Поддерживаются три транспорта на устройстве и три порта сервера:
  - **VPN (WireGuard)** поверх DTLS (`:56000/udp`) или Direct no-DTLS (`:56002/udp`)
  - **Raw-IP (TUN → Go без WireGuard)** на raw-слушатель (`:56003/udp`)
  - **Локальный SOCKS5** (`127.0.0.1:1080`)
- Совместимость со ссылками `qwdtt://config?...`, legacy `wdtt://...`, JSON-профилями и подписками qWDTT-формата (`?format=json`).
- Быстрая правка VK-хеша прямо с карточки сервера на Главной и автосинхронизация с развёрнутыми серверами.

### Режим B. Universal VPN

Универсальный клиент на базе **sing-box** (`libbox.aar`, `sing-tun`) и **XTLS/Xray-core** (`libxray.so`, локальный SOCKS5-мост в TUN для XHTTP):

- **VLESS** (`TLS`, `REALITY`, транспорты `tcp`, `ws`, `grpc`, `xhttp` / `splithttp` в режимах `auto`, `packet-up`, `stream-up`, `stream-one`).
- **Hysteria2**.
- Подписки: plain/base64-списки и индивидуальные ссылки `vless://` / `hysteria2://`, отправка HWID-заголовков (`x-hwid`, `x-device-os`, `x-ver-os`, `x-device-model`).

## Деплой и управление своим сервером (`turnplus-server`)

В приложение встроен раздел **«Свой сервер»** (`DeployScreen`, иконка облака в шапке):

- **Установка по SSH/SFTP** (`jsch` + `assets/turnplus-server-linux-{amd64,arm64}` + `turnplus-deploy.sh`): поднимает `turnplus-server` как `systemd`-сервис, настраивает NAT/BBR/файрвол и автоматически добавляет сервер в клиент.
- **HTTPS Admin API** (`ServerAdminClient` с TLS certificate pinning): телеметрия VPS (аптайм, активные подключения, память, порты), выдача/продление/отзыв клиентских доступов, генерация ссылок `qwdtt://config`.

## Возможности клиента

- **Главная**: выбор сервера в один тап, кнопка подключения внизу, быстрая правка VK-хеша и переключатель `WDTT` / `Universal`.
- **Настройки**: компактный основной список + сворачиваемые «Расширенные настройки» и «Детали подключения».
- **Подписки**: несколько подписок, ручное и фоновое автообновление, сохранение рабочей конфигурации при ошибке.
- **Диагностика**: DTLS-ping через VK TURN для WDTT и реальный HTTP-зонд через `sing-box` / `libxray.so` для Universal.
- **Split tunneling**: списки приложений + bypass-маршруты (домены/IP/CIDR).
- **Логи**: поиск, фильтры, копирование, экспорт в TXT, маскировка секретов.

## Сборка из исходников

Подробности см. в [BUILD.md](BUILD.md). Кратко:

```powershell
# 1) Сборка libwdtt.so (Go + Android NDK)
powershell -ExecutionPolicy Bypass -File .\scripts\build-wdtt-libs.ps1

# 2) Вложить бинарники сервера из ../turnplus-server/dist в assets/ (для встроенного SSH-деплоя)
powershell -ExecutionPolicy Bypass -File .\scripts\bundle-server-assets.ps1

# 3) Сборка APK и запуск юнит-тестов
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest --no-daemon
```

## Ограничения

- Для режима WDTT требуются действующий хеш VK-звонка и доступный `turnplus-server` / WDTT-сервер.
- Режим аккаунта VK (авторизация WebView) и ручное WebView-решение капчи не перенесены: используется анонимный режим с автоматическим решением Smart Captcha в Go (RJS).
- IPv6-обход в split tunneling не поддерживается (как в qWDTT); смена bypass-списков в Raw-режиме применяется при следующем подключении.

## Происхождение и лицензия

- Механизм WDTT перенесён из [qWDTT](https://github.com/SpaceNeuroX/proxy-turn-vk-android) (развитие оригинального WDTT от amurcanov). TURNPLUS Client распространяется по лицензии [GPL-3.0](LICENSE); детали заимствований и сторонних лицензий — в [NOTICE](NOTICE).
- Universal-движок: [sing-box](https://github.com/SagerNet/sing-box) (GPL-3.0, `experimental/libbox`) и [XTLS/Xray-core](https://github.com/XTLS/Xray-core) (MPL-2.0, VLESS XHTTP).
- WireGuard на Android: [wireguard-android](https://github.com/WireGuard/wireguard-android) (Apache-2.0).
