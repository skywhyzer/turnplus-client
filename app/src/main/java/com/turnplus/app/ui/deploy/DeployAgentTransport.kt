// TURNPLUS Client — UI: транспорт вызовов HTTPS-агента turnplus-agent (3 уровня).
//
// TUNNEL       — уже есть активный WDTT-туннель до этого сервера: ходим на внутренний адрес
//                (WG "10.66.66.1" / Raw "10.70.66.1");
// DIRECT       — обычный HTTPS на публичный host:agentPort (решается в ServerAdminClient);
// EMERGENCY_VK — туннеля нет, но есть VK-хеш: ServerAdminClient через
//                [ServerAdminClient.emergencyTunnelProvider] поднимает временный туннель,
//                этот файл реализует провайдер поверх ConnectionManager (tunnel/** не меняется).
package com.turnplus.app.ui.deploy

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import com.turnplus.app.deploy.AgentCallContext
import com.turnplus.app.deploy.EmergencyTunnelProvider
import com.turnplus.app.deploy.ManagedVpsServer
import com.turnplus.app.deploy.ServerAdminClient
import com.turnplus.app.servers.ServerRegistry
import com.turnplus.app.settings.AppSettings
import com.turnplus.app.tunnel.ActiveSelection
import com.turnplus.app.tunnel.ConnectionManager
import com.turnplus.core.engine.EngineState
import com.turnplus.core.engine.WdttConnectionMode
import com.turnplus.core.model.AppMode
import com.turnplus.core.model.ServerEntry
import kotlinx.coroutines.delay

/** Внутренний адрес VPS в WG-пути туннеля (DTLS/WireGuard). */
internal const val WG_TUNNEL_INNER_HOST = "10.66.66.1"

/** Внутренний адрес VPS в Raw-IP пути туннеля (TUN-fd без WireGuard). */
internal const val RAW_TUNNEL_INNER_HOST = "10.70.66.1"

/** Сколько ждём готовности только что поднятого туннеля перед вызовом агента. */
private const val TUNNEL_READY_TIMEOUT_MS = 15_000L

/** Внутренний адрес сервера в туннеле по текущему режиму подключения (по умолчанию — WG-путь). */
internal suspend fun resolveTunnelInnerHost(context: Context): String {
    val mode = runCatching { AppSettings(context).wdttOverrideParams().connectionMode }
        .getOrDefault(WdttConnectionMode.VPN)
    return if (mode == WdttConnectionMode.RAW_TUNNEL) RAW_TUNNEL_INNER_HOST else WG_TUNNEL_INNER_HOST
}

/** Туннель реально работает (состояние движка [EngineState.Connected]). */
private fun isTunnelConnected(): Boolean = runCatching {
    ConnectionManager.uiState.value.engineState is EngineState.Connected
}.getOrDefault(false)

/** Туннель сейчас в процессе подъёма — ждём, но не считаем рабочим. */
private fun isTunnelStarting(): Boolean = runCatching {
    ConnectionManager.uiState.value.engineState is EngineState.Connecting
}.getOrDefault(false)

/**
 * Собирает [AgentCallContext] для экрана администрирования сервера:
 * - `tunnelInnerHost` — только если активный туннель поднят именно до этого сервера
 *   (активный WDTT-сервер совпадает с `server.clientServerId`);
 * - `canElevateTunnel` — туннель не активен вовсе, у сервера есть VK-хеш и запись в клиенте.
 */
internal suspend fun buildAgentCallContext(context: Context, server: ManagedVpsServer): AgentCallContext {
    val targetId = server.clientServerId
    val tunnelConnected = isTunnelConnected()
    val active = runCatching { ConnectionManager.readActiveSelection(context) }.getOrNull()
    val tunnelToThisServer = tunnelConnected &&
        targetId.isNotBlank() &&
        active?.mode == AppMode.WDTT &&
        active.serverId == targetId
    val innerHost = if (tunnelToThisServer) {
        runCatching { resolveTunnelInnerHost(context) }.getOrNull()
    } else {
        null
    }
    val canElevate = !tunnelConnected && !isTunnelStarting() &&
        targetId.isNotBlank() && server.vkHashes.isNotBlank()
    return AgentCallContext(tunnelInnerHost = innerHost, canElevateTunnel = canElevate)
}

/**
 * Аварийный канал: поднимает временный WDTT-туннель до сервера и возвращает внутренний IP.
 * Туннель после вызова НЕ выключается — остаётся пользователю. null — поднять не удалось.
 *
 * Если туннель уже работает: возвращает его внутренний IP, когда он ведёт на этот же сервер;
 * при активном туннеле на другой сервер — null (чужой туннель не перехватываем).
 */
internal suspend fun openTemporaryTunnelForAdmin(
    context: Context,
    server: ManagedVpsServer,
): String? = runCatching {
    val appContext = context.applicationContext
    val targetId = server.clientServerId
    if (targetId.isBlank()) return@runCatching null

    if (isTunnelConnected()) {
        val active = runCatching { ConnectionManager.readActiveSelection(appContext) }.getOrNull()
        return@runCatching if (active?.mode == AppMode.WDTT && active.serverId == targetId) {
            resolveTunnelInnerHost(appContext)
        } else {
            null
        }
    }

    val entry = runCatching { ServerRegistry(appContext).byId(targetId) }.getOrNull()
    if (entry !is ServerEntry.Wdtt) return@runCatching null

    val started = ConnectionManager.connect(
        context = appContext,
        override = ActiveSelection(
            mode = AppMode.WDTT,
            serverId = entry.id,
            serverName = entry.displayName,
        ),
    )
    if (started.isFailure) return@runCatching null

    val deadline = System.currentTimeMillis() + TUNNEL_READY_TIMEOUT_MS
    while (System.currentTimeMillis() < deadline) {
        if (isTunnelConnected()) return@runCatching resolveTunnelInnerHost(appContext)
        if (!isTunnelStarting()) return@runCatching null
        delay(250)
    }
    if (!isTunnelConnected()) return@runCatching null
    resolveTunnelInnerHost(appContext)
}.getOrNull()

/**
 * Регистрирует [ServerAdminClient.emergencyTunnelProvider] на время жизни экрана деплоя
 * и снимает его при выходе, чтобы не держать ссылку на Activity-контекст.
 */
@Composable
internal fun AdminEmergencyTunnelEffect(context: Context) {
    DisposableEffect(context) {
        val appContext = context.applicationContext
        ServerAdminClient.emergencyTunnelProvider = object : EmergencyTunnelProvider {
            override suspend fun openTemporaryTunnel(server: ManagedVpsServer): String? =
                openTemporaryTunnelForAdmin(appContext, server)
        }
        onDispose {
            ServerAdminClient.emergencyTunnelProvider = null
        }
    }
}
