// TURNPLUS Client — app: HTTPS клиент для Admin API движка turnplus-server (с TLS certificate pinning).
package com.turnplus.app.deploy

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** Снимок состояния сервера из GET /admin/info. */
data class ServerEngineInfo(
    val engine: String,
    val version: String,
    val uptimeSec: Long,
    val activeConns: Int,
    val activeDevices: Int,
    val totalDevices: Int,
    val totalUpBytes: Long,
    val totalDownBytes: Long,
    val memAllocBytes: Long,
    val goroutines: Int,
    val diagKey: String,
    val dtlsPort: Int,
    val directPort: Int,
    val rawPort: Int,
)

/** Выданный пароль доступа из /admin/passwords. */
data class ServerAccessItem(
    val password: String,
    val label: String,
    val vkHash: String,
    val maxDevices: Int,
    val deviceIds: List<String>,
    val expiresAt: Long,
    val isDeactivated: Boolean,
    val downBytes: Long,
    val upBytes: Long,
    val activeDevices: Int,
    val configUri: String,
)

/** Клиент для HTTPS Admin API движка turnplus-server с проверкой SHA-256 отпечатка TLS-сертификата. */
object ServerAdminClient {

    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
    private val clients = ConcurrentHashMap<String, OkHttpClient>()

    private fun pinnedClient(certPin: String): OkHttpClient {
        require(certPin.startsWith("sha256/") && certPin.length > 10) {
            "Отпечаток TLS-сертификата не сохранён. Выполните деплой сервера."
        }
        return clients.getOrPut(certPin) {
            val expected = Base64.decode(certPin.removePrefix("sha256/"), Base64.DEFAULT)
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    throw CertificateException("Client certificates not supported")
                }

                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val cert = chain?.firstOrNull() ?: throw CertificateException("Missing server certificate")
                    val actual = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                    if (!MessageDigest.isEqual(expected, actual)) {
                        throw CertificateException("TLS-отпечаток сервера не совпадает с сохранённым")
                    }
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
            OkHttpClient.Builder()
                .sslSocketFactory(ssl.socketFactory, tm)
                .hostnameVerifier { _, _ -> true }
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .build()
        }
    }

    private fun baseUrl(host: String, port: Int): String {
        val clean = host.trim()
        val safeHost = if (clean.contains(':') && !clean.startsWith('[')) "[$clean]" else clean
        return "https://$safeHost:$port"
    }

    private fun extractError(body: String?, code: Int): String {
        if (!body.isNullOrBlank()) {
            val msg = runCatching { JSONObject(body).optString("error") }.getOrNull()
            if (!msg.isNullOrBlank()) return msg
        }
        return "HTTP $code"
    }

    suspend fun fetchInfo(server: ManagedVpsServer): Result<ServerEngineInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl(server.host, server.adminPort)}/admin/info")
                .header("Authorization", "Bearer ${server.adminApiToken}")
                .get()
                .build()
            pinnedClient(server.adminCertPin).newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error(extractError(text, resp.code))
                val o = JSONObject(text)
                ServerEngineInfo(
                    engine = o.optString("engine", "turnplus-server"),
                    version = o.optString("version", "?"),
                    uptimeSec = o.optLong("uptime_sec", 0L),
                    activeConns = o.optInt("active_conns", 0),
                    activeDevices = o.optInt("active_devices", 0),
                    totalDevices = o.optInt("total_devices", 0),
                    totalUpBytes = o.optLong("total_up_bytes", 0L),
                    totalDownBytes = o.optLong("total_down_bytes", 0L),
                    memAllocBytes = o.optLong("mem_alloc_bytes", 0L),
                    goroutines = o.optInt("goroutines", 0),
                    diagKey = o.optString("diag_key", ""),
                    dtlsPort = o.optInt("dtls_port", server.dtlsPort),
                    directPort = o.optInt("direct_port", server.directPort),
                    rawPort = o.optInt("raw_port", server.rawPort),
                )
            }
        }
    }

    suspend fun listPasswords(server: ManagedVpsServer): Result<List<ServerAccessItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl(server.host, server.adminPort)}/admin/passwords")
                .header("Authorization", "Bearer ${server.adminApiToken}")
                .get()
                .build()
            pinnedClient(server.adminCertPin).newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error(extractError(text, resp.code))
                val arr = JSONObject(text).optJSONArray("passwords") ?: JSONArray()
                (0 until arr.length()).map { parseAccessItem(arr.getJSONObject(it)) }
            }
        }
    }

    suspend fun createPassword(
        server: ManagedVpsServer,
        label: String,
        vkHash: String,
        days: Int,
        maxDevices: Int,
    ): Result<ServerAccessItem> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject()
                .put("label", label.trim())
                .put("vk_hash", vkHash.trim())
                .put("days", days)
                .put("max_devices", maxDevices)
                .toString()
            val req = Request.Builder()
                .url("${baseUrl(server.host, server.adminPort)}/admin/passwords")
                .header("Authorization", "Bearer ${server.adminApiToken}")
                .post(payload.toRequestBody(JSON_TYPE))
                .build()
            pinnedClient(server.adminCertPin).newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error(extractError(text, resp.code))
                parseAccessItem(JSONObject(text))
            }
        }
    }

    suspend fun setDeactivated(
        server: ManagedVpsServer,
        password: String,
        deactivated: Boolean,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject()
                .put("password", password)
                .put("is_deactivated", deactivated)
                .toString()
            val req = Request.Builder()
                .url("${baseUrl(server.host, server.adminPort)}/admin/passwords/update")
                .header("Authorization", "Bearer ${server.adminApiToken}")
                .post(payload.toRequestBody(JSON_TYPE))
                .build()
            pinnedClient(server.adminCertPin).newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error(extractError(text, resp.code))
            }
        }
    }

    suspend fun unbindDevices(server: ManagedVpsServer, password: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject().put("password", password).toString()
            val req = Request.Builder()
                .url("${baseUrl(server.host, server.adminPort)}/admin/passwords/unbind")
                .header("Authorization", "Bearer ${server.adminApiToken}")
                .post(payload.toRequestBody(JSON_TYPE))
                .build()
            pinnedClient(server.adminCertPin).newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error(extractError(text, resp.code))
            }
        }
    }

    suspend fun deletePassword(server: ManagedVpsServer, password: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject().put("password", password).toString()
            val req = Request.Builder()
                .url("${baseUrl(server.host, server.adminPort)}/admin/passwords/delete")
                .header("Authorization", "Bearer ${server.adminApiToken}")
                .post(payload.toRequestBody(JSON_TYPE))
                .build()
            pinnedClient(server.adminCertPin).newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error(extractError(text, resp.code))
            }
        }
    }

    private fun parseAccessItem(o: JSONObject): ServerAccessItem {
        val devs = mutableListOf<String>()
        o.optJSONArray("device_ids")?.let { arr ->
            for (i in 0 until arr.length()) devs.add(arr.optString(i))
        }
        return ServerAccessItem(
            password = o.optString("password"),
            label = o.optString("label"),
            vkHash = o.optString("vk_hash"),
            maxDevices = o.optInt("max_devices", 1),
            deviceIds = devs,
            expiresAt = o.optLong("expires_at", 0L),
            isDeactivated = o.optBoolean("is_deactivated", false),
            downBytes = o.optLong("down_bytes", 0L),
            upBytes = o.optLong("up_bytes", 0L),
            activeDevices = o.optInt("active_devices", 0),
            configUri = o.optString("config_uri", ""),
        )
    }
}
