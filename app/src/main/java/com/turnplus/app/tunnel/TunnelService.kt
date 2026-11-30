// TURNPLUS Client — FGS-оркестратор туннеля (перенос идей qWDTT TunnelService):
// foreground-уведомление как живой статус, START_STICKY-восстановление по
// active_profile, сетевой watchdog (пауза Go-движка при потере всех сетей),
// WakeLock/WifiLock на время работы.
package com.turnplus.app.tunnel

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.turnplus.app.R
import com.turnplus.app.logging.AppLogger
import com.turnplus.app.notifications.NotificationHelper
import com.turnplus.app.settings.AppSettings
import com.turnplus.core.engine.EngineState
import com.turnplus.core.engine.VpnEngine
import com.turnplus.core.model.AppMode
import com.turnplus.engine.wdtt.WdttEngine
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * FGS-обёртка над ConnectionManager (тип specialUse, уже в манифесте):
 *  - START: выходит в foreground, запускает connect-флоу (extras "mode"/
 *    "serverId"/"serverName" -> ActiveSelection, иначе — настройки);
 *  - STOP: disconnect + stopForeground + stopSelf;
 *  - intent==null (рестарт системы): восстанавливает туннель только при
 *    autoConnect и сохранённом active_profile, иначе останавливается;
 *  - статус движка -> уведомление повторным startForeground (как qWDTT);
 *  - NetworkCallback только на реальные сети (INTERNET|NOT_VPN): потеря всех
 *    сетей -> PAUSE (WdttEngine.writeGoCommand), возврат -> RESUME.
 */
