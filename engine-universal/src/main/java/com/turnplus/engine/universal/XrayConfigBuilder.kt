// TURNPLUS Client — :engine-universal: генератор JSON-конфигурации Xray-core
// для транспортов, не поддерживаемых sing-box (прежде всего VLESS XHTTP / SplitHTTP).
package com.turnplus.engine.universal

import com.turnplus.core.model.ProxyProtocol
import com.turnplus.core.model.ProxySpec
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Сборщик JSON-конфигурации `libxray.so` (XTLS/Xray-core): локальный SOCKS5-inbound
 * на `127.0.0.1:[socksPort]` (TCP + UDP) -> outbound `vless` (XHTTP + TLS / REALITY / none).
 */
internal object XrayConfigBuilder {

    private const val DEFAULT_DNS_PRIMARY = "1.1.1.1"
    private const val DEFAULT_DNS_SECONDARY = "8.8.8.8"

    /** Проверяет, нужно ли направлять сервер через `libxray.so` вместо нативного sing-box. */
    fun requiresXray(spec: ProxySpec): Boolean {
        if (spec.protocol != ProxyProtocol.VLESS) return false
        val type = spec.extras["type"]?.trim()?.lowercase().orEmpty()
        return type == "xhttp" || type == "splithttp"
    }

    /**
     * Генерирует конфиг Xray-core для локального SOCKS5-прокси (`127.0.0.1:[socksPort]`),
     * который используется как для диагностики (`testServer`), так и в качестве
     * локального бэкенда для TUN-моста sing-box.
     */
    fun buildConfig(
        spec: ProxySpec,
        socksPort: Int,
        dnsServers: List<String> = listOf(DEFAULT_DNS_PRIMARY, DEFAULT_DNS_SECONDARY),
        logLevel: String = "warning",
    ): String {
        if (spec.protocol != ProxyProtocol.VLESS) {
            throw IllegalArgumentException("Xray-мост поддерживает только VLESS (получен ${spec.protocol})")
        }
        val host = spec.host.trim()
        if (host.isEmpty()) throw IllegalArgumentException("Не указан адрес VLESS-сервера")
        if (spec.port !in 1..65535) throw IllegalArgumentException("Некорректный порт VLESS: ${spec.port}")
        if (spec.secret.isBlank()) throw IllegalArgumentException("Не указан UUID VLESS-сервера")

        val xrayLogLevel = when (logLevel.trim().lowercase()) {
            "debug", "trace" -> "debug"
            "info" -> "info"
            else -> "warning"
        }
        val dialHost = resolveDialAddress(host)
        val root = JSONObject()
        root.put(
            "log",
            JSONObject().put("logLevel", xrayLogLevel),
        )
        root.put("dns", buildDns(dnsServers))
        root.put("inbounds", JSONArray().put(buildSocksInbound(socksPort)))
        root.put(
            "outbounds",
            JSONArray()
                .put(buildVlessOutbound(spec, dialHost, host))
                .put(JSONObject().put("tag", DIRECT_TAG).put("protocol", "freedom")),
        )
        root.put("routing", buildRouting())
        return root.toString()
    }

    private const val DNS_OUT_TAG = "dns-out"
    private const val DIRECT_TAG = "direct"

    /**
     * Резолвит домен сервера через системный DNS Android (netd), сохраняя оригинальный
     * hostname для SNI и заголовка Host. На Android нет /etc/resolv.conf, а публичные
     * 1.1.1.1/8.8.8.8 могут фильтроваться; если резолв не удался, оставляем исходный host.
     */
    private fun resolveDialAddress(host: String): String {
        if (isIpLiteral(host)) return host
        return runCatching {
            val all = InetAddress.getAllByName(host)
            val preferred = all.firstOrNull { it is Inet4Address } ?: all.firstOrNull()
            preferred?.hostAddress ?: host
        }.getOrDefault(host)
    }

    private fun isIpLiteral(host: String): Boolean {
        val cleaned = host.removePrefix("[").removeSuffix("]")
        return cleaned.isNotEmpty() && (
            cleaned.all { it in '0'..'9' || it == '.' } ||
                cleaned.contains(':')
            )
    }

    private fun buildDns(dnsServers: List<String>): JSONObject {
        val valid = dnsServers.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val servers = if (valid.isNotEmpty()) valid else listOf(DEFAULT_DNS_PRIMARY, DEFAULT_DNS_SECONDARY)
        return JSONObject()
            .put("tag", DNS_OUT_TAG)
            .put("servers", JSONArray(servers))
    }

    private fun buildRouting(): JSONObject =
        JSONObject().put(
            "rules",
            JSONArray().put(
                JSONObject()
                    .put("type", "field")
                    .put("inboundTag", JSONArray().put(DNS_OUT_TAG))
                    .put("outboundTag", DIRECT_TAG),
            ),
        )

