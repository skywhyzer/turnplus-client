// TURNPLUS Client — app: определение двухбуквенного кода страны (ISO-3166) по IP/домену сервера.
package com.turnplus.app.servers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Определяет страну расположения сервера по его IP/домену через публичные HTTPS GeoIP API
 * с кэшированием в памяти и защитой от повторных параллельных запросов на один хост.
 */
object GeoIpResolver {

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    /** Хост -> код страны ("DE") или "" (отрицательный кэш при недоступном/локальном IP). */
    private val cache = ConcurrentHashMap<String, String>()
    private val hostLocks = ConcurrentHashMap<String, Mutex>()

    /** Извлекает чистый hostname/IP из строки вида `[2001:db8::1]:56000` или `1.2.3.4:56000`. */
    fun extractHost(peerOrHost: String): String {
        val raw = peerOrHost.trim()
        if (raw.isEmpty()) return ""
        if (raw.startsWith("[")) {
            val close = raw.indexOf(']')
            if (close > 1) return raw.substring(1, close).trim()
        }
        val firstColon = raw.indexOf(':')
        val lastColon = raw.lastIndexOf(':')
        // IPv4:port или domain:port (ровно одно двоеточие)
        if (firstColon > 0 && firstColon == lastColon) {
            return raw.substring(0, firstColon).trim()
        }
        return raw
    }

    /** Возвращает 2-буквенный ISO-код страны (например "DE") или "", если определить не удалось. */
    suspend fun resolveCountryCode(peerOrHost: String): String = withContext(Dispatchers.IO) {
        val host = extractHost(peerOrHost).lowercase()
        if (host.isEmpty()) return@withContext ""
        cache[host]?.let { return@withContext it }

        val lock = hostLocks.computeIfAbsent(host) { Mutex() }
        lock.withLock {
            cache[host]?.let { return@withLock it }
            val resolved = lookupCountryCode(host)
            cache[host] = resolved
            resolved
        }
    }

    private fun lookupCountryCode(host: String): String {
        val ip = runCatching {
            val addr = InetAddress.getByName(host)
            if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress || addr.isAnyLocalAddress) {
                return ""
            }
            addr.hostAddress.orEmpty()
        }.getOrDefault("")
        if (ip.isEmpty()) return ""

        // 1) api.country.is: быстрый и минималистичный HTTPS JSON -> {"ip":"...","country":"DE"}
        queryJsonField("https://api.country.is/$ip", "country")?.let { return it }
        // 2) ipwho.is: резервный endpoint -> {"success":true,"country_code":"DE"}
        queryIpWhoIs(ip)?.let { return it }
        return ""
    }

    private fun queryJsonField(url: String, field: String): String? = runCatching {
        val req = Request.Builder().url(url).get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            val body = resp.body?.string().orEmpty()
            val code = JSONObject(body).optString(field, "").trim().uppercase()
            if (code.length == 2 && code.all { it in 'A'..'Z' }) code else null
        }
    }.getOrNull()

    private fun queryIpWhoIs(ip: String): String? = runCatching {
        val req = Request.Builder().url("https://ipwho.is/$ip").get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            val obj = JSONObject(resp.body?.string().orEmpty())
            if (!obj.optBoolean("success", false)) return@runCatching null
            val code = obj.optString("country_code", "").trim().uppercase()
            if (code.length == 2 && code.all { it in 'A'..'Z' }) code else null
        }
    }.getOrNull()
}
