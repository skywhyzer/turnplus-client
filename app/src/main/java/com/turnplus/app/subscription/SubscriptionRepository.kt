// TURNPLUS Client — app: хранилище и обновление подписок (DataStore + OkHttp).
// Серверы подписок здесь НЕ хранятся: после успешного разбора репозиторий
// рассылает SubscriptionUpdateEvent слушателям (серверный слой / ServerRegistry).
package com.turnplus.app.subscription

import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.turnplus.app.logging.AppLogger
import com.turnplus.core.subscription.ParsedSubscription
import com.turnplus.core.subscription.Subscription
import com.turnplus.core.subscription.SubscriptionParseException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** DataStore подписок (паттерн по образцу ProfilesStore из qWDTT). */
private val Context.subscriptionsDataStore by preferencesDataStore("subscriptions")

/** Событие успешного обновления подписки — слушатели синхронизируют свои серверы. */
data class SubscriptionUpdateEvent(
    val subscriptionId: String,
    val parsed: ParsedSubscription,
)

/**
 * Слушатель обновлений (реализует серверный слой / ServerRegistry):
 * приводят серверы с subscriptionId == subscriptionId в соответствие
 * с [parsed.servers] (создают/обновляют/удаляют свои записи).
 */
interface SubscriptionUpdateListener {
    suspend fun onSubscriptionUpdated(subscriptionId: String, parsed: ParsedSubscription)
    suspend fun onSubscriptionRemoved(subscriptionId: String) {}
}

/**
 * Репозиторий подписок: хранение метаданных (DataStore), скачивание (OkHttp),
 * разбор (detectAndParse) и рассылка результатов. Серверы хранит ServerRegistry —
 * здесь только события.
 */
class SubscriptionRepository(context: Context) {

    companion object {
        private const val IDS_KEY = "subscriptions_ids"

        private fun idsKey(): Preferences.Key<String> = stringPreferencesKey(IDS_KEY)
        private fun nameKey(id: String) = stringPreferencesKey("sub_name_$id")
        private fun urlKey(id: String) = stringPreferencesKey("sub_url_$id")
        private fun serverCountKey(id: String) = intPreferencesKey("sub_server_count_$id")
        private fun lastSyncAtKey(id: String) = longPreferencesKey("sub_last_sync_at_$id")
        private fun lastSyncErrorKey(id: String) = stringPreferencesKey("sub_last_sync_error_$id")
        private fun kindKey(id: String) = stringPreferencesKey("sub_kind_$id")

        private const val USER_AGENT = "TURNPLUS-Subscription/1.0"
        private const val FALLBACK_UNIVERSAL_UA = "v2rayNG/1.9.16"
        private const val HTTP_TIMEOUT_SECONDS = 20L
        private const val DEVICE_PREFS = "turnplus_device"
        private const val KEY_FALLBACK_HWID = "fallback_hwid"
        private const val MAX_HWID_LEN = 36

        private val sharedUpdateEvents = MutableSharedFlow<SubscriptionUpdateEvent>(extraBufferCapacity = 16)
        private val sharedListeners = CopyOnWriteArrayList<SubscriptionUpdateListener>()
    }

    private val appContext = context.applicationContext
    private val dataStore = appContext.subscriptionsDataStore
    private val deviceHwid: String by lazy { resolveDeviceHwid(appContext) }
    private val deviceOsVersion: String by lazy {
        sanitizeHeaderValue(Build.VERSION.RELEASE?.takeIf { it.isNotBlank() } ?: Build.VERSION.SDK_INT.toString())
    }
    private val deviceModel: String by lazy {
        sanitizeHeaderValue("${Build.MANUFACTURER} ${Build.MODEL}".trim()).ifEmpty { "Android" }
    }