    private fun buildSocksInbound(socksPort: Int): JSONObject =
        JSONObject()
            .put("tag", "socks-in")
            .put("listen", "127.0.0.1")
            .put("port", socksPort)
            .put("protocol", "socks")
            .put(
                "settings",
                JSONObject()
                    .put("auth", "noauth")
                    .put("udp", true)
                    .put("ip", "127.0.0.1"),
            )

    private fun buildVlessOutbound(spec: ProxySpec, dialHost: String, host: String): JSONObject {
        val extras = spec.extras
        val encryption = extras["encryption"]?.trim()?.takeIf { it.isNotEmpty() } ?: "none"

        val settings = JSONObject()
            .put("address", dialHost)
            .put("port", spec.port)
            .put("id", spec.secret.trim())
            .put("encryption", encryption)

        val flow = extras["flow"]?.trim().orEmpty()
        if (flow.isNotEmpty()) {
            settings.put("flow", flow)
        }

        val streamSettings = buildStreamSettings(spec, host)

        return JSONObject()
            .put("tag", "proxy")
            .put("protocol", "vless")
            .put("settings", settings)
            .put("streamSettings", streamSettings)
    }

    private fun buildStreamSettings(spec: ProxySpec, host: String): JSONObject {
        val extras = spec.extras
        val security = extras["security"]?.trim()?.lowercase().orEmpty().ifEmpty { "none" }
        val stream = JSONObject()
            .put("network", "xhttp")
            .put("security", security)
            .put("xhttpSettings", buildXhttpSettings(extras))
            // На Android /etc/resolv.conf отсутствует: резолвим хост сервера средствами Xray DNS.
            .put("sockopt", JSONObject().put("domainStrategy", "UseIP"))

        val serverName = extras["sni"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: extras["host"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: host
        val fingerprint = extras["fp"]?.trim().orEmpty()

        when (security) {
            "none", "" -> Unit
            "tls" -> {
                val tls = JSONObject()
                    .put("serverName", serverName)
                    .put("allowInsecure", extras["allowInsecure"]?.toBooleanStrictOrNull() ?: false)
                if (fingerprint.isNotEmpty()) {
                    tls.put("fingerprint", fingerprint)
                }
                val alpn = extras["alpn"]?.trim().orEmpty()
                if (alpn.isNotEmpty()) {
                    val alpnList = alpn.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    if (alpnList.isNotEmpty()) {
                        tls.put("alpn", JSONArray(alpnList))
                    }
                }
                stream.put("tlsSettings", tls)
            }
            "reality" -> {
                val publicKey = extras["pbk"]?.trim().orEmpty()
                if (publicKey.isEmpty()) {
                    throw IllegalArgumentException("Для VLESS XHTTP Reality не указан параметр pbk")
                }
                val reality = JSONObject()
                    .put("serverName", serverName)
                    .put("fingerprint", fingerprint.ifEmpty { "chrome" })
                    .put("publicKey", publicKey)
                    .put("shortId", extras["sid"]?.trim().orEmpty())
                val spiderX = extras["spx"]?.trim().orEmpty()
                if (spiderX.isNotEmpty()) {
                    reality.put("spiderX", spiderX)
                }
                stream.put("realitySettings", reality)
            }
            else -> throw IllegalArgumentException("Неподдерживаемый тип безопасности XHTTP: $security")
        }

        return stream
    }

    private fun buildXhttpSettings(extras: Map<String, String>): JSONObject {
        val xhttp = JSONObject()
        val xhttpHost = extras["host"]?.trim().orEmpty()
        if (xhttpHost.isNotEmpty()) {
            xhttp.put("host", xhttpHost)
        }
        val path = extras["path"]?.trim()?.takeIf { it.isNotEmpty() } ?: "/"
        xhttp.put("path", path)

        val mode = extras["mode"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "auto"
        if (mode !in SUPPORTED_XHTTP_MODES) {
            throw IllegalArgumentException("Неподдерживаемый режим XHTTP: $mode")
        }
        xhttp.put("mode", mode)

        val rawExtra = extras["extra"]?.trim().orEmpty()
        if (rawExtra.isNotEmpty()) {
            val parsedExtra = runCatching { JSONTokener(rawExtra).nextValue() as? JSONObject }.getOrNull()
                ?: throw IllegalArgumentException("Некорректный JSON в параметре XHTTP extra")
            xhttp.put("extra", parsedExtra)
        }

        return xhttp
    }

    private val SUPPORTED_XHTTP_MODES = setOf("auto", "packet-up", "stream-up", "stream-one")
}
