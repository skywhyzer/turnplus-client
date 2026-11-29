# Changelog (`turnplus-client`)

## 0.2.0 — интеграция с `turnplus-server`, Raw TUN и обновление UI

### Двухнаправленная архитектура (Client ↔ `turnplus-server`)
- Добавлен экран **«Свой сервер»** (`DeployScreen`, `app/deploy/`):
  - SSH/SFTP-деплой, проверка статуса и удаление независимого серверного движка `turnplus-server` на Linux VPS (по паролю или SSH-ключу, с поддержкой `amd64` и `arm64`).
  - Поддержка встроенных в APK бинарников сервера (`scripts/bundle-server-assets.ps1` → `app/src/main/assets/turnplus-server-linux-*`) с fallback на скачивание релиза с GitHub.
  - HTTPS Admin API клиент (`ServerAdminClient`) с SHA-256 TLS certificate pinning: просмотр телеметрии, создание/редактирование/удаление доступов, отвязка устройств, генерация ссылок `qwdtt://config`.
  - Автоматическая синхронизация развёрнутого VPS с `ServerRegistry` (включая `vkHashes`, `diagKey`, `directPort`, `rawPort`).

### Исправления транспорта и UX
- Исправлен запуск **Raw TUN** (`rawtun`) и прямого режима (`noDtls`): `WdttParamsCodec.effectivePeer` и `WdttServer.toParams` теперь направляют `-peer` на `rawPort` (`56003`) в режиме `RAW_TUNNEL` и на `directPort` (`56002`) при `noDtls`, не допуская утечки `-notls` в `rawtun` и сохраняя DTLS-порт для `-ping-only`.
- Исправлена ошибка «Хеш не указан» за счёт синхронизации VK-хешей с экраном деплоя и fallback-восстановления в `ConnectionManager`.
- Обновлён интерфейс:
  - На **Главной** добавлен быстрый редактор VK-хеша на карточке сервера, кнопка быстрого перехода к экрану **«Свой сервер»** и индикатор процесса подключения.
  - В **Настройках** второстепенные параметры сгруппированы в сворачиваемые разделы («Расширенные настройки», «Детали подключения»).
- Добавлен модульный набор JUnit-тестов `WdttParamsCodecTest` (`:app:testDebugUnitTest`).

## 0.1.0 — первая версия (фундамент)

### Режим A — TURNPLUS / WDTT
- Перенос механизма WDTT из qWDTT (GPL-3.0): Go-модуль `wdtt-go` собран в `libwdtt.so` и запускается как отдельный процесс.
- Kotlin-оркестрация `WdttEngine`: TURN-креды VK, воркер-группы, RTP-obfs (`audio`/`video`), TURN по UDP/TCP, DTLS/прямой режим, три транспорта (`VPN`, `rawtun`, `SOCKS5`), watchdog, keepalive, авто-решение Smart Captcha (Go RJS).
- Совместимость: импорт `qwdtt://config`, legacy `wdtt://`, JSON-профили, подписки qWDTT-формата; секреты — `AndroidKeyStore` (`AES-256-GCM`).

### Режим B — Universal VPN
- Движок `sing-box` через `libbox.aar` + `Xray-core` (`libxray.so`) для VLESS (`TLS`/`REALITY`/`XHTTP`) и Hysteria2.

### Общее
- Подписки, автоподбор лучшего сервера, диагностика, split tunneling (app-фильтры + bypass-маршруты), кольцевой лог с маскировкой секретов, тёмная тема Material 3 (Compose).
