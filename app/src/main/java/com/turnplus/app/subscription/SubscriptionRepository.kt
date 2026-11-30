// TURNPLUS Client — app: хранилище и обновление подписок (DataStore + OkHttp).
// Серверы подписок здесь НЕ хранятся: после успешного разбора репозиторий
// рассылает SubscriptionUpdateEvent слушателям (серверный слой / ServerRegistry).
package com.turnplus.app.subscription

import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.turnplus.app.logging.AppLogger
import com.turnplus.app.servers.GeoIpResolver
import com.turnplus.core.model.ServerEntry
import com.turnplus.core.model.countryCodeToDisplayName
import com.turnplus.core.subscription.ParsedSubscription
import com.turnplus.core.subscription.Subscription
import com.turnplus.core.subscription.SubscriptionParseException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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

/** Имя-заглушка, пока авто-название не определено (пользователь имя не задавал). */
private const val DEFAULT_FALLBACK_NAME = "Подписка"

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
 *
 * Именование подписки: имя, заданное пользователем, неприкосновенно и имеет приоритет;
 * если имя не задано — берётся явное имя из содержимого подписки (subscriptionName/groupName,
 * «#SUBSCRIBE …»), и только затем — авто-название по странам серверов. Авто-догадка никогда
 * не перезаписывает имя, пришедшее из контента или от пользователя.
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
        private fun autoNamedKey(id: String) = booleanPreferencesKey("sub_auto_named_$id")

        private const val MAX_GEO_RESOLVE_HOSTS = 6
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
     * Добавляет подписку (http/https URL для TURNPLUS / VLESS / Hysteria2) или прямой доступ
     * (`wdtt://`, `qwdtt://`, `vless://`, `hysteria2://`, список ссылок, base64, JSON)
     * и сразу выполняет первичный импорт.
     * Имя, заданное в [name], сохраняется без изменений и имеет приоритет. Если [name] пустое,
     * запись называется именем из содержимого подписки (subscriptionName/groupName, «#SUBSCRIBE …»),
     * и только если контент имени не передал — авто-именем по стране серверов (через GeoIP).
     * Для удалённых URL ошибка скачивания НЕ отменяет добавление: она записывается в lastSyncError.
     */
    suspend fun addSubscription(name: String, url: String): Subscription {
        val userProvidedName = name.trim()
        val trimmedInput = url.trim()
        if (trimmedInput.isEmpty()) {
            throw SubscriptionParseException("Вставьте ссылку подписки или ключ доступа")
        }
        val isRemoteUrl = isRemoteSubscriptionUrl(trimmedInput)
        val initialName = userProvidedName.ifEmpty { DEFAULT_FALLBACK_NAME }

        if (!isRemoteUrl) {
            val detected = withContext(Dispatchers.IO) {
                detectAndParseDetailed(trimmedInput, trimmedInput)
            }
            val enriched = enrichSubscriptionWithGeo(
                parsed = detected.parsed,
                userProvidedName = userProvidedName,
                isSingleDirectImport = detected.parsed.servers.size == 1,
            )
            val contentName = explicitContentName(enriched)
            val resolvedName = if (userProvidedName.isNotEmpty()) {
                userProvidedName
            } else {
                contentName.ifEmpty { resolveAutoSubscriptionName(enriched) }
            }
            val id = UUID.randomUUID().toString()
            dataStore.edit { prefs ->
                val ids = readIds(prefs).toMutableList()
                if (!ids.contains(id)) ids.add(id)
                prefs[idsKey()] = ids.joinToString(",")
                prefs[nameKey(id)] = resolvedName.ifEmpty { DEFAULT_FALLBACK_NAME }
                prefs[urlKey(id)] = trimmedInput
                prefs[serverCountKey(id)] = enriched.servers.size
                prefs[lastSyncAtKey(id)] = System.currentTimeMillis()
                prefs[lastSyncErrorKey(id)] = ""
                prefs[kindKey(id)] = detected.formatKey
                // Имя из контента фиксируем как стабильное (как заданное пользователем);
                // маркер «авто» остаётся только у догадки, которую можно улучшить при обновлении.
                prefs[autoNamedKey(id)] = userProvidedName.isEmpty() && contentName.isEmpty()
            }
            notifyUpdated(id, enriched)
            return getSubscriptionOnce(id)
                ?: Subscription(id = id, name = resolvedName.ifEmpty { DEFAULT_FALLBACK_NAME }, url = trimmedInput)
        }

        val id = UUID.randomUUID().toString()
        dataStore.edit { prefs ->
            val ids = readIds(prefs).toMutableList()
            if (!ids.contains(id)) ids.add(id)
            prefs[idsKey()] = ids.joinToString(",")
            prefs[nameKey(id)] = initialName
            prefs[urlKey(id)] = trimmedInput
            prefs[serverCountKey(id)] = 0
            prefs[lastSyncAtKey(id)] = 0L
            prefs[lastSyncErrorKey(id)] = ""
            prefs[kindKey(id)] = ""
            prefs[autoNamedKey(id)] = userProvidedName.isEmpty()
        }
        try {
            refreshSubscription(id)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Ошибка первичного импорта уже записана в lastSyncError.
        }
        return getSubscriptionOnce(id) ?: Subscription(id = id, name = initialName, url = trimmedInput)
    }

    /** Переименовывает подписку. */
    suspend fun renameSubscription(id: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) throw SubscriptionParseException("Имя подписки не может быть пустым")
        dataStore.edit { prefs ->
            if (id in readIds(prefs)) {
                prefs[nameKey(id)] = trimmed
                prefs.remove(autoNamedKey(id))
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
            prefs.remove(autoNamedKey(id))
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
     * Обновляет одну подписку: скачивание (или локальный переразбор для прямых ссылок)
     * → обогащение GeoIP → сохранение счётчика/времени → событие слушателям.
     *
     * Имя: заданное пользователем (или зафиксированное из контента) никогда не перезаписывается.
     * Управляемое авто-имя обновляется только в двух случаях: источник прислал явное имя
     * (заменяет догадку по странам и фиксируется) либо имя ещё не определено («Подписка»),
     * чтобы первичный импорт удалённой подписки получил авто-название.
     */
    suspend fun refreshSubscription(id: String): ParsedSubscription {
        val subscription = getSubscriptionOnce(id)
            ?: throw SubscriptionParseException("Подписка не найдена")
        try {
            val detected = fetchAndDetect(subscription)
            val prefsSnapshot = dataStore.data.first()
            val isAutoNamed = prefsSnapshot[autoNamedKey(id)] == true
            // Записи прежних версий: авто-имя по странам сохранилось без маркера «авто»
            // и застыло. Распознаём такой шаблон, чтобы поднять имя из контента.
            val isLegacyAutoName = isLegacyStaleAutoName(prefsSnapshot, subscription)
            val nameIsAuto = isAutoNamed || isLegacyAutoName
            val contentName = explicitContentName(detected.parsed)
            val enriched = enrichSubscriptionWithGeo(
                parsed = detected.parsed,
                userProvidedName = if (nameIsAuto) "" else subscription.name,
                isSingleDirectImport = !isRemoteSubscriptionUrl(subscription.url) && detected.parsed.servers.size == 1,
            )
            // Явное имя из контента приоритетнее гео-догадки; уже установленное авто-имя
            // без имени в контенте не пересчитываем — имя не должно «прыгать» при обновлениях.
            val updatedName = when {
                !nameIsAuto -> ""
                contentName.isNotEmpty() -> contentName
                subscription.name.isBlank() || subscription.name == DEFAULT_FALLBACK_NAME ->
                    resolveAutoSubscriptionName(enriched)
                else -> ""
            }
            dataStore.edit { prefs ->
                prefs[serverCountKey(id)] = enriched.servers.size
                prefs[lastSyncAtKey(id)] = System.currentTimeMillis()
                prefs[lastSyncErrorKey(id)] = ""
                prefs[kindKey(id)] = detected.formatKey
                // Имя могли изменить параллельно (переименование или другое обновление) —
                // в этом случае решение, принятое по снимку выше, уже неактуально.
                if (prefs[nameKey(id)] == subscription.name) {
                    if (updatedName.isNotEmpty() && updatedName != subscription.name) {
                        prefs[nameKey(id)] = updatedName
                    }
                    if (nameIsAuto) {
                        if (contentName.isNotEmpty()) {
                            // Имя из контента зафиксировано — дальше как заданное пользователем.
                            prefs.remove(autoNamedKey(id))
                        } else {
                            // Догадка (по странам) остаётся управляемой: если провайдер позже
                            // пришлёт явное имя, обновление его подхватит.
                            prefs[autoNamedKey(id)] = true
                        }
                    }
                }
            }
            notifyUpdated(id, enriched)
            return enriched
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
     * Обновляет все удалённые http(s)-подписки, чей lastSyncAt старше [intervalMs]
     * (или никогда не обновлявшиеся). Локальные прямые ключи пропускаются.
     *
     * Дополнительно принудительно обновляет записи прежних версий с застывшим авто-именем
     * по странам: одно обновление поднимает имя из содержимого подписки, после чего
     * запись получает маркер авто-имени и больше не требует принудительного обновления.
     */
    suspend fun autoRefreshIfDue(now: Long, intervalMs: Long) {
        val prefsSnapshot = dataStore.data.first()
        val dueIds = subscriptions().first()
            .filter {
                isRemoteSubscriptionUrl(it.url) && (
                    it.lastSyncAt == 0L ||
                        now - it.lastSyncAt >= intervalMs ||
                        isLegacyStaleAutoName(prefsSnapshot, it)
                    )
            }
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

    /**
     * Признак записи прежних версий: авто-имя по странам сохранено без маркера «авто»
     * и застыло. Такое имя можно один раз обновить из содержимого подписки.
     */
    private fun isLegacyStaleAutoName(prefs: Preferences, subscription: Subscription): Boolean =
        !prefs.contains(autoNamedKey(subscription.id)) &&
            looksLikeAutoCountryTitle(subscription.name)

    /** Скачивание (или локальный разбор для wdtt://, qwdtt://, vless:// и т.п.) + авто-детект формата. */
    private suspend fun fetchAndDetect(subscription: Subscription): DetectedSubscription =
        withContext(Dispatchers.IO) {
            val url = subscription.url.trim()
            if (url.isEmpty()) {
                throw SubscriptionParseException("У подписки нет адреса обновления (URL пуст)")
            }
            if (!isRemoteSubscriptionUrl(url)) {
                return@withContext detectAndParseDetailed(url, url)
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

internal fun isRemoteSubscriptionUrl(input: String): Boolean {
    val trimmed = input.trim()
    return trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
}

internal fun extractServerHost(entry: ServerEntry): String = when (entry) {
    is ServerEntry.Wdtt -> GeoIpResolver.extractHost(entry.server.peer)
    is ServerEntry.Universal -> GeoIpResolver.extractHost(entry.server.host)
}

internal fun isPlaceholderServerName(entry: ServerEntry): Boolean {
    val name = entry.displayName.trim()
    if (name.isEmpty()) return true
    return name.startsWith("WDTT ") ||
        name.startsWith("VLESS ") ||
        name.startsWith("Hysteria2 ")
}

/**
 * Имя, которое придумал сам парсер (а не источник подписки): «Импорт», «Подписка»,
 * «WDTT <host>», «VLESS <host>», «Hysteria2 <host>». Такое имя нельзя считать
 * названием подписки — его можно заменить авто-названием по странам.
 */
private fun isGeneratedSubscriptionName(name: String): Boolean {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return true
    if (trimmed == DEFAULT_SUBSCRIPTION_NAME) return true
    if (trimmed == DEFAULT_FALLBACK_NAME) return true
    return trimmed.startsWith("WDTT ") ||
        trimmed.startsWith("VLESS ") ||
        trimmed.startsWith("Hysteria2 ")
}

/**
 * Явное имя подписки из содержимого: `subscriptionName`/`groupName` JSON,
 * «#SUBSCRIBE <имя>» списка ссылок, `name=` ссылки `qwdtt://config`.
 * Пустая строка — источник имени не передал (тогда допустима авто-догадка по странам).
 */
internal fun explicitContentName(parsed: ParsedSubscription): String {
    val name = parsed.name.trim()
    return if (isGeneratedSubscriptionName(name)) "" else name
}

/** Локализованные (ru) названия всех стран ISO-3166 — для распознавания авто-имени по странам. */
private val countryDisplayNames: Set<String> by lazy {
    ('A'..'Z').flatMap { first ->
        ('A'..'Z').map { second -> countryCodeToDisplayName("$first$second") }
    }.filter { it.isNotEmpty() }.toSet()
}

/**
 * Похоже ли имя на авто-название по странам: «Германия, Финляндия», «Германия, Финляндия (+1)».
 * Нужно для починки подписок прежних версий: там авто-имя по странам записывалось без маркера
 * «имя автоматическое» и застывало, поэтому отличить его от заданного пользователем можно только
 * по шаблону. Считаем авто-именем только склейку из двух стран — ввести такое имя вручную
 * практически невозможно; одиночное название страны не трогаем (его мог задать пользователь).
 */
internal fun looksLikeAutoCountryTitle(name: String): Boolean {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return false
    val withoutTail = trimmed.replace(Regex("""\s*\(\+\d+\)$"""), "").trim()
    val parts = withoutTail.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    if (parts.size != 2) return false
    return parts.all { it in countryDisplayNames }
}

internal fun formatCountriesTitle(countryCodes: List<String>): String {
    val names = countryCodes
        .mapNotNull { code ->
            val clean = code.trim().uppercase()
            if (clean.length != 2) null
            else countryCodeToDisplayName(clean).ifEmpty { clean }
        }
        .distinct()
    return when {
        names.isEmpty() -> ""
        names.size == 1 -> names[0]
        names.size == 2 -> "${names[0]}, ${names[1]}"
        else -> "${names[0]}, ${names[1]} (+${names.size - 2})"
    }
}

/**
 * Имя для подписки, добавленной без имени пользователя.
 * Приоритет: явное имя из содержимого (subscriptionName/groupName/#SUBSCRIBE) → авто-название
 * по странам серверов → имя первого сервера. Имя из контента важнее гео-догадки: провайдер
 * задаёт его осознанно, и «Германия, Финляндия (+1)» не должно затирать бренд подписки.
 */
internal fun resolveAutoSubscriptionName(parsed: ParsedSubscription): String {
    explicitContentName(parsed).takeIf { it.isNotEmpty() }?.let { return it }
    val countryTitle = formatCountriesTitle(parsed.servers.map { it.countryCode })
    if (countryTitle.isNotEmpty()) return countryTitle
    return parsed.servers.firstOrNull()?.displayName?.takeIf { it.isNotBlank() } ?: ""
}

internal suspend fun enrichSubscriptionWithGeo(
    parsed: ParsedSubscription,
    userProvidedName: String = "",
    isSingleDirectImport: Boolean = false,
    geoLookup: suspend (String) -> String = { host -> GeoIpResolver.resolveCountryCode(host) },
): ParsedSubscription = coroutineScope {
    val hostsToResolve = parsed.servers
        .filter { it.countryCode.isBlank() }
        .map { extractServerHost(it).lowercase() }
        .filter { it.isNotEmpty() }
        .distinct()
        .take(6)

    val hostCountries = if (hostsToResolve.isEmpty()) {
        emptyMap()
    } else {
        hostsToResolve.map { host ->
            async(Dispatchers.IO) { host to runCatching { geoLookup(host) }.getOrDefault("") }
        }.awaitAll().toMap()
    }

    val updatedServers = parsed.servers.map { entry ->
        val host = extractServerHost(entry).lowercase()
        val resolvedCc = entry.countryCode.ifBlank { hostCountries[host].orEmpty() }.uppercase()
        val countryDisplay = if (resolvedCc.length == 2) countryCodeToDisplayName(resolvedCc) else ""
        val nextName = when {
            isSingleDirectImport && userProvidedName.isNotBlank() -> userProvidedName
            userProvidedName.isBlank() && isPlaceholderServerName(entry) && countryDisplay.isNotEmpty() -> countryDisplay
            else -> entry.displayName
        }
        when (entry) {
            is ServerEntry.Wdtt -> ServerEntry.Wdtt(
                entry.server.copy(
                    name = nextName,
                    countryCode = resolvedCc,
                ),
            )
            is ServerEntry.Universal -> ServerEntry.Universal(
                entry.server.copy(
                    name = nextName,
                    countryCode = resolvedCc,
                ),
            )
        }
    }
    parsed.copy(servers = updatedServers)
}
