package com.turnplus.app.ui.deploy

import com.turnplus.core.engine.WdttConnectionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * C12: внутренний адрес сервера в туннеле зависит от режима подключения WDTT.
 * В SOCKS (локальный SOCKS5 без VpnService/TUN) адресов 10.66.66.1/10.70.66.1 не существует,
 * поэтому TUNNEL-маршрут до HTTPS-агента отдавать нельзя — иначе ServerAdminClient тратит
 * 8-секундный connect-таймаут перед fallback на DIRECT.
 *
 * [tunnelInnerHostFor] — чистая функция (без Context/Android), поэтому проверяется на JVM;
 * suspend-обёртка [resolveTunnelInnerHost] читает AppSettings и на JVM недоступна.
 */
class DeployAgentTransportTest {

    @Test
    fun vpnModeUsesWireGuardInnerHost() {
        assertEquals(WG_TUNNEL_INNER_HOST, tunnelInnerHostFor(WdttConnectionMode.VPN))
    }

    @Test
    fun rawTunnelModeUsesRawInnerHost() {
        assertEquals(RAW_TUNNEL_INNER_HOST, tunnelInnerHostFor(WdttConnectionMode.RAW_TUNNEL))
    }

    @Test
    fun socksModeHasNoTunnelInnerHost() {
        // null → AgentRoutePlanner.plan не добавит TUNNEL-маршрут (см. AgentRoutePlannerTest).
        assertNull(tunnelInnerHostFor(WdttConnectionMode.SOCKS))
    }
}
