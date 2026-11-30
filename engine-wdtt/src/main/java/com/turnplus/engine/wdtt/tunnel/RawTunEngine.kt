// Перенесено из qWDTT (SpaceNeuroX/proxy-turn-vk-android), GPL-3.0. Адаптация: TURNPLUS Client.
package com.turnplus.engine.wdtt.tunnel

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.util.Log
import com.turnplus.core.tun.TunParams
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Хост-оркестратор WDTT-туннеля (реализация — WdttEngine в app-слое).
 * В qWDTT все эти вызовы шли напрямую в TunnelManager; здесь движок
 * отвязан от хранилищ и настроек — всё приходит параметрами start().
 */
interface RawTunHost {
    /** Сетевое событие (аналог TunnelManager.addNetworkLog из qWDTT). */
    fun addNetworkLog(message: String)

    /** Диагностика raw-туннеля (аналог TunnelManager.addRawDiagLog из qWDTT). */
    fun addRawDiagLog(message: String, isError: Boolean)

    /**
     * Система отозвала VPN-разрешение. Вызывается через
     * RawTunVpnService.revokeCallback; реализация обязана вызвать
     * [RawTunEngine.onVpnRevoked] (как это делал TunnelManager.onRawTunRevoked
     * в qWDTT) и остановить WDTT-сессию.
     */
    fun onVpnRevoked()
}

/**
 * Управление [RawTunVpnService]: поднимает TUN с параметрами из RAWCONF и
 * передаёт fd в go_client через [TunFdBridge] — без промежуточного netstack,
 * go_client получает сырые IP-пакеты напрямую.
 */
object RawTunEngine {
    private const val TAG = "RawTunEngine"
    private val mutex = Mutex()

    /** Хост-оркестратор; подключается до первого вызова start(). */
    @Volatile
    var host: RawTunHost? = null

    private var activeIp = ""
    private var activeDnsCsv = ""
    private var activeMtu = 0
    private var reuseTunOnNextStart = false

    @Volatile
    var running: Boolean = false
        private set

    private fun diag(message: String, isError: Boolean = false) {
        Log.i(TAG, message)
        runCatching { host?.addRawDiagLog(message, isError) }
    }

    /**
     * Адаптация TURNPLUS: TUN-параметры приходят явно — [tun]
     * (appFilterMode/appPackages/bypassRules из com.turnplus.core.tun.TunParams),
     * [goDnsPreset] (пресет DNS для резолва bypass-доменов) и
     * [transportPackages] (пакет самого приложения + com.vkontakte.android +
     * com.vk.calls); в qWDTT сервис сам читал их из SettingsStore.
     */
    suspend fun start(
        context: Context,
        ip: String,
        dnsCsv: String,
        mtu: Int,
        sockName: String,
        tun: TunParams,
        goDnsPreset: String,
        transportPackages: Set<String>,
    ) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            diag("RawTunEngine.start(): ip=$ip mtu=$mtu sockName=$sockName")
            diag("Android: SDK=${Build.VERSION.SDK_INT} manufacturer=${Build.MANUFACTURER} model=${Build.MODEL} fingerprint=${Build.FINGERPRINT}")
            logBatteryOptimizationState(app)

            val prepareResult = VpnService.prepare(app)
            if (prepareResult != null) {
                diag("VpnService.prepare() != null — permission NOT granted, intent=$prepareResult", isError = true)
                error("VPN-разрешение не выдано")
            }
            diag("VpnService.prepare() == null — permission already granted")

            diag("ensureVpnService(): instance currently ${if (RawTunVpnService.instance == null) "NULL" else "already set"}")
            ensureVpnService(app)
            val vpn = waitForVpnService()
            if (vpn == null) {
                diag("waitForVpnService() TIMED OUT after 8s — RawTunVpnService.onCreate() never ran (service not started by Android?)", isError = true)
                error("RawTunVpnService не поднялся")
            }
            diag("RawTunVpnService instance obtained")

            val existingTun = vpn.currentTunFd()
            val canReuseTun = reuseTunOnNextStart &&
                existingTun?.fileDescriptor?.valid() == true &&
                activeIp == ip &&
                activeDnsCsv == dnsCsv &&
                activeMtu == mtu
            reuseTunOnNextStart = false

