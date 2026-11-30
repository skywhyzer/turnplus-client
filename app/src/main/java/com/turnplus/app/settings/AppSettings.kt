// TURNPLUS Client — app: настройки приложения (DataStore, «id-less ключи»).
// Не путать с ServerRegistry (turnplus_servers) — тут только глобальные
// настройки без сущностей; секретов в этом хранилище НЕТ: пароли серверов
// хранятся в ServerRegistry через SecureStringStore.
package com.turnplus.app.settings

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.turnplus.core.engine.WdttConnectionMode
import com.turnplus.core.model.AppMode
import com.turnplus.core.tun.AppFilterMode
import com.turnplus.core.tun.TunParams
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.turnplusSettingsDataStore by preferencesDataStore(name = "turnplus_settings")

/**
 * Общие настройки TURNPLUS: DataStore("turnplus_settings") с фиксированными
 * («id-less») ключами — без списков id и построчных ключей, в отличие от
 * ServerRegistry. Каждой настройке соответствует:
 *  - `fun <name>(): Flow<T>` — поток текущего значения (с дефолтом);
 *  - `suspend fun set<Name>(value)` — запись.
 *
 * Интервал авто-теста серверов намеренно отсутствует: тест серверов
 * только ручной (см. ТЗ «Диагностика»).
 */
class AppSettings(context: Context) {

    companion object {
        // ═══ Значения по умолчанию ═══
        const val DEFAULT_LOG_MAX_ENTRIES = 2000
        const val DEFAULT_SUBSCRIPTIONS_AUTO_REFRESH_HOURS = 4
        const val DEFAULT_GO_DNS_PRESET = "yandex"

        // ═══ Допустимые значения (для UI-списков и нормализации) ═══
        const val CONNECTION_MODE_VPN = "vpn"
        const val CONNECTION_MODE_RAW_TUN = "rawtun"
        const val CONNECTION_MODE_SOCKS = "socks"
        const val OBFS_MODE_AUDIO = "audio"
        const val OBFS_MODE_VIDEO = "video"
        const val TURN_TRANSPORT_UDP = "udp"
        const val TURN_TRANSPORT_TCP = "tcp"
        const val VK_ANON_PATH_VKCALLS = "vkcalls"
        const val VK_ANON_PATH_LEGACY = "legacy"
        const val CAPTCHA_MODE_AUTO = "auto"
        const val CAPTCHA_MODE_WV = "wv"
        const val CAPTCHA_MODE_RJS = "rjs"
        const val APP_FILTER_BLACKLIST = "blacklist"
        const val APP_FILTER_WHITELIST = "whitelist"

        /**
         * Режим VK-авторизации. Отдельной настройки в первой версии нет
         * (только анонимный путь по хешу); поле вынесено в
         * [WdttOverrideParams], чтобы контракт WdttServer.toParams(...) не менялся.
         */
        const val VK_AUTH_MODE_ANONYMOUS = "anonymous"

        fun parseAppMode(raw: String?): AppMode =
            if (raw?.trim().equals("universal", ignoreCase = true)) AppMode.UNIVERSAL else AppMode.WDTT

        fun parseWdttConnectionMode(raw: String?): WdttConnectionMode {
            val v = raw?.trim()?.lowercase() ?: return WdttConnectionMode.RAW_TUNNEL
            return WdttConnectionMode.values().firstOrNull { it.cliValue == v }
                ?: WdttConnectionMode.RAW_TUNNEL
        }

        fun normalizeConnectionMode(raw: String?): String = parseWdttConnectionMode(raw).cliValue

        fun normalizeObfsMode(raw: String?): String =
            if (raw?.trim().equals(OBFS_MODE_VIDEO, ignoreCase = true)) OBFS_MODE_VIDEO else OBFS_MODE_AUDIO

        fun normalizeTurnTransport(raw: String?): String =
            if (raw?.trim().equals(TURN_TRANSPORT_TCP, ignoreCase = true)) TURN_TRANSPORT_TCP else TURN_TRANSPORT_UDP

        fun normalizeVkAnonPath(raw: String?): String =
            if (raw?.trim().equals(VK_ANON_PATH_LEGACY, ignoreCase = true)) VK_ANON_PATH_LEGACY else VK_ANON_PATH_VKCALLS

        fun normalizeCaptchaMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
            CAPTCHA_MODE_WV -> CAPTCHA_MODE_WV
            CAPTCHA_MODE_RJS -> CAPTCHA_MODE_RJS
            else -> CAPTCHA_MODE_AUTO
        }

