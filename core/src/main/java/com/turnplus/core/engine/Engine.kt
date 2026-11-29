// TURNPLUS Client — core: контракты VPN-движков.
// Оба режима (WDTT и Universal) реализуют единый интерфейс управления.
package com.turnplus.core.engine

import com.turnplus.core.tun.TunParams
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/** Состояние движка подключения. */
sealed interface EngineState {
    /** Движок не запущен. */
    data object Idle : EngineState

    /** Идёт подключение. [step] — человекочитаемый этап (для UI-пайплайна). */
    data class Connecting(val step: String) : EngineState

    /** Туннель работает. */
    data object Connected : EngineState

    /** Подключение завершилось ошибкой/остановлено. [fatal] — не нужно ретраить. */
    data class Failed(val message: String, val fatal: Boolean = false) : EngineState

    /** Остановлен пользователем/системой. */
    data object Stopped : EngineState
}

/** Статистика активного туннеля (заполняется по мере доступности). */
data class EngineStats(
    /** Активных воркеров/потоков (WDTT); null — неприменимо. */
    val activeWorkers: Int? = null,
    /** Мегабайт принято (downlink) за сессию. */
    val downMb: Double = 0.0,
    /** Мегабайт отправлено (uplink) за сессию. */
    val upMb: Double = 0.0,
    /** Текстовая строка состояния от движка (человекочитаемая). */
    val summary: String = "",
)

/** Классификация результата проверки сервера (см. ТЗ «Диагностика»). */
enum class TestOutcome {
    /** Проверка прошла. */
    SUCCESS,
    /** Сервер недоступен (отказ соединения). */
    UNREACHABLE,
    /** Таймаут. */
    TIMEOUT,
    /** Неверная/неполная конфигурация клиента. */
    CONFIG_ERROR,
    /** Ошибка авторизации на стороне сервера. */
    AUTH_ERROR,
    /** Туннель не устанавливается (handshake/протокол). */
    TUNNEL_ERROR,
}

/** Результат реальной проверки доступности сервера. */
data class LatencyResult(
    val outcome: TestOutcome,
    /** RTT в миллисекундах; null, если не удалось измерить. */
    val latencyMs: Long? = null,
    /** Человекочитаемое описание ошибки. */
    val message: String = "",
)

/** Конфигурация запуска туннеля. */
sealed interface EngineStartConfig {
    /** Режим A: TURNPLUS / WDTT через VK TURN. */
    data class Wdtt(val params: WdttParams) : EngineStartConfig

    /** Режим B: Universal VPN (VLESS / Hysteria2). */
    data class Universal(val server: ProxyHandle, val tun: TunParams) : EngineStartConfig
}

/** Режим подключения WDTT (транспорт на устройстве). */
enum class WdttConnectionMode(val cliValue: String) {
    /** VPN через WireGuard (GoBackend) поверх локального Go-пиры. */
    VPN("vpn"),

    /** Raw-IP: TUN-fd передаётся в Go через SCM_RIGHTS, без WireGuard. */
    RAW_TUNNEL("rawtun"),

    /** Локальный SOCKS5 без VpnService. */
    SOCKS("socks"),
}