            val pfd = if (canReuseTun) {
                val reusableTun = requireNotNull(existingTun)
                diag("Повторно используем действующий RAW TUN fd=${reusableTun.fd}")
                reusableTun
            } else {
                vpn.establish(ip, dnsCsv, mtu, tun, transportPackages, goDnsPreset).also {
                    activeIp = ip
                    activeDnsCsv = dnsCsv
                    activeMtu = mtu
                    diag("Builder.establish() returned pfd, fd=${it.fd}")
                    host?.addNetworkLog("[RAW] TUN поднят (ip=$ip, mtu=$mtu), жду go_client…")
                }
            }

            // Блокируется до подключения go_client — тот уже печатает
            // "[RAW] Ожидание TUN fd..." и переподключается сам, так что
            // здесь можно просто ждать без доп. таймаута поверх сокета.
            try {
                diag("TunFdBridge.sendOnce(sockName=$sockName) — waiting for go_client to connect and receive fd...")
                TunFdBridge.sendOnce(sockName, pfd)
                running = true
                diag("TunFdBridge.sendOnce() returned OK — fd handed off to go_client")
                host?.addNetworkLog("[RAW] TUN fd передан в go_client")
            } catch (e: Exception) {
                diag("TunFdBridge.sendOnce() THREW: ${e.javaClass.simpleName}: ${e.message}", isError = true)
                running = false
                activeIp = ""
                activeDnsCsv = ""
                activeMtu = 0
                vpn.closeTun()
                throw e
            }
        }
    }

    private fun logBatteryOptimizationState(app: Context) {
        runCatching {
            val pm = app.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            val ignoringOpt = pm?.isIgnoringBatteryOptimizations(app.packageName)
            diag("Battery optimization: isIgnoringBatteryOptimizations=$ignoringOpt")
        }.onFailure { diag("Battery optimization check failed: $it") }
        runCatching {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            @Suppress("DEPRECATION")
            val importance = am?.runningAppProcesses?.firstOrNull { it.pid == android.os.Process.myPid() }?.importance
            diag("Process importance: $importance (foreground=100)")
        }.onFailure { diag("Process importance check failed: $it") }
    }

    suspend fun stop(context: Context) = mutex.withLock {
        withContext(Dispatchers.IO) { stopLocked(context) }
    }

    suspend fun prepareForReconnect() = mutex.withLock {
        withContext(Dispatchers.IO) {
            running = false
            reuseTunOnNextStart = false
            activeIp = ""
            activeDnsCsv = ""
            activeMtu = 0
            RawTunVpnService.instance?.closeTun()
            diag("RAW TUN закрыт перед переподключением")
        }
    }

    suspend fun prepareForTransportRestart() = mutex.withLock {
        withContext(Dispatchers.IO) {
            running = false
            reuseTunOnNextStart = RawTunVpnService.instance?.currentTunFd()?.fileDescriptor?.valid() == true
            diag("RAW TUN сохранён для мягкого перезапуска транспорта")
        }
    }

    fun onVpnRevoked() {
        running = false
        reuseTunOnNextStart = false
        activeIp = ""
        activeDnsCsv = ""
        activeMtu = 0
        RawTunVpnService.instance?.closeTun()
        host?.addNetworkLog("[RAW] VPN отозван системой")
    }

    private fun stopLocked(context: Context) {
        running = false
        reuseTunOnNextStart = false
        activeIp = ""
        activeDnsCsv = ""
        activeMtu = 0
        RawTunVpnService.instance?.closeTun()
        runCatching {
            context.applicationContext.stopService(
                Intent(context.applicationContext, RawTunVpnService::class.java)
            )
        }
        // START_STICKY-сервис может пережить stopService (гонка со стартом или
        // потерянное start-состояние) — тогда VPN-сессия и tun0 остаются
        // поднятыми, а следующий connect конкурирует с ними за интерфейс.
        // Явный stopSelf() гарантирует onDestroy → closeTun и снятие TUN.
        runCatching { RawTunVpnService.instance?.stopSelf() }
        Log.i(TAG, "raw-tun stopped")
    }

    private fun ensureVpnService(app: Context) {
        if (RawTunVpnService.instance != null) return
        val intent = Intent(app, RawTunVpnService::class.java)
        app.startService(intent)
    }

    private suspend fun waitForVpnService(): RawTunVpnService? {
        return withTimeoutOrNull(8_000) {
            while (RawTunVpnService.instance == null) {
                delay(50)
            }
            RawTunVpnService.instance
        }
    }
}
