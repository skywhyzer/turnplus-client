// TURNPLUS Client — core: параметры TUN/split tunneling для обоих движков.
package com.turnplus.core.tun

/**
 * Режим фильтра приложений:
 * BLACKLIST — выбранные приложения идут МИМО VPN (все остальные через VPN);
 * WHITELIST — только выбранные приложения идут ЧЕРЕЗ VPN.
 */
enum class AppFilterMode { BLACKLIST, WHITELIST }

/**
 * Общие параметры TUN-интерфейса. Движки применяют их своими штатными
 * механизмами (VpnService.Builder / WireGuard include/exclude / sing-box
 * tun include_package).
 */
data class TunParams(
    /** DNS-серверы туннеля; пусто — движок выбирает свои. */
    val dnsServers: List<String> = emptyList(),
    /** MTU; 0 — по умолчанию движка. */
    val mtu: Int = 0,
    /** Фильтр приложений. Транспортные пакеты (само приложение, VK)
     *  исключаются всегда на уровне движка. */
    val appFilterMode: AppFilterMode = AppFilterMode.BLACKLIST,
    /** Выбранные пакеты (смысл по [appFilterMode]). */
    val appPackages: Set<String> = emptySet(),
    /**
     * Bypass-правила (домены/IP/CIDR/wildcard), исключаемые из туннеля.
     * Пусто — полный туннель 0.0.0.0/0.
     * Формат как в qWDTT BypassRoutes: по правилу на строку.
     */
    val bypassRules: String = "",
    /** Автообновление резолва доменных bypass-правил (TunManager следит). */
    val bypassAutoRefresh: Boolean = false,
)
