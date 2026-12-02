// Перенесено из qWDTT (SpaceNeuroX/proxy-turn-vk-android), GPL-3.0. Адаптация: TURNPLUS Client.
package com.turnplus.engine.wdtt

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import com.turnplus.core.engine.EngineLogEvent
import com.turnplus.core.engine.EngineLogLevel
import com.turnplus.core.engine.EngineStartConfig
import com.turnplus.core.engine.EngineState
import com.turnplus.core.engine.EngineStats
import com.turnplus.core.engine.LatencyResult
import com.turnplus.core.engine.TestOutcome
import com.turnplus.core.engine.VpnEngine
import com.turnplus.core.engine.WdttConnectionMode
import com.turnplus.core.engine.WdttParams
import com.turnplus.core.net.NetworkDns
import com.turnplus.core.tun.TunParams
import com.turnplus.engine.wdtt.network.GoDnsProbe
import com.turnplus.engine.wdtt.tunnel.RawTunEngine
import com.turnplus.engine.wdtt.tunnel.RawTunHost
import com.turnplus.engine.wdtt.tunnel.RawTunVpnService
import com.turnplus.engine.wdtt.tunnel.TunFdBridge
import com.turnplus.engine.wdtt.tunnel.WgTunnelHelper
import com.wireguard.android.backend.GoBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlin.coroutines.coroutineContext
import java.io.File
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import kotlin.math.pow

/**
 * Движок режима A (WDTT через VK TURN) — реализация [VpnEngine] и перенос
 * оркестрации qWDTT TunnelManager: сборка CLI, запуск Go-процесса,
 * парсинг stdout (креды/капча/WRAP/TURN/DTLS/статистика/конфиги),
 * circuit-breaker, watchdog, pause/resume, тест сервера (-ping-only).
 *
 * Адаптация TURNPLUS (только привязки, логика дословно):
 * - SettingsStore/ProfilesStore/TunnelManager не читаются: параметры приходят
 *   в [WdttParams] (core), TUN-настройки — в [tunParams] (TunParams из core);
 *   трафик профиля не инкрементируется (нет ProfilesStore) — только
 *   [lastSessionTrafficMb];
 * - бинарник — libwdtt.so (не libclient.so), сборка CLI — в [WdttParamsCodec];
 * - VK-аккаунт (VkAuthWebViewManager) не переносится: VK_AUTH_REQUIRED →
 *   Failed("режим аккаунта не поддерживается");
 * - captcha-решатель — через [captchaBridge] (в qWDTT —
 *   CaptchaWebViewManager/ManlCaptchaWebViewManager);
 * - ConnectionPipelineState (визуальная схема шагов) не переносится: вместо
 *   неё этапы отражаются в EngineState.Connecting(step);
 * - isSwitching-механика (мягкое переключение с сохранением WG/поднятым
 *   VPN, keepWireGuardOnNextConfig, preservedWireGuardConfig) упрощена до
 *   stop()+start(): повторный start() при активном туннеле сначала
 *   останавливает его. Для raw-режима мягкий перезапуск транспорта всё ещё
 *   использует RawTunEngine.prepareForTransportRestart (fd переиспользуется).
 * - дедупликация логов updateLog не переносится (её делает AppLogger по
 *   EngineLogEvent.key); стабильные ключи событий и счётчики
 *   circuit-breaker перенесены дословно.
 */
/** Шаг машинной диагностики WDTT (`DIAG|{"ev":"step",...}`). */
data class WdttDiagStep(
    val id: String,
    val title: String,
    val state: String,
    val text: String,
    val timestampMs: Long = System.currentTimeMillis(),
)

/** Итоговый вердикт диагностики WDTT (`DIAG|{"ev":"verdict",...}`). */
data class WdttDiagVerdict(
    val code: String,
    val sev: String,
    val title: String,
    val text: String,
    val actions: List<String> = emptyList(),
    val facts: Map<String, String> = emptyMap(),
    val timestampMs: Long = System.currentTimeMillis(),
)

/** Состояние последнего прогона диагностики соединения WDTT. */
data class WdttDiagSessionState(
    val running: Boolean = false,
    val trigger: String = "manual",
    val mode: String = "",
    val steps: List<WdttDiagStep> = emptyList(),
    val verdict: WdttDiagVerdict? = null,
)

/** События переключения и отказа VK-звонков из пула во время работы туннеля. */
sealed interface WdttHashEvent {
    data class Failed(val hash: String, val reason: String) : WdttHashEvent
    data class Switched(val fromHash: String, val toHash: String) : WdttHashEvent
    data class PoolExhausted(val reason: String) : WdttHashEvent
}

class WdttEngine private constructor(private val appContext: Context) : VpnEngine, RawTunHost {

    companion object {
        private const val TAG = "WdttEngine"

        @Volatile
        private var instance: WdttEngine? = null

        /** Один экземпляр на приложение (в qWDTT TunnelManager был object-синглтоном). */
        fun getInstance(context: Context): WdttEngine =
            instance ?: synchronized(this) {
                instance ?: WdttEngine(context.applicationContext).also { instance = it }
            }

        private const val STALE_STATS_MS = 90_000L
        private const val HEALTH_CHECK_GRACE_MS = 120_000L
        /** Сколько ждём подъёма TUN/WG до перевода «Подключение…» в ошибку. */
        private const val CONNECT_TIMEOUT_MS = 40_000L
        private const val MIN_RECONNECT_INTERVAL_MS = 10_000L
        private const val ERROR_COUNTER_RESET_MS = 60_000L
        private const val MAX_RESTART_BACKOFF_SEC = 30
        private const val LOG_REPLAY = 64
        private const val PING_TIMEOUT_MS = 90_000L
        /** Имя потока единственного JNI-исполнителя libwg-go (видно в tombstone/ANR). */
        private const val WG_JNI_THREAD_NAME = "wdtt-wg-jni"
        private const val VK_ACCOUNT_UNSUPPORTED =
            "Режим аккаунта VK пока не поддерживается — используйте анонимный режим (хеш звонка)"

        /** Fallback Raw MTU, если сервер не прислал числовой MTU (T11: было 1350). */
        private const val DEFAULT_RAW_MTU_FALLBACK = WdttMtuPolicy.DEFAULT_RAW_MTU_FALLBACK

        /** Сервер прямо сказал, что с паролем/устройством; повторять бессмысленно (DiagVerdict.FATAL_CODES из qWDTT). */
        private val DIAG_FATAL_CODES =
            setOf("password_unknown", "password_expired", "password_deactivated", "device_limit")
    }

    /** Единый управляемый scope движка (защита от утечек, как TunnelManager.scope). */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startMutex = Mutex()
    private val stopMutex = Mutex()
    private val reconnectMutex = Mutex()

