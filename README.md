# TURNPLUS Client

TURNPLUS Client — универсальный Android VPN-клиент с двумя независимыми
движками и единым тёмным интерфейсом (Android 10+ / API 29–35).

> **Статус: `v0.1.0-alpha.1` (Super Alpha).**  
> Ранняя альфа-сборка для тестирования на реальных устройствах: основные режимы
> и транспорты работают, возможны шероховатости UX и баги на отдельных прошивках.

## Скриншоты

| Главная (WDTT) | Главная (Universal) | Логи событий |
| :---: | :---: | :---: |
| <img src="docs/screenshots/home_wdtt.png" width="230" alt="Главная — WDTT" /> | <img src="docs/screenshots/home_universal.png" width="230" alt="Главная — Universal" /> | <img src="docs/screenshots/logs.png" width="230" alt="Лог событий" /> |

| Диагностика серверов | Настройки |
| :---: | :---: |
| <img src="docs/screenshots/diagnostics.png" width="230" alt="Диагностика" /> | <img src="docs/screenshots/settings.png" width="230" alt="Настройки" /> |

## Режимы работы

### Режим A. TURNPLUS / WDTT

Основной режим: механизм WDTT, перенесённый из qWDTT
(GPL-3.0, см. [NOTICE](NOTICE) о происхождении). Трафик передаётся
зашифрованным через TURN-инфраструктуру звонков VK и выпускается в интернет
через ваш wdtt-сервер (VPS).

- Оригинальный сетевой механизм сохранён без изменений (Go-модуль
  `wdtt-go/`, бинарник `libwdtt.so` запускается как отдельный процесс).
- Совместимость с существующими конфигурациями WDTT: ссылки
  `qwdtt://config?...`, legacy `wdtt://...`, JSON-профили, подписки
  qWDTT-формата (`?format=json`, включая TURNPLUS-панель).
- Три транспорта на устройстве: **VPN (WireGuard)**, **Raw-IP (TUN → Go без WG)**,
  **локальный SOCKS5**.
- Параметризуемые ключ VK-звонка, пароль подключения, свои TURN-адреса,
  обход Smart Captcha (автоматический режим решения в Go), DNS для VK.

### Режим B. Universal VPN

Универсальный клиент на базе **sing-box 1.15.0** (`libbox.aar`, `sing-tun`)
и **XTLS/Xray-core** (`libxray.so`, локальный SOCKS5-мост в TUN для XHTTP):

- **VLESS** (`TLS`, `REALITY`, транспорты `tcp`, `ws`, `grpc`, **`xhttp` / `splithttp`** в режимах `auto`, `packet-up`, `stream-up`, `stream-one`).
- **Hysteria2**.
- Подписки: plain/base64-списки и индивидуальные ссылки `vless://` / `hysteria2://`,
  передача HWID-заголовков (`x-hwid`, `x-device-os`, `x-ver-os`, `x-device-model`).

## Возможности

- **Главная**: выбор серверов прямо на главном экране, кнопка подключения внизу
  и переключатель `WDTT` / `Universal` (показывается автоматически, когда
  добавлены серверы обоих типов).
- **Подписки**: несколько подписок одновременно, ручное и фоновое
  автообновление (интервал настраивается), сохранение последней рабочей
  конфигурации при сбое обновления.
- **Диагностика**: реальная проверка доступности всех или выбранного сервера
  (WDTT — DTLS-ping через VK TURN; Universal — реальный HTTP-зонд через
  эфемерный `sing-box` / `libxray.so`), классификация ошибок и автовыбор лучшего.
- **Split tunneling**: режимы «только выбранные приложения» / «все, кроме
  выбранных» + bypass-маршруты (домены/IP/CIDR с авто-резолвом).
- **Логи**: терминальная карточка событий с поиском, фильтрацией по уровню,
  копированием, экспортом в TXT и маскировкой секретов; опция автоматического
  перехода в логи при нажатии «Подключить».

## Установка альфа-сборки

Скачайте APK со страницы [Releases](https://github.com/skywhyzer/turnplus-client/releases)
(тег `v0.1.0-alpha.1`) и установите на устройство с Android 10+.

## Сборка из исходников

Подробности см. в [BUILD.md](BUILD.md). Кратко:

```powershell
# 1) Сборка libwdtt.so (Go + Android NDK)
scripts/build-wdtt-libs.ps1          # Windows (или scripts/build-wdtt-libs.sh на Linux/macOS)

# 2) Сборка libxray.so (требует клонированный ../third_party/xray-core)
scripts/build-xray-libs.ps1          # Windows (или scripts/build-xray-libs.sh на Linux/macOS)

# 3) libbox.aar уже в репозитории (engine-universal/libs/libbox.aar);
#    пересборка при необходимости: scripts/build-universal-libs.ps1

# 4) APK
gradlew.bat assembleDebug            # или :app:assembleRelease
```

## Ограничения текущей альфа-версии

- Серверная часть не входит в клиент: используются существующие WDTT- и
  VLESS/Hysteria2-серверы и подписки.
- Для WDTT требуются действующий хеш VK-звонка и доступный wdtt-сервер.
- Режим аккаунта VK (авторизация WebView) и ручное WebView-решение капчи
  не перенесены: используется анонимный режим с автоматическим решением
  Smart Captcha в Go (RJS).
- IPv6-обход в split tunneling не поддерживается (как в qWDTT); смена
  bypass-списков в Raw-режиме применяется при следующем подключении.

## Происхождение и лицензия

- Механизм WDTT перенесён из [qWDTT](https://github.com/SpaceNeuroX/proxy-turn-vk-android)
  (развитие оригинального WDTT от amurcanov). TURNPLUS Client распространяется по
  лицензии [GPL-3.0](LICENSE); детали заимствований и сторонних лицензий — в [NOTICE](NOTICE).
- Universal-движок: [sing-box](https://github.com/SagerNet/sing-box) (GPL-3.0,
  `experimental/libbox`) и [XTLS/Xray-core](https://github.com/XTLS/Xray-core)
  (MPL-2.0, VLESS XHTTP).
- WireGuard на Android: [wireguard-android](https://github.com/WireGuard/wireguard-android) (Apache-2.0).
