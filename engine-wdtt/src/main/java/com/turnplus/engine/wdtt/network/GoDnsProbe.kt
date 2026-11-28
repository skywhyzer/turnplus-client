// Перенесено из qWDTT (SpaceNeuroX/proxy-turn-vk-android), GPL-3.0. Адаптация: TURNPLUS Client.
package com.turnplus.engine.wdtt.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import kotlin.random.Random

/**
 * Проверка DNS для VK: UDP A-запрос `login.vk.ru` на :53 или DoH POST (HTTP/2) на endpoint.
 *
 * Адаптация TURNPLUS (только привязки, логика зонда не менялась):
 * - SettingsStore не читается: таблица пресетов DNS перенесена сюда локально
 *   (normalizeGoDnsPreset / goDnsDisplay / goDnsDisplayFromArg — дословные
 *   копии из qWDTT SettingsStore);
 * - DoH-зонд: OkHttp заменён на java.net.HttpURLConnection (okhttp нет в
 *   зависимостях :engine-wdtt). HTTP/2 остаётся: провайдер HttpURLConnection
 *   на Android — встроенный okhttp, который сам выбирает h2 по ALPN; Host для
 *   IP-эндпоинтов выставляется через setRequestProperty (на Android разрешено;
 *   обёрнуто в runCatching — JVM-провайдер может отклонять).
 */
object GoDnsProbe {
    private const val PROBE_HOST = "login.vk.ru"
    private const val DNS_PORT = 53
    private const val DOH_MEDIA_TYPE = "application/dns-message"

    data class Result(
        val reachable: Boolean,
        val title: String,
        val okHosts: List<String>,
        val failedHosts: List<String>,
        val detail: String = "",
    ) {
        val statusText: String
            get() = buildString {
                append(title)
                append(" [")
                if (okHosts.isNotEmpty()) {
                    append("OK: ")
                    append(okHosts.joinToString(", "))
                }
                if (failedHosts.isNotEmpty()) {
                    if (okHosts.isNotEmpty()) append(" | ")
                    append("FAIL: ")
                    append(failedHosts.joinToString(", "))
                }
                if (okHosts.isEmpty() && failedHosts.isEmpty()) {
                    append("список DNS пуст")
                }
                append("]")
                if (detail.isNotBlank()) {
                    append(" — ")
                    append(detail)
                }
            }
    }

    /**
     * Проверка DNS для аргумента -go-dns. Для «operator» адреса берутся из
     * [networkDns] — DNS текущей сети (см. com.turnplus.core.net.NetworkDns).
     */
    suspend fun check(goDnsArg: String, timeoutMs: Int = 2000, networkDns: List<String> = emptyList()): Result {
        if (goDnsArg.trim().equals("operator", ignoreCase = true)) {
            return checkServers("Операторский DNS", networkDns, timeoutMs)
        }
        return checkArg(goDnsArg, timeoutMs)
    }

    /** UDP-проверка заданных адресов (DNS сети, запасной вариант). */
    suspend fun checkServers(title: String, servers: List<String>, timeoutMs: Int = 2000): Result =
        withContext(Dispatchers.IO) {
            if (servers.isEmpty()) {
                return@withContext Result(
                    reachable = false,
                    title = title,
                    okHosts = emptyList(),
                    failedHosts = emptyList(),
                    detail = "сеть не сообщила адреса DNS",
                )
            }
            val checks = coroutineScope {
                servers.map { target -> async { target to probeDnsServer(target, timeoutMs) } }.awaitAll()
            }
            Result(
                reachable = checks.any { it.second },
                title = title,
                okHosts = checks.filter { it.second }.map { it.first },
                failedHosts = checks.filter { !it.second }.map { it.first },
                detail = "UDP DNS $PROBE_HOST",
            )
        }

    private suspend fun checkArg(goDnsArg: String, timeoutMs: Int): Result = withContext(Dispatchers.IO) {
        val parsed = goDnsDisplayFromArg(goDnsArg)
        val targets = if (parsed.servers.isNotEmpty()) {
            parsed.servers
        } else if (isDohGoDnsPreset(parsed.preset)) {
            goDnsDisplay("doh-yandex").servers
        } else {
            goDnsDisplay("yandex").servers
        }
        if (targets.isEmpty()) {
            return@withContext Result(
                reachable = false,
                title = parsed.title,
                okHosts = emptyList(),
                failedHosts = emptyList(),
                detail = "нет адресов",
            )
        }

        val isDoh = isDohGoDnsPreset(parsed.preset) || goDnsArg.trim().startsWith("doh:", ignoreCase = true)
        val detail = if (isDoh) "DoH $PROBE_HOST" else "UDP DNS $PROBE_HOST"

        coroutineScope {
            val checks = targets.map { target ->
                async {
                    val ok = if (isDoh) {
                        probeDohEndpoint(resolveDohEndpoint(target), timeoutMs)
                    } else {
                        probeDnsServer(target, timeoutMs)
                    }
                    target to ok
                }
            }.awaitAll()

            val okHosts = checks.filter { it.second }.map { it.first }
            val failedHosts = checks.filter { !it.second }.map { it.first }
            Result(
                reachable = okHosts.isNotEmpty(),
                title = parsed.title,
                okHosts = okHosts,
                failedHosts = failedHosts,
                detail = detail,
            )
        }
    }