    /** Один клиент на репозиторий; таймауты по контракту — 20 секунд. */
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    /** Поток событий успешных обновлений (для UI и серверного слоя). */
    val updateEvents: SharedFlow<SubscriptionUpdateEvent> = sharedUpdateEvents.asSharedFlow()

    /** Регистрирует слушателя обновлений (дубль игнорируется). */
    fun addListener(listener: SubscriptionUpdateListener) {
        sharedListeners.addIfAbsent(listener)
    }

    fun removeListener(listener: SubscriptionUpdateListener) {
        sharedListeners.remove(listener)
    }

    /** Текущие подписки (реактивный список для UI). */
    fun subscriptions(): Flow<List<Subscription>> = dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs -> readSubscriptions(prefs) }

    /** Разовое чтение подписки; null — не существует. */
    suspend fun getSubscriptionOnce(id: String): Subscription? {
        val prefs = dataStore.data.first()
        return readSubscription(prefs, id)
    }

    /**
     * Добавляет подписку и сразу выполняет первичный импорт
     * (скачивание + разбор + событие слушателям).
     * Ошибка первичного импорта НЕ отменяет добавление: она записывается
     * в lastSyncError, а serverCount появится после первого успешного обновления.
     */
    suspend fun addSubscription(name: String, url: String): Subscription {
        val trimmedName = name.trim().ifEmpty { "Подписка" }
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) {
            throw SubscriptionParseException("Укажите адрес подписки (URL)")
        }
        if (!trimmedUrl.startsWith("http://", ignoreCase = true) &&
            !trimmedUrl.startsWith("https://", ignoreCase = true)
        ) {
            throw SubscriptionParseException("Адрес подписки должен начинаться с http:// или https://")
        }
        val id = UUID.randomUUID().toString()
        dataStore.edit { prefs ->
            val ids = readIds(prefs).toMutableList()
            if (!ids.contains(id)) ids.add(id)
            prefs[idsKey()] = ids.joinToString(",")
            prefs[nameKey(id)] = trimmedName
            prefs[urlKey(id)] = trimmedUrl
            prefs[serverCountKey(id)] = 0
            prefs[lastSyncAtKey(id)] = 0L
            prefs[lastSyncErrorKey(id)] = ""
            prefs[kindKey(id)] = ""
        }
        try {
            refreshSubscription(id)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Ошибка первичного импорта уже записана в lastSyncError.
        }
        return getSubscriptionOnce(id) ?: Subscription(id = id, name = trimmedName, url = trimmedUrl)
    }

    /** Переименовывает подписку. */
    suspend fun renameSubscription(id: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) throw SubscriptionParseException("Имя подписки не может быть пустым")
        dataStore.edit { prefs ->
            if (id in readIds(prefs)) {
                prefs[nameKey(id)] = trimmed
            }
        }
    }

    /** Удаляет подписку и уведомляет слушателей для очистки её серверов. */
    suspend fun removeSubscription(id: String) {
        dataStore.edit { prefs ->
            val ids = readIds(prefs).toMutableList()
            ids.remove(id)
            prefs[idsKey()] = ids.joinToString(",")
            prefs.remove(nameKey(id))
            prefs.remove(urlKey(id))
            prefs.remove(serverCountKey(id))
            prefs.remove(lastSyncAtKey(id))
            prefs.remove(lastSyncErrorKey(id))
            prefs.remove(kindKey(id))
        }
        for (listener in sharedListeners) {
            try {
                listener.onSubscriptionRemoved(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Обновляет одну подписку: скачивание → разбор → сохранение счётчика/времени
     * → событие слушателям. При ошибке serverCount/lastSyncAt НЕ меняются
     * (последняя рабочая конфигурация серверов остаётся у слушателя),
     * текст ошибки пишется в lastSyncError, а исключение пробрасывается наверх.
     */
    suspend fun refreshSubscription(id: String): ParsedSubscription {
        val subscription = getSubscriptionOnce(id)
            ?: throw SubscriptionParseException("Подписка не найдена")
        try {
            val detected = fetchAndDetect(subscription)
            val parsed = detected.parsed
            dataStore.edit { prefs ->
                prefs[serverCountKey(id)] = parsed.servers.size
                prefs[lastSyncAtKey(id)] = System.currentTimeMillis()
                prefs[lastSyncErrorKey(id)] = ""
                prefs[kindKey(id)] = detected.formatKey
            }
            notifyUpdated(id, parsed)
            return parsed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Фиксируем текст ошибки; счётчик и время последнего успеха не трогаем.
            val message = e.message?.takeIf { it.isNotBlank() } ?: "Неизвестная ошибка обновления"
            try {
                dataStore.edit { prefs -> prefs[lastSyncErrorKey(id)] = message }
            } catch (storageError: CancellationException) {
                throw storageError
            } catch (_: Exception) {
                // Не смогли записать текст ошибки — пробрасываем исходную причину.
            }
            throw e
        }
    }

    /**
     * Скачивает и разбирает содержимое подписки: OkHttp GET c фиксированным
     * User-Agent; HTML-ответ повторяется один раз с format=json.
     */
    suspend fun fetchAndParse(subscription: Subscription): ParsedSubscription =
        fetchAndDetect(subscription).parsed

    /**
     * Обновляет все подписки, чей lastSyncAt старше [intervalMs]
     * (или никогда не обновлявшиеся). Подписки с пустым URL пропускаются.
     * Ошибки одиночных обновлений не прерывают цикл: текст каждой уже записан
     * в её lastSyncError.
     */
    suspend fun autoRefreshIfDue(now: Long, intervalMs: Long) {
        val dueIds = subscriptions().first()
            .filter { it.url.isNotBlank() && (it.lastSyncAt == 0L || now - it.lastSyncAt >= intervalMs) }
            .map { it.id }
        for (id in dueIds) {
            try {
                refreshSubscription(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Ошибка зафиксирована в lastSyncError — идём дальше.
            }
        }
    }

    // -----------------------------------------------------------------------
    // Внутреннее
    // -----------------------------------------------------------------------

    /** Скачивание + авто-детект формата; всё в IO-диспетчере. */
    private suspend fun fetchAndDetect(subscription: Subscription): DetectedSubscription =
        withContext(Dispatchers.IO) {
            val url = subscription.url.trim()
            if (url.isEmpty()) {
                throw SubscriptionParseException("У подписки нет адреса обновления (URL пуст)")
            }
            if (!url.startsWith("http://", ignoreCase = true) &&
                !url.startsWith("https://", ignoreCase = true)
            ) {
                throw SubscriptionParseException("Адрес подписки должен начинаться с http:// или https://")
            }
            try {
                var body = httpGet(url, USER_AGENT)
                // Если панель отдала HTML (например, Remnawave при неизвестном UA
                // или TURNPLUS-панель без ?format=json) — пробуем совместимый UA,
                // а затем ?format=json.
                if (isHtmlPage(body)) {
                    val fallbackBody = httpGet(url, FALLBACK_UNIVERSAL_UA)
                    body = if (!isHtmlPage(fallbackBody)) {
                        fallbackBody
                    } else if (!url.contains("format=")) {
                        httpGet(withJsonFormatParam(url), USER_AGENT)
                    } else {
                        fallbackBody
                    }
                    if (isHtmlPage(body)) {
                        throw SubscriptionParseException(
                            "Получена HTML-страница вместо подписки (проверьте формат ссылки)"
                        )
                    }
                }
                detectAndParseDetailed(body, url)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                throw SubscriptionParseException("Не удалось скачать подписку: ${e.message ?: "сетевая ошибка"}")
            } catch (e: IllegalArgumentException) {
                throw SubscriptionParseException("Некорректный адрес подписки (URL)")
            }
        }

    /** GET с User-Agent и HWID-заголовками (x-hwid / x-device-os / x-ver-os / x-device-model). */
    private fun httpGet(url: String, userAgent: String): String {
        AppLogger.debug(
            "subs",
            "GET подписки: ua=$userAgent, x-hwid=${deviceHwid.take(4)}…, os=Android $deviceOsVersion, model=$deviceModel",
        )
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("x-hwid", deviceHwid)
            .header("x-device-os", "Android")
            .header("x-ver-os", deviceOsVersion)
            .header("x-device-model", deviceModel)
            .get()
            .build()
        httpClient.newCall(request).execute().use { response ->
            val code = response.code
            val body = response.body?.string().orEmpty()
            if (code !in 200..299) {
                throw when (code) {
                    404 -> SubscriptionParseException("Подписка не найдена на сервере (HTTP 404)")
                    401, 403 -> SubscriptionParseException("Нет доступа к подписке (HTTP $code)")
                    in 500..599 -> SubscriptionParseException("Ошибка на сервере подписки (HTTP $code)")
                    else -> SubscriptionParseException("Сервер подписки вернул HTTP $code")
                }
            }
            return body
        }
    }

    /** Стабильный HWID устройства (до 36 символов): ANDROID_ID или сохранённый UUID. */
    private fun resolveDeviceHwid(context: Context): String {
        val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            ?.trim()
            ?.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            ?.take(MAX_HWID_LEN)
            .orEmpty()
        if (androidId.isNotEmpty()) return androidId

        val prefs = context.getSharedPreferences(DEVICE_PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_FALLBACK_HWID, null)?.takeIf { it.isNotBlank() }
        if (existing != null) return existing
        val generated = UUID.randomUUID().toString().replace("-", "").take(MAX_HWID_LEN)
        prefs.edit().putString(KEY_FALLBACK_HWID, generated).apply()
        return generated
    }

    /** Убирает не-ASCII и управляющие символы, чтобы OkHttp не отклонял заголовок. */
    private fun sanitizeHeaderValue(raw: String): String =
        raw.filter { it in '\u0020'..'\u007E' }.trim()

    /** Добавляет format=json к URL (через ? или &); если format уже есть — не меняет. */
    private fun withJsonFormatParam(url: String): String =
        if (url.contains("format=")) url
        else if (url.contains('?')) "$url&format=json"
        else "$url?format=json"

    private fun isHtmlPage(body: String): Boolean {
        val lower = body.trimStart().lowercase().take(20)
        return lower.startsWith("<!doctype") || lower.startsWith("<html")
    }

    /** Рассылает событие: SharedFlow + прямые слушатели. */
    private suspend fun notifyUpdated(id: String, parsed: ParsedSubscription) {
        sharedUpdateEvents.emit(SubscriptionUpdateEvent(id, parsed))
        for (listener in sharedListeners) {
            try {
                listener.onSubscriptionUpdated(id, parsed)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Ошибка слушателя не должна ломать обновление подписки
                // (слушатель сам пишет диагностику в свои логи).
            }
        }
    }

    private fun readSubscriptions(prefs: Preferences): List<Subscription> {
        val ids = readIds(prefs)
        if (ids.isEmpty()) return emptyList()
        return ids.mapNotNull { id -> readSubscription(prefs, id) }
    }

    private fun readSubscription(prefs: Preferences, id: String): Subscription? {
        val name = prefs[nameKey(id)] ?: return null
        return Subscription(
            id = id,
            name = name,
            url = prefs[urlKey(id)] ?: "",
            kindLabel = prefs[kindKey(id)] ?: "",
            serverCount = prefs[serverCountKey(id)] ?: 0,
            lastSyncAt = prefs[lastSyncAtKey(id)] ?: 0L,
            lastSyncError = prefs[lastSyncErrorKey(id)] ?: "",
        )
    }

    private fun readIds(prefs: Preferences): List<String> =
        (prefs[idsKey()] ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
}
