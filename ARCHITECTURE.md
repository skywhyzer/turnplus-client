# TURNPLUS Client — Архитектура

> Документ отражает результаты аудита исходного проекта qWDTT и архитектуру
> TURNPLUS Client. Обновляется при изменении архитектурных решений.

## 1. Аудит исходного проекта (qWDTT)

Исходный код: https://github.com/SpaceNeuroX/proxy-turn-vk-android (GPL-3.0),
сам — развитие оригинального WDTT (amurcanov/proxy-turn-vk-android).

### 1.1. Что такое WDTT (фактический механизм)

WDTT — не VPN-протокол уровня VLESS и не стандартный прокси. Это механизм
доставки зашифрованного трафика через TURN-инфраструктуру звонков VK:

1. **Получение TURN-кредов.** Клиент по хешу VK-звонка (`vk.com/call/join/<hash>`)
   проходит цепочку анонимных VK API (`login.vk.ru?act=get_anonym_token` →
   `getCallPreview` → `getAnonymousToken` → OK-сессия → `joinConversation`) и
   получает short-term TURN credentials (`username`/`password`/`turn_server.urls`).
   HTTP-запросы имитируют Chrome (tls-client, профиль Chrome 146), два стабильных
   `client_id`/`client_secret` с циклическим fallback, троттлинг запросов
   (0.6–1 c), стрим-кэширование кредов (10 мин). Альтернативный путь — `vkcalls4`
   API; режим аккаунта VK получает креды через WebView и передаёт их в Go через
   stdin (`TURN_CREDS|...`).
2. **TURN-аллокации.** Каждая «воркер-сессия» создаёт TURN allocation у VK
   (pion/turn v5, UDP или TCP-STUNConn до relay; TLS VK не поддерживает).
   Несколько воркеров (по 9 на группу, группы по хешам, общий rate-limit 1
   Allocate / 100 мс) дают агрегатную полосу и живучесть.
3. **Обфускация RTP-obfs.** Каждый пакет шифруется ChaCha20-Poly1305 AEAD
   (`wrapKey` = HKDF-SHA256 от пароля подключения, `WDTT-WRAP-v1`) и
   оборачивается в RTP-заголовок (PT 111 «OPUS» или 96 «видео») — на DPI
   трафик выглядит как медиа WebRTC-звонка. Nonce строится из RTP-полей
   (SSRC/Seq/Timestamp), replay-window на приёме.
4. **Транспорт до VPS.** Поверх TURN-relay: DTLS (pion/dtls, self-signed,
   CID, без SNI) — «классический» режим, либо прямой режим `-notls`
   (RTP-obfs AEAD без DTLS, порт 56002), либо raw-IP (без WireGuard,
   порт 56003). Сервер (wdtt-server) принимает, авторизует по паролю
   (`GETCONF:<localPort>|<deviceID>|<password>` → WireGuard-конфиг или
   `DENIED:wrong_password|expired|device_mismatch`) и выпускает трафик.
5. **Выход на устройстве.** Три режима:
   - `vpn`: Go-процесс слушает UDP 127.0.0.1:9000 как WireGuard-пир; сервер
     выдаёт WG-конфиг; Android поднимает TUN через wireguard-android GoBackend
     (userspace wireguard-go) и заворачивает весь трафик в локальный WG →
     Go-диспетчер.
   - `rawtun`: Android VpnService сам создаёт TUN и передаёт fd в Go-процесс
     через abstract-namespace unix-сокет (SCM_RIGHTS); Go читает/пишет сырые
     IP-пакеты напрямую.
   - `socks`: локальный SOCKS5 + userspace WireGuard (без VpnService).
6. **Диспетчер.** Мультиплексирование пакетов по воркерам адаптивными
   «чанками» (affinity к одному relay внутри чанка — против reorder TCP;
   смена relay между чанками — полоса), приоритетный канал для мелких
   пакетов (ACK), flow-pinning мелких UDP-потоков, keepalive-планировщик
   с low-power режимом, диагностика потери потоков.

### 1.2. Границы Kotlin ↔ Go

Go-клиент (`go_client`) собирается **обычным `go build` с CGO (NDK clang) в ELF**
(`libclient.so` в jniLibs, `extractNativeLibs="true"`) и запускается как
**отдельный OS-процесс** через `ProcessBuilder` из `nativeLibraryDir`.
Связь — текстовый протокол по stdin/stdout:

**stdout (Go → Kotlin):** машинные префиксы `HASH_CHECK|…`, `PING_RESULT|ms`,
`PING_ERROR|…`, `CAPTCHA_SOLVE|mode|redirectUri|token`, `VK_AUTH_REQUIRED|hash`,
`RAWCONF:ip|dns|mtu`, WG-конфиг в ASCII-рамке, `[СТАТИСТИКА]`-строки,
`[ДИАГ]`/`DIAG|json` диагностика, логи воркеров (текст для humans + эвристики
клиента: `FATAL_AUTH`, `WRAP_AUTH_TIMEOUT`, Flood control и т.д.).
**stdin (Kotlin → Go):** `PAUSE`/`RESUME`, `SCREEN_ON/OFF`, `STOP`,
`CAPTCHA_RESULT|…`, `TURN_CREDS|hash|base64…`.

CLI-флаги Go-клиента: `-peer`, `-vk <hashes>`, `-n <workers>`, `-listen`,
`-password`, `-device-id`, `-mode vpn|socks|rawtun`, `-tun-fd-sock @name`,
`-obfs audio|video`, `-notls`, `-turn-transport udp|tcp`, `-turn`, `-go-dns`,
`-dns-fallback`, `-vk-auth anonymous|account`, `-vk-anon-path vkcalls|legacy`,
`-vk-creds-file`, `-captcha-mode auto|wv|rjs`, `-diag`, `-diag-ports`,
`-diag-key`, `-diag-trigger <file>`, `-ping-only`, `-check-hashes`.

### 1.3. Серверный контракт (независимый движок `turnplus-server`)