    /** Проверка по пресету + сырому значению своих адресов/URL (как в qWDTT для настроек UI). */
    suspend fun checkPreset(
        preset: String,
        customRaw: String = "",
        dohCustomRaw: String = "",
        timeoutMs: Int = 2000,
        networkDns: List<String> = emptyList(),
    ): Result {
        val arg = when (val normalized = normalizeGoDnsPreset(preset)) {
            "custom" -> {
                val servers = normalizeGoDnsServers(customRaw)
                if (servers.isNotEmpty()) "custom:$servers" else "yandex"
            }
            "doh-custom" -> {
                val urls = normalizeGoDnsDohUrls(dohCustomRaw)
                if (urls.isNotEmpty()) "doh:$urls" else "doh-yandex"
            }
            else -> normalized
        }
        return check(arg, timeoutMs, networkDns)
    }

    private fun resolveDohEndpoint(target: String): String {
        val trimmed = target.trim()
        if (trimmed.startsWith("https://", ignoreCase = true)) {
            return trimmed
        }
        return when (trimmed.lowercase()) {
            "common.dot.dns.yandex.net", "dns.yandex.ru", "77.88.8.8", "77.88.8.1" ->
                "https://$trimmed/dns-query"
            else -> "https://$trimmed/dns-query"
        }
    }

    /** DoH POST (RFC 8484): тот же DNS-запрос, но по HTTPS с телом application/dns-message. */
    private fun probeDohEndpoint(endpoint: String, timeoutMs: Int): Boolean {
        return try {
            val txId = Random.nextInt(0, 0x10000)
            val query = buildDnsQuery(txId, PROBE_HOST)
            val timeout = timeoutMs.coerceIn(500, 5000)
            val connection = URL(endpoint).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.connectTimeout = timeout
                connection.readTimeout = timeout
                connection.addRequestProperty("Accept", DOH_MEDIA_TYPE)
                connection.addRequestProperty("Content-Type", DOH_MEDIA_TYPE)
                dohHostHeader(endpoint)?.let { host ->
                    // На Android Host переопределяется свободно; JVM-провайдер
                    // может запрещать — зонд не должен падать из-за этого.
                    runCatching { connection.setRequestProperty("Host", host) }
                }
                connection.outputStream.use { output ->
                    output.write(query)
                    output.flush()
                }
                if (!connection.responseCode.toString().startsWith("2")) return false
                val data = connection.inputStream.use { it.readBytes() }
                validateDnsResponse(data, txId)
            } finally {
                connection.disconnect()
            }
        } catch (_: SocketTimeoutException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun dohHostHeader(endpoint: String): String? {
        val host = try {
            URL(endpoint).host
        } catch (_: Exception) {
            return null
        }
        if (!host.matches(Regex("""\d{1,3}(?:\.\d{1,3}){3}"""))) {
            return null
        }
        return when (host) {
            "1.1.1.1", "1.0.0.1" -> "cloudflare-dns.com"
            "8.8.8.8", "8.8.4.4" -> "dns.google"
            "77.88.8.8", "77.88.8.1" -> "common.dot.dns.yandex.net"
            else -> null
        }
    }

    private fun probeDnsServer(serverIp: String, timeoutMs: Int): Boolean {
        return try {
            val txId = Random.nextInt(0, 0x10000)
            val query = buildDnsQuery(txId, PROBE_HOST)
            DatagramSocket().use { socket ->
                socket.soTimeout = timeoutMs.coerceIn(500, 5000)
                val addr = InetAddress.getByName(serverIp)
                socket.send(DatagramPacket(query, query.size, addr, DNS_PORT))

                val buf = ByteArray(512)
                val response = DatagramPacket(buf, buf.size)
                socket.receive(response)
                validateDnsResponse(response.data, txId, response.length)
            }
        } catch (_: SocketTimeoutException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun validateDnsResponse(data: ByteArray, txId: Int, length: Int = data.size): Boolean {
        if (length < 12) return false
        val respId = ((data[0].toInt() and 0xff) shl 8) or (data[1].toInt() and 0xff)
        if (respId != txId) return false

        val flags = ((data[2].toInt() and 0xff) shl 8) or (data[3].toInt() and 0xff)
        if ((flags and 0x8000) == 0) return false

        val rcode = flags and 0x000F
        return rcode == 0 || rcode == 3
    }

    private fun buildDnsQuery(txId: Int, hostname: String): ByteArray {
        val labels = hostname.trimEnd('.').split('.')
        val qnameSize = labels.sumOf { 1 + it.length } + 1
        val packet = ByteArray(12 + qnameSize + 4)
        packet[0] = ((txId shr 8) and 0xff).toByte()
        packet[1] = (txId and 0xff).toByte()
        packet[2] = 0x01
        packet[3] = 0x00
        packet[4] = 0x00
        packet[5] = 0x01

        var offset = 12
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            packet[offset++] = bytes.size.toByte()
            System.arraycopy(bytes, 0, packet, offset, bytes.size)
            offset += bytes.size
        }
        packet[offset++] = 0x00
        packet[offset++] = 0x00
        packet[offset++] = 0x01
        packet[offset++] = 0x00
        packet[offset] = 0x01
        return packet
    }

    // ==================== Пресеты DNS (перенос из SettingsStore qWDTT) ====================

    /** DNS для Go-резолвера (login.vk.ru, api.vk.me). */
    private fun normalizeGoDnsPreset(preset: String?): String {
        return when (preset?.trim()?.lowercase()) {
            "cloudflare", "google", "custom", "operator",
            "doh-yandex", "doh-cloudflare", "doh-google", "doh-custom" -> preset.trim().lowercase()
            else -> "yandex" // включая устаревший "auto"
        }
    }

    private fun isDohGoDnsPreset(preset: String?): Boolean {
        return normalizeGoDnsPreset(preset).startsWith("doh")
    }

    private fun normalizeGoDnsServers(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.split(",", " ", "\n", ";")
            .map { it.trim() }
            .filter { it.matches(Regex("""\d{1,3}(?:\.\d{1,3}){3}""")) }
            .distinct()
            .joinToString(",")
    }

    private fun normalizeGoDnsDohUrls(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.split(",", "\n", ";")
            .mapNotNull { normalizeGoDnsDohUrlSingle(it) }
            .distinct()
            .joinToString(",")
    }

    private fun normalizeGoDnsDohUrlSingle(raw: String): String? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) return null
        return try {
            val url = URL(trimmed)
            if (url.host.isNullOrBlank()) return null
            val path = url.path.trim('/')
            if (path.isEmpty()) trimmed.trimEnd('/') + "/dns-query" else trimmed
        } catch (_: Exception) {
            null
        }
    }

