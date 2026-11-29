// TURNPLUS Client — :engine-universal: генератор JSON-конфигурации sing-box 1.15+
// для серверов VLESS и Hysteria2, с поддержкой TUN, split tunneling и bypass.
package com.turnplus.engine.universal

import com.turnplus.core.model.ProxyProtocol
import com.turnplus.core.model.ProxySpec
import com.turnplus.core.tun.AppFilterMode
import com.turnplus.core.tun.TunParams
import org.json.JSONArray
import org.json.JSONObject

/**
 * Сборщик конфигурации sing-box (формат 1.14+/1.15: типизированные DNS-серверы,
 * `address` в TUN, `action: sniff` / `hijack-dns`, `default_domain_resolver`).
 */
internal object SingBoxConfigBuilder {

    private const val DEFAULT_TUN_ADDRESS = "172.19.0.1/30"
    private const val DEFAULT_TUN_MTU = 1400
    private const val DEFAULT_DNS_SERVER = "1.1.1.1"
    private const val PROXY_TAG = "proxy"
    private const val DIRECT_TAG = "direct"

    /** Нормализует уровень логирования sing-box (`warn` / `info` / `debug`). */
    fun normalizeLogLevel(raw: String?): String = when (raw?.trim()?.lowercase()) {
        "warn", "warning" -> "warn"
        "debug", "trace" -> "debug"
        else -> "info"
    }

    /** Полная VPN-конфигурация с TUN-inbound и маршрутизацией. */
    fun buildTunnelConfig(spec: ProxySpec, tun: TunParams, logLevel: String = "info"): String =
        buildTunnelConfigWithOutbound(buildOutbound(spec), tun, normalizeLogLevel(logLevel))

    /**
     * Полная VPN-конфигурация, направляющая весь TUN-трафик в локальный SOCKS5-прокси
     * (используется для моста TUN -> внешнего процесса libxray.so, например VLESS XHTTP).
     */
    fun buildSocksBridgeTunnelConfig(
        socksPort: Int,
        tun: TunParams,
        logLevel: String = "info",
    ): String {
        val socksOutbound = JSONObject()
            .put("type", "socks")
            .put("tag", PROXY_TAG)
            .put("server", "127.0.0.1")
            .put("server_port", socksPort)
        return buildTunnelConfigWithOutbound(socksOutbound, tun, normalizeLogLevel(logLevel))
    }

    private fun buildTunnelConfigWithOutbound(
        proxyOutbound: JSONObject,
        tun: TunParams,
        logLevel: String,
    ): String {
        val bypass = parseBypassRules(tun.bypassRules)
        val root = JSONObject()

        root.put(
            "log",
            JSONObject().apply {
                put("level", logLevel)
                put("timestamp", false)
            },
        )

        root.put("dns", buildDnsConfig(tun.dnsServers, bypass))
        root.put("inbounds", JSONArray().put(buildTunInbound(tun, bypass)))
        root.put(
            "outbounds",
            JSONArray()
                .put(proxyOutbound)
                .put(JSONObject().put("type", "direct").put("tag", DIRECT_TAG)),
        )
        root.put("route", buildRouteConfig(bypass))
        return root.toString()
    }

    /**
     * Эфемерная конфигурация для реальной диагностики (`testServer`):
     * локальный SOCKS5-inbound на 127.0.0.1:[socksPort] -> outbound [spec].
     */
    fun buildProbeConfig(spec: ProxySpec, socksPort: Int): String {
        val root = JSONObject()
        root.put(
            "log",
            JSONObject().apply {
                put("level", "warn")
                put("timestamp", false)
            },
        )
        root.put(
            "dns",
            JSONObject().apply {
                put(
                    "servers",
                    JSONArray().put(
                        JSONObject()
                            .put("type", "local")
                            .put("tag", "dns-direct"),
                    ),
                )
                put("final", "dns-direct")
            },
        )
        root.put(
            "inbounds",
            JSONArray().put(
                JSONObject()
                    .put("type", "socks")
                    .put("tag", "socks-test")
                    .put("listen", "127.0.0.1")
                    .put("listen_port", socksPort),
            ),
        )
        root.put(
            "outbounds",
            JSONArray()
                .put(buildOutbound(spec))
                .put(JSONObject().put("type", "direct").put("tag", DIRECT_TAG)),
        )
        root.put(
            "route",
            JSONObject().apply {
                put("auto_detect_interface", true)
                put("default_domain_resolver", "dns-direct")
                put("final", PROXY_TAG)
            },
        )
        return root.toString()
    }

