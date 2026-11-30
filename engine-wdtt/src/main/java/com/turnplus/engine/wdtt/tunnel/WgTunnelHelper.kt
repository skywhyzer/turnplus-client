// Перенесено из qWDTT (SpaceNeuroX/proxy-turn-vk-android), GPL-3.0. Адаптация: TURNPLUS Client.
package com.turnplus.engine.wdtt.tunnel

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import com.turnplus.core.tun.AppFilterMode
import com.turnplus.core.tun.BypassRoutes
import com.turnplus.core.tun.TunParams
import com.turnplus.engine.wdtt.WdttMtuPolicy
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.config.Interface
import com.wireguard.config.Peer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream

/**
 * WireGuard-туннель WDTT (режим VPN поверх локальной Go-пиры).
 *
 * Адаптация TURNPLUS: [GoBackend] передаётся DI-ом в конструктор (в qWDTT
 * брался из WdttApplication.getBackend — его делает app-модуль); фильтры
 * приложений и bypass-правила приходят в [TunParams] вместо чтения
 * SettingsStore (legacy-миграцию whitelist-режима делает app-слой до
 * формирования TunParams); сетевые события уходят в [logSink], а
 * перезагрузка туннеля при изменении IP обходных доменов — в
 * onRoutesChanged-колбэк вызывающего (аналог TunnelManager.reloadWireGuard).
 */