Серверная часть развивается в отдельном репозитории [`turnplus-server`](https://github.com/skywhyzer/turnplus-server) (`../turnplus-server`), а клиент интегрируется с ней по сетевому контракту и через встроенный SSH-деплой / HTTPS Admin API:

- DTLS-листенер `0.0.0.0:56000/udp` (WG-режим, HTTP `/api/health` на том же порту TCP), Direct no-DTLS `0.0.0.0:56002/udp`, Raw-IP `0.0.0.0:56003/udp`, HTTPS Admin API `0.0.0.0:56002/tcp`.
- Команды: `GETCONF:` / `GETCONF_RAW:` / `AUTH:` / `DISCONNECT_RAW:<deviceID>`;
  ответы: WG-конфиг (текст), `RAWCONF:ip|dns|mtu`, `NOCONF`, `DENIED:*`.
- Клиент (`WdttServer.toParams` + `WdttParamsCodec.effectivePeer`) автоматически направляет `-peer` на `rawPort` (`56003`) в режиме `RAW_TUNNEL`, на `directPort` (`56002`) при `noDtls`, и на `dtls` (`56000`) в остальных режимах (при `-ping-only` используется DTLS-порт).
- WRAP-ключ сервера — тот же HKDF-SHA256 от пароля подключения (`WDTT-WRAP-v1`); RTP-obfs идентичен.
- Ссылки для клиентов: `qwdtt://config?name=&peer=&hashes=&workers=9&port=9000&pass=&dk=&raw=&direct=` и JSON-профили `.conf` (`name, peer, vkHashes, workersPerHash, listenPort, password, diagKey?, rawPort?, directPort?`). Легаси-формат `wdtt://ip:dtls:wg:local:pass:hash` тоже поддержан.

### 1.4. Структура переиспользования и разделение модулей

- **`wdtt-go/`** → нативный Go-клиент `libwdtt.so` (механизм VK TURN, RTP-obfs AEAD, диспетчер, `rawtun` / `vpn` / `socks`).
- **`engine-wdtt/`** → `WdttEngine`, `WdttParamsCodec` (в т.ч. выбор целевого порта по режиму), `RawTunEngine` / `RawTunVpnService` / `TunFdBridge`, `WdttWireGuardHelper`.
- **`engine-universal/`** → `UniversalEngine` (`libbox.aar` sing-box + `libxray.so` XHTTP-мост).
- **`app/deploy/` & `ui/deploy/`** → собственный слой деплоя и администрирования независимого движка [`turnplus-server`](https://github.com/skywhyzer/turnplus-server): `SshDeployer` (JSch SSH/SFTP, встроенные бинарники из `assets/` или GitHub Releases), `ServerAdminClient` (HTTPS Admin API + SHA-256 certificate pinning), `ManagedServersStore` (синхронизация с `ServerRegistry`, включая VK-хеши и порты).

### 1.5. Лицензионные ограничения

qWDTT — GPL-3.0 ⇒ производный TURNPLUS обязан быть GPL-3.0, исходники
должны предоставляться получателям бинарников. Сделано: `LICENSE` (GPL-3.0),
`NOTICE` (происхождение: qWDTT → WDTT), SPDX-заголовки MIT-файлов
(`obfs.go`, `wrap.go`) сохранены. Приватность GitHub-репозитория не
снимает обязательств перед получателями распространяемых копий.

## 2. Архитектура TURNPLUS Client

### 2.1. Модули Gradle

```
:core             — общие модели/контракты/утилиты (без движков)
:engine-wdtt      — режим A: WDTT через VK TURN (Go-процесс libwdtt.so)
:engine-universal — режим B: sing-box libbox (VLESS, Hysteria2)
:app              — UI (Compose Material 3), подписки, хранение, сервисы
```

Зависимости: `app → core, engine-wdtt, engine-universal`;
`engine-* → core`; движки **не зависят друг от друга**. Вся сетевая
логика каждого режима физически изолирована: WDTT — отдельный
OS-процесс на Go; Universal — отдельная нативная библиотека sing-box.

### 2.2. Ключевые контракты (`:core`)

```kotlin
// Единый интерфейс управления подключением для обоих режимов:
interface VpnEngine {
    val state: StateFlow<EngineState>          // Idle/Connecting/Connected/Failed(msg)/Stopped
    val stats: StateFlow<EngineStats?>         // up/down байты, активные потоки, задержка
    suspend fun start(config: EngineStartConfig): Result<Unit>
    suspend fun stop(): Result<Unit>
    suspend fun testServer(server: ServerSpec): Result<LatencyResult>   // реальная проверка
    val logEvents: SharedFlow<LogEvent>       // структурированные логи движка
}

sealed interface EngineStartConfig {
    data class Wdtt(params: WdttParams) : EngineStartConfig        // peer, hashes, password, mode…
    data class Universal(server: ProxySpec, tun: TunParams) : EngineStartConfig
}

data class ProxySpec(  // единая модель сервера Universal: vless:// или hy2://
    val id: String, val name: String, val protocol: ProxyProtocol,
    val host: String, val port: Int, /* protocol-specific fields */
    val rawUri: String,               // оригинальная ссылка для экспорта
    val subscriptionId: String?, val latencyMs: Long?, val lastCheckedAt: Long?, val lastError: String?
)
```

`TunParams` несёт настройки VpnService: DNS, приложение-фильтры
(whitelist/blacklist), bypass-маршруты, MTU. Оркестратор `ConnectionManager`
в `:app` выбирает движок по режиму, владеет VpnService-permission flow,
foreground-сервисом и переключением «на лету».

### 2.3. Режим A — TURNPLUS / WDTT (`:engine-wdtt`)

- `wdtt-go/` — Go-модуль, скопированный из qWDTT `go_client` без изменений
  сетевой логики (только механические правки: имя бинарника). Сборка:
  `scripts/build-wdtt-libs.(ps1|sh)` — CGO + NDK clang, ELF в
  `app/src/main/jniLibs/<abi>/libwdtt.so`.
- Kotlin-слой портирован из qWDTT `TunnelManager`/`TunnelService`/`RawTun*`/
  `WireGuardHelper`/`TunFdBridge`, разложен на: `WdttEngine`
  (реализация `VpnEngine`: сборка CLI-команды, запуск процесса, парсинг
  stdout, captcha-оркестрация через `CaptchaBridge`, watchdog, keepalive),
  `WdttVpnService` (FGS-оркестратор), `RawTunVpnService` + `TunFdBridge`
  (TUN fd по SCM_RIGHTS), `WdttWireGuardHelper` (GoBackend).
- Совместимость: импорт существующих `qwdtt://config`-ссылок, legacy
  `wdtt://…`, JSON `.conf`, полная параметризация (hashes, workers, ports,
  obfs, DNS, turn-transport, no-dtls, captcha-mode, vk-anon-path).
- Диагностика WDTT: `-ping-only` (реальный DTLS-roundtrip до сервера),
  `-check-hashes` (жизнеспособность VK-звонков), `-diag` (полная проверка
  TURN→сервер→пароль→порты через `-diag-trigger`/`-diag-key`).

### 2.4. Режим B — Universal VPN (`:engine-universal`)

Движок: **sing-box** (`github.com/SagerNet/sing-box`, GPL-3.0) через
официальную мобильную обвязку `experimental/libbox`, собираемую gomobile в
`libbox.aar` (`scripts/build-universal-libs.sh`). Обоснование выбора:
- единственный активно поддерживаемый движок, покрывающий **и VLESS,
  и Hysteria2** одновременно; написан на Go (единый toolchain с WDTT,
  переиспользуем NDK); низкое потребление памяти; официальный Android-API
  (libbox.PlatformInterface: TUN fd, wakeup, службы);
- GPL-3.0 — совместим с лицензией проекта; альтернативы (Xray-core: нет
  Hysteria2; mihomo: тот же класс, хуже документированная мобильная
  интеграция; собственная реализация протоколов — прямо запрещена ТЗ).

`UniversalEngine` реализует `VpnEngine`: строит sing-box JSON-конфиг из
`ProxySpec` (outbound vless/hysteria2 + tun-inbound), передаёт TUN fd через
`PlatformInterface`, обрабатывает события libbox. Диагностика — реальный
URLTest через ephemeral sing-box instance (socks-inbound → выбранный
outbound → HTTP-проба, измерение RTT), не фиктивные значения.

### 2.5. Подписки (`:app/subscriptions`)

- Расширяемая система парсеров `SubscriptionParser`:
  - `QwdttUriParser` — `qwdtt://config` и legacy `wdtt://…` → WDTT-серверы;
  - `QwdttJsonParser` — JSON/Base64 подписки qWDTT;
  - `UriListParser` — base64/plain списки ссылок `vless://`, `hysteria2://`,
    `hy2://`;
  - `SingBoxParser` — (зарезервировано, НЕ заявлено до реализации) форматы
    sing-box/Clash.
- Хранение: DataStore; серверы из подписки обновляются по groupId;
  при неудачном обновлении сохраняется последняя рабочая конфигурация
  (старые записи не удаляются до успешного импорта).
- Автообновление: WorkManager-периодика, по умолчанию каждые 4 часа,
  настраивается (вкл/выкл, интервал); ручное обновление — из UI.
- Секреты (пароли WDTT, UUID vless, auth hysteria2) — через
  `SecureStringStore` (AndroidKeyStore AES-GCM), не в открытом виде.

### 2.6. Диагностика

Единый `ServerTester` в `:app` диспетчеризует по протоколу: WDTT →
`WdttEngine.testServer` (ping/diag), VLESS/Hy2 → `UniversalEngine.testServer`
(urltest). Результаты: latency, класс ошибки (недоступен/таймаут/
конфигурация/авторизация/туннель/успех), время последней проверки. Хранятся
в `ServerRegistry` и видны на экранах Серверы/Диагностика.

### 2.7. Split tunneling

Перенос `BypassRoutes` (IPv4-CIDR-комплемент + DNS-резолв доменов) и
app-фильтров (whitelist `addAllowedApplication` / blacklist
`addDisallowedApplication`), применяется в обоих режимах:
WDTT: WG AllowedIPs / RawTun Builder-маршруты; Universal: tun-inbound
sing-box (`include_package`/`exclude_package`, route-исключения).
Ограничение документируется: в raw-режиме смена bypass требует
переподключения; IPv6-обход не поддерживается (как в qWDTT).

### 2.8. Логи

`AppLogger` — кольцевой буфер (лимит настраивается, по умолчанию 2000
записей) + `LogEvent` из движков + системные события (подписки, VPNService,
diagnostics). UI: фильтрация по уровню/источнику, копирование, экспорт в
TXT (FileProvider), очистка. Секреты (пароли, ключи, токены, UUID, креды VK)
маскируются до записи в лог.

### 2.9. Транспорт данных (полный путь, режим A)

```
Приложение → TUN (VpnService) → [WG: GoBackend userspace → 127.0.0.1:9000 |
Raw: fd→SCM_RIGHTS→Go-процесс]
→ Go Dispatcher (чанки, приоритеты, flow-pin)
→ N × (TURN allocate у VK → RTP-obfs AEAD → [DTLS])
→ VK TURN relay → VPS (wdtt-server) → интернет.
```
Режим B: `Приложение → TUN → libbox (tun-inbound) → outbound vless/hy2 → сервер`.

## 3. Хранение и состояния

- DataStore (`settings`, `servers`, `subscriptions`) — как в qWDTT
  (id-list + построчные ключи), секреты — Keystore-шифрование.
- Текущий режим, выбранный сервер, последние результаты тестов —
  переживают перезапуск (`ConnectionManager.restore()`).
- После перезагрузки устройства туннель не поднимается автоматически
  (первая версия; задокументировано).

## 4. Границы ответственности и ограничения

- Проект разделён на два направления: клиент (`turnplus-client`) и сервер (`turnplus-server`). В приложении реализован локальный SSH/SFTP-деплой и управление своим `turnplus-server` через Admin API, при этом сторонний SaaS-бэкенд / биллинг / Remnawave не используются.
- Пользовательские серверы, подписки и SSH/Admin-учётные данные хранятся локально (`DataStore` + `AndroidKeyStore`).
- Режим WDTT требует действующий VK-хеш звонка (можно указать глобально в Настройках, прямо в карточке на Главной или в настройках развёрнутого VPS).
