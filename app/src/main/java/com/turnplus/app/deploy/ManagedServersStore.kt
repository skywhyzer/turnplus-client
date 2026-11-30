// TURNPLUS Client — app: хранилище собственных VPS-серверов пользователя для деплоя и администрирования.
package com.turnplus.app.deploy

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.turnplus.core.security.SecureStringStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.UUID

private val Context.managedServersDataStore by preferencesDataStore(name = "turnplus_managed_servers")

/** Откуда брать бинарник turnplus-server при установке на VPS. */
enum class BinarySourceMode(val id: String) {
    /** Скачать с URL / GitHub Releases (поддерживает плейсхолдер {arch} -> amd64/arm64). */
    RELEASE_URL("url"),

    /** Выбрать локальный файл turnplus-server с телефона и загрузить по SFTP. */
    LOCAL_FILE("file"),

    /** Встроенный в APK assets бинарник (если собран вместе с клиентом). */
    BUNDLED_ASSET("asset"),
    ;

    companion object {
        /**
         * Разбор сохранённого id. Дефолт — [BUNDLED_ASSET]: встроенный в APK бинарник 0.3.0+
         * поддерживает `--agent` и маркеры установщика; GitHub `releases/latest` может отдавать
         * старую версию без агента, из-за чего деплой умирает на шаге агента.
         */
        fun fromId(raw: String?): BinarySourceMode =
            entries.firstOrNull { it.id == raw } ?: BUNDLED_ASSET
    }
}

/**
 * Режим деплоя на VPS: комбо-сервис, только turnplus-server или только Reality (Xray).
 *
 * Сейчас деплой доступен только в [TURNPLUS]: [COMBO] и [REALITY] временно скрыты в UI
 * (см. DeployScreen) до готовности сценариев; значения enum сохранены для совместимости
 * с уже развёрнутыми серверами и будущего включения.
 */
enum class DeployMode(val id: String) {
    /** turnplus-server + Reality в одном установщике. Временно недоступен для деплоя. */
    COMBO("combo"),

    /** Только turnplus-server (WDTT/DTLS), без Reality. */
    TURNPLUS("turnplus"),

    /** Только Reality (VLESS) на Xray/sing-box, без turnplus-server. Временно недоступен. */
    REALITY("reality"),
    ;

    /**
     * На VPS установлен turnplus-server (WDTT/DTLS-движок), который клиент может зеркалить
     * в свой реестр WDTT-серверов. В [REALITY] движка нет — только Reality + агент-контроллер.
     */
    val hasWdttEngine: Boolean
        get() = this != REALITY

    companion object {
        fun fromId(v: String?): DeployMode =
            entries.firstOrNull { it.id == v?.trim()?.lowercase() } ?: TURNPLUS
    }
}

/** Описание собственного VPS-сервера для SSH-деплоя и управления через Admin API. */
data class ManagedVpsServer(
    val id: String = "",
    val name: String = "",
    val host: String = "",
    val sshPort: Int = 22,
    val sshLogin: String = "root",
    val sshPassword: String = "",
    val sshUseKey: Boolean = false,
    val sshPrivateKey: String = "",
    val sshKeyPassphrase: String = "",
    val sshKeyName: String = "",
    val ownerPassword: String = "",
    val vkHashes: String = "",
    val dns1: String = "1.1.1.1",
    val dns2: String = "1.0.0.1",
    val manualPorts: Boolean = false,
    val dtlsPort: Int = 56000,
    val wgPort: Int = 56001,
    val directPort: Int = 56002,
    val rawPort: Int = 56003,
    val adminPort: Int = 56002,
    val adminApiToken: String = "",
    val adminCertPin: String = "",
    val diagKey: String = "",
    val binarySource: BinarySourceMode = BinarySourceMode.BUNDLED_ASSET,
    val binaryUrl: String = DEFAULT_BINARY_URL,
    val uploadViaPhone: Boolean = false,
    val clientServerId: String = "",
    val serverVersion: String = "",
    val countryCode: String = "",
    val lastDeployedAt: Long = 0L,
    val lastDeployStatus: String = "",
    // --- Агент turnplus-agent (сервер 0.3.0+): HTTPS API на agentPort, TLS-пин agentCertPin. ---
    /** Порт HTTPS-агента; 0 = агент не деплоился (сервер «старый», управление только через adminPort). */
    val agentPort: Int = 0,
    /** Bearer-токен агента (шифруется через [com.turnplus.core.security.SecureStringStore]). */
    val agentToken: String = "",
    /** Отпечаток TLS-сертификата агента в формате "sha256/<base64 DER>". */
    val agentCertPin: String = "",
    /** Выбранный при деплое режим (combo / turnplus / reality). По умолчанию — только TURNPLUS. */
    val deployMode: DeployMode = DeployMode.TURNPLUS,
    /** SNI, который Reality-модуль использует для маскировки. */
    val realitySni: String = "",
    /** Публичный ключ Reality (pbk) — не секрет, отдаётся клиентам в ссылке VLESS. */
    val realityPublicKey: String = "",
    /** Short ID Reality (sid). */
    val realityShortId: String = "",
) {
    companion object {
        const val BUNDLED_SERVER_VERSION = "0.4.0"
        const val DEFAULT_BINARY_URL =
            "https://github.com/skywhyzer/turnplus-server/releases/latest/download/turnplus-server-linux-{arch}"
    }

    val effectiveName: String
        get() = name.ifBlank { host.ifBlank { "Новый сервер" } }
}