        fun normalizeAppFilterMode(raw: String?): String =
            if (raw?.trim().equals(APP_FILTER_WHITELIST, ignoreCase = true)) APP_FILTER_WHITELIST
            else APP_FILTER_BLACKLIST

        fun parseAppFilterMode(raw: String?): AppFilterMode =
            if (normalizeAppFilterMode(raw) == APP_FILTER_WHITELIST) AppFilterMode.WHITELIST
            else AppFilterMode.BLACKLIST

        /** Пусто/мусор → дефолтный пресет; кастомные значения (custom:IP, doh-*) не фильтруются. */
        fun normalizeGoDnsPreset(raw: String?): String {
            val v = raw?.trim().orEmpty()
            return v.ifEmpty { DEFAULT_GO_DNS_PRESET }
        }

        /** CSV пакетов → множество (пустые элементы выбрасываются). */
        fun parseCsvPackages(csv: String?): Set<String> =
            csv.orEmpty()
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()

        // ═══ Ключи DataStore («id-less», фиксированные) ═══
        private val APP_MODE = stringPreferencesKey("app_mode") // "wdtt" | "universal"
        private val SELECTED_WDTT_SERVER_ID = stringPreferencesKey("selected_wdtt_server_id")
        private val SELECTED_PROXY_SERVER_ID = stringPreferencesKey("selected_proxy_server_id")

        /** Глобальные хеши VK-звонков (для профилей с пустым hashes). */
        private val GLOBAL_VK_HASHES = stringPreferencesKey("global_vk_hashes")

        // ═══ WDTT ═══
        private val CONNECTION_MODE = stringPreferencesKey("connection_mode") // vpn|rawtun|socks
        private val OBFS_MODE = stringPreferencesKey("obfs_mode") // audio|video
        private val NO_DTLS = booleanPreferencesKey("no_dtls")
        private val TURN_TRANSPORT = stringPreferencesKey("turn_transport") // udp|tcp
        private val TURN_HOSTS = stringPreferencesKey("turn_hosts")
        private val GO_DNS_PRESET = stringPreferencesKey("go_dns_preset")
        private val VK_ANON_PATH = stringPreferencesKey("vk_anon_path") // vkcalls|legacy
        private val CAPTCHA_MODE = stringPreferencesKey("captcha_mode") // auto|wv|rjs
        private val WDTT_WORKERS_OVERRIDE = intPreferencesKey("wdtt_workers_override") // 0 = авто, иначе >= 9

        // ═══ TUN / split tunneling ═══
        private val APP_FILTER_MODE = stringPreferencesKey("app_filter_mode") // blacklist|whitelist
        private val APP_PACKAGES = stringPreferencesKey("app_packages") // CSV
        private val BYPASS_RULES = stringPreferencesKey("bypass_rules") // по правилу на строку
        private val BYPASS_WHITELIST_MODE = stringPreferencesKey("bypass_whitelist_mode") // off|basic|full
        private val BYPASS_WHITELIST_CUSTOM = stringPreferencesKey("bypass_whitelist_custom") // кэш с GitHub
        private val BYPASS_WHITELIST_UPDATED_AT = longPreferencesKey("bypass_whitelist_updated_at")
        private val BYPASS_AUTO_REFRESH = booleanPreferencesKey("bypass_auto_refresh")

        // ═══ Логи ═══
        private val LOG_MAX_ENTRIES = intPreferencesKey("log_max_entries")
        private val DETAILED_LOGS = booleanPreferencesKey("detailed_logs")
        private val SING_BOX_LOG_LEVEL = stringPreferencesKey("sing_box_log_level") // warn|info|debug

