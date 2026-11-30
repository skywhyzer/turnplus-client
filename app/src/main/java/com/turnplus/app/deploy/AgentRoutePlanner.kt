// TURNPLUS Client — app: чистая логика маршрутизации вызовов HTTPS-агента turnplus-agent.
//
// Транспорт 3-уровневый:
//   1) TUNNEL       — активный туннель до этого сервера уже поднят: ходим на внутренний IP
//                     (WG "10.66.66.1" / Raw "10.70.66.1"), TLS-пин тот же, hostnameVerifier уже true;
//   2) DIRECT       — обычный HTTPS на публичный host:agentPort;
//   3) EMERGENCY_VK — прямой путь недоступен/не отвечает, но есть VK-хеш: UI поднимает кратковременный
//                     VK TURN-туннель и агент вызывается через его внутренний адрес.
//
// Уровень 3 предлагается только когда активного туннеля нет: при живом туннеле он избыточен.
package com.turnplus.app.deploy

/** Тип маршрута до HTTPS-агента сервера. */
enum class AgentRouteKind { TUNNEL, DIRECT, EMERGENCY_VK }

/** Конкретный маршрут: тип + host, к которому нужно подключиться (порт берётся из server.agentPort). */
data class AgentRoute(val kind: AgentRouteKind, val host: String)

object AgentRoutePlanner {

    /** Сервер «агентский», если агент задеплоен: есть порт, Bearer-токен и TLS-пин сертификата. */
    fun isAgentCapable(server: ManagedVpsServer): Boolean =
        server.agentPort > 0 && server.agentToken.isNotBlank() && server.agentCertPin.isNotBlank()

    /**
     * Планирует порядок маршрутов для вызова агента.
     *
     * Пустой список — агент на сервере недоступен (старый сервер без агента или неполные данные деплоя).
     * Иначе: [TUNNEL] (если туннель на этот сервер активен) → [DIRECT] → [EMERGENCY_VK]
     * (последний — только если туннеля нет, разрешена эскалация и есть VK-хеш).
     */
    fun plan(server: ManagedVpsServer, ctx: AgentCallContext): List<AgentRoute> {
        val host = server.host.trim()
        if (host.isEmpty()) return emptyList()
        if (!isAgentCapable(server)) return emptyList()

        val routes = ArrayList<AgentRoute>(3)
        val tunnelHost = ctx.tunnelInnerHost?.trim().orEmpty()
        val hasTunnel = tunnelHost.isNotEmpty()
        if (hasTunnel) {
            routes.add(AgentRoute(AgentRouteKind.TUNNEL, tunnelHost))
        }
        routes.add(AgentRoute(AgentRouteKind.DIRECT, host))
        if (!hasTunnel && ctx.canElevateTunnel && server.vkHashes.isNotBlank()) {
            routes.add(AgentRoute(AgentRouteKind.EMERGENCY_VK, host))
        }
        return routes
    }
}
