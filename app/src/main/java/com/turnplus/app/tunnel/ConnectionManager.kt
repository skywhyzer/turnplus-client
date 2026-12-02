// TURNPLUS Client — оркестратор подключения: настройки -> конфиг движка -> запуск,
// сводное UI-состояние, диагностика серверов, восстановление после рестарта.
package com.turnplus.app.tunnel

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.provider.Settings
import com.turnplus.app.deploy.ManagedServersStore
import com.turnplus.app.logging.AppLogger
import com.turnplus.app.servers.ServerRegistry
import com.turnplus.app.settings.AppSettings
import com.turnplus.app.subscription.normalizeVkHashes
import com.turnplus.app.vk.VkCallPoolLogic
import com.turnplus.app.vk.VkCallPoolStore
import com.turnplus.core.engine.EngineStartConfig
import com.turnplus.core.engine.EngineState
import com.turnplus.core.engine.EngineStats
import com.turnplus.core.engine.LatencyResult
import com.turnplus.core.engine.ProxyHandle
import com.turnplus.core.engine.TestOutcome
import com.turnplus.core.engine.VpnEngine
import com.turnplus.core.engine.WdttConnectionMode
import com.turnplus.core.engine.WdttParams
import com.turnplus.core.model.AppMode
import com.turnplus.core.model.ProxySpec
import com.turnplus.core.model.ServerEntry
import com.turnplus.core.model.WdttServer
import com.turnplus.core.tun.AppFilterMode
import com.turnplus.core.tun.TunParams
import com.turnplus.engine.universal.UniversalEngine
import com.turnplus.engine.wdtt.WdttEngine
import com.turnplus.engine.wdtt.WdttHashEvent
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * Последний успешно запущенный профиль подключения. Минимальная запись в
 * SharedPreferences ("active_profile": mode+serverId+serverName), по которой
 * TunnelService переподнимает туннель после убийства процесса (START_STICKY).
 */
data class ActiveSelection(
    val mode: AppMode,
    val serverId: String,
    val serverName: String = "",
)

/**
 * VPN-разрешение не выдано. Диалог показывает сам UI-слой
 * (prepareIntent + ActivityResultContracts.StartActivityForResult), connect
 * его намеренно НЕ стартует. После RESULT_OK вызывающая сторона повторяет
 * запуск (connect или TunnelService.start) — второй вызов пройдёт дальше.
 */
class VpnPermissionPendingException :
    Exception("Требуется VPN-разрешение; покажите системный диалог и повторите подключение")

/**
 * Оркестратор туннеля: читает настройки/выбор сервера, строит EngineStartConfig,
 * запускает движок нужного режима и агрегирует состояние для UI.
 *
 * AppSettings/ServerRegistry — классы с context-конструктором; экземпляры
 * создаются на вызов (лёгкие обёртки), длинных ссылок на Activity не держим.
 *
 * Порядок типового запуска из UI (MainActivity):
 *  1. [prepareIntent] != null? -> показать диалог через
 *     ActivityResultContracts.StartActivityForResult (connect сам интент
 *     НЕ стартует — иначе он конкурировал бы с лаунчером UI);
 *  2. после RESULT_OK — либо TunnelService.start(context) (FGS поднимет
 *     уведомление и сам вызовет connect(context, null)), либо прямой
 *     connect(context, activity) — сервис затем подхватит уже работающий
 *     движок, не перезапуская его.
 */
object ConnectionManager {

    /** Сводное состояние для UI: режим, движок, сервер, латентность, статистика, последняя ошибка. */
    data class UiState(
        val mode: AppMode,
        val engineState: EngineState,
        val selectedServerName: String,
        val latencyMs: Long?,
        val stats: EngineStats?,
        val lastErrorAtMs: Long? = null,
        val lastErrorMessage: String? = null,
        val lastErrorEngine: AppMode? = null,
        /**
         * Время последнего ЯВНОГО пользовательского останова (мс от epoch) —
         * по нему UI строит кулдаун кнопки «Подключить». null — останова не было
         * либо уже прошло успешное подключение. При самопроизвольном падении
         * движка (EngineState.Failed) НЕ выставляется, иначе UI включал бы
         * кулдаун после аварии.
         */
        val disconnectAtMs: Long? = null,
        /**
         * Время фактического перехода движка в [EngineState.Connected] (мс от
         * epoch). Хранится здесь, а не в remember UI-экрана: тайл «Длительность»
         * не обнуляется при переключении вкладок/уходе с экрана. null — туннель
         * не подключён (сбрасывается при останове); при Failed не трогаем.
         */
        val connectedAtMs: Long? = null,
    )

    private const val SOURCE = "ConnectionManager"

    // --- Транспортные пакеты: их трафик (TURN/вызовы VK) всегда идёт МИМО VPN. ---
    private const val VK_MAIN_PACKAGE = "com.vkontakte.android"
    private const val VK_CALLS_PACKAGE = "com.vk.calls"

    // --- Хранилище активного профиля (минимум для рестарта TunnelService). ---
    private const val PREFS_NAME = "turnplus_tunnel"
    private const val KEY_ACTIVE_PROFILE = "active_profile"
    private const val FIELD_SEPARATOR = "\u001F"

    /** Параллелизм реальной проверки серверов (см. [testAll]). */
    private const val TEST_CONCURRENCY = 2