    private fun buildDnsConfig(dnsServers: List<String>, bypass: ParsedBypass): JSONObject {
        val primaryDns = dnsServers.firstOrNull { it.isNotBlank() }?.trim() ?: DEFAULT_DNS_SERVER
        val servers = JSONArray()
            .put(
                JSONObject()
                    .put("type", "udp")
                    .put("tag", "dns-remote")
                    .put("server", primaryDns)
                    .put("detour", PROXY_TAG),
            )
            .put(
                JSONObject()
                    .put("type", "local")
                    .put("tag", "dns-direct"),
            )

        val rules = JSONArray()
        if (bypass.domains.isNotEmpty() || bypass.domainSuffixes.isNotEmpty()) {
            val bypassDnsRule = JSONObject().put("server", "dns-direct")
            if (bypass.domains.isNotEmpty()) {
                bypassDnsRule.put("domain", JSONArray(bypass.domains))
            }
            if (bypass.domainSuffixes.isNotEmpty()) {
                bypassDnsRule.put("domain_suffix", JSONArray(bypass.domainSuffixes))
            }
            rules.put(bypassDnsRule)
        }

        return JSONObject().apply {
            put("servers", servers)
            if (rules.length() > 0) put("rules", rules)
            put("final", "dns-remote")
        }
    }

    private fun buildTunInbound(tun: TunParams, bypass: ParsedBypass): JSONObject {
        val inbound = JSONObject()
            .put("type", "tun")
            .put("tag", "tun-in")
            .put("address", JSONArray().put(DEFAULT_TUN_ADDRESS))
            .put("mtu", if (tun.mtu > 0) tun.mtu else DEFAULT_TUN_MTU)
            .put("auto_route", true)
            .put("strict_route", true)

        if (bypass.cidrs.isNotEmpty()) {
            inbound.put("route_exclude_address", JSONArray(bypass.cidrs))
        }
        if (tun.appPackages.isNotEmpty()) {
            val key = when (tun.appFilterMode) {
                AppFilterMode.WHITELIST -> "include_package"
                AppFilterMode.BLACKLIST -> "exclude_package"
            }
            inbound.put(key, JSONArray(tun.appPackages.toList()))
        }
        return inbound
    }

