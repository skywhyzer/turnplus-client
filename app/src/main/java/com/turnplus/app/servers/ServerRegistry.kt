// TURNPLUS Client — app: реестр серверов (WDTT + Universal) в DataStore.
// Паттерн хранения как в qWDTT ServersStore: CSV-список id (wdtt_ids /
// proxy_ids) + построчные ключи "<type>_<field>_<id>". Секреты (password,
// diagKey, proxy secret) шифруются SecureStringStore (AndroidKeyStore
// AES-GCM); legacy plaintext-значения мигрируются при создании реестра
// по qWDTT SettingsStore-паттерну (readSecret/putSecret/migrateSecret).
package com.turnplus.app.servers

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.turnplus.core.engine.LatencyResult
import com.turnplus.core.engine.TestOutcome
import com.turnplus.core.model.ProxyProtocol
import com.turnplus.core.model.ProxySpec
import com.turnplus.core.model.ServerEntry
import com.turnplus.core.model.WdttServer
import com.turnplus.core.security.SecureStringStore
import com.turnplus.core.subscription.ParsedSubscription
import com.turnplus.core.subscription.SubscriptionUpdateListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

private val Context.turnplusServersDataStore by preferencesDataStore(name = "turnplus_servers")

/**
 * Хранилище серверов обоих типов в DataStore("turnplus_servers").
 *
 * Ключи: wdtt_ids / proxy_ids — CSV списка id; поля сервера —
 * wdtt_<field>_<id> и proxy_<field>_<id>; секреты — wdtt_pass_<id>,
 * wdtt_dk_<id>, proxy_secret_<id> (только зашифрованные значения,
 * формат SecureStringStore "v1:<b64iv>:<b64ct>").
 *
 * Реализует [SubscriptionUpdateListener]: SubscriptionRepository после
 * успешного разбора подписки вызывает [onSubscriptionUpdated], и реестр
 * атомарно заменяет серверы этой подписки (ручные серверы с
 * subscriptionId == null не затрагиваются).
 */
class ServerRegistry(context: Context) : SubscriptionUpdateListener {

    companion object {
        private const val WDTT_IDS = "wdtt_ids"
        private const val PROXY_IDS = "proxy_ids"

        /** Формат SecureStringStore — для распознавания legacy plaintext. */
        private const val SECURE_PREFIX = "v1:"

        private val wdttIdsKey = stringPreferencesKey(WDTT_IDS)
        private val proxyIdsKey = stringPreferencesKey(PROXY_IDS)

        // ═══ Поля WdttServer ═══
        private fun wdttNameKey(id: String) = stringPreferencesKey("wdtt_name_$id")
        private fun wdttPeerKey(id: String) = stringPreferencesKey("wdtt_peer_$id")
        private fun wdttHashesKey(id: String) = stringPreferencesKey("wdtt_hashes_$id")
        private fun wdttWorkersKey(id: String) = intPreferencesKey("wdtt_workers_$id")
        private fun wdttPortKey(id: String) = intPreferencesKey("wdtt_port_$id")
        private fun wdttPassKey(id: String) = stringPreferencesKey("wdtt_pass_$id")
        private fun wdttDkKey(id: String) = stringPreferencesKey("wdtt_dk_$id")
        private fun wdttRawKey(id: String) = intPreferencesKey("wdtt_raw_$id")
        private fun wdttDirectKey(id: String) = intPreferencesKey("wdtt_direct_$id")
        private fun wdttSubKey(id: String) = stringPreferencesKey("wdtt_sub_$id")
        private fun wdttLatencyKey(id: String) = longPreferencesKey("wdtt_latency_$id")
        private fun wdttCheckedKey(id: String) = longPreferencesKey("wdtt_checked_$id")
        private fun wdttErrorKey(id: String) = stringPreferencesKey("wdtt_error_$id")
        private fun wdttCountryKey(id: String) = stringPreferencesKey("wdtt_cc_$id")

        // ═══ Поля ProxySpec ═══
        private fun proxyNameKey(id: String) = stringPreferencesKey("proxy_name_$id")
        private fun proxyProtoKey(id: String) = stringPreferencesKey("proxy_proto_$id")
        private fun proxyHostKey(id: String) = stringPreferencesKey("proxy_host_$id")
        private fun proxyPortKey(id: String) = intPreferencesKey("proxy_port_$id")
        private fun proxyExtrasKey(id: String) = stringPreferencesKey("proxy_extras_$id")
        private fun proxyUriKey(id: String) = stringPreferencesKey("proxy_uri_$id")
        private fun proxyLabelKey(id: String) = stringPreferencesKey("proxy_label_$id")
        private fun proxySecretKey(id: String) = stringPreferencesKey("proxy_secret_$id")
        private fun proxySubKey(id: String) = stringPreferencesKey("proxy_sub_$id")
        private fun proxyLatencyKey(id: String) = longPreferencesKey("proxy_latency_$id")
        private fun proxyCheckedKey(id: String) = longPreferencesKey("proxy_checked_$id")
        private fun proxyErrorKey(id: String) = stringPreferencesKey("proxy_error_$id")
        private fun proxyCountryKey(id: String) = stringPreferencesKey("proxy_cc_$id")

        /** Одноразовость фоновой миграции plaintext-секретов (несколько экземпляров реестра). */
        @Volatile
        private var migrationStarted = false
        private val MIGRATION_LOCK = Any()

        private fun csvIds(raw: String?): List<String> =
            raw.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

        private fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(12)
    }

