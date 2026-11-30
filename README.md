# TURNPLUS Client

Android-клиент в экосистеме **TurnApp** (**два независимых направления**: [`turnplus-client`](https://github.com/skywhyzer/turnplus-client) и [`turnplus-server`](https://github.com/skywhyzer/turnplus-server)) с двумя VPN-движками, встроенным деплоем собственного сервера, персональным пулом «Мои VK-звонки» и тёмным интерфейсом на Compose Material 3 (Android 10+ / API 29–35).

> **Связанное направление**: Независимый Go-движок сервера [`turnplus-server`](https://github.com/skywhyzer/turnplus-server) (DTLS + WG, Direct no-DTLS, Raw-IP TUN, HTTPS Admin API).

## Скриншоты

| Главная (WDTT) | Мои VK-звонки | Пул звонков и статусы |
| :---: | :---: | :---: |
| <img src="docs/screenshots/home_wdtt.png" width="230" alt="Главная — WDTT" /> | <img src="docs/screenshots/vk_calls.png" width="230" alt="Мои VK-звонки" /> | <img src="docs/screenshots/vk_calls_pool.png" width="230" alt="Пул VK-звонков" /> |

| Главная (Universal) | Настройки | Split Tunneling (БС-домены) | Диагностика серверов | Логи событий |
| :---: | :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/home_universal.png" width="175" alt="Главная — Universal" /> | <img src="docs/screenshots/settings.png" width="175" alt="Настройки" /> | <img src="docs/screenshots/split_whitelist.png" width="175" alt="Split Tunneling — БС-домены" /> | <img src="docs/screenshots/diagnostics.png" width="175" alt="Диагностика" /> | <img src="docs/screenshots/logs.png" width="175" alt="Лог событий" /> |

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

### Мои VK-звонки (персональный пул и failover)

Встроенный менеджер собственных VK-звонков (`MyVkCallsScreen`, `VkCallPoolStore`, `VkAuthActivity`):

- **Авторизация через официальный VK**: вход выполняется в WebView на доменах VK (`m.vk.ru` / `oauth.vk.ru`) — приложение не запрашивает пароль от VK в собственную форму, а OAuth-токен шифруется через `AndroidKeyStore` (`SecureStringStore`).
- **Создание пула**: выбор количества звонков (`3`, `5`, `10`, по умолчанию `5`), создание реальных конференций через `calls.start` и поддержка ручного добавления ссылок.
- **Двухуровневая проверка живучести** (отдельно от полного теста туннеля до VPS):
  - проверка корректности ссылки приглашения;
  - проверка входа в конференцию и получения TURN-данных VK;
  - проверка реального установления TURN-соединения (`Allocate`) с замером `api_ms`, `turn_ms` и общего времени подключения;
  - сохранение статуса (`Работает` / `Проверяется` / `Не отвечает`) и времени последней проверки.
- **Умный выбор и failover**: при подключении выбирается самый быстрый рабочий звонок и закрепляется за активной сессией; при отказе `wdtt-go` автоматически переключается на следующий живой звонок (`HASH_FAILED` / `HASH_SWITCHED`), а отказавший исключается из пула до повторной проверки.

### Режим B. Universal VPN

Универсальный клиент на базе **sing-box** (`libbox.aar`, `sing-tun`) и **XTLS/Xray-core** (`libxray.so`, локальный SOCKS5-мост в TUN для XHTTP):

- **VLESS** (`TLS`, `REALITY`, транспорты `tcp`, `ws`, `grpc`, `xhttp` / `splithttp` в режимах `auto`, `packet-up`, `stream-up`, `stream-one`).
- **Hysteria2**.
- Подписки: plain/base64-списки и индивидуальные ссылки `vless://` / `hysteria2://`, отправка HWID-заголовков (`x-hwid`, `x-device-os`, `x-ver-os`, `x-device-model`).

## Деплой и управление своим сервером (`turnplus-server`)

В приложение встроен раздел **«Свой сервер»** (`DeployScreen`, иконка облака в шапке):

- **Установка по SSH/SFTP** (`jsch` + `assets/turnplus-server-linux-{amd64,arm64}` + `turnplus-deploy.sh`): поднимает `turnplus-server` как `systemd`-сервис, настраивает NAT/BBR/файрвол и автоматически добавляет сервер в клиент.
- **Режим деплоя**: сейчас доступен только **«Только TURNPLUS»** (`turnplus-server`, WDTT/DTLS через VK TURN). Режимы **«комбо»** (TURNPLUS + Reality) и **«только VLESS Reality»** временно недоступны для установки — карточки остаются в UI с пометкой «недоступно» и будут включены позже.
- **Мастер пула при деплое**: если перед установкой VPS у пользователя ещё нет VK-хешей, экран деплоя предлагает сразу сгенерировать пул из 5 VK-звонков (или продолжить без них, чтобы каждый клиент использовал свои звонки).
- **HTTPS Admin API** (`ServerAdminClient` с TLS certificate pinning): телеметрия VPS (аптайм, активные подключения, память, порты), выдача/продление/отзыв клиентских доступов, генерация ссылок `qwdtt://config`.

## Возможности клиента

- **Главная**: выбор сервера в один тап, кнопка подключения внизу, статус пула «Мои VK-звонки», быстрая правка VK-хеша и переключатель `WDTT` / `Universal`.
- **Настройки**: компактный основной список, переход в «Мои VK-звонки» и сворачиваемые тонкие настройки протокола WDTT.
- **Подписки**: несколько подписок, ручное и фоновое автообновление, сохранение рабочей конфигурации при ошибке.
- **Диагностика**: пошаговая диагностика WDTT (`-diag`), DTLS-ping через VK TURN и реальный HTTP-зонд через `sing-box` / `libxray.so` для Universal.
- **Split tunneling**: списки приложений + bypass-маршруты (домены/IP/CIDR) + готовый пресет **«Исключить БС-домены (Белый список РФ)»** (`Выкл` / `Базовый` / `Полный`) с просмотром списка и обновлением с GitHub (`hxehex/russia-mobile-internet-whitelist`, `kort0881/russia-whitelist`), работающий в обоих движках (WDTT и `sing-box`).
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

- Для режима WDTT требуются действующий звонок VK (свой пул из «Моих VK-звонков» или ссылка вручную) и доступный `turnplus-server` / WDTT-сервер.
- Потоки в туннеле используют анонимное подключение к звонку (с авторешением Smart Captcha в Go); VK-аккаунт в приложении используется для создания и обслуживания собственного пула звонков.
- IPv6-обход в split tunneling не поддерживается (как в qWDTT); смена bypass-списков в Raw-режиме применяется при следующем подключении.

## Происхождение и лицензия

- Механизм WDTT перенесён из [qWDTT](https://github.com/SpaceNeuroX/proxy-turn-vk-android) (развитие оригинального WDTT от amurcanov). TURNPLUS Client распространяется по лицензии [GPL-3.0](LICENSE); детали заимствований и сторонних лицензий — в [NOTICE](NOTICE).
- Universal-движок: [sing-box](https://github.com/SagerNet/sing-box) (GPL-3.0, `experimental/libbox`) и [XTLS/Xray-core](https://github.com/XTLS/Xray-core) (MPL-2.0, VLESS XHTTP).
- WireGuard на Android: [wireguard-android](https://github.com/WireGuard/wireguard-android) (Apache-2.0).
