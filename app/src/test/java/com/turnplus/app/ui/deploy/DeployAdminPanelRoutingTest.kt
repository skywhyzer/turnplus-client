package com.turnplus.app.ui.deploy

import com.turnplus.app.deploy.ManagedVpsServer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Выбор панели администрирования сервера ([isAgentAdminReady], [hasLegacyAdminData], [hasAdminAccess]).
 *
 * Контракт: агентская панель открывается только при полном наборе агентских данных
 * (`agentPort > 0 && agentToken.isNotBlank() && agentCertPin.isNotBlank()`), иначе показывается
 * legacy-экран движка (Admin API). «Полумигрированная» запись (порт есть, токен/пин пустые)
 * не должна открывать мёртвую агентскую панель.
 *
 * Тесты JVM-ные: функции чистые, Android-зависимостей не требуют (Robolectric не нужен).
 */
class DeployAdminPanelRoutingTest {

    private fun server(
        agentPort: Int = 0,
        agentToken: String = "",
        agentCertPin: String = "",
        adminCertPin: String = "",
        adminApiToken: String = "",
    ) = ManagedVpsServer(
        id = "srv-1",
        host = "203.0.113.10",
        agentPort = agentPort,
        agentToken = agentToken,
        agentCertPin = agentCertPin,
        adminCertPin = adminCertPin,
        adminApiToken = adminApiToken,
    )

    @Test
    fun completeAgentDataOpensAgentPanel() {
        val srv = server(
            agentPort = 8443,
            agentToken = "bearer-token",
            agentCertPin = "sha256/AAAA",
        )
        assertTrue(isAgentAdminReady(srv))
        assertTrue(hasAdminAccess(srv))
    }

    @Test
    fun agentPortWithoutTokenDoesNotOpenAgentPanel() {
        val srv = server(agentPort = 8443, agentToken = "", agentCertPin = "sha256/AAAA")
        assertFalse(isAgentAdminReady(srv))
        assertFalse(hasAdminAccess(srv))
    }

    @Test
    fun agentPortWithoutCertPinDoesNotOpenAgentPanel() {
        val srv = server(agentPort = 8443, agentToken = "bearer-token", agentCertPin = "")
        assertFalse(isAgentAdminReady(srv))
        assertFalse(hasAdminAccess(srv))
    }

    @Test
    fun tokenAndPinWithoutAgentPortDoNotOpenAgentPanel() {
        val srv = server(agentPort = 0, agentToken = "bearer-token", agentCertPin = "sha256/AAAA")
        assertFalse(isAgentAdminReady(srv))
        assertFalse(hasAdminAccess(srv))
    }

    @Test
    fun legacyAdminDataStillGivesAdminAccess() {
        val srv = server(
            agentPort = 0,
            adminCertPin = "sha256/BBBB",
            adminApiToken = "admin-token",
        )
        assertFalse(isAgentAdminReady(srv))
        assertTrue(hasLegacyAdminData(srv))
        assertTrue(hasAdminAccess(srv))
    }

    @Test
    fun halfMigratedRecordDoesNotAdvertiseAdminPanel() {
        // Порт агента сохранён, но токен/пин пустые, legacy-данных тоже нет:
        // запись не должна предлагать «Доступы» (мёртвая панель).
        val srv = server(agentPort = 8443, agentToken = "", agentCertPin = "")
        assertFalse(isAgentAdminReady(srv))
        assertFalse(hasLegacyAdminData(srv))
        assertFalse(hasAdminAccess(srv))
    }

    @Test
    fun legacyAdminDataRequiresBothPinAndToken() {
        assertFalse(hasLegacyAdminData(server(adminCertPin = "sha256/BBBB", adminApiToken = "")))
        assertFalse(hasLegacyAdminData(server(adminCertPin = "", adminApiToken = "admin-token")))
        assertTrue(hasLegacyAdminData(server(adminCertPin = "sha256/BBBB", adminApiToken = "admin-token")))
    }
}