    /**
     * Единственный поток, на котором движок входит в JNI-библиотеку libwg-go
     * (GoBackend: wgTurnOn/wgTurnOff/wgSetConfig/wgGetConfig, а также загрузка
     * libwg-go.so при инициализации класса GoBackend). libwg-go и libbox — два
     * Go c-shared рантайма в одном процессе; их вызовы не должны идти из разных
     * потоков Dispatchers.IO/Default (класс диагностированных SIGSEGV).
     * Потоки daemon: исполнитель живёт столько же, сколько процесс-синглтон движка.
     */
    private val wgJniExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, WG_JNI_THREAD_NAME).apply { isDaemon = true }
    }
    private val wgJniDispatcher: CoroutineDispatcher = wgJniExecutor.asCoroutineDispatcher()

    /** Строки в stdin Go-процесса пишутся из разных потоков — не даём им перемешаться. */
    private val goStdinLock = Any()

    // ==================== VpnEngine контракт ====================

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state

    private val _stats = MutableStateFlow<EngineStats?>(null)
    override val stats: StateFlow<EngineStats?> = _stats

    private val _logEvents = MutableSharedFlow<EngineLogEvent>(replay = LOG_REPLAY)
    override val logEvents: SharedFlow<EngineLogEvent> = _logEvents

    private val _diagnosticsState = MutableStateFlow<WdttDiagSessionState?>(null)
    val diagnosticsState: StateFlow<WdttDiagSessionState?> = _diagnosticsState

    private val _hashEvents = MutableSharedFlow<WdttHashEvent>(extraBufferCapacity = 32)
    val hashEvents: SharedFlow<WdttHashEvent> = _hashEvents

    // ==================== Публичные точки подключения (app-слой) ====================

    /**
     * Решатель капчи для WBV-режима (место для WebView-решателя из qWDTT).
     * По умолчанию [NoOpCaptchaBridge]: Go получит "error:no captcha solver".
     */
    @Volatile
    var captchaBridge: WdttCaptchaBridge = NoOpCaptchaBridge

    /**
     * TUN-настройки (фильтры приложений / bypass-правила / MTU) из
     * com.turnplus.core.tun.TunParams. App-слой задаёт до start() (в qWDTT
     * их читал SettingsStore внутри сервисов). По умолчанию — полный туннель.
     */
    @Volatile
    var tunParams: TunParams = TunParams()

    /**
     * Трафик сессии (МБ, поле «Трафик:» из [СТАТИСТИКА]). Инкремент профиля
     * не переносится (в qWDTT — ProfilesStore.incrementProfileTraffic).
     */
    @Volatile
    var lastSessionTrafficMb: Double = 0.0
        private set

    // ==================== Состояние сессии ====================

    private var process: Process? = null
    private var readerJob: Job? = null
    private var watchdogJob: Job? = null

    @Volatile
    private var running = false

    @Volatile
    private var stopping = false

    /**
     * Поколение сессии: stop() инкрементирует его, а отложенные start-корутины
     * (процесс, WireGuard, raw TUN) сверяют своё поколение перед входом в JNI.
     * Так stop() во время подключения/переподключения не оставляет поднятым
     * Go-рантайм, который стартовал уже после teardown.
     */
    private val stopEpoch = AtomicInteger(0)

    /** JNI-стоп libwg-go уже выполнен для текущей сессии (ровно один раз). */
    private val stopDone = AtomicBoolean(true)

    /**
     * WG-транспорт реально поднимался в этом процессе. Ленивая инициализация [wgBackend]
     * грузит libwg-go.so в момент первого вызова: «стоп на всякий случай» из сессии, где WG
     * не стартовал (например, Raw TUN), НЕ должен грузить Go-рантайм в teardown —
     * диагностирован SIGSEGV (signal 11) при последующем старте libbox (VLESS) в том же
     * процессе: logcat 30.11 14:06:56 «raw-tun stopped» → «Load libwg-go.so» → 14:07:23
     * «exited due to signal 11» после подключения sing-box.
     */
    @Volatile
    private var wgEverStarted = false

    /** Отложенный старт транспорта (WireGuard/RAW) из парсера stdout — гасится в stop(). */
    private var transportStartJob: Job? = null

    /** Плановый рестарт транспорта (смена сети): log reader не должен сбрасывать running. */
    @Volatile
    private var transportRestartInProgress = false

    /** pause() убил процесс, но сессия жива до resume()/stop(). */
    @Volatile
    private var pausedByUser = false

    /** Go ждёт решения капчи от [captchaBridge] — watchdog не должен рвать этот процесс. */
    @Volatile
    private var captchaPending = false

    /** Экран включён — Go реже шлёт keepalive, пока он выключен (go_client/liveness.go). */
    @Volatile
    private var screenOn = true

    /** Счётчики circuit-breaker (дословный перенос из qWDTT). */
    private var floodCount = 0
    private var mismatchCount = 0
    private var refusedCount = 0
    private var currentHashErrorCount = 0
    private var wrapAuthTimeoutCount = 0
    private var restartAttempts = 0

    private var processStartedAtMs = 0L
    private var lastActiveAtMs = 0L
    private var lastStatsReceivedAtMs = 0L
    private var lastReconnectAtMs = 0L

    @Volatile
    private var activeWorkersValue = 0

    @Volatile
    private var lastUplinkMb = 0.0
    @Volatile
    private var lastDownlinkMb = 0.0
    @Volatile
    private var lastUplinkChangedAtMs = 0L
    @Volatile
    private var lastDownlinkChangedAtMs = 0L

    @Volatile
    private var currentParams: WdttParams? = null

    /** Последний WG-конфиг из рамки (для reloadTunnel при смене IP bypass-доменов). */
    @Volatile
    private var lastWgConfig: String? = null

    /** Имя unix-сокета (без "@") для передачи TUN fd в go_client (rawtun). */
    @Volatile
    private var rawTunSockName: String = ""

    /** Файл-триггер диагностики (-diag-trigger); Go опрашивает его раз в секунду. */
    @Volatile
    private var diagTriggerFile: File? = null

    /** Проверку попросили до запуска процесса — триггер создаётся вместе с ним. */
    @Volatile
    private var pendingManualDiag = false

    /** Заголовок последнего фатального вердикта диагностики (в qWDTT — DiagnosticsState.verdict). */
    @Volatile
    private var lastFatalDiagTitle: String? = null

    // ==================== Транспорт-хелперы ====================

    /**
     * GoBackend для WireGuard-режима. Адаптация: в qWDTT —
     * WdttApplication.getBackend; здесь ленивый синглтон внутри движка.
     * ВАЖНО: app-манифест обязан объявлять
     * com.wireguard.android.backend.GoBackend$VpnService.
     *
     * Инициализация класса GoBackend вызывает SharedLibraryLoader.loadSharedLibrary("wg-go"),
     * то есть грузит libwg-go.so и стартует Go-рантайм на вызывающем потоке, поэтому первое
     * обращение идёт только через [wgHelperOnJniThread] — на выделенном потоке движка.
     */
    private val wgBackend: GoBackend by lazy { GoBackend(appContext) }

    private val wgHelper: WgTunnelHelper by lazy {
        WgTunnelHelper(appContext, wgBackend, wgJniDispatcher).also { helper ->
            helper.logSink = { addNetworkLog(it) }
        }
    }

    /**
     * Первый вход в libwg-go (загрузка .so) и точка вызова её lifecycle-операций:
     * создание [wgHelper]/[wgBackend] принудительно выполняется на [wgJniDispatcher],
     * а сами операции хелпер диспатчит на тот же однопоточный исполнитель.
     */
    private suspend fun wgHelperOnJniThread(): WgTunnelHelper =
        withContext(wgJniDispatcher) { wgHelper }

    /** Пакеты, всегда исключаемые из VPN: само приложение + VK-транспорт (как хардкод qWDTT). */
    private val transportPackages: Set<String> =
        setOf(appContext.packageName, "com.vkontakte.android", "com.vk.calls")

    init {
        // Подключение оркестратора к статическим sink'ам перенесённых сервисов
        // (в qWDTT они звали TunnelManager напрямую).
        RawTunEngine.host = this
        RawTunVpnService.diagSink = { message, isError -> addRawDiagLog(message, isError) }
        TunFdBridge.diagSink = { message, isError -> addRawDiagLog(message, isError) }
        RawTunVpnService.revokeCallback = { onVpnRevoked() }
    }

    override val isRunning: Boolean
        get() = running

    // ==================== start ====================

    override suspend fun start(config: EngineStartConfig): Result<Unit> {
        val wdttConfig = config as? EngineStartConfig.Wdtt
            ?: return Result.failure(
                IllegalArgumentException(
                    "WdttEngine поддерживает только EngineStartConfig.Wdtt (получен ${config::class.simpleName})"
                )
            )
        // Упрощение isSwitching-механики qWDTT: повторный start() при живом
        // туннеле — это stop() + start() (там было мягкое переподключение
        // с сохранением WG-интерфейса; см. kdoc класса).
        if (running) {
            internalStop(failure = null).getOrThrow()
        }
        return startWdtt(wdttConfig.params)
    }

    /**
     * Внутренний запуск (вызывается и из [start], и из переподключений
     * watchdog/restartTransport — там running уже сброшен).
     *
     * [expectedEpoch] — поколение сессии намерения: переподключение передаёт
     * поколение, снятое ДО ожидания [reconnectMutex]/остановки транспорта. Если
     * за это время прошёл stop() — новый Go-рантайм не поднимаем (иначе туннель
     * «воскресает» после того, как пользователь его остановил).
     */
    private suspend fun startWdtt(
        rawParams: WdttParams,
        expectedEpoch: Int = stopEpoch.get(),
    ): Result<Unit> = withContext(Dispatchers.IO) {
        startMutex.withLock {
            startWdttLocked(rawParams, expectedEpoch)
        }
    }

    private suspend fun startWdttLocked(rawParams: WdttParams, sessionEpoch: Int): Result<Unit> {
        val params = rawParams.copy(deviceId = resolveDeviceId(rawParams.deviceId))
        // Поколение уже сменилось, пока ждали startMutex: сессию остановили —
        // поднимать процесс/транспорт после teardown нельзя. Состояние Stopped
        // (а не Failed): это штатный пользовательский останов, ошибки в UI нет.
        if (stopEpoch.get() != sessionEpoch) {
            emitLog("start_cancelled", "Подключение отменено", 50)
            running = false
            _state.value = EngineState.Stopped
            return Result.failure(IllegalStateException("Подключение отменено"))
        }

        // --- Сброс счётчиков/фаз (как не-switching-ветка start() qWDTT) ---
        floodCount = 0
        mismatchCount = 0
        refusedCount = 0
        currentHashErrorCount = 0
        wrapAuthTimeoutCount = 0
        processStartedAtMs = 0L
        lastActiveAtMs = 0L
        lastStatsReceivedAtMs = 0L
        resetTransportTrafficHealth()
        activeWorkersValue = 0
        lastWgConfig = null
        lastFatalDiagTitle = null
        currentParams = params
        stopping = false
        stopDone.set(false)
        pausedByUser = false
        running = false
        _state.value = EngineState.Connecting("DNS")
        _stats.value = EngineStats(summary = "Подключение…")

        return try {
            // --- Валидация (дословно, строки 390-416 оригинала) ---
            val limits = WdttParamsCodec.parseWorkerLimits(params.vkHashes, params.workersPerHash, params.vkAuthMode)
            if (limits == null) {
                emitLog("hash_error", "Ошибка: Хеш не указан", 99, isError = true)
                return failStart("Хеш не указан")
            }
            if (params.password.isBlank()) {
                emitLog("password_error", "Ошибка: пароль подключения не указан", 99, isError = true)
                return failStart("Пароль не указан")
            }
            WdttParamsCodec.socksAuthErrorMessage(params)?.let { reason ->
                emitLog("socks_auth_error", "Ошибка: заполните корректные логин и пароль SOCKS5", 99, isError = true)
                return failStart(reason)
            }

            emitLog(
                "config_info",
                "[Основной] Хешей=${limits.hashCount}, Потоков=${limits.totalWorkers}",
                1,
            )
            if (!params.vkAuthMode.equals("anonymous", ignoreCase = true)) {
                // VkAuthWebViewManager не переносится: Go сам пришлёт VK_AUTH_REQUIRED,
                // на который ответим Failed (см. handleVkAuthRequired).
                emitLog("vk_auth_mode_unsupported", "[VK Auth] Режим аккаунта VK не поддерживается в этой версии", 50, isError = true)
            }

            // CRITICAL FIX (qWDTT): nativeLibraryDir с extractNativeLibs="true".
            // Адаптация TURNPLUS: бинарник называется libwdtt.so.
            val binaryPath = appContext.applicationInfo.nativeLibraryDir + "/libwdtt.so"
            if (!File(binaryPath).exists()) {
                emitLog("binary_error", "Ошибка: Бинарный файл не найден ($binaryPath)", 99, isError = true)
                return failStart("Бинарный файл не найден")
            }

            withContext(Dispatchers.IO) {
                ensureTransportStopped(params.listenPort)
                // VkCaptchaProfile.writeForGo не переносится (нет captcha-профиля qWDTT).
            }

            // --- Сборка CLI (дословный перенос строк 446-570 — см. WdttParamsCodec) ---
            val cmd = WdttParamsCodec.buildCommandLine(binaryPath, params, appContext.cacheDir).toMutableList()

            // DNS текущей сети (оператор или роутер Wi-Fi): запасной, если
            // выбранный DNS не отвечает, и основной для «Операторского».
            val networkDns = NetworkDns.current(appContext)
            if (networkDns.isNotEmpty()) {
                cmd.add("-dns-fallback")
                cmd.add(networkDns.joinToString(","))
            }

            // Триггер диагностики: создание/удаление как в оригинале.
            val triggerFile = File(appContext.cacheDir, "diag.trigger")
            diagTriggerFile = triggerFile
            if (pendingManualDiag) {
                pendingManualDiag = false
                runCatching { triggerFile.writeText("1") }
            } else {
                runCatching { triggerFile.delete() }
            }

            // rawtun: TUN-fd прилетит позже через unix-сокет.
            if (params.connectionMode == WdttConnectionMode.RAW_TUNNEL) {
                rawTunSockName = TunFdBridge.newSocketName()
                WdttParamsCodec.addTunFdSockArg(cmd, rawTunSockName)
                emitLog("conn_mode", "[СЕТЬ] Режим: VPN (raw-IP, без WireGuard)", 1)
            } else if (params.connectionMode == WdttConnectionMode.VPN) {
                emitLog("conn_mode", "[СЕТЬ] Режим: VPN (WireGuard)", 1)
            } else {
                val authLabel = if (params.socksAuthEnabled) ", с авторизацией" else ""
                emitLog("conn_mode", "[СЕТЬ] Режим: SOCKS5 (${params.socksListenAddress}$authLabel), без VPN", 1)
            }

            if (params.vkAuthMode.equals("anonymous", ignoreCase = true)) {
                emitLog("vk_anon_path", "[КЛИЕНТ] Режим VK: ${params.vkAnonPath}", 1)
            }
            emitLog("obfs_mode", "[СЕТЬ] Маскировка: ${WdttParamsCodec.obfsModeDisplay(params.obfsMode)}", 1)
            if (params.noDtls) {
                emitLog(
                    "no_dtls",
                    "[СЕТЬ] Транспорт: без DTLS (RTP-obfs напрямую, нужен сервер с -listen-direct)",
                    1,
                )
            }
            val turnTransport = WdttParamsCodec.normalizeTurnTransport(params.turnTransport)
            emitLog(
                "turn_transport",
                "[СЕТЬ] TURN: ${turnTransport.uppercase()}" +
                    if (params.turnHosts.isNotBlank()) ", свои адреса: ${params.turnHosts.trim()}" else "",
                1,
            )

            // --- DNS precheck (дословно, строки 572-632; isSwitching-ретраи
            // не переносились — switching упрощён до stop+start) ---
            setConnectingStep("DNS")
            var dnsProbe = GoDnsProbe.check(params.goDns, networkDns = networkDns)
            if (!dnsProbe.reachable) {
                // Запасной вариант: для обычного выбора — DNS сети, для
                // «Операторского» — Яндекс. Go-клиент переключается так же.
                val isOperator = params.goDns.trim().equals("operator", ignoreCase = true)
                val fallback = when {
                    isOperator -> GoDnsProbe.check("yandex")
                    networkDns.isNotEmpty() -> GoDnsProbe.checkServers("DNS сети", networkDns)
                    else -> null
                }
                if (fallback?.reachable == true) {
                    emitLog(
                        "go_dns_fallback",
                        "[СЕТЬ] ${dnsProbe.title} не отвечает — используем ${fallback.title} (${fallback.okHosts.joinToString(", ")})",
                        50,
                    )
                    dnsProbe = fallback
                } else if (fallback != null) {
                    emitLog(
                        "go_dns_fallback_fail",
                        "[СЕТЬ] Запасной ${fallback.title} тоже недоступен: ${fallback.statusText}",
                        50,
                        isError = true,
                    )
                }
            }
            if (!dnsProbe.reachable) {
                emitLog("go_dns_precheck_fail", "[СЕТЬ] DNS недоступен: ${dnsProbe.statusText}", 50, isError = true)
                emitLog(
                    "go_dns_tip",
                    "[СЕТЬ] Смените DNS в настройках приложения (Операторский / Яндекс / Cloudflare / Google / DoH / Свой)",
                    50,
                    isError = true,
                )
                return failStart("DNS недоступен")
            }
            emitLog("go_dns_precheck_ok", "[СЕТЬ] DNS доступен: ${dnsProbe.statusText}", 5, level = EngineLogLevel.SUCCESS)

            if (!coroutineContext.isActive) {
                return failStart("Подключение прервано")
            }
            // stop() мог пройти, пока шли DNS-проверки: не поднимаем Go-процесс после teardown.
            if (stopEpoch.get() != sessionEpoch) {
                emitLog("start_cancelled", "Подключение отменено", 50)
                return failStart("Подключение отменено")
            }

            // --- Запуск Go-процесса (дословно, строки 662-683) ---
            val pb = ProcessBuilder(cmd)
            pb.directory(appContext.filesDir) // Устанавливаем рабочую директорию
            pb.redirectErrorStream(true)

            // Set LD_LIBRARY_PATH
            val env = pb.environment()
            env["LD_LIBRARY_PATH"] = appContext.applicationInfo.nativeLibraryDir

            process = pb.start()
            processStartedAtMs = System.currentTimeMillis()
            if (!screenOn) writeGoCommand("SCREEN_OFF")
            wrapAuthTimeoutCount = 0
            lastActiveAtMs = 0L
            lastStatsReceivedAtMs = System.currentTimeMillis()
            transportRestartInProgress = false
            running = true
            setConnectingStep("VK")
            _stats.value = EngineStats(summary = "Ожидание данных...")
            startLogReader()
            startWatchdog(params)

            // stop() мог пройти между проверкой поколения и стартом процесса:
            // сессия уже свёрнута, поэтому новый Go-процесс/транспорт сразу гасим
            // штатным teardown (под stopMutex — без гонки с параллельным stop()),
            // иначе туннель «воскресает» после явного останова («не закрывается»).
            if (stopEpoch.get() != sessionEpoch) {
                emitLog("start_cancelled", "Подключение отменено", 50)
                internalStop(failure = null)
                return Result.failure(IllegalStateException("Подключение отменено"))
            }

            Log.i(TAG, "Go-процесс запущен: mode=${params.connectionMode.cliValue}")
            Result.success(Unit)
        } catch (e: CancellationException) {
            emitLog("start_cancelled", "Подключение отменено", 50)
            _state.value = EngineState.Failed("Подключение отменено")
            throw e
        } catch (e: Exception) {
            emitLog("critical_start_error", "Критическая ошибка запуска: ${e.readableMessage()}", 99, isError = true)
            Log.e(TAG, "start failed", e)
            _state.value = EngineState.Failed("Критическая ошибка запуска: ${e.readableMessage()}")
            Result.failure(e)
        }
    }

    /** Аварийное завершение фазы подключения (аналог abortStart + finishConnectingFailed). */
    private fun failStart(reason: String): Result<Unit> {
        transportRestartInProgress = false
        running = false
        _state.value = EngineState.Failed(reason)
        return Result.failure(IllegalStateException(reason))
    }

    // ==================== Парсер stdout Go-процесса ====================

    /** Перенос startLogReader() qWDTT: строки 770-1322, эвристики дословно. */
    @SuppressLint("StaticFieldLeak")
    private fun startLogReader() {
        readerJob = scope.launch {
            val observedProcess = process ?: return@launch
            val reader = observedProcess.inputStream.bufferedReader()
            var collectingConfig = false
            val configBuilder = StringBuilder()
            var collectingRawConfig = false
            val rawConfigBuilder = StringBuilder()

            try {
                var lastResetTime = System.currentTimeMillis()

                reader.forEachLine { line ->
                    // Периодический сброс счетчиков ошибок (раз в 60 сек)
                    val now = System.currentTimeMillis()
                    if (now - lastResetTime > ERROR_COUNTER_RESET_MS) {
                        refusedCount = 0
                        floodCount = 0
                        mismatchCount = 0
                        currentHashErrorCount = 0
                        lastResetTime = now
                    }

                    // Чистим лог от даты из Go (например, "2023/10/24 12:34:56.123456 [ВОРКЕР...")
                    val msgPrefixReplaced =
                        line.replace(Regex("^\\d{4}/\\d{2}/\\d{2}\\s\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?\\s"), "")
                    val lineTrim = msgPrefixReplaced.trim()

                    // SOCKS IPv6: туннель только IPv4 — клиент сам уйдёт на A-запись.
                    if (isBenignSocksIpv6Noise(lineTrim)) {
                        return@forEachLine
                    }

                    // Проверка соединения через VK: машинные события и её же строки лога
                    // разбираем здесь, до эвристик ниже.
                    if (lineTrim.startsWith("DIAG|")) {
                        onDiagnosticsEvent(lineTrim)
                        return@forEachLine
                    }
                    if (lineTrim.startsWith("[ДИАГ]")) {
                        logDiagnosticsLine(lineTrim)
                        return@forEachLine
                    }

                    val isError = lineTrim.contains("Ошибка", true) || lineTrim.contains("error", true) ||
                        lineTrim.contains("FAIL", true) || lineTrim.contains("timeout", true) ||
                        lineTrim.contains("refused", true) || lineTrim.contains("FATAL_AUTH", true)

                    // 0. FATAL AUTH — мгновенная остановка (пароль / срок / устройство)
                    if (lineTrim.contains("FATAL_AUTH")) {
                        val reason = when {
                            lineTrim.contains("неверный пароль") -> "Неверный пароль подключения"
                            lineTrim.contains("истёк") -> "Срок действия пароля истёк"
                            lineTrim.contains("другому устройству") -> "Пароль привязан к другому устройству"
                            else -> "Ошибка авторизации"
                        }
                        handleCriticalError("\uD83D\uDD12 $reason. Воркеры остановлены.")
                        return@forEachLine
                    }

                    // 0a. WRAP auth timeout — не фатально для отдельного воркера.
                    // Критично только, когда за стартовое окно не поднялся ни один поток.
                    if (lineTrim.contains("WRAP_AUTH_TIMEOUT", true)) {
                        if (activeWorkersValue > 0) {
                            wrapAuthTimeoutCount = 0
                            emitLog(
                                "wrap_timeout_recovered",
                                "[WRAP] Один поток не прошёл handshake, активных=$activeWorkersValue; повторяем",
                                50,
                                isError = true,
                            )
                        } else {
                            wrapAuthTimeoutCount++
                            emitLog("wrap_timeout_wait", wrapHandshakeWaitMessage(wrapAuthTimeoutCount), 50, isError = true)
                            emitLog(
                                "wrap_timeout_hint",
                                "[ПОДСКАЗКА] Проверьте пароль профиля, IP/порт сервера и что wdtt-server запущен. " +
                                    "Если VK режет UDP — попробуйте другую сеть или меньше потоков.",
                                50,
                                isError = true,
                            )
                        }
                        return@forEachLine
                    }

                    // 0b. CAPTCHA_SOLVE — запрос от Go для WBV-режима.
                    if (lineTrim.startsWith("CAPTCHA_SOLVE|")) {
                        val payload = lineTrim.substringAfter("CAPTCHA_SOLVE|")
                        val parts = payload.split("|", limit = 3)
                        when (parts.size) {
                            3 -> {
                                scope.launch { handleCaptchaSolve(parts[0], parts[1], parts[2]) }
                            }
                            2 -> {
                                scope.launch { handleCaptchaSolve("selected", parts[0], parts[1]) }
                            }
                            else -> {
                                writeCaptchaResult("error:invalid CAPTCHA_SOLVE format")
                            }
                        }
                        return@forEachLine
                    }

                    // 0c. VK_AUTH_REQUIRED — обновление TURN через аккаунт VK.
                    if (lineTrim.startsWith("VK_AUTH_REQUIRED|")) {
                        val hash = lineTrim.substringAfter("VK_AUTH_REQUIRED|").trim()
                        if (hash.isNotEmpty()) {
                            scope.launch { handleVkAuthRequired(hash) }
                        }
                        return@forEachLine
                    }

                    // 0d. События пула VK-звонков (отказ, переключение на запасной, исчерпание).
                    if (lineTrim.startsWith("HASH_FAILED|")) {
                        val parts = lineTrim.split("|", limit = 3)
                        val failedHash = parts.getOrNull(1).orEmpty().trim()
                        val reason = parts.getOrNull(2).orEmpty().trim()
                        if (failedHash.isNotEmpty()) {
                            _hashEvents.tryEmit(WdttHashEvent.Failed(failedHash, reason))
                            emitLog(
                                "vk_pool_fail_${failedHash.take(8)}",
                                "[VK Pool] Звонок ${failedHash.take(8)}… не отвечает ($reason), исключаем из пула",
                                20,
                                isError = true,
                                level = EngineLogLevel.WARN,
                            )
                        }
                        return@forEachLine
                    }
                    if (lineTrim.startsWith("HASH_SWITCHED|")) {
                        val parts = lineTrim.split("|", limit = 3)
                        val fromHash = parts.getOrNull(1).orEmpty().trim()
                        val toHash = parts.getOrNull(2).orEmpty().trim()
                        if (toHash.isNotEmpty()) {
                            currentHashErrorCount = 0
                            _hashEvents.tryEmit(WdttHashEvent.Switched(fromHash, toHash))
                            emitLog(
                                "vk_pool_switch_${toHash.take(8)}",
                                "[VK Pool] Переключились на рабочий звонок ${toHash.take(8)}…",
                                10,
                                level = EngineLogLevel.SUCCESS,
                            )
                        }
                        return@forEachLine
                    }
                    if (lineTrim.startsWith("HASH_POOL_EXHAUSTED|")) {
                        val reason = lineTrim.substringAfter("HASH_POOL_EXHAUSTED|").trim()
                        _hashEvents.tryEmit(WdttHashEvent.PoolExhausted(reason))
                        handleCriticalError("Все звонки в пуле недоступны. Проверьте пул или создайте новые.")
                        return@forEachLine
                    }

                    // 1. ПРЕДОХРАНИТЕЛЬ (Circuit Breaker) — дословно.
                    if (isError) {
                        when {
                            lineTrim.contains("Flood control", true) -> {
                                floodCount++
                                if (floodCount >= 5) {
                                    handleCriticalError("Flood Control (ВК ограничил ваш IP). Попробуйте позже.")
                                    return@forEachLine
                                }
                            }
                            lineTrim.contains("ip mismatch", true) -> {
                                mismatchCount++
                                if (mismatchCount >= 5) {
                                    handleCriticalError("IP Mismatch (IP утерян). Попробуйте переподключиться.")
                                    return@forEachLine
                                }
                            }
                            lineTrim.contains("connection refused", true) || lineTrim.contains("timeout", true) -> {
                                // Огромный лимит, потому что каждый воркер кидает эту ошибку при смене сети
                                refusedCount++
                                if (refusedCount >= 400) {
                                    handleCriticalError("Критическое отсутствие сети (400+ таймаутов). Отключение.")
                                    return@forEachLine
                                }
                            }
                            lineTrim.contains("9000") || lineTrim.contains("Call not found", true) -> {
                                val singleHashMode = WdttParamsCodec.parseVkHashes(
                                    currentParams?.vkHashes.orEmpty(),
                                ).size <= 1
                                if (singleHashMode) {
                                    currentHashErrorCount++
                                    // Нужно больше попыток, так как 1 воркер может спамить
                                    if (currentHashErrorCount >= 10) {
                                        handleHashError()
                                        return@forEachLine
                                    }
                                }
                            }
                        }
                    }

                    // 1. Статистика (Обновляемая строка)
                    if (lineTrim.contains("[СТАТИСТИКА]")) {
                        val msg = lineTrim.substringAfter("[СТАТИСТИКА]").trim()
                        lastStatsReceivedAtMs = now

                        val match = Regex("Активных:\\s*(\\d+)").find(msg)
                        var activeWorkersNow: Int? = null
                        if (match != null) {
                            val active = match.groupValues[1].toIntOrNull() ?: 0
                            activeWorkersValue = active
                            activeWorkersNow = active
                            if (active > 0) {
                                lastActiveAtMs = now
                                wrapAuthTimeoutCount = 0
                                // Страховка: воркеры работают — транспорт жив, даже если
                                // событие WG/RAW/SOCKS не распознано. Только для SOCKS:
                                // в RAW/VPN-режимах VK TURN поднимается ЗАДОЛГО до TUN/
                                // WireGuard, и «активные воркеры» не означают готовность.
                                // Диагностировано: статус «Подключено» при i/o timeout
                                // RAWCONF — пользователь видел подключение без TUN и
                                // без трафика («затупы»).
                                if (_state.value is EngineState.Connecting &&
                                    currentParams?.connectionMode == WdttConnectionMode.SOCKS
                                ) {
                                    _state.value = EngineState.Connected
                                }
                            }
                        }

                        // Трафик сессии: инкремент профиля НЕ переносится
                        // (нет ProfilesStore) — храним последнее значение.
                        Regex("Трафик:\\s*([\\d.,]+)").find(msg)
                            ?.groupValues?.getOrNull(1)
                            ?.replace(",", ".")
                            ?.toDoubleOrNull()
                            ?.let { lastSessionTrafficMb = it }

                        val downlinkMb = Regex("↓\\s*([\\d.,]+)").find(msg)
                            ?.groupValues?.getOrNull(1)?.replace(",", ".")?.toDoubleOrNull()
                        val uplinkMb = Regex("↑\\s*([\\d.,]+)").find(msg)
                            ?.groupValues?.getOrNull(1)?.replace(",", ".")?.toDoubleOrNull()
                        if (downlinkMb != null && uplinkMb != null) {
                            if (downlinkMb > lastDownlinkMb) lastDownlinkChangedAtMs = now
                            if (uplinkMb > lastUplinkMb) lastUplinkChangedAtMs = now
                            lastDownlinkMb = downlinkMb
                            lastUplinkMb = uplinkMb
                        }

                        val previousStats = _stats.value
                        _stats.value = EngineStats(
                            activeWorkers = activeWorkersNow ?: previousStats?.activeWorkers,
                            downMb = downlinkMb ?: previousStats?.downMb ?: 0.0,
                            upMb = uplinkMb ?: previousStats?.upMb ?: 0.0,
                            summary = msg,
                        )
                        emitLog("stats", "[СТАТИСТИКА] $msg", 0, level = EngineLogLevel.DEBUG, rawMessage = lineTrim)
                        return@forEachLine
                    }

                    // 2. Этапы подключения и Ошибки
                    when {
                        // ═══ Авто-оркестратор капчи ═══
                        lineTrim.contains("[КАПЧА] AUTO:") -> {
                            var text = lineTrim.substringAfter("[КАПЧА] AUTO:").trim()
                            text = text.replace(Regex("\\s*\\([^)]+\\)\\s*"), " ").trim()

                            val isErr = text.contains("ошибка", true) ||
                                text.contains("timeout", true) ||
                                text.contains("не решил", true)
                            val isDone = text.contains("решил") || text.contains("решила")
                            val stableKey = when {
                                text.contains("старт") -> "captcha_auto_1"
                                text.contains("Go v2") && text.contains("2 попыт") -> "captcha_auto_2"
                                text.contains("WBV Auto попытка") -> "captcha_auto_3"
                                text.contains("финальная") -> "captcha_auto_4"
                                text.contains("ручной WebView") -> "captcha_auto_5"
                                isDone -> "captcha_auto_done"
                                else -> "captcha_auto_${text.take(18).hashCode()}"
                            }
                            val lvl = when {
                                isErr -> EngineLogLevel.ERROR
                                isDone -> EngineLogLevel.SUCCESS
                                else -> EngineLogLevel.INFO
                            }
                            emitLog(stableKey, "[КАПЧА AUTO] $text", 5, isErr, level = lvl, rawMessage = lineTrim)
                        }

                        // ═══ RJS капча логи: [КАПЧА RJS] со стабильными ключами-шагами ═══
                        lineTrim.contains("[КАПЧА] RJS:") -> {
                            // Удаляем тайминги и лишние скобки: (123мс), (diff=2), (общее время...)
                            var text = lineTrim.substringAfter("[КАПЧА] RJS:").trim()
                            text = text.replace(Regex("\\s*\\([^)]+\\)\\s*"), " ").trim()

                            val stableKey = when {
                                text.contains("Загрузка") || text.contains("fetch") -> "captcha_rjs_1"
                                text.contains("PoW") -> "captcha_rjs_2"
                                text.contains("осматривает") || text.contains("человек") -> "captcha_rjs_3"
                                text.contains("captchaNotRobot") || text.contains("Отправка") -> "captcha_rjs_4"
                                text.contains("endSession") -> "captcha_rjs_5"
                                text.contains("решена") -> "captcha_rjs_6"
                                else -> "captcha_rjs_${text.take(15).hashCode()}"
                            }
                            val lvl = if (text.contains("решена")) EngineLogLevel.SUCCESS else EngineLogLevel.INFO
                            emitLog(stableKey, "[КАПЧА RJS] $text", 5, level = lvl, rawMessage = lineTrim)
                        }

                        // ═══ WV капча логи от Go: [КАПЧА WBV] со стабильными ключами ═══
                        lineTrim.contains("[КАПЧА] WBV:") -> {
                            var text = lineTrim.substringAfter("[КАПЧА] WBV:").trim()
                            text = text.replace(Regex("\\s*\\([^)]+\\)\\s*"), " ").trim()

                            val isErr = text.contains("Ошибка")
                            val stableKey = when {
                                text.contains("Запрос") -> "captcha_wv_step_2" // Step 2 (после создания WV)
                                text.contains("Токен") -> "captcha_wv_step_5"  // Step 5 (перед уничтожением)
                                isErr -> "captcha_wv_err"
                                else -> "captcha_wv_go_other"
                            }
                            emitLog(stableKey, "[КАПЧА WBV] $text", 5, isErr, rawMessage = lineTrim)
                        }

                        lineTrim.contains("Старт") || lineTrim.contains("Ожидайте") -> {
                            emitLog("creds_start", "[ВК] Получение учетных данных...", 2, rawMessage = lineTrim)
                            setConnectingStep("VK")
                        }
                        lineTrim.contains("Креды получены") ->
                            emitLog("creds_lifetime", lineTrim, 2, rawMessage = lineTrim)
                        lineTrim.contains("Креды OK") || lineTrim.contains("Первые креды") -> {
                            emitLog("creds_ok", "[ВК] Учетные данные проверены ✓", 2, level = EngineLogLevel.SUCCESS, rawMessage = lineTrim)
                            setConnectingStep("WRAP")
                        }
                        lineTrim.contains("Решаю VK Smart Captcha") -> {
                            emitLog("captcha_start", "[КАПЧА] Решение капчи...", 5, rawMessage = lineTrim)
                            setConnectingStep("Капча")
                        }
                        lineTrim.contains("Smart Captcha решена") -> {
                            emitLog("captcha_done", "[КАПЧА] Капча решена ✓", 5, level = EngineLogLevel.SUCCESS, rawMessage = lineTrim)
                            setConnectingStep("WRAP")
                        }
                        lineTrim.contains("капча не решена") || lineTrim.contains("ошибка решения капчи") -> {
                            emitLog("captcha_failed", "[КАПЧА] Ошибка решения капчи", 5, isError = true, rawMessage = lineTrim)
                        }
                        lineTrim.contains("DNS для VK:") -> {
                            // Не дублируем выбор DNS в ленте — достаточно precheck OK/fail.
                        }
                        lineTrim.contains("[WRAP]") -> {
                            val text = lineTrim.substringAfter("[WRAP]").trim()
                            emitLog("wrap_status", "[WRAP] $text", 1, rawMessage = lineTrim)
                            setConnectingStep("TURN")
                        }
                        lineTrim.contains("[TURN]") -> {
                            val text = lineTrim.substringAfter("[TURN]").trim()
                            val turnError = text.contains("Ошибка", true) ||
                                text.contains("не удалось", true) ||
                                text.contains("неполный ответ", true)
                            emitLog("turn_${text.take(32).hashCode()}", "[TURN] $text", 2, turnError, rawMessage = lineTrim)
                        }
                        lineTrim.contains("Relay:") -> {
                            setConnectingStep("DTLS")
                        }
                        lineTrim.contains("[ПРЯМОЙ]") -> {
                            // Raw/no-DTLS: RTP-obfs AEAD напрямую поверх TURN, без DTLS.
                            setConnectingStep("Потоки")
                        }
                        lineTrim.contains("[DTLS] Рукопожатие") -> {
                            emitLog("dtls_start", "[DTLS] Рукопожатие (Handshake)...", 1, rawMessage = lineTrim)
                        }
                        lineTrim.contains("DTLS ОК") -> {
                            emitLog("dtls_ok", "[DTLS] Соединение установлено ✓", 1, level = EngineLogLevel.SUCCESS, rawMessage = lineTrim)
                            setConnectingStep("Потоки")
                        }
                        lineTrim.contains("[READY]") -> {
                            setConnectingStep(transportStepTitle())
                        }

                        // Ошибки (в конец). [RAW-DIAG] строки исключены: это диагностика
                        // локальной fd-передачи, не сеть до сервера.
                        isError && !lineTrim.contains("[RAW-DIAG") -> {
                            val pipeParts = lineTrim.split(" | ", limit = 2)
                            val mainLine = pipeParts[0]
                            val goHint = pipeParts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                            // Формируем уникальный ключ ошибки на основе её типа (группируем по типу ошибки)
                            val errorKey = when {
                                mainLine.contains("lookup login.vk.ru", true) -> "err_vk_dns"
                                mainLine.contains("connection refused", true) -> "err_conn_refused"
                                mainLine.contains("timeout", true) || mainLine.contains("context canceled", true) -> "err_timeout"
                                mainLine.contains("кредов", true) -> "err_creds"
                                mainLine.contains("DTLS", true) -> "err_dtls"
                                mainLine.contains("[TURN]", true) -> "err_turn"
                                mainLine.contains("[ВОРКЕР", true) -> "err_worker"
                                else -> "general_error_" + mainLine.take(15).hashCode()
                            }
                            val errorMessage = when (errorKey) {
                                "err_vk_dns" ->
                                    "[СЕТЬ] DNS до VK недоступен: login.vk.ru — смените DNS в настройках приложения"
                                "err_dtls", "err_worker" -> shortenWorkerError(mainLine)
                                else -> mainLine
                            }
                            emitLog(errorKey, errorMessage, 99, isError = true, level = EngineLogLevel.ERROR, rawMessage = lineTrim)
                            val hint = goHint ?: connectionErrorHint(mainLine)
                            if (hint != null) {
                                emitLog("${errorKey}_hint", "[ПОДСКАЗКА] $hint", 50, isError = false, level = EngineLogLevel.WARN, rawMessage = lineTrim)
                            }
                            if (errorKey == "err_vk_dns") {
                                emitLog(
                                    "go_dns_tip",
                                    "[СЕТЬ] Откройте настройки сети и выберите другой DNS (Яндекс / Cloudflare / Google / Свой)",
                                    50,
                                    isError = false,
                                    level = EngineLogLevel.WARN,
                                    rawMessage = lineTrim,
                                )
                            }
                        }
                    }

                    // 3. Обработка конфига (Скрываем от пользователя)
                    if (line.contains("╔") && line.contains("WireGuard")) {
                        collectingConfig = true
                        configBuilder.clear()
                        setConnectingStep(transportStepTitle())
                        return@forEachLine
                    } else if (line.contains("╔") && line.contains("RAW Конфиг")) {
                        collectingRawConfig = true
                        rawConfigBuilder.clear()
                        setConnectingStep(transportStepTitle())
                        return@forEachLine
                    } else if (collectingRawConfig) {
                        if (line.contains("╚")) {
                            collectingRawConfig = false
                            handleRawConfFrame(rawConfigBuilder.toString().trim())
                        } else if (line.contains("║")) {
                            val content = line.replace("║", "").trim()
                            if (content.isNotEmpty()) {
                                rawConfigBuilder.appendLine(content)
                            }
                        }
                        return@forEachLine
                    } else if (lineTrim.startsWith("RAWCONF:")) {
                        // Страховка: серверный конфиг может прийти одной строкой
                        // "RAWCONF:ip|dns|mtu" (main.go собирает её в рамку, но
                        // парсер допускает и сырой формат).
                        handleRawConfLine(lineTrim.substringAfter("RAWCONF:"))
                        return@forEachLine
                    } else if (lineTrim.contains("[SOCKS] listening")) {
                        val isRaw = currentParams?.connectionMode == WdttConnectionMode.RAW_TUNNEL
                        val socksAddress = currentParams?.socksListenAddress
                            ?: lineTrim.substringAfter("listening").trim()
                        emitLog("socks_ready", "[SOCKS] listening $socksAddress", 1)
                        // Raw использует тот же локальный Go-listener (userspace WG/
                        // SOCKS-обвязка), но это не финальный шаг для Raw —
                        // дальше идёт RAW-конфиг (рамка выше).
                        if (!isRaw) {
                            markConnected("SOCKS ${currentParams?.socksListenAddress ?: "активен"}")
                        } else {
                            _stats.value = (_stats.value ?: EngineStats()).copy(summary = "Ожидание данных...")
                        }
                        return@forEachLine
                    } else if (lineTrim.contains("[SOCKS] Ошибка") || lineTrim.contains("[SOCKS] Сервер остановлен")) {
                        emitLog("socks_error", lineTrim, 99, isError = true)
                        return@forEachLine
                    } else if (collectingConfig) {
                        if (line.contains("╚")) {
                            collectingConfig = false
                            handleWireGuardConfFrame(configBuilder.toString().trim())
                        } else if (line.contains("║")) {
                            val content = line.replace("║", "").trim()
                            if (content.isNotEmpty()) {
                                configBuilder.appendLine(content)
                            }
                        }
                        return@forEachLine
                    } else if (lineTrim.isNotEmpty() &&
                        !lineTrim.contains("ВОРКЕР") && !lineTrim.contains("ПИНГ") && !lineTrim.contains("Байт/сек")
                    ) {
                        // Строка вообще ни подо что не подошла (panic, linker error и т.п.).
                        // [RAW-DIAG] из go_client (raw_diag.go): в logcat всегда,
                        // в логи движка — только ошибки (вес 50) или служебно (вес 0).
                        val isRawDiag = lineTrim.contains("[RAW-DIAG")
                        val isVerboseGo = isRawDiag ||
                            lineTrim.contains("[ДЕБАГ]") ||
                            lineTrim.contains("[STDIN]") ||
                            lineTrim.contains("[ДИСП]") ||
                            lineTrim.contains("[СЕССИЯ") ||
                            lineTrim.contains("[STREAM ") ||
                            lineTrim.contains("[ГРУППА") ||
                            lineTrim.contains("[КЛИЕНТ]") ||
                            lineTrim.contains("[КОНФИГ]") ||
                            lineTrim.contains("════")
                        if (isRawDiag) {
                            if (isError) Log.w("Go", lineTrim) else Log.i("Go", lineTrim)
                        }
                        emitLog(
                            key = if (isRawDiag) "go_raw_diag_${lineTrim.hashCode()}" else "go_unhandled_${lineTrim.hashCode()}",
                            message = "[Go] $lineTrim",
                            weight = when {
                                isError -> 50
                                isVerboseGo -> 0
                                else -> 3
                            },
                            isError = isError,
                            level = when {
                                isError -> EngineLogLevel.ERROR
                                isVerboseGo -> EngineLogLevel.DEBUG
                                else -> EngineLogLevel.INFO
                            },
                            rawMessage = lineTrim,
                        )
                    }
                }
            } catch (e: Exception) {
                if (!transportRestartInProgress && !stopping) {
                    emitLog("sys_error", "Процесс остановлен: ${e.message}", 50, isError = true)
                }
            } finally {
                // Если процесс умер сам, ловим код выхода
                try {
                    val exitCode = observedProcess.exitValue()
                    if (exitCode != 0 && !transportRestartInProgress && !stopping && !pausedByUser) {
                        emitLog("sys_exit", "Процесс крашнулся с кодом $exitCode", 99, isError = true)
                    }
                } catch (_: IllegalThreadStateException) {
                    if (!transportRestartInProgress && !stopping) {
                        observedProcess.destroy()
                    }
                }
                if (process === observedProcess) {
                    process = null
                    if (!transportRestartInProgress && !stopping && !pausedByUser) {
                        running = false
                        if (_state.value is EngineState.Connecting || _state.value is EngineState.Connected) {
                            _state.value = EngineState.Failed("Go-процесс завершился", fatal = false)
                        }
                    }
                }
            }
        }
    }

    /** Рамка «RAW Конфиг» собрана (перенос строк 1170-1210, ветка collectingRawConfig). */
    private fun handleRawConfFrame(raw: String) {
        // Строки вида "IP = 10.70.x.y", "DNS = ...", "MTU = ..."
        val fields = raw.lines().associate { l ->
            val parts = l.split("=", limit = 2).map { it.trim() }
            parts.getOrElse(0) { "" } to parts.getOrElse(1) { "" }
        }
        val ip = fields["IP"].orEmpty()
        val dnsCsv = fields["DNS"].orEmpty()
        val mtu = fields["MTU"]?.toIntOrNull() ?: DEFAULT_RAW_MTU_FALLBACK
        launchRawTun(ip, dnsCsv, mtu)
    }

    /** Сырая строка "RAWCONF:ip|dns|mtu" (формат main.go до печати рамки). */
    private fun handleRawConfLine(rawConf: String) {
        // T11: разбор вынесен в WdttMtuPolicy (юнит-тесты, единый fallback MTU).
        val conf = WdttMtuPolicy.parseRawConfLine(rawConf)
        if (conf == null) {
            emitLog("rawtun_conf_error", "[RAW] Некорректный конфиг от сервера", 99, isError = true)
            return
        }
        launchRawTun(conf.ip, conf.dnsCsv, conf.mtu)
    }

    /** Запуск raw-VPN с параметрами из RAWCONF (перенос строки 1190 оригинала). */
    private fun launchRawTun(ip: String, dnsCsv: String, mtu: Int) {
        val params = currentParams
        if (ip.isEmpty() || params == null) {
            emitLog("rawtun_conf_error", "[RAW] Некорректный конфиг от сервера", 99, isError = true)
            return
        }
        val sessionEpoch = stopEpoch.get()
        transportStartJob = scope.launch {
            try {
                // stop() уже прошёл — отложенный старт не должен поднимать TUN после teardown.
                if (!running || stopEpoch.get() != sessionEpoch) return@launch
                RawTunEngine.start(
                    appContext,
                    ip,
                    dnsCsv,
                    mtu,
                    rawTunSockName,
                    tunParams,
                    params.goDns,
                    transportPackages,
                )
                // stop() успел во время подъёма TUN — гасим, иначе raw-VPN останется
                // поднятым после teardown и следующий start погонится с ним.
                // NonCancellable: stop() уже отменил transportStartJob, и обычный
                // suspend-вызов здесь не выполнился бы из-за отмены.
                if (stopEpoch.get() != sessionEpoch) {
                    withContext(NonCancellable) {
                        runCatching { RawTunEngine.stop(appContext) }
                    }
                    return@launch
                }
                markConnected("RAW $ip")
                emitLog("rawtun_up", "[RAW] TUN поднят (ip=$ip, mtu=$mtu)", 10, level = EngineLogLevel.SUCCESS)
            } catch (e: CancellationException) {
                // Отмена transportStartJob из stop(): не превращаем её в Failed-состояние.
                throw e
            } catch (e: Exception) {
                val msg = "Ошибка запуска raw-VPN: ${e.readableMessage()}"
                emitLog("rawtun_start_error", msg, 99, isError = true)
                _state.value = EngineState.Failed(msg)
            }
        }
    }

    /** Рамка «WireGuard Конфиг» собрана (перенос строк 1237-1275, ветка collectingConfig). */
    private fun handleWireGuardConfFrame(configStr: String) {
        val params = currentParams
        if (params == null) {
            emitLog("vpn_start_error", "[VPN] Конфиг без активной сессии", 99, isError = true)
            return
        }
        lastWgConfig = configStr
        if (params.connectionMode == WdttConnectionMode.SOCKS) {
            // Userspace WG + SOCKS поднимает Go; Android VPN не трогаем.
            emitLog("socks_wg_conf", "[SOCKS] Конфиг получен, ждём локальный прокси…", 1)
            return
        }
        // keepWireGuardOnNextConfig/preservedWireGuardConfig не переносим:
        // упрощение switching — WG поднимается заново из нового конфига.
        val sessionEpoch = stopEpoch.get()
        transportStartJob = scope.launch {
            try {
                // stop() уже прошёл — отложенный старт не должен входить в JNI libwg-go.
                if (!running || stopEpoch.get() != sessionEpoch) return@launch
                // Фиксируем ДО входа в JNI: ленивая загрузка libwg-go.so при первом
                // обращении обязана происходить только на пути СТАРТА — все teardown-гварды
                // (internalStop/handleReconnectFailed/await) по этому флагу не грузят рантайм.
                wgEverStarted = true
                wgHelperOnJniThread().startTunnel(
                    configStr,
                    tunParams,
                    transportPackages,
                    params.goDns,
                    onRoutesChanged = { reloadWireGuardRoutes() },
                )
                // stop() успел, пока WG поднимался: финальное состояние обязано быть DOWN,
                // иначе libwg-go остаётся поднятым после teardown. NonCancellable — потому
                // что stop() уже отменил transportStartJob и обычный suspend-вызов здесь
                // прервался бы отменой, оставив WG поднятым.
                if (stopEpoch.get() != sessionEpoch) {
                    withContext(NonCancellable) {
                        runCatching { wgHelperOnJniThread().stopTunnel() }
                    }
                    return@launch
                }
                markConnected("WireGuard")
                emitLog("wg_up", "[VPN] WireGuard туннель поднят ✓", 10, level = EngineLogLevel.SUCCESS)
            } catch (e: CancellationException) {
                // Отмена transportStartJob из stop(): не превращаем её в Failed-состояние.
                throw e
            } catch (e: Exception) {
                val msg = "Ошибка запуска VPN: ${e.readableMessage()}"
                emitLog("vpn_start_error", msg, 99, isError = true)
                _state.value = EngineState.Failed(msg)
            }
        }
    }

    /** Перезагрузка WG при изменении IP обходных доменов (аналог TunnelManager.reloadWireGuard). */
    private suspend fun reloadWireGuardRoutes() {
        val config = lastWgConfig ?: return
        val params = currentParams ?: return
        wgHelperOnJniThread().reloadTunnel(
            config,
            tunParams,
            transportPackages,
            params.goDns,
            onRoutesChanged = { reloadWireGuardRoutes() },
        )
    }

    // ==================== Диагностика (DIAG| и [ДИАГ]) ====================

    /**
     * Машинные события netdiag (упрощённый перенос onDiagnosticsEvent: без
     * ConnectionDiagnostics-состояния; фатальные вердикты останавливают сессию
     * дословно как в qWDTT).
     */
    private fun onDiagnosticsEvent(lineTrim: String) {
        val json = runCatching { JSONObject(lineTrim.substringAfter("DIAG|")) }.getOrNull() ?: return
        when (json.optString("ev")) {
            "start" -> {
                val trigger = json.optString("trigger", "manual")
                val mode = json.optString("mode", "")
                _diagnosticsState.value = WdttDiagSessionState(
                    running = true,
                    trigger = trigger,
                    mode = mode,
                    steps = emptyList(),
                    verdict = null,
                )
                emitLog(
                    "diag_start",
                    "[ДИАГ] Проверка запущена (mode=$mode, trigger=$trigger)",
                    10,
                    level = EngineLogLevel.INFO,
                    rawMessage = lineTrim,
                )
            }
            "step" -> {
                val stepId = json.optString("step")
                val title = json.optString("title")
                val state = json.optString("state")
                val text = json.optString("text")
                val newStep = WdttDiagStep(id = stepId, title = title, state = state, text = text)
                val prev = _diagnosticsState.value ?: WdttDiagSessionState(running = true)
                val updatedSteps = prev.steps.toMutableList()
                val idx = updatedSteps.indexOfFirst { it.id == stepId }
                if (idx >= 0) updatedSteps[idx] = newStep else updatedSteps.add(newStep)
                _diagnosticsState.value = prev.copy(steps = updatedSteps)
                val lvl = when (state) {
                    "fail" -> EngineLogLevel.ERROR
                    "warn" -> EngineLogLevel.WARN
                    "ok" -> EngineLogLevel.SUCCESS
                    else -> EngineLogLevel.INFO
                }
                if (state != "run") {
                    emitLog(
                        "diag_step_${stepId}_$state",
                        "[ДИАГ] $title: $text".trim(),
                        10,
                        isError = state == "fail",
                        level = lvl,
                        rawMessage = lineTrim,
                    )
                }
            }
            "verdict" -> {
                val code = json.optString("code")
                val sev = json.optString("sev", "ok")
                val title = json.optString("title")
                val text = json.optString("text")
                val actionsJson = json.optJSONArray("actions")
                val actions = buildList {
                    if (actionsJson != null) {
                        for (i in 0 until actionsJson.length()) {
                            actionsJson.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                        }
                    }
                }
                val factsJson = json.optJSONObject("facts")
                val facts = buildMap {
                    if (factsJson != null) {
                        val keys = factsJson.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            put(k, factsJson.optString(k))
                        }
                    }
                }
                val verdict = WdttDiagVerdict(
                    code = code,
                    sev = sev,
                    title = title,
                    text = text,
                    actions = actions,
                    facts = facts,
                )
                val prev = _diagnosticsState.value ?: WdttDiagSessionState(running = true)
                _diagnosticsState.value = prev.copy(verdict = verdict)

                val isFatal = code in DIAG_FATAL_CODES
                lastFatalDiagTitle = if (isFatal) title else null
                val lvl = when (sev) {
                    "ok" -> EngineLogLevel.SUCCESS
                    "warn" -> EngineLogLevel.WARN
                    else -> EngineLogLevel.ERROR
                }
                emitLog(
                    "diag_verdict_$code",
                    "[ДИАГ] Итог: $title [$code] $text".trim(),
                    50,
                    isError = sev == "error",
                    level = lvl,
                    rawMessage = lineTrim,
                )
                // Сервер прямо ответил, что с паролем, — воркеры будут
                // биться впустую. Останавливаемся с понятной причиной.
                if (isFatal && activeWorkersValue <= 0) {
                    handleCriticalError("\uD83D\uDD12 $title. Воркеры остановлены.")
                }
            }
            "end" -> {
                _diagnosticsState.value = _diagnosticsState.value?.copy(running = false)
            }
        }
    }

    /** Человекочитаемые строки netdiag ([ДИАГ]...) — перенос logDiagnosticsLine. */
    private fun logDiagnosticsLine(lineTrim: String) {
        val text = lineTrim.removePrefix("[ДИАГ]").trim()
        val key = when {
            text.startsWith("═") -> "diag_head"
            text.startsWith("Итог:") -> "diag_result"
            else -> "diag_" + text.drop(2).substringBefore(':').trim().hashCode()
        }
        emitLog(key, "[ДИАГ] $text", 3, rawMessage = lineTrim)
    }

    /**
     * Запустить проверку соединения. Если Go-процесс работает — сразу (через
     * файл-триггер); если нет — вернёт false, и проверка стартует вместе со
     * следующим подключением.
     */
    fun requestDiagnostics(): Boolean {
        val proc = process
        val trigger = diagTriggerFile
        if (proc != null && proc.isAlive && trigger != null) {
            return runCatching { trigger.writeText("1") }.isSuccess
        }
        pendingManualDiag = true
        return false
    }

    /**
     * Полная диагностика WDTT через VK TURN (`-diag-trigger` при активном туннеле,
     * либо отдельный одноразовый запуск `libwdtt.so -diag` при простое).
     */
    suspend fun runDeepDiagnostics(
        rawParams: WdttParams,
        timeoutMs: Long = 45_000L,
    ): WdttDiagSessionState = withContext(Dispatchers.IO) {
        val params = rawParams.copy(deviceId = resolveDeviceId(rawParams.deviceId))
        if (params.password.isBlank()) {
            val v = WdttDiagVerdict(
                code = "config",
                sev = "error",
                title = "Не задан пароль подключения",
                text = "Укажите пароль подключения у выбранного WDTT-сервера.",
            )
            return@withContext WdttDiagSessionState(running = false, verdict = v).also {
                _diagnosticsState.value = it
            }
        }
        if (WdttParamsCodec.parseVkHashes(params.vkHashes).isEmpty()) {
            val v = WdttDiagVerdict(
                code = "config",
                sev = "error",
                title = "Не заданы ссылки на звонки",
                text = "Укажите ссылку на звонок (ok.ru/joincall/...) в настройках сервера или в глобальных настройках WDTT.",
            )
            return@withContext WdttDiagSessionState(running = false, verdict = v).also {
                _diagnosticsState.value = it
            }
        }

        // Если Go-процесс уже работает — используем встроенный diagWatchdog через файл-триггер.
        val activeProc = process
        val activeTrigger = diagTriggerFile
        if (activeProc != null && activeProc.isAlive && activeTrigger != null) {
            val prevRun = _diagnosticsState.value?.verdict?.timestampMs ?: 0L
            _diagnosticsState.value = WdttDiagSessionState(
                running = true,
                trigger = "manual",
                mode = params.connectionMode.cliValue,
            )
            if (runCatching { activeTrigger.writeText("1") }.isSuccess) {
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    val cur = _diagnosticsState.value
                    if (cur != null && !cur.running && cur.verdict != null && cur.verdict.timestampMs > prevRun) {
                        return@withContext cur
                    }
                    delay(200)
                }
                val timedOut = (_diagnosticsState.value ?: WdttDiagSessionState()).copy(
                    running = false,
                    verdict = WdttDiagVerdict(
                        code = "diag_timeout",
                        sev = "warn",
                        title = "Диагностика не завершилась вовремя",
                        text = "Истёк таймаут ожидания ответа от активного процесса WDTT.",
                    ),
                )
                _diagnosticsState.value = timedOut
                return@withContext timedOut
            }
        }

        val binaryPath = appContext.applicationInfo.nativeLibraryDir + "/libwdtt.so"
        if (!File(binaryPath).exists()) {
            val v = WdttDiagVerdict(
                code = "binary_missing",
                sev = "error",
                title = "Бинарник libwdtt.so не найден",
                text = "Не найден исполняемый файл движка WDTT ($binaryPath).",
            )
            return@withContext WdttDiagSessionState(running = false, verdict = v).also {
                _diagnosticsState.value = it
            }
        }

        val cmd = WdttParamsCodec.buildCommandLine(binaryPath, params, appContext.cacheDir).toMutableList()
        val networkDns = NetworkDns.current(appContext)
        if (networkDns.isNotEmpty()) {
            cmd.add("-dns-fallback")
            cmd.add(networkDns.joinToString(","))
        }
        cmd.add("-diag")

        _diagnosticsState.value = WdttDiagSessionState(
            running = true,
            trigger = "manual",
            mode = params.connectionMode.cliValue,
        )

        var diagProc: Process? = null
        try {
            val pb = ProcessBuilder(cmd)
            pb.directory(appContext.filesDir)
            pb.redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] = appContext.applicationInfo.nativeLibraryDir

            val started = pb.start()
            diagProc = started

            val readerJob = scope.launch {
                runCatching {
                    started.inputStream.bufferedReader().forEachLine { line ->
                        val lineTrim = line.replace(
                            Regex("^\\d{4}/\\d{2}/\\d{2}\\s\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?\\s"),
                            "",
                        ).trim()
                        when {
                            lineTrim.startsWith("DIAG|") -> onDiagnosticsEvent(lineTrim)
                            lineTrim.startsWith("[ДИАГ]") -> logDiagnosticsLine(lineTrim)
                            lineTrim.contains("Ошибка", true) || lineTrim.contains("error", true) -> {
                                emitLog("diag_go_err_${lineTrim.hashCode()}", "[ДИАГ] $lineTrim", 50, isError = true, level = EngineLogLevel.ERROR, rawMessage = lineTrim)
                            }
                        }
                    }
                }
            }

            try {
                withTimeout(timeoutMs) {
                    while (started.isAlive) {
                        delay(100)
                    }
                }
            } catch (_: TimeoutCancellationException) {
                started.destroyForcibly()
                val cur = _diagnosticsState.value ?: WdttDiagSessionState()
                val timedOut = cur.copy(
                    running = false,
                    verdict = cur.verdict ?: WdttDiagVerdict(
                        code = "diag_timeout",
                        sev = "warn",
                        title = "Таймаут диагностики (${timeoutMs / 1000} с)",
                        text = "Проверка через VK TURN не успела завершиться за отведённое время.",
                    ),
                )
                _diagnosticsState.value = timedOut
                return@withContext timedOut
            }

            withTimeoutOrNull(1_000) { readerJob.join() }
            val cur = _diagnosticsState.value ?: WdttDiagSessionState()
            val finished = cur.copy(
                running = false,
                verdict = cur.verdict ?: WdttDiagVerdict(
                    code = "diag_no_verdict",
                    sev = "warn",
                    title = "Диагностика завершилась без вердикта",
                    text = "Код выхода процесса: ${runCatching { started.exitValue() }.getOrDefault(-1)}",
                ),
            )
            _diagnosticsState.value = finished
            finished
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val cur = _diagnosticsState.value ?: WdttDiagSessionState()
            val failed = cur.copy(
                running = false,
                verdict = WdttDiagVerdict(
                    code = "diag_exception",
                    sev = "error",
                    title = "Ошибка запуска диагностики",
                    text = e.readableMessage(),
                ),
            )
            _diagnosticsState.value = failed
            failed
        } finally {
            diagProc?.takeIf { it.isAlive }?.destroyForcibly()
        }
    }

    // ==================== Watchdog (перенос строк 1413-1492) ====================

    /**
     * Проверяет, жив ли Go-процесс. Если умер — перезапускает (экспоненциальный
     * бэкофф). Если процесс жив, но 0 воркеров уже 90 сек — тоже перезапуск
     * (зомби). Нет статистики 90с при живых воркерах — переподключение.
     */
    private fun startWatchdog(params: WdttParams) {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            var zeroWorkersSince = 0L
            delay(10_000) // Даём 10 сек на старт
            while (isActive && running) {
                // Таймаут подключения: TUN/WireGuard обязан подняться за
                // CONNECT_TIMEOUT_MS. Без него недоступный VPS (RAWCONF
                // i/o timeout) держал UI в «Подключение…» бесконечно —
                // диагностированное «зависание» создания туннеля.
                val stateNow = _state.value
                if (
                    stateNow is EngineState.Connecting &&
                    processStartedAtMs > 0L &&
                    !captchaPending &&
                    System.currentTimeMillis() - processStartedAtMs > CONNECT_TIMEOUT_MS
                ) {
                    val reason = "Не удалось подключиться: сервер не ответил за ${CONNECT_TIMEOUT_MS / 1000} с"
                    emitLog("connect_timeout", "❌ $reason", 99, isError = true)
                    internalStop(failure = EngineState.Failed(reason))
                    return@launch
                }
                val proc = process
                if (proc == null || !proc.isAlive) {
                    // Go-процесс мёртв! применяем экспоненциальный бэкофф перед перезапуском
                    val backoffMs = min(
                        MAX_RESTART_BACKOFF_SEC * 1000L,
                        (1000.0 * 2.0.pow(restartAttempts.toDouble())).toLong()
                    )
                    emitLog(
                        "watchdog",
                        "⚠ Процесс упал. Перезапуск... (попытка ${restartAttempts + 1}, задержка ${backoffMs / 1000}s)",
                        50,
                        isError = true,
                    )
                    activeWorkersValue = 0
                    delay(backoffMs)
                    if (running) {
                        restartAttempts = (restartAttempts + 1).coerceAtMost(6)
                        reconnectAll("процесс упал")
                    }
                    return@launch // startWatchdog будет перезапущен из start()
                }

                // Детекция зомби: процесс жив, но 0 воркеров
                val workers = activeWorkersValue
                if (workers <= 0) {
                    if (zeroWorkersSince == 0L) {
                        zeroWorkersSince = System.currentTimeMillis()
                    } else if (
                        wrapAuthTimeoutCount >= 3 &&
                        processStartedAtMs > 0L &&
                        System.currentTimeMillis() - processStartedAtMs > 30_000 &&
                        lastActiveAtMs == 0L &&
                        !captchaPending
                    ) {
                        // Если проверка соединения уже назвала причину — говорим её,
                        // а не гадаем про пароль.
                        val reason = lastFatalDiagTitle
                            ?.let { "\uD83D\uDD12 $it. Воркеры остановлены." }
                            ?: "\uD83D\uDD12 Неверный пароль подключения или несовместимый WRAP. Воркеры остановлены."
                        handleCriticalError(reason)
                        return@launch
                    } else if (System.currentTimeMillis() - zeroWorkersSince > 90_000 && !captchaPending) {
                        emitLog("watchdog", "⚠ Зомби-процесс (0 воркеров 90с). Перезапуск...", 50, isError = true)
                        reconnectAll("зомби-процесс")
                        return@launch
                    }
                } else {
                    zeroWorkersSince = 0L
                    // Успешная активность — сбрасываем счётчик попыток рестарта
                    restartAttempts = 0

                    val now = System.currentTimeMillis()
                    if (
                        processStartedAtMs > 0L &&
                        now - processStartedAtMs > HEALTH_CHECK_GRACE_MS &&
                        lastStatsReceivedAtMs > 0L &&
                        now - lastStatsReceivedAtMs > STALE_STATS_MS &&
                        !captchaPending
                    ) {
                        emitLog(
                            "health_stale",
                            "⚠ Нет статистики от воркеров ${STALE_STATS_MS / 1000}с — переподключение...",
                            50,
                            isError = true,
                        )
                        reconnectAll("зависшее соединение")
                        return@launch
                    }
                }

                delay(5_000)
            }
        }
    }

    // ==================== Переподключение / pause / resume ====================

    /**
     * Смена сети: перезапустить транспорт, сохранив raw TUN fd
     * (RawTunEngine.prepareForTransportRestart) — перенос restartTransport.
     */
    fun restartTransport(reason: String = "смена сети", force: Boolean = false) {
        reconnectInternal(reason, force, preserveTransport = true)
    }

    /** Полное переподключение (watchdog): TUN/WG поднимаются заново. */
    private fun reconnectAll(reason: String, force: Boolean = false) {
        reconnectInternal(reason, force, preserveTransport = false)
    }

    /**
     * Перенос reconnectAll (строки 1523-1590) с упрощением switching: полный
     * stop+start вместо мягкого сохранения WG-интерфейса
     * (keepWireGuardOnNextConfig/preserveVpnDuringReconnect не переносились).
     */
    private fun reconnectInternal(reason: String, force: Boolean, preserveTransport: Boolean) {
        val params = currentParams ?: return
        val sessionEpoch = stopEpoch.get()
        scope.launch {
            reconnectMutex.withLock {
                // Пока ждали mutex, сессию могли остановить (кнопка «Назад»/STOP):
                // переподключение после teardown не должно поднимать Go-рантайм.
                // Сверяем только поколение: running=false бывает и штатно (watchdog
                // переподключает уже умерший процесс), это не признак остановки.
                if (stopEpoch.get() != sessionEpoch) {
                    emitLog("reconnect_skip", "Переподключение отменено: сессия остановлена", 50)
                    return@withLock
                }
                val now = System.currentTimeMillis()
                if (!force && now - lastReconnectAtMs < MIN_RECONNECT_INTERVAL_MS) {
                    emitLog("reconnect_skip", "Переподключение уже выполняется…", 50)
                    return@withLock
                }
                lastReconnectAtMs = now

                transportRestartInProgress = true
                emitLog("reconnect", "🔄 Переподключение ($reason)...", 50)
                try {
                    withContext(Dispatchers.IO) {
                        ensureTransportStopped(params.listenPort)
                        if (params.connectionMode == WdttConnectionMode.RAW_TUNNEL) {
                            if (preserveTransport) {
                                RawTunEngine.prepareForTransportRestart()
                            } else {
                                RawTunEngine.prepareForReconnect()
                            }
                        } else if (params.connectionMode == WdttConnectionMode.VPN && wgEverStarted) {
                            // Упрощение: WG не сохраняем — старт поднимет из нового конфига.
                            // wgEverStarted: не входить в JNI (ленивая загрузка .so), если WG не поднимался.
                            wgHelperOnJniThread().stopTunnel()
                        }
                    }
                    activeWorkersValue = 0
                    processStartedAtMs = 0L
                    lastActiveAtMs = 0L
                    lastStatsReceivedAtMs = 0L
                    resetTransportTrafficHealth()
                    running = false

                    // Поколение сессии фиксировано ДО ожидания reconnectMutex и
                    // остановки транспорта — startWdttLocked сверит его под startMutex
                    // и не поднимет рантайм после прошедшего stop().
                    val result = startWdtt(params, sessionEpoch)
                    if (result.isSuccess) {
                        when (params.connectionMode) {
                            WdttConnectionMode.RAW_TUNNEL -> awaitRawTunReady()
                            WdttConnectionMode.VPN -> awaitWireGuardReady()
                            WdttConnectionMode.SOCKS -> Unit // [SOCKS] listening придёт через reader
                        }
                    } else if (stopEpoch.get() != sessionEpoch) {
                        // Пока переподключались, сессию остановил пользователь/teardown:
                        // не превращаем штатный останов в Failed-ошибку в UI.
                        emitLog("reconnect_cancelled", "Переподключение отменено: сессия остановлена", 50)
                    } else {
                        handleReconnectFailed(result.exceptionOrNull()?.readableMessage() ?: "start failed")
                    }
                } catch (e: CancellationException) {
                    transportRestartInProgress = false
                    throw e
                } catch (e: Exception) {
                    handleReconnectFailed(e.message ?: e::class.java.simpleName)
                } finally {
                    transportRestartInProgress = false
                }
            }
        }
    }

    /** Перенос handleReconnectFailed (строки 747-755). */
    private fun handleReconnectFailed(reason: String) {
        transportRestartInProgress = false
        emitLog("reconnect_fail", "❌ Переподключение не удалось: $reason", 99, isError = true)
        scope.launch {
            // wgEverStarted: если WG не поднимался — его «стоп» лишь лениво загрузил бы
            // libwg-go.so в момент отказа переподключения (см. комментарий у флага).
            if (wgEverStarted) runCatching { wgHelperOnJniThread().stopTunnel() }
            internalStop(failure = EngineState.Failed("Переподключение не удалось: $reason"))
        }
    }

    /** Пауза при потере сети: процесс убивается, сессия логически жива до resume(). */
    fun pause() {
        if (!running) return
        pausedByUser = true
        killProcess() // Не ставим running=false — сервис не должен считать сессию мёртвой
        activeWorkersValue = 0
    }

    /** Сеть появилась: перезапустить транспорт поверх сохранённого raw TUN. */
    fun resume() {
        pausedByUser = false
        restartTransport("сеть появилась", force = true)
    }

    private fun resetTransportTrafficHealth() {
        lastUplinkMb = 0.0
        lastDownlinkMb = 0.0
        lastUplinkChangedAtMs = 0L
        lastDownlinkChangedAtMs = 0L
    }

    /** Дождаться подъёма raw TUN (перенос awaitRawTunReady, строки 1609-1620). */
    private suspend fun awaitRawTunReady(timeoutMs: Long = 20_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (RawTunEngine.running) return
            val proc = process
            if (proc == null || !proc.isAlive) {
                error("RAW: go_client завершился до подъёма TUN")
            }
            delay(100)
        }
        error("RAW TUN не поднялся за ${timeoutMs / 1000} с")
    }

    /** Дождаться подъёма WireGuard (перенос awaitWireGuardReady, строки 1622-1637). */
    private suspend fun awaitWireGuardReady(timeoutMs: Long = 20_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            // Транспорт поднимается асинхронно: не трогаем libwg-go до его реального старта,
            // иначе первый watchdog-опрос лениво загрузил бы .so (не путь старта).
            if (!wgEverStarted) {
                delay(100)
                continue
            }
            when (wgHelperOnJniThread().watchdogState()) {
                WgTunnelHelper.WatchdogState.UP,
                WgTunnelHelper.WatchdogState.DISABLED_BY_EMPTY_WHITELIST -> return
                else -> Unit
            }
            val proc = process
            if (proc == null || !proc.isAlive) {
                error("WireGuard: go_client завершился до подъёма VPN")
            }
            delay(100)
        }
        error("WireGuard VPN не поднялся за ${timeoutMs / 1000} с")
    }

    // ==================== stop ====================

    override suspend fun stop(): Result<Unit> {
        // Грациозное «игнорирование STOP в первые секунды после connect» из qWDTT
        // здесь намеренно УБРАНО: в TURNPLUS это прямой пользовательский жест
        // («Отключить»/«Отменить подключение», ACTION_STOP из уведомления,
        // cleanup сервиса). Игнорирование оставляло запуск жить после останова —
        // диагностированная причина жалобы «туннель не закрывается»: движок
        // продолжал подниматься, а UI уже считал его остановленным.
        return internalStop(failure = null)
    }

    /**
     * Полный teardown: процесс (STOP → SIGTERM → SIGKILL), raw TUN, WireGuard.
     * [failure] != null — оставить причину в состоянии (Failed), иначе Stopped
     * (но уже Failed-состояние не затираем).
     *
     * NonCancellable: остановку вызывают пути сворачивания/навигации «Назад»
     * (TunnelService.onDestroy → withTimeout(STOP_TIMEOUT_MS) { disconnect() },
     * отзыв VPN системой, circuit-breaker). Отмена корутины не должна пропускать
     * JNI-стоп Go-библиотек: иначе libwg-go/libbox остаются поднятыми, и
     * следующий start гоняется с их рантаймом — класс диагностированных SIGSEGV.
     */
    private suspend fun internalStop(failure: EngineState.Failed?): Result<Unit> = withContext(NonCancellable) {
        stopMutex.withLock {
            val hasProcess = process != null
            if (!running && currentParams == null && !hasProcess && failure == null) {
                return@withLock Result.success(Unit)
            }
            // Отложенные старты транспорта (WireGuard/RAW) не должны дойти до JNI
            // после teardown: новое поколение сессии + отмена их job'ов.
            stopEpoch.incrementAndGet()
            transportStartJob?.cancel()
            transportStartJob = null
            stopping = true
            pendingManualDiag = false
            captchaPending = false
            watchdogJob?.cancel()
            watchdogJob = null
            readerJob?.cancel()
            readerJob = null
            val hadSession = running || currentParams != null
            running = false
            activeWorkersValue = 0

            _state.value = when {
                failure != null -> failure
                _state.value is EngineState.Failed -> _state.value
                else -> EngineState.Stopped
            }

            val paramsSnapshot = currentParams
            currentParams = null
            lastWgConfig = null

            withContext(Dispatchers.IO) {
                runCatching { stopGoProcessGracefully() }
                // RAW TUN гасим не только по снапшоту параметров: к моменту
                // останова currentParams мог быть потерян, но VPN-сервис и tun0
                // при этом живы. Лишний идемпотентный stop() безвреден, а
                // оставленный RAW-интерфейс ломает следующий connect.
                val rawWasUsed = paramsSnapshot?.connectionMode == WdttConnectionMode.RAW_TUNNEL ||
                    RawTunEngine.running ||
                    RawTunVpnService.instance != null
                if (rawWasUsed) {
                    runCatching { RawTunEngine.stop(appContext) }
                }
                // JNI-стоп libwg-go — ровно один раз на сессию и только на выделенном
                // потоке: повторные stop() (STOP-интент, onDestroy-cleanup, отзыв VPN)
                // не дублируют вход в Go-рантайм. Только если WG реально поднимался:
                // иначе первый же вызов лениво загрузил бы libwg-go.so посреди teardown
                // (диагностированный краш: Raw-сессия → stop грузит .so → старт libbox → SIGSEGV).
                if (wgEverStarted && stopDone.compareAndSet(false, true)) {
                    runCatching { wgHelperOnJniThread().stopTunnel() }
                }
            }
            stopping = false
            if (hadSession) {
                emitLog("stopped", "Туннель остановлен", 50)
            }
            Log.i(TAG, "internalStop: сессия остановлена (hadSession=$hadSession)")
            return@withLock Result.success(Unit)
        }
    }

    // ==================== Управление процессом ====================

    /** Убивает процесс без изменения running (перенос killProcess). */
    private fun killProcess() {
        watchdogJob?.cancel()
        readerJob?.cancel()
        stopGoProcessGracefully()
    }

    /**
     * STOP в stdin → SIGTERM → SIGKILL, затем добивает осиротевшие Go-процессы
     * (перенос stopGoProcessGracefully, строки 1646-1679).
     *
     * Осиротевшие процессы остаются, когда ссылка [process] уже потеряна
     * (аварийный reader, перезапуск транспорта) или когда Go-процесс
     * проигнорировал SIGTERM. Они держат raw TUN fd и локальный порт:
     * диагностировано на устройстве — после «Отключить» висели два
     * libwdtt.so, tun0 не снимался («туннель не закрывается»), а следующий
     * connect конкурировал за 127.0.0.1:9000 («затупы» при подключении).
     */
    private fun stopGoProcessGracefully() {
        val proc = process
        process = null
        if (proc == null) {
            killOrphanGoProcesses()
            return
        }
        try {
            proc.outputStream.write("STOP\n".toByteArray(Charsets.UTF_8))
            proc.outputStream.flush()
        } catch (_: Exception) {
        }
        try {
            proc.waitFor(400, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        }
        if (proc.isAlive) {
            try {
                proc.destroy()
            } catch (_: Exception) {
            }
            try {
                proc.waitFor(800, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
            }
        }
        if (proc.isAlive) {
            try {
                proc.destroyForcibly()
            } catch (_: Exception) {
            }
            try {
                proc.waitFor(1500, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
            }
        }
        // Даже если tracked-процесс убит штатно, рядом могли остаться сироты,
        // удерживающие TUN fd и порт. Добиваем их до выхода из teardown.
        killOrphanGoProcesses()
    }

    /**
     * Добивает осиротевшие процессы Go-транспорта (libwdtt.so), которые уже
     * не отслеживаются ссылкой [process] и держат raw TUN fd / локальный порт.
     *
     * Процессы того же uid читаются через /proc без root. Признак «наш»:
     * в cmdline есть libwdtt.so и аргумент, который формирует только этот
     * движок (`-tun-fd-sock @turnplus_tun_fd_…` для raw-режима или
     * `-listen 127.0.0.1:…`). Чужие процессы с тем же именем библиотеки
     * не затрагиваются; собственный и tracked-pid исключены.
     */
    private fun killOrphanGoProcesses() {
        val selfPid = android.os.Process.myPid()
        val procDirs = runCatching { java.io.File("/proc").listFiles() }.getOrNull() ?: return
        for (dir in procDirs) {
            val pid = dir.name.toIntOrNull() ?: continue
            if (pid == selfPid) continue
            val cmdline = runCatching {
                java.io.File(dir, "cmdline").readText(Charsets.UTF_8).replace('\u0000', ' ').trim()
            }.getOrNull()
            if (cmdline.isNullOrBlank() || !cmdline.contains("libwdtt.so")) continue
            val ours = cmdline.contains("-tun-fd-sock @turnplus_tun_fd_") ||
                cmdline.contains("-listen 127.0.0.1:")
            if (!ours) continue
            val killed = runCatching { android.os.Process.sendSignal(pid, android.os.Process.SIGNAL_KILL) }
            if (killed.isSuccess) {
                Log.w(TAG, "killOrphanGoProcesses: убит осиротевший Go-процесс pid=$pid")
            } else {
                Log.w(TAG, "killOrphanGoProcesses: не удалось убить pid=$pid: ${killed.exceptionOrNull()?.message}")
            }
        }
    }

    private fun canBindUdpPort(port: Int): Boolean {
        return try {
            DatagramSocket(null).use { socket ->
                socket.reuseAddress = true
                socket.bind(InetSocketAddress("127.0.0.1", port))
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun waitForUdpPortFree(port: Int, timeoutMs: Long = 6000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (canBindUdpPort(port)) return
            delay(100)
        }
        emitLog("port_wait_warn", "Порт $port занят дольше обычного, пробуем запуск…", 50, isError = true)
    }

    private suspend fun ensureTransportStopped(port: Int) {
        killProcess()
        waitForUdpPortFree(port)
    }

    // ==================== stdin Go-процесса ====================

    /** Одна строка-команда в stdin Go-процесса. false — процесса нет или запись не удалась. */
    fun writeGoCommand(command: String): Boolean {
        val proc = process
        if (proc == null || !proc.isAlive) return false
        return synchronized(goStdinLock) {
            runCatching {
                proc.outputStream.write("$command\n".toByteArray(Charsets.UTF_8))
                proc.outputStream.flush()
            }.isSuccess
        }
    }

    /**
     * Экран выключился/включился. При выключенном экране Go шлёт keepalive
     * реже, чтобы радио спало; при включении сразу проверяет все потоки.
     * App-слой зовёт сам (registerScreenCallbacks не переносится).
     */
    fun setScreenOn(on: Boolean) {
        if (screenOn == on) return
        screenOn = on
        writeGoCommand(if (on) "SCREEN_ON" else "SCREEN_OFF")
    }

    // ==================== Капча (перенос captcha-оркестрации) ====================

    /**
     * CAPTCHA_SOLVE от Go-процесса. В qWDTT здесь были авто/ручной WebView
     * (CaptchaWebViewManager/ManlCaptchaWebViewManager); в TURNPLUS — мост
     * [captchaBridge]. Результат ВСЕГДА уходит в Go через [writeCaptchaResult].
     */
    private suspend fun handleCaptchaSolve(requestMode: String, redirectUri: String, sessionToken: String) {
        val mode = requestMode.lowercase()
        captchaPending = true
        try {
            val token = captchaBridge.solveCaptcha(mode, redirectUri, sessionToken)
            if (token != null) {
                emitLog("captcha_wv_step_4", "[КАПЧА WBV] Капча решена ✓", 5)
                writeCaptchaResult(token)
            } else {
                if (captchaBridge === NoOpCaptchaBridge) {
                    emitLog(
                        "captcha_wv_err",
                        "[КАПЧА WBV] Нет решателя капчи (NoOp) — авто-режим Go решает сам",
                        5,
                        isError = true,
                    )
                } else {
                    emitLog("captcha_wv_err", "[КАПЧА WBV] Решатель вернул пустой результат", 5, isError = true)
                }
                writeCaptchaResult("error:no captcha solver")
            }
        } catch (e: TimeoutCancellationException) {
            emitLog("captcha_wv_err", "[КАПЧА WBV] Таймаут WebView", 5, isError = true)
            writeCaptchaResult("error:timeout")
        } catch (e: CancellationException) {
            // Как в qWDTT: отмена не рерайзится — Go обязан узнать, что решения не будет.
            emitLog("captcha_wv_err", "[КАПЧА WBV] Отменено", 5, isError = true)
            writeCaptchaResult("error:cancelled")
        } catch (e: Exception) {
            emitLog("captcha_wv_err", "[КАПЧА WBV] Ошибка — ${e.readableMessage()}", 5, isError = true)
            writeCaptchaResult("error:${e.message ?: e::class.java.simpleName}")
        } finally {
            captchaPending = false
        }
        // WebView уничтожен в finally блоке соответствующего менеджера.
        emitLog("captcha_wv_step_6", "[КАПЧА WBV] Решатель завершил работу", 5)
    }

    /** Записывает результат решения капчи в stdin Go-процесса. */
    private fun writeCaptchaResult(result: String) {
        if (!writeGoCommand("CAPTCHA_RESULT|$result")) {
            emitLog("captcha_write_err", "[КАПЧА] Ошибка записи в процесс", 99, isError = true)
        }
    }

    // ==================== VK-аккаунт (не поддерживается) ====================

    /**
     * VK_AUTH_REQUIRED от Go: режим аккаунта (VkAuthWebViewManager из qWDTT)
     * не переносится — логируем и останавливаем с понятной причиной.
     */
    private suspend fun handleVkAuthRequired(hash: String) {
        emitLog(
            "vk_auth_fail",
            "[VK Auth] Режим аккаунта VK не поддерживается в этой версии (hash=${hash.take(8)}…)",
            99,
            isError = true,
        )
        internalStop(failure = EngineState.Failed(VK_ACCOUNT_UNSUPPORTED, fatal = true))
    }

    // ==================== Критические ошибки ====================

    /** Мгновенная остановка с причиной (перенос handleCriticalError). */
    private fun handleCriticalError(message: String) {
        emitLog("circuit_breaker", "[СТОП] $message", 99, isError = true)
        scope.launch { internalStop(failure = EngineState.Failed(message, fatal = true)) }
    }

    /**
     * «9000»/«Call not found» >= 10: хеш мёртв. Упрощение TURNPLUS: запасной
     * хеш не входит в WdttParams (в qWDTT здесь было переключение на
     * secondaryVkHash через start(isSwitching=true)) — останавливаемся.
     */
    private fun handleHashError() {
        currentHashErrorCount = 0
        handleCriticalError("Хеш звонка умер, запасного нет. Отключение.")
    }

    // ==================== testServer (-ping-only) ====================

    override suspend fun testServer(config: EngineStartConfig): LatencyResult {
        val params = (config as? EngineStartConfig.Wdtt)?.params
            ?: return LatencyResult(TestOutcome.CONFIG_ERROR, null, "Ожидается EngineStartConfig.Wdtt")
        if (params.password.isBlank()) {
            return LatencyResult(TestOutcome.CONFIG_ERROR, null, "Пароль подключения не указан")
        }
        val firstHash = WdttParamsCodec.parseVkHashes(params.vkHashes).firstOrNull()
            ?: return LatencyResult(TestOutcome.CONFIG_ERROR, null, "Хеш не указан")

        return withContext(Dispatchers.IO) {
            val binaryPath = appContext.applicationInfo.nativeLibraryDir + "/libwdtt.so"
            if (!File(binaryPath).exists()) {
                return@withContext LatencyResult(TestOutcome.CONFIG_ERROR, null, "Бинарник libwdtt.so не найден")
            }

            // -ping-only: реальный DTLS-roundtrip до сервера (перенос PingHelper).
            val cmd = mutableListOf(
                binaryPath,
                "-ping-only",
                "-peer", WdttParamsCodec.ensurePeerPort(params.peer),
                "-vk", firstHash,
                "-password", params.password,
                "-go-dns", params.goDns,
            )
            NetworkDns.current(appContext).takeIf { it.isNotEmpty() }?.let {
                cmd += listOf("-dns-fallback", it.joinToString(","))
            }
            cmd += listOf("-turn-transport", WdttParamsCodec.normalizeTurnTransport(params.turnTransport))
            cmd += listOf("-obfs", WdttParamsCodec.normalizeObfsMode(params.obfsMode))
            if (params.noDtls) cmd.add("-notls")

            val pb = ProcessBuilder(cmd)
            pb.directory(appContext.filesDir)
            pb.redirectErrorStream(true) // Merge stderr into stdout
            pb.environment()["LD_LIBRARY_PATH"] = appContext.applicationInfo.nativeLibraryDir

            var pingProcess: Process? = null
            var latencyMs: Long? = null
            var errorText: String? = null
            try {
                val started = pb.start()
                pingProcess = started

                val readerJob = scope.launch {
                    try {
                        started.inputStream.bufferedReader().forEachLine { line ->
                            when {
                                line.startsWith("PING_RESULT|") ->
                                    latencyMs = line.substringAfter("PING_RESULT|").trim().toLongOrNull()
                                line.startsWith("PING_ERROR|") ->
                                    errorText = line.substringAfter("PING_ERROR|").trim()
                            }
                        }
                    } catch (_: Exception) {
                    }
                }

                // Таймаут процесса 90с (креды VK + DTLS handshake под капотом Go).
                try {
                    withTimeout(PING_TIMEOUT_MS) {
                        while (started.isAlive) {
                            delay(100)
                        }
                    }
                } catch (_: TimeoutCancellationException) {
                    return@withContext LatencyResult(
                        TestOutcome.TIMEOUT,
                        null,
                        "Таймаут проверки (${PING_TIMEOUT_MS / 1000} с)",
                    )
                }
                // Даём читателю дописать последние строки (как PingHelper).
                withTimeoutOrNull(1_000) { readerJob.join() }

                val ms = latencyMs
                if (ms != null) {
                    return@withContext LatencyResult(TestOutcome.SUCCESS, ms, "RTT $ms мс")
                }
                val err = errorText
                if (err != null) {
                    // Маппинг по тексту ошибки (задание): «хеш мёртв»/«Call not
                    // found» → UNREACHABLE; timeout → TIMEOUT; прочее — туннель.
                    val outcome = when {
                        err.contains("хеш мёртв", true) || err.contains("Call not found", true) ->
                            TestOutcome.UNREACHABLE
                        err.contains("timeout", true) -> TestOutcome.TIMEOUT
                        else -> TestOutcome.TUNNEL_ERROR
                    }
                    return@withContext LatencyResult(outcome, null, err.take(200))
                }
                val exit = runCatching { started.exitValue() }.getOrDefault(-1)
                LatencyResult(TestOutcome.TUNNEL_ERROR, null, "Go-процесс завершился без результата (exit=$exit)")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LatencyResult(TestOutcome.TUNNEL_ERROR, null, "Ошибка проверки: ${e.readableMessage()}")
            } finally {
                pingProcess?.takeIf { it.isAlive }?.destroyForcibly()
            }
        }
    }

    // ==================== RawTunHost (оркестратор raw-туннеля) ====================

    /** Сетевое событие (аналог TunnelManager.addNetworkLog из qWDTT). */
    override fun addNetworkLog(message: String) {
        emitLog("network_event", message, 2)
    }

    /**
     * Подробная диагностика raw TUN: каждый вызов — отдельное событие (ключ
     * содержит nanoTime, дедупликация не схлопывает). Не-ошибки идут с весом 0
     * (служебные) — AppLogger показывает их только в подробном режиме,
     * ошибки — всегда (вес 50). В qWDTT это был флаг detailedLogs.
     */
    override fun addRawDiagLog(message: String, isError: Boolean) {
        val weight = if (isError) 50 else 0
        emitLog(
            "raw_diag_${message.hashCode()}_${System.nanoTime()}",
            "[RAW-DIAG ${formatRawDiagTime()}] $message",
            weight,
            isError,
        )
    }

    /**
     * Система отозвала raw VPN (RawTunVpnService.onRevoke → revokeCallback).
     * По контракту RawTunHost гасим RawTunEngine и останавливаем WDTT-сессию.
     */
    override fun onVpnRevoked() {
        RawTunEngine.onVpnRevoked()
        emitLog("raw_revoked", "[RAW] VPN отозван системой", 99, isError = true)
        scope.launch {
            internalStop(failure = EngineState.Failed("VPN-разрешение отозвано системой", fatal = false))
        }
    }

    // ==================== Вспомогательные ====================

    private fun emitLog(
        key: String,
        message: String,
        weight: Int,
        isError: Boolean = false,
        level: EngineLogLevel = when {
            isError -> EngineLogLevel.ERROR
            weight == 0 -> EngineLogLevel.DEBUG
            else -> EngineLogLevel.INFO
        },
        rawMessage: String = message,
    ) {
        _logEvents.tryEmit(
            EngineLogEvent(
                key = key,
                message = message,
                weight = weight,
                isError = isError,
                level = level,
                rawMessage = rawMessage,
            ),
        )
    }

    /** Этап подключения в EngineState.Connecting (аналог setConnectionPipelineCurrent). */
    private fun setConnectingStep(step: String) {
        if (_state.value is EngineState.Connecting) {
            _state.value = EngineState.Connecting(step)
        }
    }

    /** Туннель реально поднялся (аналог finishConnectionPipeline + stats.value). */
    private fun markConnected(summary: String) {
        _state.value = EngineState.Connected
        _stats.value = (_stats.value ?: EngineStats()).copy(summary = summary)
    }

    /** Название финального транспортного шага по текущему режиму. */
    private fun transportStepTitle(): String = when (currentParams?.connectionMode) {
        WdttConnectionMode.RAW_TUNNEL -> "Raw TUN"
        WdttConnectionMode.SOCKS -> "SOCKS"
        else -> "WireGuard"
    }

    /**
     * HH:mm:ss.SSS — миллисекундная точность, чтобы сопоставлять моменты
     * Android-стороны (TunFdBridge.sendOnce) с моментами go_client при
     * разборе таймлайна подъёма Raw TUN. Новый Calendar на каждый вызов —
     * SimpleDateFormat не потокобезопасен (перенос formatRawDiagTime).
     */
    private fun formatRawDiagTime(): String {
        val c = Calendar.getInstance()
        return String.format(
            Locale.US, "%02d:%02d:%02d.%03d",
            c.get(Calendar.HOUR_OF_DAY),
            c.get(Calendar.MINUTE),
            c.get(Calendar.SECOND),
            c.get(Calendar.MILLISECOND)
        )
    }

    /** ANDROID_ID как device-id (в qWDTT читался прямо в start()). */
    private fun resolveDeviceId(deviceId: String): String {
        if (deviceId.isNotBlank() && deviceId != "unknown") return deviceId
        return android.provider.Settings.Secure.getString(
            appContext.contentResolver,
            android.provider.Settings.Secure.ANDROID_ID
        ) ?: "unknown"
    }

    private fun wrapHandshakeWaitMessage(count: Int): String =
        "[WRAP] Handshake не подтвердился ($count). " +
            "Возможно: неверный пароль, сервер недоступен, UDP режет оператор или wdtt-server не запущен"

    /** Перенос shortenWorkerError (строки 2231-2266). */
    private fun shortenWorkerError(line: String): String {
        val attempt = Regex("попытка\\s+(\\d+)", RegexOption.IGNORE_CASE)
            .find(line)?.groupValues?.getOrNull(1)
        val worker = Regex("#(\\d+)").find(line)?.groupValues?.getOrNull(1)
        val prefix = buildString {
            append("[ВОРКЕР")
            if (worker != null) append(" #$worker")
            append("] ")
        }
        val lower = line.lowercase()
        val core = when {
            lower.contains("wrap_auth_timeout") || lower.contains("dtls timeout") ->
                "WRAP/DTLS не подтверждён"
            lower.contains("context canceled") ->
                "DTLS handshake прерван"
            lower.contains("connection refused") ->
                "сервер отклонил подключение"
            lower.contains("connection reset") ->
                "сервер сбросил соединение"
            lower.contains("timeout") || lower.contains("deadline") ->
                "таймаут DTLS handshake"
            lower.contains("turn квота") || lower.contains("quota") ->
                "исчерпана квота TURN"
            lower.contains("turn allocate") ->
                "ошибка TURN Allocate"
            lower.contains("[turn]") ->
                line.substringAfter("[TURN]", line).trim().take(96)
            else ->
                line.substringAfter(": ", line).take(96)
        }
        return buildString {
            append(prefix)
            append(core)
            if (attempt != null) append(" (попытка $attempt)")
        }
    }

    /** Перенос isBenignSocksIpv6Noise (строки 2268-2280). */
    private fun isBenignSocksIpv6Noise(line: String): Boolean {
        val lower = line.lowercase()
        if (!lower.contains("socks")) return false
        if (lower.contains("blocked by rules")) return true
        if (lower.contains("ipv6 skipped") || lower.contains("ipv6")) return true
        // Connect to [2001:…] / :: … no route
        val looksIpv6 = line.contains("::") || (line.contains('[') && line.contains(']') && line.contains(':'))
        return looksIpv6 && (
            lower.contains("no route") ||
                lower.contains("failed to handle") ||
                lower.contains("connect to")
            )
    }

    /**
     * Подсказка по тексту ошибки (перенос connectionErrorHint, строки
     * 2282-2310; пути настроек — из qWDTT-UI, текст сохранён дословно).
     */
    private fun connectionErrorHint(line: String): String? {
        val lower = line.lowercase()
        if (isBenignSocksIpv6Noise(line)) return null
        return when {
            lower.contains("wrap_auth_timeout") || lower.contains("dtls timeout") ->
                "Сервер не ответил на WRAP/DTLS — проверьте пароль профиля, IP/порт VPS и что wdtt-server запущен"
            lower.contains("context canceled") ->
                "Соединение прервано до handshake — часто сервер недоступен, UDP режет оператор или сменилась сеть"
            lower.contains("connection refused") ->
                "Сервер отклонил подключение — проверьте IP, порт DTLS и что wdtt-server запущен на VPS"
            lower.contains("connection reset") ->
                "Сервер сбросил соединение — возможен неверный пароль WRAP или перезапуск wdtt-server"
            lower.contains("no route") || lower.contains("network is unreachable") ->
                "Нет маршрута до сервера — проверьте интернет; отключите другие VPN/прокси"
            lower.contains("lookup") || lower.contains("no such host") ->
                "DNS не резолвит адрес — смените DNS в настройках сети приложения"
            lower.contains("turn квота") || lower.contains("quota") || lower.contains("486") ->
                "Исчерпаны TURN-слоты — уменьшите число потоков или смените звонок"
            lower.contains("turn allocate") ->
                "Ошибка TURN relay — возможно, режется UDP; попробуйте другую ссылку на звонок или режим капчи"
            lower.contains("rate limit") || lower.contains("flood") || lower.contains("error 29") ->
                "Сервис временно ограничил запросы — подождите или смените IP/ссылку на звонок"
            lower.contains("rtp aead") || lower.contains("auth failed") ->
                "Ошибка WRAP/RTP — неверный пароль или несовместимая версия сервера"
            lower.contains("timeout") || lower.contains("deadline") ->
                "Таймаут — сервер не отвечает, проверьте доступность VPS и пароль"
            else -> null
        }
    }

    private fun Throwable.readableMessage(): String {
        val text = message ?: localizedMessage
        return if (text.isNullOrBlank()) this::class.java.simpleName else "${this::class.java.simpleName}: $text"
    }
}
