package com.turnplus.app.vk

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class VkUserProfile(
    val userId: String,
    val displayName: String,
)

class VkAuthExpiredException(message: String) : IllegalStateException(message)

/**
 * Клиент официальных VK OAuth / calls.start запросов без ввода пароля в приложении.
 * Токен получается только через официальный WebView OAuth VK (или обновляется по
 * существующей WebView-сессии без сохранения логина/пароля).
 */
object VkOAuthClient {

    private const val VK_CLIENT_ID = "6287487"
    private const val API_VERSION = "5.199"
    const val REDIRECT_URI = "https://oauth.vk.ru/blank.html"
    const val LEGACY_REDIRECT_URI = "https://oauth.vk.com/blank.html"

    private val apiHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    fun buildAuthorizeUrl(): String {
        val redirect = URLEncoder.encode(REDIRECT_URI, Charsets.UTF_8.name())
        return "https://oauth.vk.ru/authorize" +
            "?client_id=$VK_CLIENT_ID" +
            "&display=mobile" +
            "&redirect_uri=$redirect" +
            "&response_type=token" +
            "&scope=messages" +
            "&v=$API_VERSION"
    }

    fun extractTokenData(url: String): Pair<String, String>? {
        if (!url.contains("access_token=")) return null
        val part = when {
            url.contains('#') -> url.substringAfter('#')
            url.contains('?') -> url.substringAfter('?')
            else -> url
        }
        val params = part.split('&').mapNotNull { kv ->
            val idx = kv.indexOf('=')
            if (idx <= 0) null else kv.substring(0, idx) to kv.substring(idx + 1)
        }.toMap()
        val token = params["access_token"]?.takeIf { it.isNotBlank() } ?: return null
        val userId = params["user_id"].orEmpty()
        return token to userId
    }