    private val dataStore = context.applicationContext.turnplusServersDataStore
    private val secureStore = SecureStringStore(context.applicationContext)

    /** Устойчивый к ошибкам чтения поток снапшота хранилища. */
    private val data: Flow<Preferences> = dataStore.data.catch { emit(emptyPreferences()) }

    // После инициализации всех полей: фоновая миграция plaintext-секретов.
    init {
        scheduleLegacySecretMigration()
    }

    // ═══ Секреты (qWDTT SettingsStore-паттерн) ═══

    /**
     * Чтение секрета: сперва расшифровка (v1:…); если значение хранится
     * plaintext без префикса (legacy) — вернуть как есть; фоновая миграция
     * [scheduleLegacySecretMigration] зашифрует его при первом создании.
     */
    private fun readSecret(prefs: Preferences, key: Preferences.Key<String>): String {
        val stored = prefs[key]
        val decrypted = secureStore.decrypt(stored)
        if (!decrypted.isNullOrEmpty()) return decrypted
        if (!stored.isNullOrBlank() && !stored.startsWith(SECURE_PREFIX)) return stored
        return ""
    }

    /** Пустой секрет — удалить ключ; иначе записать зашифрованным. */
    private fun putSecret(prefs: MutablePreferences, key: Preferences.Key<String>, value: String) {
        if (value.isBlank()) prefs.remove(key) else prefs[key] = secureStore.encrypt(value)
    }