/** Полный набор параметров запуска WDTT-клиента (CLI-контракт wdtt-go). */
data class WdttParams(
    /** Адрес VPS-сервера (IP[:port]; порт по умолчанию 56000). */
    val peer: String,
    /** Хеши VK-звонков (до 6, запятая/пробел-разделитель). */
    val vkHashes: String,
    /** Пароль подключения (источник WRAP-ключа и авторизации на сервере). */
    val password: String,
    /** Воркеров на хеш (1..27; лимит 162 суммарно). */
    val workersPerHash: Int = 9,
    /** Локальный UDP-порт WireGuard-пиры (режим VPN). */
    val listenPort: Int = 9000,
    /** Режим транспорта на устройстве. */
    val connectionMode: WdttConnectionMode = WdttConnectionMode.VPN,
    /** Режим VK-авторизации: anonymous (по хешу) или account (WebView). */
    val vkAuthMode: String = "anonymous",
    /** Анонимный путь VK: "vkcalls" или "legacy". */
    val vkAnonPath: String = "vkcalls",
    /** Режим обхода капчи: auto / wv / rjs. */
    val captchaMode: String = "auto",
    /** Режим RTP-маскировки: audio / video. */
    val obfsMode: String = "audio",
    /** Прямой режим без DTLS (порт 56002 на сервере). */
    val noDtls: Boolean = false,
    /** Транспорт до TURN-relay VK: udp / tcp. */
    val turnTransport: String = "udp",
    /** Свои TURN-адреса (замена адресов VK), запятая. */
    val turnHosts: String = "",
    /** DNS для запросов к VK (пресет yandex/cloudflare/google/operator/doh-* или custom:IP). */
    val goDns: String = "yandex",
    /** Ключ диагностики сервера (dk= из ссылки), опционально. */
    val diagKey: String = "",
    /** Порты сервера для -diag-ports, напр. "dtls=56000,direct=56002,raw=56003". */
    val diagPorts: String = "",
    /** SOCKS5: локальный адрес. */
    val socksListenAddress: String = "127.0.0.1:1080",
    /** SOCKS5: требовать логин/пароль. */
    val socksAuthEnabled: Boolean = false,
    val socksUsername: String = "",
    val socksPassword: String = "",
    /** Уникальный ID устройства (Android ANDROID_ID). */
    val deviceId: String = "unknown",
    /** Имя профиля/сервера для логов и UI. */
    val displayName: String = "",
)

/**
 * Референс на сервер Universal (VLESS/Hysteria2) внутри движка.
 * Движок получает полную модель из репозитория приложения по [id];
 * [rawUri] продублирован, чтобы движок не зависел от слоя хранения.
 */
data class ProxyHandle(
    val id: String,
    val rawUri: String,
)

/**
 * Единый интерфейс управления подключением. Реализации обязаны быть
 * безопасными к вызову start() из любого состояния (внутри — stop+start)
 * и не должны блокировать вызывающий поток надолго.
 */
interface VpnEngine {
    /** Текущее состояние движка. */
    val state: StateFlow<EngineState>

    /** Статистика активного туннеля или null. */
    val stats: StateFlow<EngineStats?>

    /** Структурированные события движка для экрана логов. */
    val logEvents: SharedFlow<EngineLogEvent>

    /** Запустить туннель. Успех означает «процесс/ядро запущены», финальное
     *  состояние приходит через [state] (Connected/Failed). */
    suspend fun start(config: EngineStartConfig): Result<Unit>

    /** Остановить туннель и освободить все ресурсы (процесс, TUN, WG). */
    suspend fun stop(): Result<Unit>

    /**
     * Реальная проверка сервера (диагностика). Реализация обязана выполнять
     * фактический сетевой тест, имитации запрещены.
     * Реализация может ожидать, что VpnService-разрешение уже выдано.
     */
    suspend fun testServer(config: EngineStartConfig): LatencyResult

    /** Транспорт активен — для URL-теста движком Universal. */
    val isRunning: Boolean
}

/** Уровень события лога движка. */
enum class EngineLogLevel {
    DEBUG,
    INFO,
    SUCCESS,
    WARN,
    ERROR,
}

/** Событие лога движка (движок не пишет в общий лог сам — эмитит событие). */
data class EngineLogEvent(
    /** Ключ дедупликации/тема (стабильный для одинаковых повторов). */
    val key: String,
    /** Человекочитаемое сообщение. Секреты должны быть замаскированы ДО эмита. */
    val message: String,
    /** Значимость: 0..99 (0 — служебное, 50 — важное, 99 — критическое). */
    val weight: Int,
    val isError: Boolean = false,
    val level: EngineLogLevel = when {
        isError -> EngineLogLevel.ERROR
        weight == 0 -> EngineLogLevel.DEBUG
        else -> EngineLogLevel.INFO
    },
    /** Исходная строка движка до сокращения/форматирования (для подробного режима). */
    val rawMessage: String = message,
)
