// TURNPLUS Client — UI: выбор панели администрирования сервера (HTTPS-агент vs legacy Admin API).
// Чистые функции без Android-зависимостей: используются DeployScreen и покрыты JVM-юнит-тестами.
package com.turnplus.app.ui.deploy

import com.turnplus.app.deploy.ManagedVpsServer

/**
 * Панель HTTPS-агента (сервер 0.3.0+) доступна только при полном наборе агентских данных.
 * «Полумигрированная» запись (`agentPort > 0`, но пустые `agentToken`/`agentCertPin`) не должна
 * открывать мёртвую агентскую панель: все запросы к ней гарантированно упадут.
 */
internal fun isAgentAdminReady(server: ManagedVpsServer): Boolean =
    server.agentPort > 0 && server.agentToken.isNotBlank() && server.agentCertPin.isNotBlank()

/** Legacy-панель движка (Admin API: TLS-пин + Bearer-токен) доступна при полном наборе admin-данных. */
internal fun hasLegacyAdminData(server: ManagedVpsServer): Boolean =
    server.adminCertPin.isNotBlank() && server.adminApiToken.isNotBlank()

/** Есть ли у записи хотя бы одна рабочая панель администрирования. */
internal fun hasAdminAccess(server: ManagedVpsServer): Boolean =
    isAgentAdminReady(server) || hasLegacyAdminData(server)