    /**
     * Разовая фоновая миграция legacy plaintext-секретов в Keystore-шифрование
     * (аналог qWDTT SettingsStore.migrateSecretsToKeystore, запускается при
     * создании реестра, не блокирует чтение: readSecret уже понимает plaintext).
     */
    private fun scheduleLegacySecretMigration() {
        if (migrationStarted) return
        synchronized(MIGRATION_LOCK) {
            if (migrationStarted) return
            migrationStarted = true
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                runCatching { migrateLegacySecrets() }
            }
        }
    }

    /** Шифрует все plaintext-секреты (однократно; public — чтобы Application мог дождаться). */
    suspend fun migrateLegacySecrets() {
        val prefs = data.first()
        val plainWdttPass = mutableListOf<Pair<Preferences.Key<String>, String>>()
        val plainWdttDk = mutableListOf<Pair<Preferences.Key<String>, String>>()
        val plainProxySecret = mutableListOf<Pair<Preferences.Key<String>, String>>()
        for (id in csvIds(prefs[wdttIdsKey])) {
            (prefs[wdttPassKey(id)])?.let { v ->
                if (v.isNotBlank() && !v.startsWith(SECURE_PREFIX)) plainWdttPass.add(kotlin.Pair(wdttPassKey(id), v))
            }
            (prefs[wdttDkKey(id)])?.let { v ->
                if (v.isNotBlank() && !v.startsWith(SECURE_PREFIX)) plainWdttDk.add(kotlin.Pair(wdttDkKey(id), v))
            }
        }
        for (id in csvIds(prefs[proxyIdsKey])) {
            (prefs[proxySecretKey(id)])?.let { v ->
                if (v.isNotBlank() && !v.startsWith(SECURE_PREFIX)) plainProxySecret.add(kotlin.Pair(proxySecretKey(id), v))
            }
        }
        if (plainWdttPass.isEmpty() && plainWdttDk.isEmpty() && plainProxySecret.isEmpty()) return
        dataStore.edit { m ->
            (plainWdttPass + plainWdttDk + plainProxySecret).forEach { (key, value) ->
                m[key] = secureStore.encrypt(value)
            }
        }
    }

    // ═══ Чтение: парсинг записей из Preferences ═══

    private fun wdttFromPrefs(prefs: Preferences, id: String): WdttServer = WdttServer(
        id = id,
        name = prefs[wdttNameKey(id)] ?: "",
        peer = prefs[wdttPeerKey(id)] ?: "",
        vkHashes = prefs[wdttHashesKey(id)] ?: "",
        workersPerHash = prefs[wdttWorkersKey(id)] ?: 9,
        listenPort = prefs[wdttPortKey(id)] ?: 9000,
        password = readSecret(prefs, wdttPassKey(id)),
        diagKey = readSecret(prefs, wdttDkKey(id)),
        rawPort = prefs[wdttRawKey(id)] ?: 0,
        directPort = prefs[wdttDirectKey(id)] ?: 0,
        subscriptionId = prefs[wdttSubKey(id)]?.takeIf { it.isNotBlank() },
        latencyMs = prefs[wdttLatencyKey(id)],
        lastCheckedAt = prefs[wdttCheckedKey(id)],
        lastError = prefs[wdttErrorKey(id)]?.takeIf { it.isNotBlank() },
        countryCode = prefs[wdttCountryKey(id)] ?: "",
    )

    /** null = протокол в хранилище не распознаётся (битая запись отфильтровывается). */
    private fun proxyFromPrefs(prefs: Preferences, id: String): ProxySpec? {
        val proto = ProxyProtocol.fromScheme(prefs[proxyProtoKey(id)] ?: "") ?: return null
        return ProxySpec(
            id = id,
            name = prefs[proxyNameKey(id)] ?: "",
            protocol = proto,
            host = prefs[proxyHostKey(id)] ?: "",
            port = prefs[proxyPortKey(id)] ?: 0,
            extras = parseExtras(prefs[proxyExtrasKey(id)]),
            rawUri = prefs[proxyUriKey(id)] ?: "",
            protocolLabel = prefs[proxyLabelKey(id)]?.takeIf { it.isNotBlank() } ?: proto.name,
            secret = readSecret(prefs, proxySecretKey(id)),
            subscriptionId = prefs[proxySubKey(id)]?.takeIf { it.isNotBlank() },
            latencyMs = prefs[proxyLatencyKey(id)],
            lastCheckedAt = prefs[proxyCheckedKey(id)],
            lastError = prefs[proxyErrorKey(id)]?.takeIf { it.isNotBlank() },
            countryCode = prefs[proxyCountryKey(id)] ?: "",
        )
    }

    /** JSON-строка extras → Map (org.json, без внешних библиотек; битый JSON → пусто). */
    private fun parseExtras(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val out = LinkedHashMap<String, String>()
            for (key in obj.keys()) out[key] = obj.optString(key, "")
            out
        }.getOrDefault(emptyMap())
    }

    private fun extrasToJson(extras: Map<String, String>): String {
        if (extras.isEmpty()) return ""
        return JSONObject().apply { extras.forEach { (k, v) -> put(k, v) } }.toString()
    }

    // ═══ Запись: поля записи ═══

    private fun putWdttFields(prefs: MutablePreferences, id: String, s: WdttServer) {
        prefs[wdttNameKey(id)] = s.name
        prefs[wdttPeerKey(id)] = s.peer
        prefs[wdttHashesKey(id)] = s.vkHashes
        prefs[wdttWorkersKey(id)] = s.workersPerHash
        prefs[wdttPortKey(id)] = s.listenPort
        putSecret(prefs, wdttPassKey(id), s.password)
        putSecret(prefs, wdttDkKey(id), s.diagKey)
        prefs[wdttRawKey(id)] = s.rawPort
        prefs[wdttDirectKey(id)] = s.directPort
        putSubscriptionId(prefs, wdttSubKey(id), s.subscriptionId)
        putLatencyStatus(
            prefs,
            latencyKey = wdttLatencyKey(id),
            checkedKey = wdttCheckedKey(id),
            errorKey = wdttErrorKey(id),
            latencyMs = s.latencyMs,
            lastCheckedAt = s.lastCheckedAt,
            lastError = s.lastError,
        )
        if (s.countryCode.isBlank()) prefs.remove(wdttCountryKey(id)) else prefs[wdttCountryKey(id)] = s.countryCode.uppercase()
    }

    private fun putProxyFields(prefs: MutablePreferences, id: String, s: ProxySpec) {
        prefs[proxyNameKey(id)] = s.name
        prefs[proxyProtoKey(id)] = s.protocol.uriScheme
        prefs[proxyHostKey(id)] = s.host
        prefs[proxyPortKey(id)] = s.port
        val extrasJson = extrasToJson(s.extras)
        if (extrasJson.isBlank()) prefs.remove(proxyExtrasKey(id)) else prefs[proxyExtrasKey(id)] = extrasJson
        prefs[proxyUriKey(id)] = s.rawUri
        if (s.protocolLabel.isBlank()) prefs.remove(proxyLabelKey(id)) else prefs[proxyLabelKey(id)] = s.protocolLabel
        putSecret(prefs, proxySecretKey(id), s.secret)
        putSubscriptionId(prefs, proxySubKey(id), s.subscriptionId)
        putLatencyStatus(
            prefs,
            latencyKey = proxyLatencyKey(id),
            checkedKey = proxyCheckedKey(id),
            errorKey = proxyErrorKey(id),
            latencyMs = s.latencyMs,
            lastCheckedAt = s.lastCheckedAt,
            lastError = s.lastError,
        )
        if (s.countryCode.isBlank()) prefs.remove(proxyCountryKey(id)) else prefs[proxyCountryKey(id)] = s.countryCode.uppercase()
    }

    private fun putSubscriptionId(
        prefs: MutablePreferences,
        key: Preferences.Key<String>,
        subscriptionId: String?,
    ) {
        if (subscriptionId.isNullOrBlank()) prefs.remove(key) else prefs[key] = subscriptionId
    }

    private fun putLatencyStatus(
        prefs: MutablePreferences,
        latencyKey: Preferences.Key<Long>,
        checkedKey: Preferences.Key<Long>,
        errorKey: Preferences.Key<String>,
        latencyMs: Long?,
        lastCheckedAt: Long?,
        lastError: String?,
    ) {
        if (latencyMs != null) prefs[latencyKey] = latencyMs else prefs.remove(latencyKey)
        if (lastCheckedAt != null) prefs[checkedKey] = lastCheckedAt else prefs.remove(checkedKey)
        if (!lastError.isNullOrBlank()) prefs[errorKey] = lastError else prefs.remove(errorKey)
    }

    private fun removeWdttKeys(prefs: MutablePreferences, id: String) {
        prefs.remove(wdttNameKey(id))
        prefs.remove(wdttPeerKey(id))
        prefs.remove(wdttHashesKey(id))
        prefs.remove(wdttWorkersKey(id))
        prefs.remove(wdttPortKey(id))
        prefs.remove(wdttPassKey(id))
        prefs.remove(wdttDkKey(id))
        prefs.remove(wdttRawKey(id))
        prefs.remove(wdttDirectKey(id))
        prefs.remove(wdttSubKey(id))
        prefs.remove(wdttLatencyKey(id))
        prefs.remove(wdttCheckedKey(id))
        prefs.remove(wdttErrorKey(id))
        prefs.remove(wdttCountryKey(id))
    }

    private fun removeProxyKeys(prefs: MutablePreferences, id: String) {
        prefs.remove(proxyNameKey(id))
        prefs.remove(proxyProtoKey(id))
        prefs.remove(proxyHostKey(id))
        prefs.remove(proxyPortKey(id))
        prefs.remove(proxyExtrasKey(id))
        prefs.remove(proxyUriKey(id))
        prefs.remove(proxyLabelKey(id))
        prefs.remove(proxySecretKey(id))
        prefs.remove(proxySubKey(id))
        prefs.remove(proxyLatencyKey(id))
        prefs.remove(proxyCheckedKey(id))
        prefs.remove(proxyErrorKey(id))
        prefs.remove(proxyCountryKey(id))
    }

    private fun appendId(
        prefs: MutablePreferences,
        idsKey: Preferences.Key<String>,
        id: String,
    ) {
        val ids = csvIds(prefs[idsKey]).toMutableList()
        if (id !in ids) ids.add(id)
        prefs[idsKey] = ids.joinToString(",")
    }

    /** Уникальный id, не пересекающийся с [used]. */
    private fun uniqueId(used: Set<String>): String {
        while (true) {
            val candidate = newId()
            if (candidate !in used) return candidate
        }
    }

    // ═══ Списки (Flow) ═══

    /** Все WDTT-серверы (порядок = порядок в CSV-списке). */
    fun wdttServers(): Flow<List<WdttServer>> = data.map { prefs ->
        csvIds(prefs[wdttIdsKey]).map { id -> wdttFromPrefs(prefs, id) }
    }.flowOn(Dispatchers.IO)

    /** Все Universal-прокси (битые записи с неизвестным протоколом отфильтрованы). */
    fun proxyServers(): Flow<List<ProxySpec>> = data.map { prefs ->
        csvIds(prefs[proxyIdsKey]).mapNotNull { id -> proxyFromPrefs(prefs, id) }
    }.flowOn(Dispatchers.IO)

    /** Единый список UI: мерж WDTT + Universal ([ServerEntry]). */
    fun servers(): Flow<List<ServerEntry>> =
        combine(wdttServers(), proxyServers()) { wdtt, proxy ->
            wdtt.map { ServerEntry.Wdtt(it) } + proxy.map { ServerEntry.Universal(it) }
        }.flowOn(Dispatchers.IO)

    /** Сервер по id любого типа; null — не найден. */
    suspend fun byId(id: String): ServerEntry? {
        val prefs = data.first()
        if (id in csvIds(prefs[wdttIdsKey])) return ServerEntry.Wdtt(wdttFromPrefs(prefs, id))
        if (id in csvIds(prefs[proxyIdsKey])) {
            return proxyFromPrefs(prefs, id)?.let { ServerEntry.Universal(it) }
        }
        return null
    }

    // ═══ CRUD WDTT ═══

    /**
     * Добавляет новый WDTT-сервер: id генерируется реестром (поле [WdttServer.id]
     * входной модели игнорируется), password/diagKey шифруются.
     * Возвращает сгенерированный id.
     */
    suspend fun addWdttServer(s: WdttServer): String = withContext(Dispatchers.IO) {
        var id = newId()
        dataStore.edit { prefs ->
            val used = (csvIds(prefs[wdttIdsKey]) + csvIds(prefs[proxyIdsKey])).toHashSet()
            while (id in used) id = newId()
            appendId(prefs, wdttIdsKey, id)
            putWdttFields(prefs, id, s)
        }
        id
    }

    /**
     * Обновляет WDTT-сервер по [WdttServer.id] (upsert: если id не было в
     * списке — сервер добавляется). Секреты перешифровываются, статус
     * проверки (latency/lastCheckedAt/lastError) перезаписывается из модели —
     * UI должен передавать модель, прочитанную из [wdttServers], с нужными правками.
     */
    suspend fun updateWdttServer(s: WdttServer) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            appendId(prefs, wdttIdsKey, s.id)
            putWdttFields(prefs, s.id, s)
        }
    }

    suspend fun removeWdttServer(id: String) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            val ids = csvIds(prefs[wdttIdsKey])
            if (id in ids) prefs[wdttIdsKey] = (ids - id).joinToString(",")
            removeWdttKeys(prefs, id)
        }
    }

    // ═══ CRUD Universal ═══

    /**
     * Добавляет Universal-прокси: id генерируется реестром (поле [ProxySpec.id]
     * входной модели игнорируется), secret шифруется. Возвращает id.
     */
    suspend fun addProxyServer(s: ProxySpec): String = withContext(Dispatchers.IO) {
        var id = newId()
        dataStore.edit { prefs ->
            val used = (csvIds(prefs[wdttIdsKey]) + csvIds(prefs[proxyIdsKey])).toHashSet()
            while (id in used) id = newId()
            appendId(prefs, proxyIdsKey, id)
            putProxyFields(prefs, id, s)
        }
        id
    }

    /** Обновляет прокси по [ProxySpec.id] (upsert, как [updateWdttServer]). */
    suspend fun updateProxyServer(s: ProxySpec) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            appendId(prefs, proxyIdsKey, s.id)
            putProxyFields(prefs, s.id, s)
        }
    }

    suspend fun removeProxyServer(id: String) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            val ids = csvIds(prefs[proxyIdsKey])
            if (id in ids) prefs[proxyIdsKey] = (ids - id).joinToString(",")
            removeProxyKeys(prefs, id)
        }
    }

    // ═══ Переименование ═══

    suspend fun renameWdttServer(id: String, newName: String) {
        dataStore.edit { prefs ->
            if (id !in csvIds(prefs[wdttIdsKey])) return@edit
            prefs[wdttNameKey(id)] = newName.trim()
        }
    }

    suspend fun renameProxyServer(id: String, newName: String) {
        dataStore.edit { prefs ->
            if (id !in csvIds(prefs[proxyIdsKey])) return@edit
            prefs[proxyNameKey(id)] = newName.trim()
        }
    }

    /** Массово сохраняет определённые ISO-коды стран (serverId -> "DE") одной транзакцией DataStore. */
    suspend fun updateCountryCodes(updates: Map<String, String>) = withContext(Dispatchers.IO) {
        if (updates.isEmpty()) return@withContext
        dataStore.edit { prefs ->
            val wdttSet = csvIds(prefs[wdttIdsKey]).toHashSet()
            val proxySet = csvIds(prefs[proxyIdsKey]).toHashSet()
            updates.forEach { (id, rawCode) ->
                val code = rawCode.trim().uppercase()
                if (code.length != 2) return@forEach
                when {
                    id in wdttSet -> prefs[wdttCountryKey(id)] = code
                    id in proxySet -> prefs[proxyCountryKey(id)] = code
                }
            }
        }
    }

    // ═══ Диагностика ═══

    /**
     * Записывает результат реальной проверки сервера (id любого типа):
     * SUCCESS → latencyMs (+ очистка lastError); иначе latency=null и
     * lastError= message (или имя исхода, если сообщение пусто).
     * Неизвестный id — тихо игнорируется (сервер уже удалён).
     */
    suspend fun applyLatency(id: String, result: LatencyResult) =
        applyLatencies(mapOf(id to result))

    /** Батчевая запись результатов проверки серверов одной транзакцией DataStore. */
    suspend fun applyLatencies(results: Map<String, LatencyResult>) = withContext(Dispatchers.IO) {
        if (results.isEmpty()) return@withContext
        dataStore.edit { prefs ->
            val now = System.currentTimeMillis()
            val wdttSet = csvIds(prefs[wdttIdsKey]).toHashSet()
            val proxySet = csvIds(prefs[proxyIdsKey]).toHashSet()
            for ((id, result) in results) {
                when {
                    id in wdttSet -> {
                        prefs[wdttCheckedKey(id)] = now
                        if (result.outcome == TestOutcome.SUCCESS) {
                            val latency = result.latencyMs
                            if (latency != null) prefs[wdttLatencyKey(id)] = latency
                            else prefs.remove(wdttLatencyKey(id))
                            prefs.remove(wdttErrorKey(id))
                        } else {
                            prefs.remove(wdttLatencyKey(id))
                            prefs[wdttErrorKey(id)] = result.message.ifBlank { result.outcome.name }
                        }
                    }

                    id in proxySet -> {
                        prefs[proxyCheckedKey(id)] = now
                        if (result.outcome == TestOutcome.SUCCESS) {
                            val latency = result.latencyMs
                            if (latency != null) prefs[proxyLatencyKey(id)] = latency
                            else prefs.remove(proxyLatencyKey(id))
                            prefs.remove(proxyErrorKey(id))
                        } else {
                            prefs.remove(proxyLatencyKey(id))
                            prefs[proxyErrorKey(id)] = result.message.ifBlank { result.outcome.name }
                        }
                    }
                }
            }
        }
    }

    // ═══ Обновление по подписке ═══

    /**
     * Атомарно (одна edit-транзакция DataStore) заменяет серверы подписки
     * [subscriptionId]: прежние записи этой подписки удаляются, записи из
     * [parsed] вставляются с новыми уникальными id и зашифрованными секретами.
     *
     * Старые записи удаляются только в одной транзакции с вставкой новых —
     * при исключении в середине ничего не применяется; сюда попадает уже
     * успешно разобранный [parsed] (парсеры чистые, ошибка сети/разбора
     * не доходит до этого метода). Серверы, добавленные вручную
     * (subscriptionId == null), не затрагиваются. Записи [parsed] с чужим
     * subscriptionId игнорируются; с null — считаются записями этой подписки.
     */
    suspend fun applySubscriptionUpdate(subscriptionId: String, parsed: ParsedSubscription) =
        withContext(Dispatchers.IO) {
            dataStore.edit { prefs ->
                val wdttIds = csvIds(prefs[wdttIdsKey])
                val proxyIds = csvIds(prefs[proxyIdsKey])

                // Прежние серверы этой подписки.
                val oldWdtt = wdttIds.filter { prefs[wdttSubKey(it)] == subscriptionId }
                val oldProxy = proxyIds.filter { prefs[proxySubKey(it)] == subscriptionId }
                val oldWdttSet = oldWdtt.toHashSet()
                val oldProxySet = oldProxy.toHashSet()

                // Новые записи: null-subscriptionId допускается (парсер не обязан помечать).
                val entries = parsed.servers.filter { e ->
                    e.subscriptionId == null || e.subscriptionId == subscriptionId
                }
                val newWdtt = entries.mapNotNull { (it as? ServerEntry.Wdtt)?.server }
                val newProxy = entries.mapNotNull { (it as? ServerEntry.Universal)?.server }

                // Удаляем старые (той же подписки; ручные не в этих списках).
                oldWdtt.forEach { removeWdttKeys(prefs, it) }
                oldProxy.forEach { removeProxyKeys(prefs, it) }

                val wdttFinal = wdttIds.filter { it !in oldWdttSet }.toMutableList()
                val proxyFinal = proxyIds.filter { it !in oldProxySet }.toMutableList()
                val used = (wdttFinal + proxyFinal).toHashSet()

                // Вставляем новые с уникальными id и секретами.
                newWdtt.forEach { server ->
                    val id = uniqueId(used)
                    used.add(id)
                    putWdttFields(prefs, id, server.copy(id = id, subscriptionId = subscriptionId))
                    wdttFinal.add(id)
                }
                newProxy.forEach { server ->
                    val id = uniqueId(used)
                    used.add(id)
                    putProxyFields(prefs, id, server.copy(id = id, subscriptionId = subscriptionId))
                    proxyFinal.add(id)
                }

                prefs[wdttIdsKey] = wdttFinal.joinToString(",")
                prefs[proxyIdsKey] = proxyFinal.joinToString(",")
            }
        }

    /** Удаляет все серверы, принадлежащие подписке [subscriptionId] (ручные не трогаем). */
    suspend fun removeBySubscription(subscriptionId: String) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            val wdttIds = csvIds(prefs[wdttIdsKey])
            val proxyIds = csvIds(prefs[proxyIdsKey])
            val oldWdtt = wdttIds.filter { prefs[wdttSubKey(it)] == subscriptionId }
            val oldProxy = proxyIds.filter { prefs[proxySubKey(it)] == subscriptionId }
            oldWdtt.forEach { removeWdttKeys(prefs, it) }
            oldProxy.forEach { removeProxyKeys(prefs, it) }
            val oldWdttSet = oldWdtt.toHashSet()
            val oldProxySet = oldProxy.toHashSet()
            prefs[wdttIdsKey] = wdttIds.filter { it !in oldWdttSet }.joinToString(",")
            prefs[proxyIdsKey] = proxyIds.filter { it !in oldProxySet }.joinToString(",")
        }
    }

    /** Точка входа SubscriptionRepository: применяет обновление подписки. */
    override suspend fun onSubscriptionUpdated(subscriptionId: String, parsed: ParsedSubscription) {
        applySubscriptionUpdate(subscriptionId, parsed)
    }
}