/**
 * Зашифрованное хранилище управляемых VPS-серверов в DataStore.
 * Все чувствительные поля (SSH-пароль/ключ, пароль владельца, Admin API token, diagKey)
 * шифруются через [SecureStringStore] (AndroidKeyStore AES-256-GCM).
 */
class ManagedServersStore(context: Context) {

    companion object {
        private val IDS_KEY = stringPreferencesKey("managed_ids")

        private fun nameKey(id: String) = stringPreferencesKey("vps_name_$id")
        private fun hostKey(id: String) = stringPreferencesKey("vps_host_$id")
        private fun sshPortKey(id: String) = intPreferencesKey("vps_ssh_port_$id")
        private fun sshLoginKey(id: String) = stringPreferencesKey("vps_ssh_login_$id")
        private fun sshPassKey(id: String) = stringPreferencesKey("vps_ssh_pass_$id")
        private fun sshUseKeyKey(id: String) = booleanPreferencesKey("vps_ssh_use_key_$id")
        private fun sshPrivKey(id: String) = stringPreferencesKey("vps_ssh_priv_key_$id")
        private fun sshKeyPassKey(id: String) = stringPreferencesKey("vps_ssh_key_pass_$id")
        private fun sshKeyNameKey(id: String) = stringPreferencesKey("vps_ssh_key_name_$id")
        private fun ownerPassKey(id: String) = stringPreferencesKey("vps_owner_pass_$id")
        private fun vkHashesKey(id: String) = stringPreferencesKey("vps_vk_hashes_$id")
        private fun dns1Key(id: String) = stringPreferencesKey("vps_dns1_$id")
        private fun dns2Key(id: String) = stringPreferencesKey("vps_dns2_$id")
        private fun manualPortsKey(id: String) = booleanPreferencesKey("vps_manual_ports_$id")
        private fun dtlsPortKey(id: String) = intPreferencesKey("vps_dtls_port_$id")
        private fun wgPortKey(id: String) = intPreferencesKey("vps_wg_port_$id")
        private fun directPortKey(id: String) = intPreferencesKey("vps_direct_port_$id")
        private fun rawPortKey(id: String) = intPreferencesKey("vps_raw_port_$id")
        private fun adminPortKey(id: String) = intPreferencesKey("vps_admin_port_$id")
        private fun adminTokenKey(id: String) = stringPreferencesKey("vps_admin_token_$id")
        private fun adminPinKey(id: String) = stringPreferencesKey("vps_admin_pin_$id")
        private fun diagKeyKey(id: String) = stringPreferencesKey("vps_diag_key_$id")
        private fun binSourceKey(id: String) = stringPreferencesKey("vps_bin_source_$id")
        private fun binUrlKey(id: String) = stringPreferencesKey("vps_bin_url_$id")
        private fun uploadViaPhoneKey(id: String) = booleanPreferencesKey("vps_upload_via_phone_$id")
        private fun clientServerIdKey(id: String) = stringPreferencesKey("vps_client_srv_id_$id")
        private fun serverVersionKey(id: String) = stringPreferencesKey("vps_server_version_$id")
        private fun countryCodeKey(id: String) = stringPreferencesKey("vps_country_code_$id")
        private fun lastDeployedKey(id: String) = longPreferencesKey("vps_last_deployed_$id")
        private fun lastStatusKey(id: String) = stringPreferencesKey("vps_last_status_$id")
        private fun agentPortKey(id: String) = intPreferencesKey("vps_agent_port_$id")
        private fun agentTokenKey(id: String) = stringPreferencesKey("vps_agent_token_$id")
        private fun agentPinKey(id: String) = stringPreferencesKey("vps_agent_pin_$id")
        private fun deployModeKey(id: String) = stringPreferencesKey("vps_deploy_mode_$id")
        private fun realitySniKey(id: String) = stringPreferencesKey("vps_reality_sni_$id")
        private fun realityPbkKey(id: String) = stringPreferencesKey("vps_reality_pbk_$id")
        private fun realitySidKey(id: String) = stringPreferencesKey("vps_reality_sid_$id")

        private fun csvIds(raw: String?): List<String> =
            raw.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

        /** Префикс шифротекста [SecureStringStore] (`v1:<b64iv>:<b64ct>`), см. также ServerRegistry. */
        private const val SECURE_PREFIX = "v1:"
    }

