// TURNPLUS Client — :engine-universal: реализация VpnEngine на базе sing-box (libbox.aar).
package com.turnplus.engine.universal

import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.turnplus.core.engine.EngineLogEvent
import com.turnplus.core.engine.EngineLogLevel
import com.turnplus.core.engine.EngineStartConfig
import com.turnplus.core.engine.EngineState
import com.turnplus.core.engine.EngineStats
import com.turnplus.core.engine.LatencyResult
import com.turnplus.core.engine.TestOutcome
import com.turnplus.core.engine.VpnEngine
import com.turnplus.core.model.ProxySpec
import com.turnplus.core.tun.TunParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import libbox.CommandClient
import libbox.CommandClientHandler
import libbox.CommandClientOptions
import libbox.CommandServer
import libbox.CommandServerHandler
import libbox.ConnectionEvents
import libbox.Libbox
import libbox.LogIterator
import libbox.OutboundGroupItemIterator
import libbox.OutboundGroupIterator
import libbox.OverrideOptions
import libbox.SetupOptions
import libbox.StatusMessage
import libbox.StringIterator
import libbox.SystemProxyStatus
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLException

/**
 * Движок режима B — Universal VPN (VLESS / Hysteria2 через sing-box libbox).
 *
 * Контракт с `:app` ([com.turnplus.app.tunnel.ConnectionManager]):
 *  - синглтон [getInstance];
 *  - [setTargetServer] передаёт полную модель [ProxySpec] (включая секрет и extras)
 *    перед вызовом [start] или [testServer];
 *  - [testServer] выполняет реальный сетевой URL-тест через эфемерный sing-box
 *    (SOCKS5-inbound → выбранный outbound → HTTPS/HTTP-запрос к probe-хосту).
 */
class UniversalEngine private constructor(private val appContext: Context) : VpnEngine {