    /** Предел ожидания фактического останова движка после успешного stop(). */
    private const val ENGINE_STOP_WAIT_MS = 8_000L

    /** Шаг опроса [VpnEngine.state] в ожидании останова. */
    private const val ENGINE_STOP_POLL_MS = 100L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Сериализация запуска: параллельные connect() не должны гонять движки. */
    private val connectMutex = Mutex()

    private val _uiState = MutableStateFlow(
        UiState(
            mode = AppMode.WDTT,
            engineState = EngineState.Idle,
            selectedServerName = "",
            latencyMs = null,
            stats = null,
        ),
    )

    /** Единое состояние для UI-слоя (обновляется движками, выбором и настройками). */
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    /** Движок текущего (последнего) подключения; null до первого connect. */
    @Volatile
    private var activeEngine: VpnEngine? = null

    /** appContext последнего connect — для очистки active_profile в disconnect(). */
    @Volatile
    private var lastAppContext: Context? = null

    private var stateJob: Job? = null
    private var statsJob: Job? = null
    private var modeFlowJob: Job? = null
    private var hashEventCollectorJob: Job? = null

    /** Лог-коллекторы: по одной подписке на движок, живут весь процесс. */
    private val logCollectorJobs = ConcurrentHashMap<VpnEngine, Job>()

    // ------------------------------------------------------------------
    // VPN-разрешение
    // ------------------------------------------------------------------

    /** Intent системного VPN-диалога или null, если разрешение уже выдано. */
    fun prepareIntent(context: Context): Intent? = VpnPermissionContract.prepareIntent(context)

    // ------------------------------------------------------------------
    // Подключение
    // ------------------------------------------------------------------