class WgTunnelHelper(
    private val appContext: Context,
    private val backend: GoBackend,
    /**
     * Однопоточный диспетчер JNI-вызовов libwg-go (принадлежит движку —
     * WdttEngine.wgJniExecutor). Загрузка libwg-go.so и все
     * wgTurnOn/wgTurnOff/wgSetConfig/wgGetConfig обязаны идти на одном и том же
     * потоке: libwg-go и libbox — два Go c-shared рантайма в одном процессе, и
     * их вызовы не должны пересекаться в пулах Dispatchers.IO/Default.
     */
    private val wgDispatcher: CoroutineDispatcher,
) {
    /** Сетевой лог оркестратора (аналог TunnelManager.addNetworkLog из qWDTT). */
    @Volatile
    var logSink: ((String) -> Unit)? = null

    /** Scope автообновления bypass-маршрутов (аналог TunnelManager.scope из qWDTT). */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private companion object {
        const val EMPTY_WHITELIST_MESSAGE = "В режиме БС выберите хотя бы одно приложение"
        val wgMutex = Mutex()
        var sharedTunnel: WgTunnel? = null
        var disabledByEmptyWhitelist = false
    }

    class WgTunnel : Tunnel {
        override fun getName() = "turnplus"
        override fun onStateChange(newState: Tunnel.State) {}
    }

    enum class WatchdogState {
        UP,
        DOWN,
        DISABLED_BY_EMPTY_WHITELIST
    }

    /**
     * Поднимает WireGuard-туннель.
     *
     * Адаптация TURNPLUS: [tun] — фильтры/bypass из core, [transportPackages] —
     * пакет самого приложения + com.vkontakte.android + com.vk.calls (в qWDTT
     * хардкодились внутри), [goDnsPreset] — пресет DNS для резолва bypass-
     * доменов, [onRoutesChanged] — колбэк перезагрузки туннеля при изменении
     * IP обходных доменов, [forceFullTunnel] — бывший глобальный флаг
     * FORCE_FULL_TUNNEL из qWDTT.
     */
    suspend fun startTunnel(
        configString: String,
        tun: TunParams,
        transportPackages: Set<String>,
        goDnsPreset: String,
        onRoutesChanged: suspend () -> Unit,
        forceFullTunnel: Boolean = false,
    ) = wgMutex.withLock {
        startTunnelLocked(configString, tun, transportPackages, goDnsPreset, onRoutesChanged, forceFullTunnel)
    }

    private suspend fun startTunnelLocked(
        configString: String,
        tun: TunParams,
        transportPackages: Set<String>,
        goDnsPreset: String,
        onRoutesChanged: suspend () -> Unit,
        forceFullTunnel: Boolean,
    ) = withContext(wgDispatcher) {
        try {
            if (VpnService.prepare(appContext) != null) {
                throw IllegalStateException("VPN-разрешение не выдано")
            }

            ensureGoBackendServiceStarted()

            val parsedConfig = Config.parse(ByteArrayInputStream(configString.toByteArray(Charsets.UTF_8)))

            val builder = Interface.Builder()
                .parseAddresses(parsedConfig.`interface`.addresses.joinToString(", ") { it.toString() })

            if (parsedConfig.`interface`.dnsServers.isNotEmpty()) {
                builder.parseDnsServers(parsedConfig.`interface`.dnsServers.joinToString(", ") { it.hostAddress ?: "" })
            }
            if (parsedConfig.`interface`.listenPort.isPresent) {
                builder.parseListenPort(parsedConfig.`interface`.listenPort.get().toString())
            }
            if (parsedConfig.`interface`.mtu.isPresent) {
                val serverMtu = parsedConfig.`interface`.mtu.get()
                // T11: разрешаем серверу опускать WG MTU до 1200 (проблемные
                // мобильные сети); раньше clamp был 1280 и 1220..1240 терялись.
                builder.parseMtu(WdttMtuPolicy.clampWgMtu(serverMtu).toString())
            } else {
                builder.parseMtu(WdttMtuPolicy.DEFAULT_WG_MTU.toString())
            }
            builder.parsePrivateKey(parsedConfig.`interface`.keyPair.privateKey.toBase64())

            // WDTT and VK calls must stay outside the VPN transport path.
            if (forceFullTunnel) {
                Log.w("WG", "FORCE_FULL_TUNNEL: игнорирую фильтр приложений — весь трафик через туннель")
                val transportOnly = transportPackages
                    .filter { it.isInstalledPackage() }
                    .toSet()
                if (transportOnly.isNotEmpty()) {
                    builder.excludeApplications(transportOnly)
                }
            } else {
                // Адаптация TURNPLUS: режим фильтра и выбранные пакеты — из
                // TunParams (в qWDTT: excludedApps/isWhitelist из SettingsStore
                // после migrateLegacyWhitelistMode).
                val isWhitelist = tun.appFilterMode == AppFilterMode.WHITELIST
                val userSelected = tun.appPackages

                if (isWhitelist) {
                    val installedIncluded = userSelected
                        .filter { it !in transportPackages && it.isInstalledPackage() }
                        .toSet()
                    if (installedIncluded.isEmpty()) {
                        throw IllegalStateException(EMPTY_WHITELIST_MESSAGE)
                    }
                    builder.includeApplications(installedIncluded)
                } else {
                    val excluded = transportPackages.toMutableSet()
                    excluded.addAll(userSelected)
                    val installedExcluded = excluded.filter { it.isInstalledPackage() }.toSet()
                    if (installedExcluded.isNotEmpty()) {
                        builder.excludeApplications(installedExcluded)
                    }
                }
            }

            val newInterface = builder.build()

            val peerBuilder = Peer.Builder()
            val firstPeer = parsedConfig.peers.firstOrNull()
                ?: throw IllegalStateException("WireGuard config has no peer")
            firstPeer.let { peer ->
                peerBuilder.parsePublicKey(peer.publicKey.toBase64())
                if (peer.preSharedKey.isPresent) peerBuilder.parsePreSharedKey(peer.preSharedKey.get().toBase64())
                if (peer.endpoint.isPresent) peerBuilder.parseEndpoint(peer.endpoint.get().toString())
                if (peer.persistentKeepalive.isPresent) peerBuilder.parsePersistentKeepalive(peer.persistentKeepalive.get().toString())
            }
            val bypassExcludeCount: Int
            if (forceFullTunnel) {
                Log.w("WG", "FORCE_FULL_TUNNEL: игнорирую bypass routes — 0.0.0.0/0")
                peerBuilder.parseAllowedIPs("0.0.0.0/0")
                BypassRoutes.noteAppliedAllowedIps("0.0.0.0/0")
                bypassExcludeCount = 0
            } else {
                // Адаптация TURNPLUS: bypass-правила — из TunParams (в qWDTT
                // читались из SettingsStore.bypassRoutes), DNS-пресет —
                // параметром goDnsPreset.
                val bypassRaw = tun.bypassRules
                val bypass = BypassRoutes.buildAllowedIps(bypassRaw, appContext, goDnsPreset)
                if (bypass.unresolved.isNotEmpty()) {
                    Log.w("WG", "Bypass unresolved: ${bypass.unresolved.joinToString()}")
                }
                if (bypass.truncated) {
                    Log.w("WG", "Bypass AllowedIPs truncated (excludes=${bypass.excludeCount})")
                }
                peerBuilder.parseAllowedIPs(bypass.allowedIps)
                BypassRoutes.noteAppliedAllowedIps(bypass.allowedIps)
                bypassExcludeCount = bypass.excludeCount
            }

            var finalConfig = Config.Builder()
                .setInterface(newInterface)
                .addPeer(peerBuilder.build())
                .build()

            disabledByEmptyWhitelist = false
            stopSharedTunnel("previous tunnel before restart")
            val nextTunnel = WgTunnel()
            try {
                setTunnelUpWithRetry(nextTunnel, finalConfig)
            } catch (e: Exception) {
                // Binder ~1MB: слишком длинный AllowedIPs после вычитания → полный туннель.
                if (bypassExcludeCount > 0 && e.isTransactionTooLarge()) {
                    Log.w("WG", "Bypass AllowedIPs too large for Binder, falling back to 0.0.0.0/0")
                    val fallbackPeer = Peer.Builder()
                    firstPeer.let { peer ->
                        fallbackPeer.parsePublicKey(peer.publicKey.toBase64())
                        if (peer.preSharedKey.isPresent) fallbackPeer.parsePreSharedKey(peer.preSharedKey.get().toBase64())
                        if (peer.endpoint.isPresent) fallbackPeer.parseEndpoint(peer.endpoint.get().toString())
                        if (peer.persistentKeepalive.isPresent) {
                            fallbackPeer.parsePersistentKeepalive(peer.persistentKeepalive.get().toString())
                        }
                    }
                    fallbackPeer.parseAllowedIPs("0.0.0.0/0")
                    BypassRoutes.noteAppliedAllowedIps("0.0.0.0/0")
                    finalConfig = Config.Builder()
                        .setInterface(newInterface)
                        .addPeer(fallbackPeer.build())
                        .build()
                    setTunnelUpWithRetry(nextTunnel, finalConfig)
                } else {
                    throw e
                }
            }
            sharedTunnel = nextTunnel
            // Адаптация TURNPLUS: вместо TunnelManager.scope и колбэка
            // TunnelManager.reloadWireGuard — свой scope и onRoutesChanged
            // вызывающего; правила/пресет DNS передаются явно.
            BypassRoutes.startAutoRefresh(scope, appContext, tun.bypassRules, goDnsPreset) {
                addNetworkLog("[ОБХОД] IP доменов изменились — обновляю маршруты VPN")
                onRoutesChanged()
            }
            Log.d("WG", "WireGuard tunnel started successfully")
        } catch (e: Exception) {
            if (e.isEmptyWhitelistFailure()) {
                throw e
            }
            val detailed = "WireGuard start failed: ${e.readableMessage()}; ${configString.describeWireGuardConfig()}"
            Log.e("WG", detailed)
            e.printStackTrace()
            throw IllegalStateException(detailed, e)
        }
    }

    /**
     * Перезагрузка туннеля (новые исключения/bypass-правила). В qWDTT
     * конфиг брался из TunnelManager.config; адаптация TURNPLUS: конфиг —
     * параметр [configString], null — просто выходим (туннеля не было).
     */
    suspend fun reloadTunnel(
        configString: String?,
        tun: TunParams,
        transportPackages: Set<String>,
        goDnsPreset: String,
        onRoutesChanged: suspend () -> Unit,
        forceFullTunnel: Boolean = false,
    ) = wgMutex.withLock {
        withContext(wgDispatcher) {
            try {
                if (configString == null) return@withContext
                startTunnelLocked(configString, tun, transportPackages, goDnsPreset, onRoutesChanged, forceFullTunnel)
                Log.d("WG", "WireGuard tunnel reloaded for new exceptions")
            } catch (e: Exception) {
                if (e.isEmptyWhitelistFailure()) {
                    stopSharedTunnel("empty whitelist")
                    disabledByEmptyWhitelist = true
                    Log.d("WG", "WireGuard tunnel disabled for empty whitelist")
                } else {
                    Log.e("WG", "Failed to reload WireGuard: ${e.readableMessage()}")
                }
            }
        }
    }

    suspend fun watchdogState(): WatchdogState = wgMutex.withLock {
        withContext(wgDispatcher) {
            when {
                disabledByEmptyWhitelist -> WatchdogState.DISABLED_BY_EMPTY_WHITELIST
                isSharedTunnelUpLocked() -> WatchdogState.UP
                else -> WatchdogState.DOWN
            }
        }
    }

    suspend fun stopTunnel() = wgMutex.withLock {
        withContext(wgDispatcher) {
            try {
                BypassRoutes.stopAutoRefresh()
                sharedTunnel?.let {
                    backend.setState(it, Tunnel.State.DOWN, null)
                    sharedTunnel = null
                    Log.d("WG", "WireGuard tunnel stopped")
                }
                disabledByEmptyWhitelist = false
            } catch (e: Exception) {
                Log.e("WG", "Failed to stop WireGuard: ${e.readableMessage()}")
            }
        }
    }

    private suspend fun ensureGoBackendServiceStarted() {
        withContext(Dispatchers.Main) {
            runCatching {
                val intent = Intent(appContext, GoBackend.VpnService::class.java)
                appContext.startService(intent)
            }.onFailure {
                Log.w("WG", "GoBackend service warmup failed: ${it.readableMessage()}")
            }
        }
        delay(300)
    }

    private suspend fun stopSharedTunnel(reason: String) {
        sharedTunnel?.let { existingTunnel ->
            try {
                backend.setState(existingTunnel, Tunnel.State.DOWN, null)
            } catch (e: Exception) {
                Log.w("WG", "Failed to stop tunnel for $reason: ${e.readableMessage()}")
            }
            sharedTunnel = null
            delay(150)
        }
    }

    private suspend fun setTunnelUpWithRetry(nextTunnel: WgTunnel, finalConfig: Config) {
        var lastError: Exception? = null
        repeat(3) { attempt ->
            try {
                backend.setState(nextTunnel, Tunnel.State.UP, finalConfig)
                return
            } catch (e: Exception) {
                lastError = e
                Log.w("WG", "WireGuard UP attempt ${attempt + 1}/3 failed: ${e.readableMessage()}")
                runCatching { backend.setState(nextTunnel, Tunnel.State.DOWN, null) }
                ensureGoBackendServiceStarted()
                delay(250L * (attempt + 1))
            }
        }
        throw lastError ?: IllegalStateException("WireGuard UP failed")
    }

    /** Сетевое событие в лог оркестратора (аналог TunnelManager.addNetworkLog). */
    private fun addNetworkLog(message: String) {
        runCatching { logSink?.invoke(message) }
    }

    private fun Throwable.readableMessage(): String {
        val text = message ?: localizedMessage
        return if (text.isNullOrBlank()) this::class.java.simpleName else "${this::class.java.simpleName}: $text"
    }

    private fun Throwable.isEmptyWhitelistFailure(): Boolean {
        return message?.contains(EMPTY_WHITELIST_MESSAGE) == true
    }

    private fun Throwable.isTransactionTooLarge(): Boolean {
        var cur: Throwable? = this
        while (cur != null) {
            if (cur is android.os.TransactionTooLargeException) return true
            if (cur.message?.contains("TransactionTooLargeException", ignoreCase = true) == true) return true
            cur = cur.cause
        }
        return false
    }

    private fun isSharedTunnelUpLocked(): Boolean {
        val current = sharedTunnel ?: return false
        return try {
            backend.getState(current) == Tunnel.State.UP
        } catch (e: Exception) {
            false
        }
    }

    private fun String.isInstalledPackage(): Boolean {
        return runCatching {
            appContext.packageManager.getPackageInfo(this, 0)
            true
        }.getOrDefault(false)
    }

    private fun String.describeWireGuardConfig(): String {
        val lines = lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val hasInterface = lines.any { it.equals("[Interface]", ignoreCase = true) }
        val hasPeer = lines.any { it.equals("[Peer]", ignoreCase = true) }
        val hasPrivateKey = lines.any { it.startsWith("PrivateKey", ignoreCase = true) }
        val hasPublicKey = lines.any { it.startsWith("PublicKey", ignoreCase = true) }
        val hasAddress = lines.any { it.startsWith("Address", ignoreCase = true) }
        val endpoint = lines.firstOrNull { it.startsWith("Endpoint", ignoreCase = true) }
            ?.substringAfter("=", "")
            ?.trim()
            ?.take(80)
            ?: "none"
        return "config lines=${lines.size}, interface=$hasInterface, peer=$hasPeer, privateKey=$hasPrivateKey, publicKey=$hasPublicKey, address=$hasAddress, endpoint=$endpoint"
    }
}
