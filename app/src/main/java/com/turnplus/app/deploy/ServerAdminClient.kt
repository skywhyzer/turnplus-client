// TURNPLUS Client — app: HTTPS клиент для Admin API движка turnplus-server (с TLS certificate pinning).
package com.turnplus.app.deploy

import android.util.Base64
import com.turnplus.app.logging.AppLogger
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

/**
 * Провайдер аварийного (третьего уровня) канала до агента сервера.
 * Выставляется UI/tunnel-слоем; реализация поднимает кратковременный VK TURN-туннель
 * до конкретного сервера и возвращает его внутренний адрес (10.66.66.1 / 10.70.66.1) либо null.
 */
fun interface EmergencyTunnelProvider {
    /** Поднять кратковременный канал до сервера и вернуть внутренний хост (10.66.66.1/10.70.66.1) или null. */
    suspend fun openTemporaryTunnel(server: ManagedVpsServer): String?
}

/** Клиент для HTTPS Admin API движка turnplus-server с проверкой SHA-256 отпечатка TLS-сертификата. */
object ServerAdminClient {

    private const val SOURCE = "AgentApi"
    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
    private val clients = ConcurrentHashMap<String, OkHttpClient>()

    /**
     * Аварийный канал до агента (уровень 3): выставляется UI/tunnel-слоем.
     * Если не задан, маршрут [AgentRouteKind.EMERGENCY_VK] недоступен.
     */
    @Volatile
    var emergencyTunnelProvider: EmergencyTunnelProvider? = null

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

    // -------------------------------------------------------------------------------------------
    // API агента turnplus-agent (сервер 0.4.0+): HTTPS на server.agentPort, Bearer server.agentToken,
    // TLS-пин server.agentCertPin. Транспорт 3-уровневый: TUNNEL → DIRECT → EMERGENCY_VK.
    // -------------------------------------------------------------------------------------------

    /** GET /admin/services — состояние сервисов, режим и текущая задача. */
    suspend fun agentServices(server: ManagedVpsServer, ctx: AgentCallContext): Result<AgentServicesInfo> =
        agentCall(server, ctx, "GET", "/admin/services").mapCatching { parseAgentServicesInfo(JSONObject(it)) }

    /**
     * POST /admin/services/{name}/{action}.
     * name: "turnplus-server" | "sing-box"; action: start | stop | restart | enable | disable.
     */
    suspend fun agentServiceAction(
        server: ManagedVpsServer,
        ctx: AgentCallContext,
        name: String,
        action: String,
    ): Result<Unit> = runCatching {
        val path = "/admin/services/${pathSegment(name, "имя сервиса")}/${pathSegment(action, "действие")}"
        agentCall(server, ctx, "POST", path, JSONObject()).getOrThrow()
        Unit
    }

    /** GET /admin/services/{name}/logs?limit=N — текст логов сервиса (JSON {"logs":...} разворачивается). */
    suspend fun agentServiceLogs(
        server: ManagedVpsServer,
        ctx: AgentCallContext,
        name: String,
        limit: Int = 50,
    ): Result<String> = runCatching {
        val safeLimit = limit.coerceAtLeast(0)
        val path = "/admin/services/${pathSegment(name, "имя сервиса")}/logs?limit=$safeLimit"
        extractLogsText(agentCall(server, ctx, "GET", path).getOrThrow())
    }

    /** POST /admin/modules/{module}/install (202) — установка модуля: "turnplus" | "reality". */
    suspend fun agentInstallModule(
        server: ManagedVpsServer,
        ctx: AgentCallContext,
        module: String,
    ): Result<Unit> = runCatching {
        val path = "/admin/modules/${pathSegment(module, "модуль")}/install"
        agentCall(server, ctx, "POST", path, JSONObject()).getOrThrow()
        Unit
    }

    /** GET /admin/reality — состояние Reality-модуля. */
    suspend fun agentRealityInfo(server: ManagedVpsServer, ctx: AgentCallContext): Result<AgentRealityInfo> =
        agentCall(server, ctx, "GET", "/admin/reality").mapCatching { parseAgentRealityInfo(JSONObject(it)) }

    /**
     * POST /admin/reality/rotate-sni: {"auto":true} при manualSni = null/пусто, иначе {"sni":manualSni}.
     * Отдельный увеличенный read-таймаут: авто-ротация пробит с VPS короткий список кандидатов
     * (24 хоста) и может занять больше стандартных 10 секунд.
     */
    suspend fun agentRotateSni(
        server: ManagedVpsServer,
        ctx: AgentCallContext,
        manualSni: String? = null,
    ): Result<AgentRotateResult> {
        val sni = manualSni?.trim().orEmpty()
        val payload = if (sni.isEmpty()) JSONObject().put("auto", true) else JSONObject().put("sni", sni)
        return agentCall(server, ctx, "POST", "/admin/reality/rotate-sni", payload, longRead = true)
            .mapCatching { parseAgentRotateResult(JSONObject(it)) }
    }

    /** GET /admin/updates — доступные обновления компонентов. */
    suspend fun agentUpdates(server: ManagedVpsServer, ctx: AgentCallContext): Result<AgentUpdatesInfo> =
        agentCall(server, ctx, "GET", "/admin/updates").mapCatching { parseAgentUpdatesInfo(JSONObject(it)) }

    /** POST /admin/updates/{target} (202) — target: "turnplus-server" | "sing-box". */
    suspend fun agentStartUpdate(
        server: ManagedVpsServer,
        ctx: AgentCallContext,
        target: String,
    ): Result<Unit> = runCatching {
        val path = "/admin/updates/${pathSegment(target, "цель обновления")}"
        agentCall(server, ctx, "POST", path, JSONObject()).getOrThrow()
        Unit
    }