        // ═══ Поведение ═══
        private val SELECTED_SUBSCRIPTION_FILTER = stringPreferencesKey("selected_subscription_filter")
        private val AUTO_CONNECT = booleanPreferencesKey("auto_connect")
        private val SUBSCRIPTIONS_AUTO_REFRESH_HOURS = intPreferencesKey("subscriptions_auto_refresh_hours")
        private val AUTO_SELECT_BEST = booleanPreferencesKey("auto_select_best")
        private val OPEN_LOGS_ON_CONNECT = booleanPreferencesKey("open_logs_on_connect")
        private val ONBOARDING_DONE = booleanPreferencesKey("onboarding_done")
    }

    private val dataStore = context.applicationContext.turnplusSettingsDataStore

    /** Устойчивый к ошибкам чтения поток снапшота настроек. */
    private val data: Flow<Preferences> = dataStore.data.catch { emit(emptyPreferences()) }

    // ═══ Режим приложения ═══

    /** Режим работы приложения: WDTT (A) / UNIVERSAL (B). По умолчанию WDTT. */
    fun appMode(): Flow<AppMode> = data.map { parseAppMode(it[APP_MODE]) }

    suspend fun setAppMode(mode: AppMode) {
        dataStore.edit { prefs ->
            prefs[APP_MODE] = if (mode == AppMode.UNIVERSAL) "universal" else "wdtt"
        }
    }

    // ═══ Выбранные серверы ═══

    /** id выбранного WDTT-сервера; "" — ничего не выбрано. */
    fun selectedWdttServerId(): Flow<String> = data.map { it[SELECTED_WDTT_SERVER_ID] ?: "" }

    suspend fun setSelectedWdttServerId(id: String) {
        dataStore.edit { prefs -> prefs[SELECTED_WDTT_SERVER_ID] = id }
    }

    /** id выбранного Universal-прокси; "" — ничего не выбрано. */
    fun selectedProxyServerId(): Flow<String> = data.map { it[SELECTED_PROXY_SERVER_ID] ?: "" }

    suspend fun setSelectedProxyServerId(id: String) {
        dataStore.edit { prefs -> prefs[SELECTED_PROXY_SERVER_ID] = id }
    }

    // ═══ Фильтр подписок на Главной ═══

    /** Последний выбранный на Главной фильтр подписки: "all" или id подписки; "" — не задан. */
    fun selectedSubscriptionFilter(): Flow<String> = data.map { it[SELECTED_SUBSCRIPTION_FILTER] ?: "" }

    suspend fun setSelectedSubscriptionFilter(value: String) {
        dataStore.edit { prefs -> prefs[SELECTED_SUBSCRIPTION_FILTER] = value.trim() }
    }

    // ═══ Глобальные хеши VK ═══

    /**
     * Глобальные хеши VK-звонков: используются, когда у WDTT-профиля
     * поле hashes пустое (пустой hashes в подписке легален).
     */
    fun globalVkHashes(): Flow<String> = data.map { it[GLOBAL_VK_HASHES] ?: "" }

    suspend fun setGlobalVkHashes(value: String) {
        dataStore.edit { prefs -> prefs[GLOBAL_VK_HASHES] = value.trim() }
    }

    // ═══ Настройки WDTT ═══

    /** Транспорт на устройстве: "rawtun" | "vpn" | "socks". По умолчанию "rawtun" (Raw TUN). */
    fun connectionMode(): Flow<String> = data.map { normalizeConnectionMode(it[CONNECTION_MODE]) }

    suspend fun setConnectionMode(value: String) {
        dataStore.edit { prefs -> prefs[CONNECTION_MODE] = normalizeConnectionMode(value) }
    }

    /** Режим RTP-маскировки: "audio" | "video". По умолчанию "audio". */
    fun obfsMode(): Flow<String> = data.map { normalizeObfsMode(it[OBFS_MODE]) }

    suspend fun setObfsMode(value: String) {
        dataStore.edit { prefs -> prefs[OBFS_MODE] = normalizeObfsMode(value) }
    }

    /** Быстрый прямой режим без DTLS (порт 56002 на сервере). По умолчанию true. */
    fun noDtls(): Flow<Boolean> = data.map { it[NO_DTLS] ?: true }

    suspend fun setNoDtls(value: Boolean) {
        dataStore.edit { prefs -> prefs[NO_DTLS] = value }
    }

    /** Транспорт до TURN-relay VK: "udp" | "tcp". По умолчанию "udp". */
    fun turnTransport(): Flow<String> = data.map { normalizeTurnTransport(it[TURN_TRANSPORT]) }

    suspend fun setTurnTransport(value: String) {
        dataStore.edit { prefs -> prefs[TURN_TRANSPORT] = normalizeTurnTransport(value) }
    }

    /** Свои TURN-адреса (замена адресов VK), запятая. Пусто — адреса VK. */
    fun turnHosts(): Flow<String> = data.map { it[TURN_HOSTS] ?: "" }

    suspend fun setTurnHosts(value: String) {
        dataStore.edit { prefs -> prefs[TURN_HOSTS] = value.trim() }
    }

    /** DNS для запросов к VK: yandex/cloudflare/google/doh-.../custom:IP. По умолчанию "yandex". */
    fun goDnsPreset(): Flow<String> = data.map { normalizeGoDnsPreset(it[GO_DNS_PRESET]) }

    suspend fun setGoDnsPreset(value: String) {
        dataStore.edit { prefs -> prefs[GO_DNS_PRESET] = normalizeGoDnsPreset(value) }
    }

    /** Анонимный путь VK: "vkcalls" | "legacy". По умолчанию "vkcalls". */
    fun vkAnonPath(): Flow<String> = data.map { normalizeVkAnonPath(it[VK_ANON_PATH]) }

    suspend fun setVkAnonPath(value: String) {
        dataStore.edit { prefs -> prefs[VK_ANON_PATH] = normalizeVkAnonPath(value) }
    }

    /** Режим обхода капчи: "auto" | "wv" | "rjs". По умолчанию "auto". */
    fun captchaMode(): Flow<String> = data.map { normalizeCaptchaMode(it[CAPTCHA_MODE]) }

    suspend fun setCaptchaMode(value: String) {
        dataStore.edit { prefs -> prefs[CAPTCHA_MODE] = normalizeCaptchaMode(value) }
    }

    /** Переопределение числа воркеров WDTT: 0 = из профиля сервера, иначе 9..162. По умолчанию 9. */
    fun wdttWorkersOverride(): Flow<Int> = data.map {
        val raw = it[WDTT_WORKERS_OVERRIDE] ?: 9
        if (raw <= 0) 0 else raw.coerceIn(9, 162)
    }

    suspend fun setWdttWorkersOverride(value: Int) {
        dataStore.edit { prefs ->
            prefs[WDTT_WORKERS_OVERRIDE] = if (value <= 0) 0 else value.coerceIn(9, 162)
        }
    }

    // ═══ TUN / split tunneling ═══

    /** Фильтр приложений: "blacklist" | "whitelist". По умолчанию "blacklist". */
    fun appFilterMode(): Flow<String> = data.map { normalizeAppFilterMode(it[APP_FILTER_MODE]) }

    suspend fun setAppFilterMode(value: String) {
        dataStore.edit { prefs -> prefs[APP_FILTER_MODE] = normalizeAppFilterMode(value) }
    }

    /** Выбранные пакеты приложений (CSV; смысл зависит от appFilterMode). */
    fun appPackages(): Flow<String> = data.map { it[APP_PACKAGES] ?: "" }

    suspend fun setAppPackages(csv: String) {
        dataStore.edit { prefs -> prefs[APP_PACKAGES] = csv.trim() }
    }

    /** Bypass-правила (домены/IP/CIDR/wildcard), по правилу на строку. */
    fun bypassRules(): Flow<String> = data.map { it[BYPASS_RULES] ?: "" }

    suspend fun setBypassRules(value: String) {
        dataStore.edit { prefs -> prefs[BYPASS_RULES] = value }
    }

    /** Исключать домены Белого Списка РФ (БС): off | basic | full. */
    fun bypassWhitelistMode(): Flow<WhitelistBypassMode> =
        data.map { WhitelistBypassMode.fromKey(it[BYPASS_WHITELIST_MODE]) }

    suspend fun setBypassWhitelistMode(mode: WhitelistBypassMode) {
        dataStore.edit { prefs -> prefs[BYPASS_WHITELIST_MODE] = mode.key }
    }

    /** Обновлённый с GitHub список БС-доменов (если пусто — используется встроенный FULL_DOMAINS). */
    fun bypassWhitelistCustom(): Flow<String> = data.map { it[BYPASS_WHITELIST_CUSTOM] ?: "" }

    fun bypassWhitelistUpdatedAt(): Flow<Long> = data.map { it[BYPASS_WHITELIST_UPDATED_AT] ?: 0L }

    suspend fun setBypassWhitelistCustom(domains: List<String>) {
        dataStore.edit { prefs ->
            prefs[BYPASS_WHITELIST_CUSTOM] = domains.joinToString("\n")
            prefs[BYPASS_WHITELIST_UPDATED_AT] = System.currentTimeMillis()
        }
    }

    suspend fun clearBypassWhitelistCustom() {
        dataStore.edit { prefs ->
            prefs.remove(BYPASS_WHITELIST_CUSTOM)
            prefs.remove(BYPASS_WHITELIST_UPDATED_AT)
        }
    }

    /** Автообновление резолва доменных bypass-правил. По умолчанию true. */
    fun bypassAutoRefresh(): Flow<Boolean> = data.map { it[BYPASS_AUTO_REFRESH] ?: true }

    suspend fun setBypassAutoRefresh(value: Boolean) {
        dataStore.edit { prefs -> prefs[BYPASS_AUTO_REFRESH] = value }
    }

    // ═══ Логи ═══

    /** Лимит кольцевого буфера AppLogger. По умолчанию 2000. */
    fun logMaxEntries(): Flow<Int> = data.map {
        (it[LOG_MAX_ENTRIES] ?: DEFAULT_LOG_MAX_ENTRIES).coerceAtLeast(100)
    }

    suspend fun setLogMaxEntries(value: Int) {
        dataStore.edit { prefs ->
            prefs[LOG_MAX_ENTRIES] = value.coerceAtLeast(100)
        }
    }

    /** Подробные логи движка (штатный вывод Go-процесса целиком). По умолчанию false. */
    fun detailedLogs(): Flow<Boolean> = data.map { it[DETAILED_LOGS] ?: false }

    suspend fun setDetailedLogs(value: Boolean) {
        dataStore.edit { prefs -> prefs[DETAILED_LOGS] = value }
    }

    /** Уровень логирования ядра sing-box: "warn" | "info" | "debug". По умолчанию "info". */
    fun singBoxLogLevel(): Flow<String> = data.map {
        when (it[SING_BOX_LOG_LEVEL]?.trim()?.lowercase()) {
            "warn" -> "warn"
            "debug" -> "debug"
            else -> "info"
        }
    }

    suspend fun setSingBoxLogLevel(value: String) {
        val normalized = when (value.trim().lowercase()) {
            "warn", "warning" -> "warn"
            "debug", "trace" -> "debug"
            else -> "info"
        }
        dataStore.edit { prefs -> prefs[SING_BOX_LOG_LEVEL] = normalized }
    }

    // ═══ Поведение ═══

    /** Автоподключение при старте приложения. По умолчанию false. */
    fun autoConnect(): Flow<Boolean> = data.map { it[AUTO_CONNECT] ?: false }

    suspend fun setAutoConnect(value: Boolean) {
        dataStore.edit { prefs -> prefs[AUTO_CONNECT] = value }
    }

    /** Автообновление подписок, часы; 0 = выключено. По умолчанию 4. */
    fun subscriptionsAutoRefreshHours(): Flow<Int> = data.map {
        (it[SUBSCRIPTIONS_AUTO_REFRESH_HOURS] ?: DEFAULT_SUBSCRIPTIONS_AUTO_REFRESH_HOURS).coerceAtLeast(0)
    }

    suspend fun setSubscriptionsAutoRefreshHours(value: Int) {
        dataStore.edit { prefs ->
            prefs[SUBSCRIPTIONS_AUTO_REFRESH_HOURS] = value.coerceAtLeast(0)
        }
    }

    /** Авто-выбор лучшего сервера перед подключением. По умолчанию false. */
    fun autoSelectBest(): Flow<Boolean> = data.map { it[AUTO_SELECT_BEST] ?: false }

    suspend fun setAutoSelectBest(value: Boolean) {
        dataStore.edit { prefs -> prefs[AUTO_SELECT_BEST] = value }
    }

    /** Открывать вкладку «Логи» сразу после нажатия «Подключить». По умолчанию false. */
    fun openLogsOnConnect(): Flow<Boolean> = data.map { it[OPEN_LOGS_ON_CONNECT] ?: false }

    suspend fun setOpenLogsOnConnect(value: Boolean) {
        dataStore.edit { prefs -> prefs[OPEN_LOGS_ON_CONNECT] = value }
    }

    // ═══ Агрегированные параметры ═══

    /**
     * Собирает TUN-настройки (split tunneling) в [TunParams].
     * DNS-серверы и MTU настройками не управляются (движок выбирает свои).
     */
    suspend fun tunParams(): TunParams {
        val prefs = data.first()
        val manualRules = prefs[BYPASS_RULES] ?: ""
        val wlMode = WhitelistBypassMode.fromKey(prefs[BYPASS_WHITELIST_MODE])
        val wlCustom = prefs[BYPASS_WHITELIST_CUSTOM] ?: ""
        return TunParams(
            dnsServers = emptyList(),
            mtu = 0,
            appFilterMode = parseAppFilterMode(prefs[APP_FILTER_MODE]),
            appPackages = parseCsvPackages(prefs[APP_PACKAGES]),
            bypassRules = WhitelistDomainsPreset.mergeBypassRules(manualRules, wlMode, wlCustom),
            bypassAutoRefresh = prefs[BYPASS_AUTO_REFRESH] ?: true,
        )
    }

    /**
     * Собирает глобальные WDTT-настройки, которые ConnectionManager
     * подставляет в WdttServer.toParams(...) для выбранного сервера
     * (поля сервера перекрывают только peer/hashes/password/ports).
     */
    suspend fun wdttOverrideParams(): WdttOverrideParams {
        val prefs = data.first()
        return WdttOverrideParams(
            connectionMode = parseWdttConnectionMode(prefs[CONNECTION_MODE]),
            obfsMode = normalizeObfsMode(prefs[OBFS_MODE]),
            noDtls = prefs[NO_DTLS] ?: true,
            turnTransport = normalizeTurnTransport(prefs[TURN_TRANSPORT]),
            turnHosts = prefs[TURN_HOSTS] ?: "",
            goDns = normalizeGoDnsPreset(prefs[GO_DNS_PRESET]),
            vkAnonPath = normalizeVkAnonPath(prefs[VK_ANON_PATH]),
            captchaMode = normalizeCaptchaMode(prefs[CAPTCHA_MODE]),
            workersOverride = (prefs[WDTT_WORKERS_OVERRIDE] ?: 9).let { if (it <= 0) 0 else it.coerceIn(9, 162) },
        )
    }

    fun onboardingDone(): Flow<Boolean> = data.map { it[ONBOARDING_DONE] ?: false }

    suspend fun setOnboardingDone(done: Boolean) {
        dataStore.edit { prefs -> prefs[ONBOARDING_DONE] = done }
    }
}

/**
 * Глобальные WDTT-настройки (из [AppSettings.wdttOverrideParams]) —
 * «переопределения», применяемые к любому выбранному WDTT-серверу.
 * Подставляются в WdttServer.toParams(...) при запуске/тесте движка.
 */
data class WdttOverrideParams(
    val connectionMode: WdttConnectionMode,
    val obfsMode: String,
    val noDtls: Boolean,
    val turnTransport: String,
    val turnHosts: String,
    val goDns: String,
    val vkAnonPath: String,
    val captchaMode: String,
    /** Режим VK-авторизации; настройка зарезервирована, первая версия — anonymous. */
    val vkAuthMode: String = AppSettings.VK_AUTH_MODE_ANONYMOUS,
    /** Глобальное переопределение числа воркеров (0 = брать из профиля сервера, по умолчанию 9). */
    val workersOverride: Int = 9,
)