class TunnelService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Отложенный cleanup-скоуп onDestroy: НИКАКОГО runBlocking в main — корутина
     * на Dispatchers.IO намеренно переживает сервис, пока не завершится stop().
     */
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var connectJob: Job? = null
    private var stateJob: Job? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val activeNetworks = Collections.synchronizedSet(HashSet<Network>())

    /** Снимок активного движка для команд PAUSE/RESUME из сетевых коллбеков. */
    @Volatile
    private var engineRef: VpnEngine? = null

    /** Снимок UiState для рендера уведомления. */
    @Volatile
    private var lastUi: ConnectionManager.UiState? = null

    /** Туннель приостановлен из-за потери всех реальных сетей. */
    @Volatile
    private var tunnelPaused = false

    private var lastNotificationText: String? = null

    override fun onCreate() {
        super.onCreate()
        // Приём qWDTT: локи берём сразу при создании, до onStartCommand.
        acquireWakeLock()
        acquireWifiLock()
        setupNetworkCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                handleStop()
                return START_NOT_STICKY
            }

            ACTION_START, null -> {
                // Немедленно в foreground (5-секундное правило FGS) — до любых
                // suspend-проверок настроек.
                enterForegroundSafely("Подключение…")
                val startIntent = intent
                connectJob?.cancel()
                connectJob = serviceScope.launch {
                    if (startIntent == null) {
                        // Рестарт системы (START_STICKY, intent == null).
                        val autoConnect = AppSettings(applicationContext).autoConnect().first()
                        val saved = ConnectionManager.readActiveSelection(applicationContext)
                        if (!autoConnect || saved == null) {
                            AppLogger.info(
                                SOURCE,
                                "Рестарт сервиса: профиль=${saved?.serverName ?: "нет"}, " +
                                    "autoConnect=$autoConnect — останавливаемся",
                            )
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        } else {
                            AppLogger.info(
                                SOURCE,
                                "Рестарт сервиса: восстановление «${saved.serverName}»",
                            )
                            handleStartLocked(startIntent, saved)
                        }
                    } else {
                        handleStartLocked(startIntent, selectionFromIntent(startIntent))
                    }
                }
                return START_STICKY
            }

            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    /** STOP: корректно гасим движок, снимаем foreground, заканчиваем сервис. */
    private fun handleStop() {
        connectJob?.cancel()
        connectJob = null
        serviceScope.launch {
            val result = ConnectionManager.disconnect()
            if (result.isFailure) {
                AppLogger.error(SOURCE, "Стоп: ошибка остановки движка")
            } else {
                AppLogger.info(SOURCE, "Туннель остановлен по запросу")
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /**
     * Запуск connect-флоу. override — из extras рестарта (intent==null ->
     * active_profile), из intent-extras, иначе null (настройки AppSettings).
     * Если движок уже работает (connect из Activity до старта сервиса) —
     * сервис только подписывается на статус, не перезапуская движок.
     */
    private suspend fun handleStartLocked(intent: Intent?, override: ActiveSelection?) {
        val appContext = applicationContext
        val engine = ConnectionManager.activeEngineSnapshot()
            ?: ConnectionManager.currentEngine(appContext)
            ?: return
        engineRef = engine
        val state = engine.state.value
        val engineAlive = engine.isRunning &&
            (state is EngineState.Connected || state is EngineState.Connecting)
        if (!engineAlive) {
            val target = override?.let { " · профиль «${it.serverName}»" } ?: ""
            AppLogger.info(SOURCE, "Запуск подключения$target")
            val result = ConnectionManager.connect(appContext, activity = null, override = override)
            if (result.isFailure) {
                val err = result.exceptionOrNull()
                val message = err?.message ?: err?.javaClass?.simpleName ?: "неизвестная ошибка"
                AppLogger.error(SOURCE, "Подключение не удалось: $message")
                // FGS без туннеля не имеет смысла: показать причину и погасить сервис.
                updateNotificationNow("Ошибка: $message")
                delay(ERROR_LINGER_MS)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return
            }
        } else {
            AppLogger.info(SOURCE, "Движок уже активен — сервис только следит")
        }
        subscribeUiState()
    }

    /** extras "mode"/"serverId"/"serverName" -> ActiveSelection. */
    private fun selectionFromIntent(intent: Intent?): ActiveSelection? {
        val modeName = intent?.getStringExtra(EXTRA_MODE) ?: return null
        val mode = runCatching { AppMode.valueOf(modeName) }.getOrNull() ?: return null
        val serverId = intent.getStringExtra(EXTRA_SERVER_ID)?.takeIf { it.isNotBlank() } ?: return null
        val serverName = intent.getStringExtra(EXTRA_SERVER_NAME).orEmpty()
        return ActiveSelection(mode, serverId, serverName)
    }

    /** Состояние -> уведомление: повторный startForeground (приём qWDTT). */
    private fun subscribeUiState() {
        stateJob?.cancel()
        stateJob = serviceScope.launch {
            ConnectionManager.uiState.collect { ui ->
                lastUi = ui
                updateNotificationNow(renderStatusText(ui))
            }
        }
    }

    private fun renderStatusText(ui: ConnectionManager.UiState): String {
        if (tunnelPaused && ui.engineState is EngineState.Connected) return "Ожидание сети…"
        return when (val s = ui.engineState) {
            is EngineState.Connecting ->
                if (s.step.isBlank()) "Подключение…" else "Подключение… · ${s.step}"

            is EngineState.Connected ->
                if (ui.selectedServerName.isBlank()) "Подключено" else "Подключено · ${ui.selectedServerName}"

            is EngineState.Failed -> "Ошибка: ${s.message}"
            EngineState.Stopped -> "Остановлен"
            EngineState.Idle -> "Подключение…"
        }
    }

    /** Обновление уведомления с дедупом по тексту. */
    private fun updateNotificationNow(text: String) {
        if (lastNotificationText == text) return
        lastNotificationText = text
        enterForegroundSafely(text)
    }

    /**
     * Повторный startForeground — надёжнее на Android 13+/OEM-прошивках, чем
     * notify() (приём qWDTT): сервис всегда foreground с актуальным текстом.
     * Тип specialUse передаётся на SDK>=34 (объявлен в манифесте).
     *
     * В уведомление передаются действия: тап по карточке открывает Activity,
     * кнопка «Отключить» шлёт сервису ACTION_STOP (иначе из уведомления туннель
     * не закрыть и пользователь видит «не закрывается»).
     */
    @SuppressLint("MissingForegroundServiceType")
    private fun enterForegroundSafely(text: String) {
        // PendingIntent-ы пересоздаются на каждый текст: FLAG_UPDATE_CURRENT
        // обновляет extras у уже существующих PendingIntent'ов, FLAG_IMMUTABLE —
        // обязателен на Android 12+.
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, com.turnplus.app.MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, TunnelService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = runCatching {
            NotificationHelper.buildTunnelNotification(
                this,
                APP_TITLE,
                text,
                contentIntent,
                stopIntent,
            )
        }.getOrElse { e ->
            AppLogger.error(SOURCE, "Уведомление не построено: ${e.message}")
            buildFallbackNotification(text, contentIntent, stopIntent)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.onFailure {
            AppLogger.error(SOURCE, "startForeground не удался: ${it.message}")
        }
    }

    /**
     * Резервное уведомление, если NotificationHelper недоступен/упал: тап
     * открывает Activity, кнопка «Отключить» шлёт ACTION_STOP (без них из
     * аварийного уведомления туннель не закрыть).
     */
    private fun buildFallbackNotification(
        text: String,
        contentIntent: PendingIntent,
        stopIntent: PendingIntent,
    ): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null) {
            nm.createNotificationChannel(
                NotificationChannel(FALLBACK_CHANNEL_ID, "TURNPLUS", NotificationManager.IMPORTANCE_LOW),
            )
        }
        return Notification.Builder(this, FALLBACK_CHANNEL_ID)
            .setContentTitle(APP_TITLE)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_connected)
            .setOngoing(true)
            .setContentIntent(contentIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Отключить", stopIntent)
            .build()
    }

    // ------------------------------------------------------------------
    // Сетевой watchdog (перенос идеи qWDTT)
    // ------------------------------------------------------------------

    /**
     * Слушаем ТОЛЬКО реальные сети (INTERNET + NOT_VPN): иначе VPN-интерфейс
     * (tun0) считается активной сетью и «режим полёта» не опустошает
     * activeNetworks. Потеря ВСЕХ сетей -> пауза движка; возврат -> resume.
     */
    private fun setupNetworkCallback() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        connectivityManager = cm
        activeNetworks.clear()
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val wasEmpty = activeNetworks.isEmpty()
                activeNetworks.add(network)
                if (wasEmpty) onNetworksRestored() else logNetwork("доступна дополнительная сеть")
            }

            override fun onLost(network: Network) {
                activeNetworks.remove(network)
                if (activeNetworks.isEmpty()) onAllNetworksLost() else logNetwork("одна из сетей потеряна")
            }
        }
        networkCallback = callback
        runCatching { cm.registerNetworkCallback(request, callback) }
            .onFailure {
                AppLogger.error(SOURCE, "NetworkCallback не зарегистрирован: ${it.message}")
            }
    }

    private fun logNetwork(message: String) {
        AppLogger.info(SOURCE, "Сеть: $message")
    }

    /** Все реальные сети потеряны: командуем движку паузу. */
    private fun onAllNetworksLost() {
        val engine = engineRef
        if (engine == null || !engine.isRunning) {
            logNetwork("все сети потеряны (туннель не активен)")
            return
        }
        if (tunnelPaused) return
        tunnelPaused = true
        AppLogger.warn(SOURCE, "Сеть: все сети потеряны — PAUSE туннеля")
        when (engine) {
            is WdttEngine -> engine.writeGoCommand("PAUSE")
            // sing-box паузы не имеет — ждём возврата сети без команды.
            else -> AppLogger.warn(
                SOURCE,
                "PAUSE не поддерживается движком sing-box — туннель ждёт сеть",
            )
        }
        lastUi?.let { updateNotificationNow(renderStatusText(it)) }
    }

    /** Сети вернулись: снимаем паузу и возвращаем статус. */
    private fun onNetworksRestored() {
        val wasPaused = tunnelPaused
        tunnelPaused = false
        if (!wasPaused) {
            logNetwork("первая сеть доступна")
            return
        }
        AppLogger.info(SOURCE, "Сеть: сеть восстановлена — RESUME туннеля")
        when (val engine = engineRef) {
            is WdttEngine -> engine.writeGoCommand("RESUME")
            null -> Unit
            else -> AppLogger.warn(
                SOURCE,
                "RESUME не поддерживается движком sing-box",
            )
        }
        lastUi?.let { updateNotificationNow(renderStatusText(it)) }
    }

    // ------------------------------------------------------------------
    // Локи
    // ------------------------------------------------------------------

    /** CPU не спит, пока живёт туннель (приём qWDTT). */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "turnplus:tunnel_cpu").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    /** Wi-Fi радиомодуль не отключается при выключенном экране (minSdk 29). */
    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        val wm = applicationContext.getSystemService(WifiManager::class.java) ?: return
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "turnplus:tunnel_wifi").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseLocks() {
        if (wakeLock?.isHeld == true) wakeLock?.release()
        wakeLock = null
        if (wifiLock?.isHeld == true) wifiLock?.release()
        wifiLock = null
    }

    /**
     * Аккуратная остановка. runBlocking с таймаутом в main НЕЛЬЗЯ, поэтому
     * движок останавливает отложенная корутина на cleanupScope(Dispatchers.IO):
     * скоуп не отменяется вместе с сервисом и переживает onDestroy, пока не
     * завершится ConnectionManager.disconnect() (или таймаут). Если движок уже
     * остановлен (ветка STOP) — ничего не делаем.
     */
    override fun onDestroy() {
        super.onDestroy()
        connectJob?.cancel()
        stateJob?.cancel()
        networkCallback?.let { cb ->
            runCatching { connectivityManager?.unregisterNetworkCallback(cb) }
                .onFailure { AppLogger.error(SOURCE, "NetworkCallback не снят: ${it.message}") }
        }
        networkCallback = null
        releaseLocks()
        // Cleanup нужен и когда connect ещё в пути: ConnectionManager держит
        // activeEngine с самого начала запуска, поэтому disconnect дождётся
        // connectMutex и погасит полуподнятый движок (иначе туннель остаётся
        // жить после уничтожения сервиса — «не закрывается»).
        val active = ConnectionManager.activeEngineSnapshot()
        val engine = engineRef ?: active
        if (engine != null && (engine.isRunning || active != null)) {
            cleanupScope.launch {
                runCatching { withTimeout(STOP_TIMEOUT_MS) { ConnectionManager.disconnect() } }
                    .onSuccess { AppLogger.info(SOURCE, "Движок остановлен (cleanup)") }
                    .onFailure {
                        AppLogger.error(SOURCE, "Cleanup-остановка не удалась: ${it.message}")
                    }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val SOURCE = "TunnelService"

        /** Id уведомления туннеля (требование задачи). */
        const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.turnplus.app.tunnel.action.START"
        const val ACTION_STOP = "com.turnplus.app.tunnel.action.STOP"

        /** Extras профиля (ActiveSelection) для запуска с явным сервером. */
        const val EXTRA_MODE = "mode"
        const val EXTRA_SERVER_ID = "serverId"
        const val EXTRA_SERVER_NAME = "serverName"

        private const val APP_TITLE = "TURNPLUS"
        private const val STOP_TIMEOUT_MS = 10_000L

        /** Сколько держать уведомление с причиной неудачи до остановки сервиса. */
        private const val ERROR_LINGER_MS = 4_000L
        private const val FALLBACK_CHANNEL_ID = "turnplus_tunnel_fallback"

        /**
         * Запуск сервиса (startForegroundService). [selection] — явный профиль
         * (после autoSelectBest / boot-restore); null — текущий выбор настроек.
         */
        fun start(context: Context, selection: ActiveSelection? = null) {
            val intent = Intent(context, TunnelService::class.java).setAction(ACTION_START)
            if (selection != null) {
                intent.putExtra(EXTRA_MODE, selection.mode.name)
                intent.putExtra(EXTRA_SERVER_ID, selection.serverId)
                intent.putExtra(EXTRA_SERVER_NAME, selection.serverName)
            }
            context.startForegroundService(intent)
        }

        /** Остановка: intent с ACTION_STOP — сервис сам погасит движок и снимет FGS. */
        fun stop(context: Context) {
            context.startService(Intent(context, TunnelService::class.java).setAction(ACTION_STOP))
        }
    }
}