    /** POST /admin/access {"label","days"} — выдать унифицированный доступ. days<=0 сервер сам трактует как 30. */
    suspend fun agentCreateAccess(
        server: ManagedVpsServer,
        ctx: AgentCallContext,
        label: String,
        days: Int,
    ): Result<UnifiedAccessItem> {
        val payload = JSONObject()
            .put("label", label.trim())
            .put("days", days)
        return agentCall(server, ctx, "POST", "/admin/access", payload)
            .mapCatching { parseUnifiedAccessItem(JSONObject(it)) }
    }

    /** GET /admin/access — список унифицированных доступов. */
    suspend fun agentListAccess(
        server: ManagedVpsServer,
        ctx: AgentCallContext,
    ): Result<List<UnifiedAccessItem>> =
        agentCall(server, ctx, "GET", "/admin/access").mapCatching { parseUnifiedAccessList(JSONObject(it)) }

    /** DELETE /admin/access/{id} — отозвать доступ. */
    suspend fun agentDeleteAccess(
        server: ManagedVpsServer,
        ctx: AgentCallContext,
        id: String,
    ): Result<Unit> = runCatching {
        val path = "/admin/access/${pathSegment(id, "id доступа")}"
        agentCall(server, ctx, "DELETE", path).getOrThrow()
        Unit
    }

    /**
     * Общий вызов агента: идёт по маршрутам [AgentRoutePlanner.plan] и возвращает тело первого успешного
     * ответа. Ошибка маршрута — пробуем следующий; если упали все — failure с последней ошибкой.
     */
    private suspend fun agentCall(
        server: ManagedVpsServer,
        ctx: AgentCallContext,
        method: String,
        path: String,
        body: JSONObject? = null,
        longRead: Boolean = false,
    ): Result<String> = withContext(Dispatchers.IO) {
        val routes = AgentRoutePlanner.plan(server, ctx)
        if (routes.isEmpty()) {
            return@withContext Result.failure(
                IllegalStateException(
                    "Агент управления не установлен на сервере. Выполните деплой сервера версии " +
                        "${ManagedVpsServer.BUNDLED_SERVER_VERSION} или новее.",
                ),
            )
        }
        var lastError: Throwable? = null
        for (route in routes) {
            val attempt = runCatching {
                val host = resolveRouteHost(server, route)
                val client = if (longRead) {
                    pinnedClient(server.agentCertPin).newBuilder()
                        .readTimeout(30, TimeUnit.SECONDS)
                        .build()
                } else {
                    pinnedClient(server.agentCertPin)
                }
                executeAgentRequest(
                    client = client,
                    base = baseUrl(host, server.agentPort),
                    token = server.agentToken,
                    method = method,
                    path = path,
                    body = body,
                )
            }
            attempt.getOrNull()?.let { return@withContext Result.success(it) }
            val error = attempt.exceptionOrNull()
            lastError = error
            AppLogger.debug(SOURCE, "Маршрут ${route.kind} (${route.host}) не сработал: ${error?.message}")
        }
        Result.failure(lastError ?: IllegalStateException("Не удалось связаться с агентом сервера"))
    }

    /** Для EMERGENCY_VK поднимает аварийный канал через провайдера и возвращает внутренний адрес. */
    private suspend fun resolveRouteHost(server: ManagedVpsServer, route: AgentRoute): String {
        if (route.kind != AgentRouteKind.EMERGENCY_VK) return route.host
        val provider = emergencyTunnelProvider
            ?: error("Аварийный VK-туннель недоступен: провайдер не подключён")
        val inner = provider.openTemporaryTunnel(server)
            ?: error("Не удалось поднять аварийный VK-туннель до ${server.host}")
        val clean = inner.trim()
        require(clean.isNotEmpty()) { "Аварийный VK-туннель вернул пустой внутренний адрес" }
        return clean
    }

    /** Выполняет один HTTPS-запрос к агенту; возвращает тело ответа либо бросает ошибку с текстом сервера. */
    private fun executeAgentRequest(
        client: OkHttpClient,
        base: String,
        token: String,
        method: String,
        path: String,
        body: JSONObject?,
    ): String {
        val builder = Request.Builder()
            .url(base + path)
            .header("Authorization", "Bearer $token")
        when (method.uppercase()) {
            "GET" -> builder.get()
            "POST" -> builder.post((body ?: JSONObject()).toString().toRequestBody(JSON_TYPE))
            "DELETE" -> if (body == null) builder.delete() else builder.delete(body.toString().toRequestBody(JSON_TYPE))
            else -> builder.method(method.uppercase(), body?.toString()?.toRequestBody(JSON_TYPE))
        }
        client.newCall(builder.build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error(extractError(text, resp.code))
            return text
        }
    }

    /** Проверяет сегмент пути (имя сервиса/модуля/target/id), чтобы не собрать мусорный URL. */
    private fun pathSegment(raw: String, what: String): String {
        val clean = raw.trim()
        require(clean.isNotEmpty()) { "Не указано: $what" }
        require(clean.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }) {
            "Недопустимое значение ($what): $raw"
        }
        return clean
    }

    /** Разворачивает ответ логов: {"logs":"..."} / {"logs":[...]} → текст, иначе возвращает тело как есть. */
    private fun extractLogsText(raw: String): String {
        if (raw.isBlank()) return ""
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return raw
        val logs = json.opt("logs")
        return when (logs) {
            is JSONArray -> (0 until logs.length()).joinToString("\n") { logs.optString(it) }
            is String -> logs
            else -> raw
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