    companion object {
        private const val LOG_REPLAY = 64
        private const val VPN_SERVICE_WAIT_MS = 8_000L
        private const val PROBE_HOST = "cp.cloudflare.com"
        private const val PROBE_PORT = 80
        private const val PROBE_PATH = "/generate_204"
        private const val PROBE_TIMEOUT_MS = 6_000
        private const val TEST_TOTAL_TIMEOUT_MS = 10_000L
        private const val STATUS_INTERVAL_NS = 1_000_000_000L
        private const val BYTES_PER_MB = 1024.0 * 1024.0

        /** Имя потока единственного JNI-исполнителя libbox/libgojni (видно в tombstone/ANR). */
        private const val JNI_THREAD_NAME = "universal-jni"

        /** Предел ожидания не-suspend JNI-вызовов (coreVersion/validateConfig) из app-слоя. */
        private const val JNI_BLOCKING_TIMEOUT_MS = 10_000L

        @Volatile
        private var instance: UniversalEngine? = null

        @Volatile
        private var libboxInitialized = false
        private val setupLock = Any()

        fun getInstance(context: Context): UniversalEngine =
            instance ?: synchronized(this) {
                instance ?: UniversalEngine(context.applicationContext).also { instance = it }
            }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()

    /**
     * Единственный поток JNI-вызовов libbox/libgojni: Libbox.setup/checkConfig/
     * version/formatBitrate, CommandServer (start/startOrReloadService/closeService/
     * close), CommandClient.disconnect. Раньше они шли из разных потоков
     * Dispatchers.IO/Default/UI — в одном процессе с libwg-go это среда для гонок
     * Go-рантаймов (класс диагностированных SIGSEGV). Потоки daemon: исполнитель
     * живёт столько же, сколько процесс-синглтон движка.
     */
    private val jniExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, JNI_THREAD_NAME).apply { isDaemon = true }
    }
    private val jniDispatcher: CoroutineDispatcher = jniExecutor.asCoroutineDispatcher()

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state

    private val _stats = MutableStateFlow<EngineStats?>(null)
    override val stats: StateFlow<EngineStats?> = _stats

    private val _logEvents = MutableSharedFlow<EngineLogEvent>(replay = LOG_REPLAY)
    override val logEvents: SharedFlow<EngineLogEvent> = _logEvents

    @Volatile
    private var targetServer: ProxySpec? = null

    @Volatile
    private var commandServer: CommandServer? = null

    @Volatile
    private var commandClient: CommandClient? = null

    @Volatile
    private var xrayProcess: XrayProcessRunner? = null

    @Volatile
    private var running = false

    /** Уровень логирования ядра sing-box / xray (`warn` / `info` / `debug`). */
    @Volatile
    var logLevel: String = "info"

    override val isRunning: Boolean
        get() = running

    /** Передача полной модели сервера перед [start] или [testServer]. */
    fun setTargetServer(spec: ProxySpec) {
        targetServer = spec
    }

    /** Версия встроенного ядра sing-box (libbox). */
    fun coreVersion(): String = runCatching {
        onJniBlocking {
            val ver = Libbox.version().trim()
            val goVer = runCatching { Libbox.goVersion().trim() }.getOrDefault("")
            when {
                ver.isNotBlank() && !ver.equals("unknown", ignoreCase = true) ->
                    if (goVer.isNotBlank()) "$ver ($goVer)" else ver
                goVer.isNotBlank() -> "libbox ($goVer)"
                else -> "libbox (встроенное)"
            }
        }
    }.getOrDefault("libbox (встроенное)")

    /** Проверяет корректность сгенерированной конфигурации sing-box / Xray без запуска VPN. */
    fun validateConfig(spec: ProxySpec, tun: TunParams = TunParams()): Result<String> = runCatching {
        onJniBlocking {
            ensureLibboxSetup()
            val level = SingBoxConfigBuilder.normalizeLogLevel(logLevel)
            if (XrayConfigBuilder.requiresXray(spec)) {
                val xrayJson = XrayConfigBuilder.buildConfig(spec, 10808, tun.dnsServers, level)
                val bridgeJson = SingBoxConfigBuilder.buildSocksBridgeTunnelConfig(10808, tun, level)
                Libbox.checkConfig(bridgeJson)
                "Конфиг sing-box + Xray XHTTP валиден (${xrayJson.length + bridgeJson.length} Б)"
            } else {
                val configJson = SingBoxConfigBuilder.buildTunnelConfig(spec, tun, level)
                Libbox.checkConfig(configJson)
                "Конфиг sing-box валиден (${configJson.length} Б)"
            }
        }
    }

    /**
     * JNI-вызовы libbox из не-suspend API (coreVersion/validateConfig зовёт app-слой,
     * в том числе с UI-потока): submit на однопоточный исполнитель + ограниченное
     * ожидание. Если вызывающий уже на JNI-потоке (вложенный вызов) — выполняем
     * inline, чтобы не заблокироваться на самом себе.
     */
    private fun <T> onJniBlocking(block: () -> T): T {
        if (Thread.currentThread().name == JNI_THREAD_NAME) return block()
        val future = jniExecutor.submit(Callable { block() })
        return try {
            future.get(JNI_BLOCKING_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            future.cancel(true)
            throw IllegalStateException("JNI-поток libbox занят дольше $JNI_BLOCKING_TIMEOUT_MS мс", e)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    override suspend fun start(config: EngineStartConfig): Result<Unit> = lifecycleMutex.withLock {
        val universal = config as? EngineStartConfig.Universal
            ?: return@withLock Result.failure(
                IllegalArgumentException("UniversalEngine ожидает EngineStartConfig.Universal"),
            )
        val spec = targetServer?.takeIf { it.id == universal.server.id }
            ?: return@withLock Result.failure(
                IllegalStateException("Перед start() необходимо вызвать setTargetServer() для ${universal.server.id}"),
            )

        if (running || commandServer != null || xrayProcess != null) {
            // Teardown предыдущего запуска — тоже JNI (CommandClient/CommandServer),
            // поэтому на выделенном потоке, а не на потоке вызывающего.
            withContext(jniDispatcher) { stopInternal(emitStopped = false) }
        }

        if (VpnService.prepare(appContext) != null) {
            val msg = "Не выдано системное разрешение VPN"
            _state.value = EngineState.Failed(msg, fatal = true)
            return@withLock Result.failure(IllegalStateException(msg))
        }

        _state.value = EngineState.Connecting("Подготовка конфигурации…")
        _stats.value = null

        // Весь lifecycle-блок идёт на выделенном однопоточном JNI-исполнителе:
        // Libbox.setup/checkConfig, CommandServer и CommandClient — JNI-вызовы
        // libbox/libgojni, они не должны идти из пула Dispatchers.IO (в одном
        // процессе живёт второй Go-рантайм libwg-go).
        return@withLock withContext(jniDispatcher) {
            try {
                ensureLibboxSetup()
                val effectiveLogLevel = SingBoxConfigBuilder.normalizeLogLevel(logLevel)
                emitLog(
                    "singbox-prepare",
                    "Подготовка конфигурации sing-box (${spec.protocolLabel}, log=$effectiveLogLevel)",
                    weight = 20,
                    level = EngineLogLevel.INFO,
                )

                val configJson = if (XrayConfigBuilder.requiresXray(spec)) {
                    _state.value = EngineState.Connecting("Запуск ядра Xray (XHTTP)…")
                    emitLog("xray-start", "Запуск локального моста Xray (XHTTP)", weight = 25, level = EngineLogLevel.INFO)
                    val socksPort = findFreePort()
                    val xrayJson = XrayConfigBuilder.buildConfig(spec, socksPort, universal.tun.dnsServers, effectiveLogLevel)
                    xrayProcess = XrayProcessRunner.start(appContext, xrayJson, socksPort) { line, lvl ->
                        val w = when (lvl) {
                            EngineLogLevel.ERROR -> 85
                            EngineLogLevel.WARN -> 50
                            EngineLogLevel.DEBUG -> 0
                            else -> 15
                        }
                        emitLog("xray", line, weight = w, isError = lvl == EngineLogLevel.ERROR, level = lvl)
                    }
                    SingBoxConfigBuilder.buildSocksBridgeTunnelConfig(socksPort, universal.tun, effectiveLogLevel)
                } else {
                    SingBoxConfigBuilder.buildTunnelConfig(spec, universal.tun, effectiveLogLevel)
                }
                Libbox.checkConfig(configJson)

                _state.value = EngineState.Connecting("Подъём VPN-интерфейса…")
                UniversalVpnService.revokeCallback = {
                    scope.launch { onVpnRevoked() }
                }
                val vpnService = ensureVpnService()
                UniversalNetworkMonitor.acquire(appContext)

                val serverHandler = object : CommandServerHandler {
                    override fun connectSSHAgent(): Int = -1
                    override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus()
                    override fun serviceReload() = Unit
                    override fun serviceStop() {
                        scope.launch { stop() }
                    }

                    override fun setSystemProxyEnabled(enabled: Boolean) = Unit
                    override fun triggerNativeCrash() = Unit
                    override fun writeDebugMessage(message: String?) {
                        if (!message.isNullOrBlank()) {
                            emitLog("singbox-debug", message, weight = 0, level = EngineLogLevel.DEBUG)
                        }
                    }
                }

                val server = CommandServer(serverHandler, vpnService.platformInterface)
                server.start()
                commandServer = server

                _state.value = EngineState.Connecting("Запуск ядра sing-box…")
                server.startOrReloadService(configJson, OverrideOptions())

                startCommandClient()
                running = true
                _state.value = EngineState.Connected
                emitLog(
                    "singbox-start",
                    "sing-box запущен: ${spec.protocolLabel} ${spec.name}",
                    weight = 50,
                    level = EngineLogLevel.SUCCESS,
                )
                Result.success(Unit)
            } catch (e: CancellationException) {
                stopInternal(emitStopped = false)
                throw e
            } catch (e: Exception) {
                val msg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                emitLog("singbox-start-err", "Ошибка запуска sing-box: $msg", weight = 90, isError = true, level = EngineLogLevel.ERROR)
                stopInternal(emitStopped = false)
                _state.value = EngineState.Failed(msg, fatal = false)
                Result.failure(e)
            }
        }
    }

    override suspend fun stop(): Result<Unit> = lifecycleMutex.withLock {
        // NonCancellable: teardown по «Назад»/onDestroy идёт под
        // withTimeout(STOP_TIMEOUT_MS) в TunnelService — отмена корутины не должна
        // пропустить JNI-стоп libbox (иначе Go-рантайм остаётся поднятым и
        // следующий start гоняется с ним — класс диагностированных SIGSEGV).
        withContext(NonCancellable + jniDispatcher) {
            stopInternal(emitStopped = true)
        }
    }

    private suspend fun onVpnRevoked() {
        lifecycleMutex.withLock {
            withContext(NonCancellable + jniDispatcher) {
                emitLog("universal-revoked", "VPN-разрешение отозвано системой", weight = 80, isError = true)
                stopInternal(emitStopped = true)
            }
        }
    }

    private fun stopInternal(emitStopped: Boolean): Result<Unit> {
        running = false
        val client = commandClient
        commandClient = null
        if (client != null) {
            runCatching { client.disconnect() }
        }

        val server = commandServer
        commandServer = null
        if (server != null) {
            runCatching { server.closeService() }
            runCatching { server.close() }
        }

        val xray = xrayProcess
        xrayProcess = null
        if (xray != null) {
            runCatching { xray.stop() }
        }

        UniversalVpnService.revokeCallback = null
        UniversalVpnService.instance?.let { svc ->
            runCatching { svc.closeTun() }
            runCatching { svc.stopSelf() }
        }
        UniversalNetworkMonitor.release()
        _stats.value = null
        if (emitStopped) {
            _state.value = EngineState.Stopped
        }
        return Result.success(Unit)
    }

    /**
     * Реальная проверка сервера: поднимает эфемерный экземпляр sing-box с локальным
     * SOCKS5-inbound (без `CommandServer.start()`, чтобы не конфликтовать с `command.sock`),
     * выполняет реальный HTTP GET через этот SOCKS5-туннель и замеряет RTT.
     */
    override suspend fun testServer(config: EngineStartConfig): LatencyResult {
        val universal = config as? EngineStartConfig.Universal
            ?: return LatencyResult(TestOutcome.CONFIG_ERROR, null, "Ожидался конфиг Universal")
        val spec = targetServer?.takeIf { it.id == universal.server.id }
            ?: return LatencyResult(TestOutcome.CONFIG_ERROR, null, "Модель ProxySpec не задана")

        return withContext(Dispatchers.IO) {
            var ephemeralServer: CommandServer? = null
            var ephemeralXray: XrayProcessRunner? = null
            var acquiredMonitor = false
            try {
                val rttMs = if (XrayConfigBuilder.requiresXray(spec)) {
                    val socksPort = findFreePort()
                    val xrayJson = XrayConfigBuilder.buildConfig(spec, socksPort)
                    withTimeoutOrNull(TEST_TOTAL_TIMEOUT_MS) {
                        val runner = XrayProcessRunner.start(appContext, xrayJson, socksPort)
                        ephemeralXray = runner
                        val startedAt = System.nanoTime()
                        probeViaSocks5(socksPort)
                        ((System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(1L)
                    }
                } else {
                    // JNI libbox (setup/checkConfig/CommandServer) — на выделенном потоке;
                    // блокирующая SOCKS-проба ниже остаётся на IO, чтобы не занимать его.
                    withContext(jniDispatcher) { ensureLibboxSetup() }
                    val socksPort = findFreePort()
                    val probeJson = SingBoxConfigBuilder.buildProbeConfig(spec, socksPort)
                    withContext(jniDispatcher) { Libbox.checkConfig(probeJson) }

                    UniversalNetworkMonitor.acquire(appContext)
                    acquiredMonitor = true

                    val noopHandler = object : CommandServerHandler {
                        override fun connectSSHAgent(): Int = -1
                        override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus()
                        override fun serviceReload() = Unit
                        override fun serviceStop() = Unit
                        override fun setSystemProxyEnabled(enabled: Boolean) = Unit
                        override fun triggerNativeCrash() = Unit
                        override fun writeDebugMessage(message: String?) = Unit
                    }

                    val server = withContext(jniDispatcher) {
                        CommandServer(noopHandler, BasePlatformInterface(appContext))
                    }
                    ephemeralServer = server
                    // Намеренно НЕ вызываем server.start(): без gRPC-сокета не будет
                    // конфликта с command.sock уже работающего VPN-туннеля.
                    withTimeoutOrNull(TEST_TOTAL_TIMEOUT_MS) {
                        withContext(jniDispatcher) { server.startOrReloadService(probeJson, OverrideOptions()) }
                        val startedAt = System.nanoTime()
                        probeViaSocks5(socksPort)
                        ((System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(1L)
                    }
                } ?: return@withContext LatencyResult(
                    TestOutcome.TIMEOUT,
                    null,
                    "Таймаут проверки (${TEST_TOTAL_TIMEOUT_MS / 1000} с)",
                )

                LatencyResult(
                    outcome = TestOutcome.SUCCESS,
                    latencyMs = rttMs,
                    message = "OK ($rttMs мс)",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                LatencyResult(TestOutcome.CONFIG_ERROR, null, e.message ?: "Некорректная конфигурация")
            } catch (e: SocketTimeoutException) {
                LatencyResult(TestOutcome.TIMEOUT, null, "Таймаут проверки (${e.message ?: "timeout"})")
            } catch (e: UnknownHostException) {
                LatencyResult(TestOutcome.UNREACHABLE, null, "Хост не найден: ${e.message}")
            } catch (e: ConnectException) {
                LatencyResult(TestOutcome.UNREACHABLE, null, "Отказ подключения: ${e.message}")
            } catch (e: SSLException) {
                LatencyResult(TestOutcome.TUNNEL_ERROR, null, "Ошибка TLS: ${e.message}")
            } catch (e: IOException) {
                classifyIoError(e)
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                val outcome = if (msg.contains("config", ignoreCase = true) ||
                    msg.contains("parse", ignoreCase = true) ||
                    msg.contains("decode", ignoreCase = true)
                ) {
                    TestOutcome.CONFIG_ERROR
                } else {
                    TestOutcome.TUNNEL_ERROR
                }
                LatencyResult(outcome, null, msg)
            } finally {
                runCatching { ephemeralXray?.stop() }
                withContext(NonCancellable + jniDispatcher) {
                    runCatching { ephemeralServer?.closeService() }
                    runCatching { ephemeralServer?.close() }
                }
                if (acquiredMonitor) {
                    UniversalNetworkMonitor.release()
                }
            }
        }
    }

    private fun ensureLibboxSetup() {
        val isDebug = SingBoxConfigBuilder.normalizeLogLevel(logLevel) == "debug"
        if (libboxInitialized) {
            runCatching {
                val opts = buildSetupOptions(isDebug)
                Libbox.reloadSetupOptions(opts)
            }
            return
        }
        synchronized(setupLock) {
            if (libboxInitialized) return
            Libbox.setup(buildSetupOptions(isDebug))
            Libbox.setLocale(Locale.getDefault().toLanguageTag())
            libboxInitialized = true
        }
    }

    private fun buildSetupOptions(debugEnabled: Boolean): SetupOptions {
        val baseDir = File(appContext.filesDir, "libbox").apply { mkdirs() }
        val workDir = File(baseDir, "working").apply { mkdirs() }
        val tempDir = File(appContext.cacheDir, "libbox_tmp").apply { mkdirs() }
        return SetupOptions().apply {
            basePath = baseDir.absolutePath
            workingPath = workDir.absolutePath
            tempPath = tempDir.absolutePath
            fixAndroidStack = true
            logMaxLines = 500L
            debug = debugEnabled
            oomKillerDisabled = true
        }
    }

    private suspend fun ensureVpnService(): UniversalVpnService {
        UniversalVpnService.instance?.let { return it }
        appContext.startService(Intent(appContext, UniversalVpnService::class.java))
        return withTimeoutOrNull(VPN_SERVICE_WAIT_MS) {
            while (UniversalVpnService.instance == null) {
                delay(50)
            }
            UniversalVpnService.instance
        } ?: error("UniversalVpnService не запустился за ${VPN_SERVICE_WAIT_MS} мс")
    }

    private fun startCommandClient() {
        val options = CommandClientOptions().apply {
            addCommand(Libbox.CommandLog)
            addCommand(Libbox.CommandStatus)
            statusInterval = STATUS_INTERVAL_NS
        }
        val handler = object : CommandClientHandler {
            override fun clearLogs() = Unit
            override fun connected() = Unit
            override fun disconnected(message: String?) = Unit
            override fun initializeClashMode(modeList: StringIterator?, currentMode: String?) = Unit
            override fun setDefaultLogLevel(level: Int) = Unit
            override fun updateClashMode(newMode: String?) = Unit
            override fun writeConnectionEvents(events: ConnectionEvents?) = Unit
            override fun writeGroups(message: OutboundGroupIterator?) = Unit
            override fun writeOutbounds(message: OutboundGroupItemIterator?) = Unit

            override fun writeLogs(messageList: LogIterator?) {
                if (messageList == null) return
                while (messageList.hasNext()) {
                    val entry = messageList.next() ?: continue
                    val msg = entry.message.orEmpty()
                    if (msg.isNotBlank()) {
                        // sing-box log levels: 0=Panic, 1=Fatal, 2=Error, 3=Warn, 4=Info, 5=Debug, 6=Trace
                        val lvl = when (entry.level) {
                            0, 1, 2 -> EngineLogLevel.ERROR
                            3 -> EngineLogLevel.WARN
                            4 -> EngineLogLevel.INFO
                            else -> EngineLogLevel.DEBUG
                        }
                        val w = when (lvl) {
                            EngineLogLevel.ERROR -> 90
                            EngineLogLevel.WARN -> 50
                            EngineLogLevel.INFO -> 20
                            else -> 0
                        }
                        emitLog(
                            key = "singbox_${entry.level}_${msg.take(24).hashCode()}",
                            message = msg,
                            weight = w,
                            isError = lvl == EngineLogLevel.ERROR,
                            level = lvl,
                        )
                    }
                }
            }

            override fun writeStatus(message: StatusMessage?) {
                if (message == null || !running) return
                val downMb = message.downlinkTotal / BYTES_PER_MB
                val upMb = message.uplinkTotal / BYTES_PER_MB
                val downRate = Libbox.formatBitrate(message.downlink * 8)
                val upRate = Libbox.formatBitrate(message.uplink * 8)
                _stats.value = EngineStats(
                    activeWorkers = message.connectionsOut,
                    downMb = downMb,
                    upMb = upMb,
                    summary = "↓ $downRate · ↑ $upRate · соединений: ${message.connectionsOut}",
                )
            }
        }
        val client = CommandClient(handler, options)
        commandClient = client
        // connect() — блокирующий JNI-цикл libbox (работает до disconnect()): его нельзя
        // держать на однопоточном JNI-исполнителе, иначе stop() не сможет вызвать
        // disconnect(). Поэтому цикл живёт на IO, а disconnect() идёт на JNI-потоке.
        scope.launch {
            runCatching { client.connect() }
        }
    }

    private fun emitLog(
        key: String,
        message: String,
        weight: Int,
        isError: Boolean = false,
        level: EngineLogLevel = if (isError) EngineLogLevel.ERROR else if (weight == 0) EngineLogLevel.DEBUG else EngineLogLevel.INFO,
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

    private fun findFreePort(): Int =
        ServerSocket(0).use { it.localPort }

    /**
     * SOCKS5 CONNECT с ATYP=DOMAINNAME (0x03) на локальный порт sing-box
     * и HTTP GET /generate_204. Резолв домена идёт внутри прокси.
     */
    private fun probeViaSocks5(socksPort: Int) {
        Socket().use { socket ->
            socket.soTimeout = PROBE_TIMEOUT_MS
            socket.connect(InetSocketAddress("127.0.0.1", socksPort), PROBE_TIMEOUT_MS)

            val out = socket.getOutputStream()
            val inp = socket.getInputStream()

            // SOCKS5 Greeting: VER=5, NMETHODS=1, METHOD=NO_AUTH(0)
            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val methodReply = ByteArray(2)
            readFully(inp, methodReply)
            if (methodReply[0] != 0x05.toByte() || methodReply[1] != 0x00.toByte()) {
                throw IOException("SOCKS5 handshake rejected (method=${methodReply[1]})")
            }

            // SOCKS5 CONNECT: VER=5, CMD=1, RSV=0, ATYP=3 (Domain), LEN, HOST, PORT
            val hostBytes = PROBE_HOST.toByteArray(StandardCharsets.US_ASCII)
            val req = ByteArray(4 + 1 + hostBytes.size + 2)
            req[0] = 0x05
            req[1] = 0x01
            req[2] = 0x00
            req[3] = 0x03
            req[4] = hostBytes.size.toByte()
            System.arraycopy(hostBytes, 0, req, 5, hostBytes.size)
            req[5 + hostBytes.size] = ((PROBE_PORT ushr 8) and 0xFF).toByte()
            req[6 + hostBytes.size] = (PROBE_PORT and 0xFF).toByte()
            out.write(req)
            out.flush()

            val header = ByteArray(4)
            readFully(inp, header)
            val rep = header[1].toInt() and 0xFF
            if (rep != 0) {
                throw IOException("SOCKS5 connect failed (rep=$rep)")
            }
            // Дочитываем BND.ADDR + BND.PORT согласно ATYP.
            when (header[3].toInt() and 0xFF) {
                0x01 -> readFully(inp, ByteArray(4 + 2))
                0x04 -> readFully(inp, ByteArray(16 + 2))
                0x03 -> {
                    val lenBuf = ByteArray(1)
                    readFully(inp, lenBuf)
                    val addrLen = lenBuf[0].toInt() and 0xFF
                    readFully(inp, ByteArray(addrLen + 2))
                }
            }

            val httpReq = "GET $PROBE_PATH HTTP/1.1\r\nHost: $PROBE_HOST\r\nConnection: close\r\n\r\n"
            out.write(httpReq.toByteArray(StandardCharsets.US_ASCII))
            out.flush()

            val respBuf = ByteArray(256)
            val n = inp.read(respBuf)
            if (n <= 0) throw IOException("Пустой HTTP-ответ через туннель")
            val statusLine = String(respBuf, 0, n, StandardCharsets.US_ASCII)
                .lineSequence()
                .firstOrNull()
                .orEmpty()
            if (!statusLine.startsWith("HTTP/1.")) {
                throw IOException("Некорректный HTTP-ответ: $statusLine")
            }
        }
    }

    private fun readFully(inp: java.io.InputStream, buf: ByteArray) {
        var offset = 0
        while (offset < buf.size) {
            val read = inp.read(buf, offset, buf.size - offset)
            if (read < 0) throw IOException("Неожиданный EOF от SOCKS5-пробы")
            offset += read
        }
    }

    private fun classifyIoError(e: IOException): LatencyResult {
        val msg = e.message.orEmpty()
        val lower = msg.lowercase()
        val outcome = when {
            "timed out" in lower || "timeout" in lower -> TestOutcome.TIMEOUT
            "auth" in lower || "denied" in lower || "unauthorized" in lower -> TestOutcome.AUTH_ERROR
            "refused" in lower || "unreachable" in lower || "rep=3" in lower || "rep=4" in lower || "rep=5" in lower ->
                TestOutcome.UNREACHABLE
            else -> TestOutcome.TUNNEL_ERROR
        }
        return LatencyResult(outcome, null, msg.ifBlank { "Ошибка соединения" })
    }
}