    /**
     * Запуск туннеля по текущим настройкам.
     *
     * a) читает режим и выбранный сервер (AppSettings/ServerRegistry);
     * b) разрешение VPN: если prepare() вернул intent — отказ с диагностикой
     *    ([VpnPermissionPendingException] при activity != null), сам диалог
     *    НЕ показываем — это делает UI (ActivityResultContracts по
     *    prepareIntent); после RESULT_OK вызов повторяется и проходит;
     * c) строит EngineStartConfig (WDTT — toParams из wdttOverrideParams() с
     *    globalVkHashes-fallback; Universal — ProxyHandle + TunParams с
     *    вмерженными транспортными пакетами);
     * d) движок по режиму + подготовка (WdttEngine.tunParams / UniversalEngine
     *    .setTargetServer); e) лог-коллектор -> AppLogger; f) start + подписки.
     *
     * @param override явный выбор сервера (extras сервиса / восстановление);
     *   null — текущий выбранный сервер из AppSettings.
     */
    suspend fun connect(
        context: Context,
        activity: Activity? = null,
        override: ActiveSelection? = null,
    ): Result<Unit> = connectMutex.withLock {
        val appContext = context.applicationContext
        val settings = AppSettings(appContext)
        val registry = ServerRegistry(appContext)
        lastAppContext = appContext
        ensureModeCollector(appContext)

        // a) режим и выбранный сервер.
        val mode = override?.mode ?: settings.appMode().first()
        var serverId = override?.serverId ?: currentSelectedId(settings, mode)
        _uiState.update { it.copy(mode = mode) }
        if (serverId.isBlank()) {
            AppLogger.warn(SOURCE, "Подключение отклонено: сервер не выбран")
            recordError(mode, "Сервер не выбран")
            return@withLock Result.failure(IllegalStateException("Сервер не выбран"))
        }
        var entry = registry.byId(serverId)
        if (entry == null) {
            // Список серверов мог замениться подпиской — сохранённый id повис.
            // Не отказываем в подключении: берём первый сервер того же типа,
            // фиксируем его как выбранный и продолжаем уже с ним.
            val fallback = firstServerOfMode(registry, mode)
            if (fallback != null) {
                AppLogger.warn(
                    SOURCE,
                    "Выбранный сервер отсутствует (id=$serverId) — переключаюсь на «${fallback.displayName}» (id=${fallback.id})",
                )
                when (mode) {
                    AppMode.WDTT -> settings.setSelectedWdttServerId(fallback.id)
                    AppMode.UNIVERSAL -> settings.setSelectedProxyServerId(fallback.id)
                }
                serverId = fallback.id
                entry = fallback
            }
        }
        if (entry == null) {
            AppLogger.error(SOURCE, "Подключение отклонено: сервер не найден (id=$serverId)")
            recordError(mode, "Сервер не найден")
            return@withLock Result.failure(IllegalStateException("Сервер не найден"))
        }

        // b) разрешение VPN: сам диалог НЕ показываем (его показывает UI через
        // ActivityResultContracts по prepareIntent); здесь только отказ.
        val vpnIntent = VpnService.prepare(appContext)
        if (vpnIntent != null) {
            if (activity != null) {
                AppLogger.warn(SOURCE, "connect: VPN-разрешение не выдано — UI должен показать системный диалог")
                return@withLock Result.failure(VpnPermissionPendingException())
            }
            recordError(mode, "Требуется разрешение VPN")
            return@withLock Result.failure(IllegalStateException("Требуется разрешение VPN"))
        }

        // c) конфиг запуска по режиму.
        var universalSpec: ProxySpec? = null
        val config: EngineStartConfig = when (mode) {
            AppMode.WDTT -> {
                val wdtt = entry as? ServerEntry.Wdtt
                    ?: return@withLock Result.failure(
                        IllegalStateException("Сервер «${entry.displayName}» не является WDTT-сервером"),
                    )
                val params = try {
                    buildWdttParams(appContext, settings, wdtt.server, pinSession = true)
                } catch (e: IllegalStateException) {
                    val msg = e.message ?: "Не удалось подготовить параметры WDTT"
                    recordError(mode, msg)
                    return@withLock Result.failure(e)
                }
                EngineStartConfig.Wdtt(params)
            }

            AppMode.UNIVERSAL -> {
                val proxy = entry as? ServerEntry.Universal
                    ?: return@withLock Result.failure(
                        IllegalStateException("Сервер «${entry.displayName}» не является сервером sing-box"),
                    )
                universalSpec = proxy.server
                val tun = mergeTransport(appContext, settings.tunParams())
                EngineStartConfig.Universal(ProxyHandle(proxy.server.id, proxy.server.rawUri), tun)
            }
        }

        // d) движок по режиму + гарантия «чистого» старта: полуживой движок
        // (или движок предыдущего режима) сначала тихо гасим и ждём останова —
        // иначе новый start гонится с ним за UDP-порт/WG/TUN и «не открывается».
        val engine = engineFor(mode, appContext)
        prepareEngineForCleanStart(engine)
        // Ссылку на движок держим с этого момента: если connect отменят посреди
        // запуска (onDestroy/TunnelService cleanup), disconnect должен знать,
        // что гасить, даже когда start() не успел вернуться.
        activeEngine = engine
        when (mode) {
            AppMode.WDTT -> {
                (engine as WdttEngine).tunParams = settings.tunParams()
                // captchaBridge не трогаем: его ставит UI-слой (NoOp по умолчанию).
            }

            AppMode.UNIVERSAL -> {
                val spec = universalSpec
                    ?: return@withLock Result.failure(
                        IllegalStateException("sing-box требует ProxySpec перед start"),
                    )
                val singBoxEngine = engine as UniversalEngine
                singBoxEngine.logLevel = effectiveSingBoxLogLevel(settings)
                singBoxEngine.setTargetServer(spec)
            }
        }

        // e) события движка -> AppLogger + подписка на состояние/статистику ДО start(),
        // чтобы синхронные ошибки валидации внутри start() сразу попадали в UiState.
        ensureLogCollector(engine, mode)
        if (engine is WdttEngine) {
            ensureHashEventCollector(appContext, engine)
        }
        subscribeEngine(engine, mode)

        // f) запуск + обновление активного выбора. CancellationException отсюда
        // пробрасываем как есть: activeEngine уже указывает на движок, и cleanup
        // (onDestroy/STOP сервиса) остановит начавший подниматься рантайм.
        val startResult = engine.start(config)
        if (startResult.isFailure) {
            val err = startResult.exceptionOrNull()?.message ?: "unknown"
            AppLogger.error(SOURCE, "Движок ${modeLabel(mode)} не запустился: $err")
            recordError(mode, err)
            // Неудачный старт: активного движка нет (полуживой движок гасится
            // в prepareEngineForCleanStart перед следующим подключением).
            if (activeEngine === engine) activeEngine = null
            return@withLock startResult
        }
        activeEngine = engine
        saveActiveSelection(appContext, ActiveSelection(mode, entry.id, entry.displayName))
        _uiState.update {
            it.copy(
                mode = mode,
                selectedServerName = entry.displayName,
                latencyMs = entry.latencyMs,
                // Новое успешное подключение снимает кулдаун кнопки «Подключить».
                disconnectAtMs = null,
            )
        }
        AppLogger.info(
            SOURCE,
            "Туннель запущен: движок=${modeLabel(mode)}, сервер=${entry.displayName}",
        )
        Result.success(Unit)
    }

