package com.turnplus.app.deploy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Чистая логика 3-уровневого выбора маршрута до агента VPS:
 * TUNNEL (через активный WDTT-туннель) → DIRECT (напрямую по host:agentPort)
 * → EMERGENCY_VK (поднять временный туннель через VK-звонки).
 */
class AgentRoutePlannerTest {

    private fun server(
        host: String = "185.10.20.30",
        agentPort: Int = 45123,
        agentToken: String = "agent-token",
        agentCertPin: String = "sha256/abc",
        vkHashes: String = "",
        clientServerId: String = "srv-1",
    ): ManagedVpsServer = ManagedVpsServer(
        host = host,
        agentPort = agentPort,
        agentToken = agentToken,
        agentCertPin = agentCertPin,
        vkHashes = vkHashes,
        clientServerId = clientServerId,
    )

    private fun tunnelCtx(host: String = "10.66.66.1", canElevate: Boolean = false): AgentCallContext =
        AgentCallContext(tunnelInnerHost = host, canElevateTunnel = canElevate)

    @Test
    fun agentNotDeployedProducesNoRoutes() {
        assertTrue(AgentRoutePlanner.plan(server(agentPort = 0), tunnelCtx()).isEmpty())
        assertTrue(AgentRoutePlanner.plan(server(agentToken = ""), tunnelCtx()).isEmpty())
    }

    @Test
    fun activeTunnelRoutesThroughInnerHostFirstThenDirect() {
        val routes = AgentRoutePlanner.plan(server(), tunnelCtx(host = "10.66.66.1"))
        assertEquals(2, routes.size)
        assertEquals(AgentRouteKind.TUNNEL, routes[0].kind)
        assertEquals("10.66.66.1", routes[0].host)
        assertEquals(AgentRouteKind.DIRECT, routes[1].kind)
        assertEquals("185.10.20.30", routes[1].host)
    }

    @Test
    fun noTunnelAndNoVkHashesFallsBackToDirectOnly() {
        val routes = AgentRoutePlanner.plan(server(vkHashes = ""), AgentCallContext())
        assertEquals(1, routes.size)
        assertEquals(AgentRouteKind.DIRECT, routes[0].kind)
        assertEquals("185.10.20.30", routes[0].host)
    }

    @Test
    fun noTunnelWithVkHashesAndElevationAllowedAddsEmergencyVkLast() {
        val routes = AgentRoutePlanner.plan(
            server(vkHashes = "hash-1,hash-2"),
            AgentCallContext(canElevateTunnel = true),
        )
        assertEquals(2, routes.size)
        assertEquals(AgentRouteKind.DIRECT, routes[0].kind)
        assertEquals(AgentRouteKind.EMERGENCY_VK, routes[1].kind)
    }

    @Test
    fun activeTunnelSuppressesEmergencyVkEvenWithVkHashes() {
        val routes = AgentRoutePlanner.plan(
            server(vkHashes = "hash-1"),
            AgentCallContext(tunnelInnerHost = "10.70.66.1", canElevateTunnel = true),
        )
        assertEquals(2, routes.size)
        assertEquals(AgentRouteKind.TUNNEL, routes[0].kind)
        assertEquals("10.70.66.1", routes[0].host)
        assertEquals(AgentRouteKind.DIRECT, routes[1].kind)
        assertTrue(routes.none { it.kind == AgentRouteKind.EMERGENCY_VK })
    }

    @Test
    fun vkHashesWithoutElevationFlagNeverAddsEmergencyVk() {
        val routes = AgentRoutePlanner.plan(server(vkHashes = "hash-1"), AgentCallContext(canElevateTunnel = false))
        assertEquals(1, routes.size)
        assertEquals(AgentRouteKind.DIRECT, routes[0].kind)
    }
}