    private data class GoDnsDisplay(
        val preset: String,
        val title: String,
        val servers: List<String>,
    )

    private fun goDnsDisplay(preset: String, customRaw: String = ""): GoDnsDisplay {
        return when (normalizeGoDnsPreset(preset)) {
            "cloudflare" -> GoDnsDisplay("cloudflare", "Cloudflare", listOf("1.1.1.1", "1.0.0.1"))
            "google" -> GoDnsDisplay("google", "Google DNS", listOf("8.8.8.8", "8.8.4.4"))
            "doh-yandex" -> GoDnsDisplay("doh-yandex", "Яндекс DoH", listOf("common.dot.dns.yandex.net"))
            "doh-cloudflare" -> GoDnsDisplay("doh-cloudflare", "Cloudflare DoH", listOf("cloudflare-dns.com"))
            "doh-google" -> GoDnsDisplay("doh-google", "Google DoH", listOf("dns.google"))
            "doh-custom" -> {
                val urls = normalizeGoDnsDohUrls(customRaw)
                    .split(",")
                    .filter { it.isNotEmpty() }
                GoDnsDisplay("doh-custom", "Свой DoH", urls)
            }
            "custom" -> {
                val servers = normalizeGoDnsServers(customRaw)
                    .split(",")
                    .filter { it.isNotEmpty() }
                GoDnsDisplay("custom", "Свой DNS", servers)
            }
            // Адреса берутся у текущей сети в момент подключения
            // (com.turnplus.core.net.NetworkDns передаётся параметром networkDns).
            "operator" -> GoDnsDisplay("operator", "Операторский DNS", emptyList())
            else -> GoDnsDisplay("yandex", "Яндекс DNS", listOf("77.88.8.8", "77.88.8.1"))
        }
    }

    private fun goDnsDisplayFromArg(arg: String): GoDnsDisplay {
        val trimmed = arg.trim()
        return when {
            trimmed.startsWith("custom:", ignoreCase = true) ->
                goDnsDisplay("custom", trimmed.removePrefix("custom:").removePrefix("CUSTOM:"))
            trimmed.startsWith("doh:", ignoreCase = true) ->
                goDnsDisplay("doh-custom", trimmed.removePrefix("doh:").removePrefix("DOH:"))
            else -> goDnsDisplay(trimmed)
        }
    }
}