    /**
     * Остановка активного туннеля. Безопасна при отсутствии подключения:
     * повторный вызов (двойное «Отключить», ACTION_STOP от сервиса, cleanup
     * после явного disconnect) — тихий успех без ошибки в лог и без Failed
     * в [UiState].
     *
     * Выполняется под тем же [connectMutex], что и [connect]: иначе
     * параллельные connect/disconnect гоняют один движок-синглтон
     * (диагностированная причина «не закрывается / не открывается»).
     *
     * После успешного stop() дожидается фактического останова
     * ([awaitEngineStopped]) и только затем сбрасывает [activeEngine]: быстрые
     * «Отключить» -> «Подключить» иначе ловят движок в полузапущенном teardown.
     */
    suspend fun disconnect(): Result<Unit> = connectMutex.withLock {
        val engine = activeEngine
        if (engine == null) {
            // Уже остановлен — тихий успех (ни ошибки, ни Failed в UiState).
            return@withLock Result.success(Unit)
        }
        // Явный останов после аварии движка не должен включать кулдаун в UI:
        // «живым» считаем только реально работающий/подключающийся движок.
        val wasAlive = engine.isRunning ||
            engine.state.value is EngineState.Connected ||
            engine.state.value is EngineState.Connecting
        val result: Result<Unit> = try {
            engine.stop()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.error(SOURCE, "Ошибка остановки туннеля: ${e.message ?: e.javaClass.simpleName}")
            Result.failure(e)
        }
        if (result.isFailure) {
            val err = result.exceptionOrNull()?.message ?: "unknown"
            AppLogger.error(SOURCE, "Ошибка остановки туннеля: $err")
            // Реальный останов не подтверждён — activeEngine сохраняем, чтобы
            // следующий disconnect повторил попытку.
            return@withLock result
        }
        awaitEngineStopped(engine)
        // Сброс активного движка: повторный connect не должен видеть мёртвый
        // движок как активный/«уже запущенный».
        if (activeEngine === engine) activeEngine = null
        // Явное отключение убирает профиль восстановления: рестарты системы
        // больше не поднимают туннель, пока пользователь не попросит снова.
        lastAppContext?.let { clearActiveSelection(it) }
        _uiState.update {
            it.copy(
                engineState = EngineState.Stopped,
                // Статистика остановленной сессии не должна висеть в UI.
                stats = null,
                connectedAtMs = null,
                disconnectAtMs = if (wasAlive) System.currentTimeMillis() else it.disconnectAtMs,
            )
        }
        AppLogger.info(SOURCE, "Туннель остановлен")
        Result.success(Unit)
    }

    /**
     * Гарантия «чистого» старта внутри [connect] (под [connectMutex]):
     *  - активный движок ДРУГОГО режима (переключение WDTT <-> sing-box) сначала
     *    гасим: иначе старый туннель продолжает работать, а UI показывает новый;
     *  - целевой движок, если он всё ещё [VpnEngine.isRunning], гасим тоже:
     *    подключение поверх полуживого движка дерётся с ним за порт/WG/TUN.
     */
    private suspend fun prepareEngineForCleanStart(engine: VpnEngine) {
        val previous = activeEngine
        if (previous != null && previous !== engine && previous.isRunning) {
            AppLogger.info(SOURCE, "Перед новым подключением останавливаем движок предыдущего режима")
            stopEngineQuietly(previous)
        }
        // Ссылку на целевой движок ставим ДО его остановки: если connect отменят
        // посреди teardown, disconnect/cleanup должен найти, что останавливать.
        activeEngine = engine
        if (engine.isRunning) {
            AppLogger.info(SOURCE, "Движок ещё работает — останавливаем перед новым подключением")
            stopEngineQuietly(engine)
        }
    }

    /** Тихо гасит движок перед стартом: ошибка только в лог, ожидание — [awaitEngineStopped]. */
    private suspend fun stopEngineQuietly(engine: VpnEngine) {
        val result: Result<Unit> = try {
            engine.stop()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        if (result.isFailure) {
            AppLogger.warn(
                SOURCE,
                "Остановка движка перед стартом не удалась: " +
                    (result.exceptionOrNull()?.message ?: "unknown"),
            )
        }
        awaitEngineStopped(engine)
    }

    /**
     * Дожидается фактического останова движка после успешного stop():
     * опрос [VpnEngine.state] до [EngineState.Stopped]/[EngineState.Idle],
     * таймаут [ENGINE_STOP_WAIT_MS].
     *
     * Уже мёртвый движок (isRunning=false и state=Failed после аварии) считаем
     * остановленным: ждать нечего, а 8-секундная пауза на пути «стоп после
     * аварии» недопустима. При таймауте — только warning: stop() уже прошёл
     * успешно, поэтому результат disconnect/connect не меняем.
     */
    private suspend fun awaitEngineStopped(
        engine: VpnEngine,
        timeoutMs: Long = ENGINE_STOP_WAIT_MS,
    ) {
        if (isEngineStopped(engine)) return
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(ENGINE_STOP_POLL_MS)
            if (isEngineStopped(engine)) return
        }
        AppLogger.warn(
            SOURCE,
            "Движок не подтвердил остановку за $timeoutMs мс " +
                "(isRunning=${engine.isRunning}) — продолжаем",
        )
    }

    /** Движок остановлен: процесс/ядро не работает и состояние терминальное. */
    private fun isEngineStopped(engine: VpnEngine): Boolean {
        if (engine.isRunning) return false
        return when (engine.state.value) {
            EngineState.Stopped, EngineState.Idle -> true
            is EngineState.Failed -> true // аварийное завершение: процесса уже нет
            else -> false
        }
    }

    /** Движок текущего режима (по AppSettings); подписывает лог-коллектор. */
    suspend fun currentEngine(context: Context): VpnEngine? {
        val appContext = context.applicationContext
        val mode = AppSettings(appContext).appMode().first()
        val engine = engineFor(mode, appContext)
        ensureLogCollector(engine, mode)
        ensureModeCollector(appContext)
        return engine
    }

    /** Снимок активного движка (для FGS/watchdog), без suspend. */
    fun activeEngineSnapshot(): VpnEngine? = activeEngine

    /** Прямой доступ к движкам (для диагностики и сбора версии ядра). */
    fun wdttEngine(context: Context): WdttEngine = WdttEngine.getInstance(context.applicationContext)

    fun universalEngine(context: Context): UniversalEngine = UniversalEngine.getInstance(context.applicationContext)