    fun hasVkSessionCookies(): Boolean {
        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return false
        val domains = listOf(
            "https://vk.com",
            "https://vk.ru",
            "https://m.vk.com",
            "https://m.vk.ru",
            "https://login.vk.com",
            "https://oauth.vk.com",
            "https://id.vk.com",
            "https://id.vk.ru",
        )
        val sid = domains
            .mapNotNull { runCatching { cm.getCookie(it) }.getOrNull() }
            .joinToString(";")
            .split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("remixsid=") }
            ?.removePrefix("remixsid=")
            ?.trim()
            .orEmpty()
        return sid.length >= 8
    }

    fun clearWebViewCookies() {
        runCatching {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
        }
    }

    suspend fun fetchUserProfile(accessToken: String, fallbackUserId: String = ""): VkUserProfile =
        withContext(Dispatchers.IO) {
            val url = HttpUrl.Builder()
                .scheme("https")
                .host("api.vk.ru")
                .addPathSegments("method/users.get")
                .addQueryParameter("access_token", accessToken)
                .addQueryParameter("v", API_VERSION)
                .build()
            val body = runCatching {
                apiHttpClient.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                    resp.body?.string().orEmpty()
                }
            }.getOrNull().orEmpty()

            if (body.isNotBlank()) {
                val json = runCatching { JSONObject(body) }.getOrNull()
                val arr = json?.optJSONArray("response")
                val userObj = arr?.optJSONObject(0)
                if (userObj != null) {
                    val id = userObj.optLong("id", 0L).takeIf { it > 0 }?.toString() ?: fallbackUserId
                    val first = userObj.optString("first_name").trim()
                    val last = userObj.optString("last_name").trim()
                    val name = listOf(first, last).filter { it.isNotEmpty() }.joinToString(" ")
                        .ifBlank { if (id.isNotBlank()) "ID $id" else "Аккаунт" }
                    return@withContext VkUserProfile(userId = id, displayName = name)
                }
            }
            val fallbackName = if (fallbackUserId.isNotBlank()) "ID $fallbackUserId" else "Аккаунт"
            VkUserProfile(userId = fallbackUserId, displayName = fallbackName)
        }

    /**
     * Пытается тихо получить свежий access_token по сохранённым cookies WebView,
     * если токен отсутствует или истёк.
     */
    suspend fun tryRefreshTokenViaCookies(context: Context): Pair<String, String>? =
        withContext(Dispatchers.IO) {
            val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return@withContext null
            val cookieHeader = listOf(
                "https://oauth.vk.com",
                "https://login.vk.com",
                "https://login.vk.ru",
                "https://vk.com",
                "https://vk.ru",
                "https://m.vk.com",
                "https://m.vk.ru",
                "https://id.vk.com",
                "https://id.vk.ru",
            )
                .mapNotNull { runCatching { cm.getCookie(it) }.getOrNull() }
                .flatMap { it.split(';') }
                .map { it.trim() }
                .filter { it.contains('=') }
                .distinctBy { it.substringBefore('=') }
                .joinToString("; ")
            if (cookieHeader.isBlank()) return@withContext null

            val client = OkHttpClient.Builder()
                .followRedirects(false)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
            val ua = runCatching { WebSettings.getDefaultUserAgent(context) }.getOrDefault("Mozilla/5.0")
            var nextUrl = buildAuthorizeUrl()

            for (hop in 0 until 10) {
                val req = Request.Builder()
                    .url(nextUrl)
                    .header("Cookie", cookieHeader)
                    .header("User-Agent", ua)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .get()
                    .build()

                val stepResult = runCatching {
                    client.newCall(req).execute().use { resp ->
                        val loc = resp.header("Location").orEmpty()
                        extractTokenData(loc)?.let { return@use it to null }
                        if (loc.isNotBlank()) return@use null to loc
                        if (!resp.isSuccessful) return@use null to null
                        val html = resp.body?.string().orEmpty()
                        val href = Regex("""location\.href\s*=\s*["']([^"']+)["']""")
                            .find(html)?.groupValues?.getOrNull(1).orEmpty()
                        extractTokenData(href)?.let { return@use it to null }
                        val grantUrl = Regex("""(https://login\.vk\.(?:com|ru)/\?act=grant_access[^"'\s<]+)""")
                            .find(html)?.groupValues?.getOrNull(1)
                            ?.replace("&amp;", "&")
                            ?.replace("\\/", "/")
                        null to grantUrl
                    }
                }.getOrNull() ?: return@withContext null

                if (stepResult.first != null) return@withContext stepResult.first
                val next = stepResult.second ?: return@withContext null
                nextUrl = next
            }
            null
        }

    /**
     * Создаёт [count] настоящих конференций VK через метод calls.start
     * и возвращает список нормализованных хешей.
     */
    suspend fun createCalls(
        context: Context,
        store: VkCallPoolStore,
        count: Int,
        onProgress: (created: Int, total: Int) -> Unit = { _, _ -> },
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        val targetCount = count.coerceIn(1, 15)
        var activeToken = store.getAccessToken().orEmpty()
        if (activeToken.isBlank()) {
            val refreshed = tryRefreshTokenViaCookies(context)
            if (refreshed != null) {
                activeToken = refreshed.first
                store.updateAccessToken(activeToken)
            }
        }
        if (activeToken.isBlank()) {
            return@withContext Result.failure(VkAuthExpiredException("Сначала подключите аккаунт"))
        }

        val createdHashes = mutableListOf<String>()
        for (idx in 0 until targetCount) {
            if (idx > 0) delay(1_600)
            var result = startSingleCall(activeToken)
            if (result.isFailure && result.exceptionOrNull() is VkAuthExpiredException) {
                val refreshed = tryRefreshTokenViaCookies(context)
                if (refreshed != null) {
                    activeToken = refreshed.first
                    store.updateAccessToken(activeToken)
                    result = startSingleCall(activeToken)
                }
            }
            val hash = result.getOrElse { err ->
                if (createdHashes.isNotEmpty()) {
                    return@withContext Result.success(createdHashes)
                }
                return@withContext Result.failure(err)
            }
            createdHashes.add(hash)
            onProgress(createdHashes.size, targetCount)
        }
        Result.success(createdHashes)
    }

    private fun startSingleCall(accessToken: String): Result<String> {
        val url = HttpUrl.Builder()
            .scheme("https")
            .host("api.vk.ru")
            .addPathSegments("method/calls.start")
            .addQueryParameter("access_token", accessToken)
            .addQueryParameter("v", API_VERSION)
            .build()

        val body = runCatching {
            apiHttpClient.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                resp.body?.string().orEmpty()
            }
        }.getOrElse { err ->
            return Result.failure(IllegalStateException("Сетевая ошибка сервиса звонков: ${err.message ?: "unknown"}"))
        }

        if (body.isBlank()) {
            return Result.failure(IllegalStateException("Пустой ответ от сервиса звонков"))
        }
        val json = runCatching { JSONObject(body) }.getOrElse {
            return Result.failure(IllegalStateException("Некорректный ответ от сервиса звонков"))
        }
        if (json.has("error")) {
            val errObj = json.getJSONObject("error")
            val code = errObj.optInt("error_code", 0)
            val msg = errObj.optString("error_msg", "ошибка сервиса")
            return when (code) {
                5, 1114, 1117 -> Result.failure(
                    VkAuthExpiredException("Сессия аккаунта истекла — подключите аккаунт заново"),
                )
                9, 6, 29 -> Result.failure(
                    IllegalStateException("Сервис временно ограничил создание звонков (подождите немного)"),
                )
                14 -> Result.failure(
                    IllegalStateException("Сервис запросил капчу при создании звонка — попробуйте позже или переподключите аккаунт"),
                )
                else -> Result.failure(IllegalStateException("Ошибка сервиса ($code): $msg"))
            }
        }
        val joinLink = json.optJSONObject("response")?.optString("join_link").orEmpty()
        val hash = VkCallPoolLogic.normalizeInviteHash(joinLink)
            ?: return Result.failure(IllegalStateException("Сервис вернул некорректную ссылку на звонок"))
        return Result.success(hash)
    }
}