    private fun buildRouteConfig(bypass: ParsedBypass): JSONObject {
        val rules = JSONArray()
            .put(JSONObject().put("action", "sniff"))
            .put(JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
            .put(JSONObject().put("ip_is_private", true).put("outbound", DIRECT_TAG))

        if (bypass.cidrs.isNotEmpty()) {
            rules.put(
                JSONObject()
                    .put("ip_cidr", JSONArray(bypass.cidrs))
                    .put("outbound", DIRECT_TAG),
            )
        }
        if (bypass.domains.isNotEmpty() || bypass.domainSuffixes.isNotEmpty()) {
            val domainRule = JSONObject().put("outbound", DIRECT_TAG)
            if (bypass.domains.isNotEmpty()) {
                domainRule.put("domain", JSONArray(bypass.domains))
            }
            if (bypass.domainSuffixes.isNotEmpty()) {
                domainRule.put("domain_suffix", JSONArray(bypass.domainSuffixes))
            }
            rules.put(domainRule)
        }

        return JSONObject().apply {
            put("auto_detect_interface", true)
            put("default_domain_resolver", "dns-direct")
            put("rules", rules)
            put("final", PROXY_TAG)
        }
    }

    private fun buildOutbound(spec: ProxySpec): JSONObject {
        require(spec.host.isNotBlank()) { "Не указан адрес сервера (host)" }
        require(spec.port in 1..65535) { "Некорректный порт сервера: ${spec.port}" }
        require(spec.secret.isNotBlank()) { "Отсутствует секрет авторизации (UUID / пароль)" }

        return when (spec.protocol) {
            ProxyProtocol.VLESS -> buildVlessOutbound(spec)
            ProxyProtocol.HYSTERIA2 -> buildHysteria2Outbound(spec)
        }
    }

    private fun buildVlessOutbound(spec: ProxySpec): JSONObject {
        val extras = spec.extras
        val outbound = JSONObject()
            .put("type", "vless")
            .put("tag", PROXY_TAG)
            .put("server", spec.host)
            .put("server_port", spec.port)
            .put("uuid", spec.secret)

        extras["flow"]?.takeIf { it.isNotBlank() }?.let { outbound.put("flow", it) }

        val security = extras["security"].orEmpty().lowercase()
        if (security == "tls" || security == "reality") {
            val tls = JSONObject().put("enabled", true)
            val sni = extras["sni"].orEmpty().ifBlank { extras["host"].orEmpty() }.ifBlank { spec.host }
            if (sni.isNotBlank()) tls.put("server_name", sni)
            if (extras["allowInsecure"] == "true") tls.put("insecure", true)

            val fp = extras["fp"].orEmpty().ifBlank { if (security == "reality") "chrome" else "" }
            if (fp.isNotBlank()) {
                tls.put(
                    "utls",
                    JSONObject()
                        .put("enabled", true)
                        .put("fingerprint", fp),
                )
            }
            if (security == "reality") {
                val pbk = extras["pbk"].orEmpty()
                require(pbk.isNotBlank()) { "VLESS Reality требует параметр pbk (public_key)" }
                val reality = JSONObject()
                    .put("enabled", true)
                    .put("public_key", pbk)
                extras["sid"]?.takeIf { it.isNotBlank() }?.let { reality.put("short_id", it) }
                tls.put("reality", reality)
            }
            outbound.put("tls", tls)
        }

        val transportType = extras["type"].orEmpty().lowercase()
        val transportHost = extras["host"].orEmpty()
        val path = extras["path"].orEmpty()
        when (transportType) {
            "ws" -> {
                val ws = JSONObject().put("type", "ws")
                if (path.isNotBlank()) ws.put("path", path)
                if (transportHost.isNotBlank()) {
                    ws.put("headers", JSONObject().put("Host", transportHost))
                }
                outbound.put("transport", ws)
            }

            "grpc" -> {
                val serviceName = extras["serviceName"].orEmpty().ifBlank { path.trimStart('/') }
                val grpc = JSONObject().put("type", "grpc")
                if (serviceName.isNotBlank()) grpc.put("service_name", serviceName)
                outbound.put("transport", grpc)
            }

            "http", "h2" -> {
                val http = JSONObject().put("type", "http")
                if (transportHost.isNotBlank()) {
                    http.put("host", JSONArray(transportHost.split(',').map { it.trim() }.filter { it.isNotEmpty() }))
                }
                if (path.isNotBlank()) http.put("path", path)
                outbound.put("transport", http)
            }

            "httpupgrade" -> {
                val upgrade = JSONObject().put("type", "httpupgrade")
                if (transportHost.isNotBlank()) upgrade.put("host", transportHost)
                if (path.isNotBlank()) upgrade.put("path", path)
                outbound.put("transport", upgrade)
            }

            "tcp", "" -> {
                if (extras["headerType"]?.lowercase() == "http") {
                    val http = JSONObject().put("type", "http")
                    if (transportHost.isNotBlank()) {
                        http.put("host", JSONArray(transportHost.split(',').map { it.trim() }.filter { it.isNotEmpty() }))
                    }
                    if (path.isNotBlank()) http.put("path", path)
                    outbound.put("transport", http)
                }
            }

            "xhttp", "splithttp" -> {
                throw IllegalArgumentException("Транспорт $transportType не поддерживается ядром sing-box")
            }
        }
        return outbound
    }

    private fun buildHysteria2Outbound(spec: ProxySpec): JSONObject {
        val extras = spec.extras
        val outbound = JSONObject()
            .put("type", "hysteria2")
            .put("tag", PROXY_TAG)
            .put("server", spec.host)
            .put("server_port", spec.port)
            .put("password", spec.secret)

        parseBandwidthMbps(extras["up"])?.let { outbound.put("up_mbps", it) }
        parseBandwidthMbps(extras["down"])?.let { outbound.put("down_mbps", it) }

        val obfsType = extras["obfs"].orEmpty()
        if (obfsType.isNotBlank() && obfsType != "none") {
            val obfs = JSONObject().put("type", obfsType)
            extras["obfs-password"]?.takeIf { it.isNotBlank() }?.let { obfs.put("password", it) }
            outbound.put("obfs", obfs)
        }

        val tls = JSONObject().put("enabled", true)
        val sni = extras["sni"].orEmpty().ifBlank { spec.host }
        if (sni.isNotBlank()) tls.put("server_name", sni)
        if (extras["insecure"] == "true") tls.put("insecure", true)
        val alpn = extras["alpn"].orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (alpn.isNotEmpty()) tls.put("alpn", JSONArray(alpn))
        outbound.put("tls", tls)

        return outbound
    }

    private fun parseBandwidthMbps(raw: String?): Int? {
        val text = raw?.trim()?.lowercase()?.removeSuffix("mbps")?.trim().orEmpty()
        val value = text.toIntOrNull() ?: return null
        return value.takeIf { it > 0 }
    }

    private data class ParsedBypass(
        val cidrs: List<String>,
        val domains: List<String>,
        val domainSuffixes: List<String>,
    )

    private fun parseBypassRules(rawRules: String): ParsedBypass {
        if (rawRules.isBlank()) return ParsedBypass(emptyList(), emptyList(), emptyList())
        val cidrs = LinkedHashSet<String>()
        val domains = LinkedHashSet<String>()
        val suffixes = LinkedHashSet<String>()

        for (rawLine in rawRules.split('\n', '\r', ',')) {
            val line = rawLine.trim().substringBefore('#').trim()
            if (line.isEmpty()) continue
            when {
                isIpv4OrCidr(line) -> {
                    cidrs.add(if ('/' in line) line else "$line/32")
                }

                line.startsWith("*.") -> {
                    val suffix = line.removePrefix("*.").trimStart('.').lowercase()
                    if (suffix.isNotEmpty()) suffixes.add(suffix)
                }

                line.startsWith(".") -> {
                    val suffix = line.trimStart('.').lowercase()
                    if (suffix.isNotEmpty()) suffixes.add(suffix)
                }

                else -> domains.add(line.lowercase())
            }
        }
        return ParsedBypass(cidrs.toList(), domains.toList(), suffixes.toList())
    }

    private fun isIpv4OrCidr(token: String): Boolean {
        val slash = token.indexOf('/')
        val ipPart = if (slash >= 0) token.substring(0, slash) else token
        if (slash >= 0) {
            val prefix = token.substring(slash + 1).toIntOrNull() ?: return false
            if (prefix !in 0..32) return false
        }
        val octets = ipPart.split('.')
        if (octets.size != 4) return false
        return octets.all { part ->
            val v = part.toIntOrNull() ?: return@all false
            v in 0..255
        }
    }
}