    /** Подключает сборщик логов для движка (используется и при диагностике). */
    fun attachEngineLogs(context: Context, mode: AppMode) {
        ensureLogCollector(engineFor(mode, context.applicationContext), mode)
    }

    /** Собирает эффективные параметры WDTT (с fallback на глобальные и сохранённые VK-хеши). */
    suspend fun buildEffectiveWdttParams(context: Context, server: WdttServer): WdttParams {
        val appContext = context.applicationContext
        return buildWdttParams(appContext, AppSettings(appContext), server)
    }

    // ------------------------------------------------------------------
    // Подписки (движки -> UiState; логи -> AppLogger)
    // ------------------------------------------------------------------

    /** state/stats активного движка -> UiState; подписка перезапускается на connect. */
    private fun subscribeEngine(engine: VpnEngine, mode: AppMode) {
        stateJob?.cancel()
        statsJob?.cancel()
        stateJob = scope.launch {
            engine.state.collect { state ->
                _uiState.update { current ->
                    when (state) {
                        is EngineState.Failed -> current.copy(
                            engineState = state,
                            lastErrorAtMs = System.currentTimeMillis(),
                            lastErrorMessage = state.message,
                            lastErrorEngine = mode,
                            // connectedAtMs при аварии не трогаем (контракт с UI):
                            // тайл «Длительность» не должен «прыгать» после ошибки.
                        )
                        EngineState.Connected -> current.copy(
                            engineState = state,
                            // Метку ставим только на ПЕРЕХОДЕ в Connected, чтобы
                            // повторные эмиссии того же состояния её не сдвигали.
                            connectedAtMs = if (current.engineState is EngineState.Connected) {
                                current.connectedAtMs
                            } else {
                                System.currentTimeMillis()
                            },
                            lastErrorAtMs = null,
                            lastErrorMessage = null,
                            lastErrorEngine = null,
                        )
                        EngineState.Stopped, EngineState.Idle -> current.copy(
                            engineState = state,
                            // Останов: длительность сессии обнуляется.
                            connectedAtMs = null,
                        )
                        else -> current.copy(engineState = state)
                    }
                }
            }
        }
        statsJob = scope.launch {
            engine.stats.collect { stats ->
                _uiState.update { it.copy(stats = stats) }
            }
        }
    }

    /** События движка -> AppLogger; одна подписка на движок на весь процесс. */
    private fun ensureLogCollector(engine: VpnEngine, mode: AppMode) {
        if (logCollectorJobs.containsKey(engine)) return
        val source = modeLabel(mode)
        val job = scope.launch {
            engine.logEvents.collect { event ->
                AppLogger.logEngineEvent(source, event)
            }
        }
        // Гонка двух одновременных подписок: побеждает первая.
        val existing = logCollectorJobs.putIfAbsent(engine, job)
        if (existing != null) job.cancel()
    }

    private fun ensureHashEventCollector(appContext: Context, engine: WdttEngine) {
        if (hashEventCollectorJob != null) return
        val poolStore = VkCallPoolStore(appContext)
        hashEventCollectorJob = scope.launch {
            engine.hashEvents.collect { ev ->
                when (ev) {
                    is WdttHashEvent.Failed -> {
                        poolStore.markRuntimeFailed(ev.hash, ev.reason)
                    }
                    is WdttHashEvent.Switched -> {
                        poolStore.setActiveSessionHash(ev.toHash)
                    }
                    is WdttHashEvent.PoolExhausted -> {
                        poolStore.setActiveSessionHash(null)
                    }
                }
            }
        }
    }

    private fun modeLabel(mode: AppMode): String = if (mode == AppMode.WDTT) "WDTT" else "sing-box"

    private suspend fun effectiveSingBoxLogLevel(settings: AppSettings): String {
        val explicit = settings.singBoxLogLevel().first()
        val detailed = settings.detailedLogs().first()
        return if (detailed && explicit == "info") "debug" else explicit
    }

    private fun recordError(mode: AppMode, message: String) {
        _uiState.update {
            it.copy(
                engineState = EngineState.Failed(message),
                lastErrorAtMs = System.currentTimeMillis(),
                lastErrorMessage = message,
                lastErrorEngine = mode,
            )
        }
    }

    /** Запускает фоновую синхронизацию режима и выбранного сервера из настроек. */
    fun observeSettings(context: Context) {
        ensureModeCollector(context)
    }