    private val appContext = context.applicationContext
    private val dataStore = appContext.managedServersDataStore
    private val secureStore = SecureStringStore(appContext)

    private val data: Flow<Preferences> = dataStore.data.catch { emit(emptyPreferences()) }

    fun servers(): Flow<List<ManagedVpsServer>> = data.map { prefs ->
        csvIds(prefs[IDS_KEY]).map { id -> fromPrefs(prefs, id) }
    }.flowOn(Dispatchers.IO)

    suspend fun getById(id: String): ManagedVpsServer? = withContext(Dispatchers.IO) {
        val prefs = data.first()
        if (id !in csvIds(prefs[IDS_KEY])) return@withContext null
        fromPrefs(prefs, id)
    }

    suspend fun upsert(server: ManagedVpsServer): ManagedVpsServer = withContext(Dispatchers.IO) {
        val id = server.id.ifBlank { UUID.randomUUID().toString().replace("-", "").take(12) }
        val normalized = server.copy(id = id)
        dataStore.edit { prefs ->
            val ids = csvIds(prefs[IDS_KEY]).toMutableList()
            if (id !in ids) ids.add(id)
            prefs[IDS_KEY] = ids.joinToString(",")
            putFields(prefs, id, normalized)
        }
        normalized
    }

    suspend fun remove(id: String) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            val ids = csvIds(prefs[IDS_KEY])
            prefs[IDS_KEY] = (ids - id).joinToString(",")
            listOf(
                nameKey(id), hostKey(id), sshLoginKey(id), sshPassKey(id),
                sshPrivKey(id), sshKeyPassKey(id), sshKeyNameKey(id),
                ownerPassKey(id), vkHashesKey(id), dns1Key(id), dns2Key(id),
                adminTokenKey(id), adminPinKey(id), diagKeyKey(id),
                binSourceKey(id), binUrlKey(id), clientServerIdKey(id), serverVersionKey(id), countryCodeKey(id), lastStatusKey(id),
                agentTokenKey(id), agentPinKey(id), deployModeKey(id),
                realitySniKey(id), realityPbkKey(id), realitySidKey(id),
            ).forEach { prefs.remove(it) }
            listOf(
                sshPortKey(id), dtlsPortKey(id), wgPortKey(id),
                directPortKey(id), rawPortKey(id), adminPortKey(id),
                agentPortKey(id),
            ).forEach { prefs.remove(it) }
            listOf(sshUseKeyKey(id), manualPortsKey(id), uploadViaPhoneKey(id))
                .forEach { prefs.remove(it) }
            prefs.remove(lastDeployedKey(id))
        }
    }

    /**
     * Чтение секрета: сперва расшифровка (`v1:…`); если значение хранится plaintext без
     * шифро-префикса (legacy-запись до включения Keystore) — вернуть его как есть, а не пустую
     * строку (как в [com.turnplus.app.servers.ServerRegistry.readSecret]). Ошибка/невозможность
     * расшифровки зашифрованного значения по-прежнему даёт пустую строку — секрет не «протекает»
     * и не превращается в мусор. Совместимо с [putSecret]: тот пишет только `v1:`-шифротекст.
     */
    private fun readSecret(prefs: Preferences, key: Preferences.Key<String>): String {
        val stored = prefs[key]
        val decrypted = secureStore.decrypt(stored)
        if (!decrypted.isNullOrEmpty()) return decrypted
        if (!stored.isNullOrBlank() && !stored.startsWith(SECURE_PREFIX)) return stored
        return ""
    }

    private fun putSecret(prefs: MutablePreferences, key: Preferences.Key<String>, value: String) {
        if (value.isBlank()) prefs.remove(key) else prefs[key] = secureStore.encrypt(value)
    }

    private fun fromPrefs(prefs: Preferences, id: String): ManagedVpsServer = ManagedVpsServer(
        id = id,
        name = prefs[nameKey(id)] ?: "",
        host = prefs[hostKey(id)] ?: "",
        sshPort = prefs[sshPortKey(id)] ?: 22,
        sshLogin = prefs[sshLoginKey(id)] ?: "root",
        sshPassword = readSecret(prefs, sshPassKey(id)),
        sshUseKey = prefs[sshUseKeyKey(id)] ?: false,
        sshPrivateKey = readSecret(prefs, sshPrivKey(id)),
        sshKeyPassphrase = readSecret(prefs, sshKeyPassKey(id)),
        sshKeyName = prefs[sshKeyNameKey(id)] ?: "",
        ownerPassword = readSecret(prefs, ownerPassKey(id)),
        vkHashes = prefs[vkHashesKey(id)] ?: "",
        dns1 = prefs[dns1Key(id)] ?: "1.1.1.1",
        dns2 = prefs[dns2Key(id)] ?: "1.0.0.1",
        manualPorts = prefs[manualPortsKey(id)] ?: false,
        dtlsPort = prefs[dtlsPortKey(id)] ?: 56000,
        wgPort = prefs[wgPortKey(id)] ?: 56001,
        directPort = prefs[directPortKey(id)] ?: 56002,
        rawPort = prefs[rawPortKey(id)] ?: 56003,
        adminPort = prefs[adminPortKey(id)] ?: 56002,
        adminApiToken = readSecret(prefs, adminTokenKey(id)),
        adminCertPin = prefs[adminPinKey(id)] ?: "",
        diagKey = readSecret(prefs, diagKeyKey(id)),
        binarySource = BinarySourceMode.fromId(prefs[binSourceKey(id)]),
        binaryUrl = prefs[binUrlKey(id)]?.ifBlank { ManagedVpsServer.DEFAULT_BINARY_URL }
            ?: ManagedVpsServer.DEFAULT_BINARY_URL,
        uploadViaPhone = prefs[uploadViaPhoneKey(id)] ?: false,
        clientServerId = prefs[clientServerIdKey(id)] ?: "",
        serverVersion = prefs[serverVersionKey(id)] ?: "",
        countryCode = prefs[countryCodeKey(id)] ?: "",
        lastDeployedAt = prefs[lastDeployedKey(id)] ?: 0L,
        lastDeployStatus = prefs[lastStatusKey(id)] ?: "",
        agentPort = prefs[agentPortKey(id)] ?: 0,
        agentToken = readSecret(prefs, agentTokenKey(id)),
        agentCertPin = prefs[agentPinKey(id)] ?: "",
        deployMode = DeployMode.fromId(prefs[deployModeKey(id)]),
        realitySni = prefs[realitySniKey(id)] ?: "",
        realityPublicKey = prefs[realityPbkKey(id)] ?: "",
        realityShortId = prefs[realitySidKey(id)] ?: "",
    )

    private fun putFields(prefs: MutablePreferences, id: String, s: ManagedVpsServer) {
        prefs[nameKey(id)] = s.name
        prefs[hostKey(id)] = s.host
        prefs[sshPortKey(id)] = s.sshPort
        prefs[sshLoginKey(id)] = s.sshLogin
        putSecret(prefs, sshPassKey(id), s.sshPassword)
        prefs[sshUseKeyKey(id)] = s.sshUseKey
        putSecret(prefs, sshPrivKey(id), s.sshPrivateKey)
        putSecret(prefs, sshKeyPassKey(id), s.sshKeyPassphrase)
        prefs[sshKeyNameKey(id)] = s.sshKeyName
        putSecret(prefs, ownerPassKey(id), s.ownerPassword)
        prefs[vkHashesKey(id)] = s.vkHashes
        prefs[dns1Key(id)] = s.dns1
        prefs[dns2Key(id)] = s.dns2
        prefs[manualPortsKey(id)] = s.manualPorts
        prefs[dtlsPortKey(id)] = s.dtlsPort
        prefs[wgPortKey(id)] = s.wgPort
        prefs[directPortKey(id)] = s.directPort
        prefs[rawPortKey(id)] = s.rawPort
        prefs[adminPortKey(id)] = s.adminPort
        putSecret(prefs, adminTokenKey(id), s.adminApiToken)
        prefs[adminPinKey(id)] = s.adminCertPin
        putSecret(prefs, diagKeyKey(id), s.diagKey)
        prefs[binSourceKey(id)] = s.binarySource.id
        prefs[binUrlKey(id)] = s.binaryUrl
        prefs[uploadViaPhoneKey(id)] = s.uploadViaPhone
        prefs[clientServerIdKey(id)] = s.clientServerId
        prefs[serverVersionKey(id)] = s.serverVersion
        prefs[countryCodeKey(id)] = s.countryCode.uppercase()
        prefs[lastDeployedKey(id)] = s.lastDeployedAt
        prefs[lastStatusKey(id)] = s.lastDeployStatus
        prefs[agentPortKey(id)] = s.agentPort
        putSecret(prefs, agentTokenKey(id), s.agentToken)
        prefs[agentPinKey(id)] = s.agentCertPin
        prefs[deployModeKey(id)] = s.deployMode.id
        prefs[realitySniKey(id)] = s.realitySni
        prefs[realityPbkKey(id)] = s.realityPublicKey
        prefs[realitySidKey(id)] = s.realityShortId
    }
}