    /** Режим и выбранный сервер из настроек/реестра -> UiState (один коллектор на процесс). */
    private fun ensureModeCollector(context: Context) {
        if (modeFlowJob != null) return
        val appContext = context.applicationContext
        val settings = AppSettings(appContext)
        val registry = ServerRegistry(appContext)
        modeFlowJob = scope.launch {
            combine(
                settings.appMode(),
                settings.selectedWdttServerId(),
                settings.selectedProxyServerId(),
                registry.servers(),
            ) { mode, wdttId, proxyId, servers ->
                val targetId = if (mode == AppMode.WDTT) wdttId else proxyId
                val entry = servers.firstOrNull { it.id == targetId }
                Triple(mode, entry?.displayName.orEmpty(), entry?.latencyMs)
            }.distinctUntilChanged().collect { (mode, serverName, latency) ->
                _uiState.update {
                    it.copy(
                        mode = mode,
                        selectedServerName = serverName,
                        latencyMs = latency,
                    )
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Диагностика серверов
    // ------------------------------------------------------------------

    /** Проверка выбранного сервера текущего режима; null — сервер не выбран/не найден. */
    suspend fun testSelected(context: Context): LatencyResult? {
        val appContext = context.applicationContext
        val settings = AppSettings(appContext)
        val registry = ServerRegistry(appContext)
        val mode = settings.appMode().first()
        val serverId = currentSelectedId(settings, mode)
        if (serverId.isBlank()) {
            AppLogger.warn(SOURCE, "Проверка не выполнена: сервер не выбран")
            return null
        }
        val entry = registry.byId(serverId)
        if (entry == null) {
            AppLogger.error(SOURCE, "Проверка не выполнена: сервер не найден (id=$serverId)")
            return null
        }
        val result = testEntry(appContext, settings, entry)
        registry.applyLatency(entry.id, result)
        _uiState.update { it.copy(latencyMs = result.latencyMs) }
        return result
    }

    /** Точечная проверка конкретного [ServerEntry] с сохранением результата в реестре. */
    suspend fun testAllForSingle(context: Context, entry: ServerEntry): LatencyResult {
        val appContext = context.applicationContext
        val settings = AppSettings(appContext)
        val registry = ServerRegistry(appContext)
        val result = runCatching { testEntry(appContext, settings, entry) }.getOrElse { e ->
            LatencyResult(TestOutcome.CONFIG_ERROR, null, e.message ?: e.javaClass.simpleName)
        }
        registry.applyLatency(entry.id, result)
        return result
    }

    /**
     * Реальная проверка ВСЕХ серверов обоих реестров параллельно
     * (Semaphore [TEST_CONCURRENCY]). Каждый результат пишется в
     * ServerRegistry.applyLatency и AppLogger. Возвращает map id -> LatencyResult.
     */
    suspend fun testAll(context: Context): Map<String, LatencyResult> = coroutineScope {
        val appContext = context.applicationContext
        val settings = AppSettings(appContext)
        val registry = ServerRegistry(appContext)
        val entries = allEntries(registry)
        if (entries.isEmpty()) {
            AppLogger.info(SOURCE, "Проверка серверов: список пуст")
            return@coroutineScope emptyMap()
        }
        AppLogger.info(
            SOURCE,
            "Проверка серверов: ${entries.size} шт., параллелизм=$TEST_CONCURRENCY",
        )
        val semaphore = Semaphore(TEST_CONCURRENCY)
        val results = entries.map { entry ->
            async {
                semaphore.withPermit {
                    runCatching { testEntry(appContext, settings, entry) }.getOrElse { e ->
                        LatencyResult(
                            outcome = TestOutcome.CONFIG_ERROR,
                            latencyMs = null,
                            message = e.message ?: e.javaClass.simpleName,
                        )
                    }
                }
            }
        }.awaitAll()
        val resultMap = entries.mapIndexed { index, entry -> entry.id to results[index] }.toMap()
        // Батчем записываем результаты в DataStore одной транзакцией (без шторма рекомпозиций).
        registry.applyLatencies(resultMap)
        // Латентность выбранного сервера — в UiState.
        val mode = settings.appMode().first()
        val selectedId = currentSelectedId(settings, mode)
        resultMap[selectedId]?.let { res -> _uiState.update { it.copy(latencyMs = res.latencyMs) } }
        resultMap
    }

    /** Все ServerEntry обоих типов (WDTT + Universal) из реестра. */
    private suspend fun allEntries(registry: ServerRegistry): List<ServerEntry> = buildList {
        registry.wdttServers().first().forEach { add(ServerEntry.Wdtt(it)) }
        registry.proxyServers().first().forEach { add(ServerEntry.Universal(it)) }
    }

    /** Проверка одного ServerEntry движком соответствующего типа (без записи в DataStore). */
    private suspend fun testEntry(
        context: Context,
        settings: AppSettings,
        entry: ServerEntry,
    ): LatencyResult {
        val appContext = context.applicationContext
        val mode = if (entry is ServerEntry.Wdtt) AppMode.WDTT else AppMode.UNIVERSAL
        val engine = engineFor(mode, appContext)
        ensureLogCollector(engine, mode)
        val config: EngineStartConfig = when (entry) {
            is ServerEntry.Wdtt ->
                EngineStartConfig.Wdtt(buildWdttParams(appContext, settings, entry.server))

            is ServerEntry.Universal -> {
                val tun = mergeTransport(appContext, settings.tunParams())
                EngineStartConfig.Universal(ProxyHandle(entry.server.id, entry.server.rawUri), tun)
            }
        }
        // UniversalEngine.testServer использует targetSpec (как и start): без
        // него движок вернёт CONFIG_ERROR — ставим перед проверкой.
        if (entry is ServerEntry.Universal) {
            val sb = engine as UniversalEngine
            sb.logLevel = effectiveSingBoxLogLevel(settings)
            sb.setTargetServer(entry.server)
        }
        val result = engine.testServer(config)
        if (result.outcome == TestOutcome.SUCCESS) {
            AppLogger.info(
                SOURCE,
                "Проверка «${entry.displayName}»: OK${result.latencyMs?.let { " · $it мс" } ?: ""}",
            )
        } else {
            AppLogger.warn(
                SOURCE,
                "Проверка «${entry.displayName}»: ${result.outcome.name}" +
                    (result.message.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
            )
        }
        return result
    }

    /**
     * Автовыбор: сервер с минимальным успешным latencyMs в текущем режиме
     * (null — проверенных серверов нет). Выбор фиксируется и в AppSettings
     * (setSelectedWdttServerId/setSelectedProxyServerId), и в ActiveSelection
     * (рестарт-профиль для TunnelService).
     */
    suspend fun autoSelectBest(context: Context): String? {
        val appContext = context.applicationContext
        val settings = AppSettings(appContext)
        val registry = ServerRegistry(appContext)
        val mode = settings.appMode().first()
        val servers: List<ServerEntry> = when (mode) {
            AppMode.WDTT -> registry.wdttServers().first().map { ServerEntry.Wdtt(it) }
            AppMode.UNIVERSAL -> registry.proxyServers().first().map { ServerEntry.Universal(it) }
        }
        val best = servers
            .filter { it.latencyMs != null }
            .minByOrNull { it.latencyMs!! }
        if (best == null) {
            AppLogger.info(SOURCE, "Автовыбор: нет проверенных серверов")
            return null
        }
        when (mode) {
            AppMode.WDTT -> settings.setSelectedWdttServerId(best.id)
            AppMode.UNIVERSAL -> settings.setSelectedProxyServerId(best.id)
        }
        saveActiveSelection(appContext, ActiveSelection(mode, best.id, best.displayName))
        _uiState.update { it.copy(selectedServerName = best.displayName, latencyMs = best.latencyMs) }
        AppLogger.info(SOURCE, "Автовыбор: «${best.displayName}» (${best.latencyMs} мс)")
        return best.id
    }

    // ------------------------------------------------------------------
    // Восстановление после рестарта системы
    // ------------------------------------------------------------------

    /**
     * Заглушка-контракт boot-восстановления: если включён autoConnect и есть
     * сохранённый профиль — поднять TunnelService, который сам переподключит
     * движок по ActiveSelection. Вызывается BOOT-приёмником (манифест —
     * вне скоупа tunnel/).
     */
    suspend fun onBootRestore(context: Context) {
        val appContext = context.applicationContext
        val autoConnect = AppSettings(appContext).autoConnect().first()
        val saved = readActiveSelection(appContext)
        AppLogger.info(
            SOURCE,
            "Восстановление после загрузки: autoConnect=$autoConnect, профиль=${saved?.serverName ?: "нет"}",
        )
        if (!autoConnect || saved == null) return
        TunnelService.start(appContext, saved)
    }

    // ------------------------------------------------------------------
    // ActiveSelection: SharedPreferences-минимум "active_profile"
    // ------------------------------------------------------------------

    /** Записать активный профиль (санитизация разделителя в имени). */
    fun saveActiveSelection(context: Context, selection: ActiveSelection) {
        val safeName = selection.serverName.replace(FIELD_SEPARATOR, " ")
        prefs(context).edit()
            .putString(
                KEY_ACTIVE_PROFILE,
                selection.mode.name + FIELD_SEPARATOR + selection.serverId + FIELD_SEPARATOR + safeName,
            )
            .apply()
    }

    /** Прочитать активный профиль; null — не было успешного подключения. */
    fun readActiveSelection(context: Context): ActiveSelection? {
        val raw = prefs(context).getString(KEY_ACTIVE_PROFILE, null) ?: return null
        val parts = raw.split(FIELD_SEPARATOR)
        if (parts.size < 2) return null
        val mode = runCatching { AppMode.valueOf(parts[0]) }.getOrNull() ?: return null
        return ActiveSelection(
            mode = mode,
            serverId = parts[1],
            serverName = parts.getOrElse(2) { "" },
        )
    }

    /** Убрать профиль восстановления (после явного disconnect). */
    fun clearActiveSelection(context: Context) {
        prefs(context).edit().remove(KEY_ACTIVE_PROFILE).apply()
    }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ------------------------------------------------------------------
    // Внутренние помощники
    // ------------------------------------------------------------------

    /** Движок по режиму (обе реализации — синглтоны по context). */
    private fun engineFor(mode: AppMode, context: Context): VpnEngine = when (mode) {
        AppMode.WDTT -> WdttEngine.getInstance(context)
        AppMode.UNIVERSAL -> UniversalEngine.getInstance(context)
    }

    /** id выбранного сервера по режиму (AppSettings). */
    private suspend fun currentSelectedId(settings: AppSettings, mode: AppMode): String = when (mode) {
        AppMode.WDTT -> settings.selectedWdttServerId().first()
        AppMode.UNIVERSAL -> settings.selectedProxyServerId().first()
    }

    /** Первый сервер нужного типа из реестра (fallback для устаревшего selected id). */
    private suspend fun firstServerOfMode(registry: ServerRegistry, mode: AppMode): ServerEntry? =
        when (mode) {
            AppMode.WDTT -> registry.wdttServers().first().firstOrNull()?.let { ServerEntry.Wdtt(it) }
            AppMode.UNIVERSAL -> registry.proxyServers().first().firstOrNull()?.let { ServerEntry.Universal(it) }
        }

    /**
     * WdttParams из модели сервера: deviceId=ANDROID_ID; параметры соединения —
     * из AppSettings.wdttOverrideParams() (connectionMode/obfs/noDtls/transport/
     * DNS/anonPath/captcha/vkAuthMode). vkHashes: пустые у сервера => глобальные
     * хеши настроек (AppSettings.globalVkHashes).
     */
    private suspend fun buildWdttParams(
        context: Context,
        settings: AppSettings,
        server: WdttServer,
        pinSession: Boolean = false,
    ): WdttParams {
        val poolStore = VkCallPoolStore(context)
        val poolState = poolStore.currentState()
        val poolHashes = if (poolState.usePoolInTurnplus && poolState.calls.isNotEmpty()) {
            VkCallPoolLogic.selectHashesForSession(poolState.calls)
        } else {
            emptyList()
        }

        var vkHashes = if (poolHashes.isNotEmpty()) {
            if (pinSession) {
                poolStore.setActiveSessionHash(poolHashes.first())
            }
            poolHashes.take(6).joinToString(",")
        } else {
            if (pinSession) {
                poolStore.setActiveSessionHash(null)
            }
            normalizeVkHashes(server.vkHashes)
                .ifBlank { normalizeVkHashes(settings.globalVkHashes().first()) }
        }

        if (vkHashes.isBlank()) {
            val managedList = ManagedServersStore(context).servers().first()
            val peerHost = server.peer.substringBefore(':').trim()
            val match = managedList.firstOrNull { it.clientServerId == server.id && it.vkHashes.isNotBlank() }
                ?: managedList.firstOrNull {
                    it.host.trim().equals(peerHost, ignoreCase = true) && it.vkHashes.isNotBlank()
                }
            val recovered = normalizeVkHashes(match?.vkHashes.orEmpty())
            if (recovered.isNotBlank()) {
                vkHashes = recovered
                ServerRegistry(context).updateWdttServer(server.copy(vkHashes = recovered))
            }
        }
        if (vkHashes.isBlank() && poolState.usePoolInTurnplus && poolState.calls.isNotEmpty()) {
            throw IllegalStateException("В пуле «Мои звонки» нет рабочих звонков — проверьте пул или создайте новые")
        }
        val override = settings.wdttOverrideParams()
        val effectiveWorkers = if (override.workersOverride > 0) {
            override.workersOverride
        } else {
            server.workersPerHash
        }
        return server.toParams(
            deviceId = deviceId(context),
            mode = override.connectionMode,
            obfsMode = override.obfsMode,
            noDtls = override.noDtls,
            turnTransport = override.turnTransport,
            turnHosts = override.turnHosts,
            goDns = override.goDns,
            vkAuthMode = override.vkAuthMode,
            vkAnonPath = override.vkAnonPath,
            captchaMode = override.captchaMode,
        ).copy(
            vkHashes = vkHashes,
            workersPerHash = effectiveWorkers,
        )
    }

    /**
     * "vpn"/"rawtun"/"socks" -> WdttConnectionMode (нормализация как в qWDTT).
     * Fallback-утилита: основной путь берёт типизированный connectionMode из
     * AppSettings.wdttOverrideParams().
     */
    fun parseConnectionMode(value: String): WdttConnectionMode = when (value.trim().lowercase()) {
        "rawtun", "raw", "raw_tunnel", "raw-tunnel" -> WdttConnectionMode.RAW_TUNNEL
        "socks" -> WdttConnectionMode.SOCKS
        else -> WdttConnectionMode.VPN
    }

    /** Стабильный ID устройства (ANDROID_ID; "unknown" — последний fallback). */
    fun deviceId(context: Context): String =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            ?.takeIf { it.isNotBlank() }
            ?: "unknown"

    /**
     * Фильтр по факту установки (приём qWDTT applyAppFilters): Builder движка
     * падает на пакетах, которых нет на устройстве.
     */
    fun installedPackages(context: Context, packages: Set<String>): Set<String> {
        val pm = context.packageManager
        return packages.filterTo(LinkedHashSet()) { pkg ->
            runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, 0)
                }
            }.isSuccess
        }
    }

    /**
     * Транспортные пакеты: само приложение + клиенты VK. Их трафик должен
     * идти МИМО VPN (иначе петля: WDTT-транспорт поверх собственного туннеля).
     */
    fun transportPackages(context: Context): Set<String> =
        installedPackages(
            context,
            setOf(context.packageName, VK_MAIN_PACKAGE, VK_CALLS_PACKAGE),
        )

    /**
     * Встраивает транспортные пакеты в TunParams по правилам qWDTT
     * applyAppFilters: BLACKLIST — исключить их из туннеля вместе с выбором
     * пользователя; WHITELIST — только выбранные, транспорт всегда мимо.
     * Движок WDTT (RawTunVpnService) делает ту же дедупликацию сам —
     * повторное вложение безопасно и для UniversalEngine.
     */
    private fun mergeTransport(context: Context, tun: TunParams): TunParams {
        val transport = transportPackages(context)
        if (transport.isEmpty()) return tun
        return when (tun.appFilterMode) {
            AppFilterMode.BLACKLIST -> tun.copy(appPackages = tun.appPackages + transport)
            AppFilterMode.WHITELIST -> tun.copy(appPackages = tun.appPackages - transport)
        }
    }
}
