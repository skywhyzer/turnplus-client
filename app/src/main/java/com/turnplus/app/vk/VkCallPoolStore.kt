package com.turnplus.app.vk

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.turnplus.core.security.SecureStringStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

private val Context.vkCallPoolDataStore by preferencesDataStore(name = "turnplus_vk_pool")

class VkCallPoolStore(context: Context) {

    private val appContext = context.applicationContext
    private val dataStore = appContext.vkCallPoolDataStore
    private val secureStore = SecureStringStore(appContext)

    companion object {
        const val DEFAULT_GENERATE_COUNT = 5
        const val MAX_POOL_SIZE = 20

        private val ACCOUNT_CONNECTED = booleanPreferencesKey("vk_account_connected")
        private val ACCOUNT_USER_ID = stringPreferencesKey("vk_account_user_id")
        private val ACCOUNT_DISPLAY_NAME = stringPreferencesKey("vk_account_display_name")
        private val ACCOUNT_UPDATED_AT = longPreferencesKey("vk_account_updated_at")
        private val ENCRYPTED_ACCESS_TOKEN = stringPreferencesKey("vk_encrypted_access_token")
        private val CALLS_JSON = stringPreferencesKey("vk_pool_calls_json")
        private val USE_POOL_IN_TURNPLUS = booleanPreferencesKey("vk_use_pool_in_turnplus")
        private val ACTIVE_SESSION_HASH = stringPreferencesKey("vk_active_session_hash")
    }

    private val data: Flow<Preferences> = dataStore.data.catch { emit(emptyPreferences()) }

    val state: Flow<VkPoolState> = data.map { prefs ->
        VkPoolState(
            account = VkAccountState(
                connected = prefs[ACCOUNT_CONNECTED] ?: false,
                userId = prefs[ACCOUNT_USER_ID] ?: "",
                displayName = prefs[ACCOUNT_DISPLAY_NAME] ?: "",
                updatedAtMs = prefs[ACCOUNT_UPDATED_AT] ?: 0L,
            ),
            calls = decodeCalls(prefs[CALLS_JSON]),
            usePoolInTurnplus = prefs[USE_POOL_IN_TURNPLUS] ?: false,
            activeSessionHash = prefs[ACTIVE_SESSION_HASH]?.takeIf { it.isNotBlank() },
        )
    }

    suspend fun currentState(): VkPoolState = state.first()

    suspend fun getAccessToken(): String? {
        val encrypted = data.first()[ENCRYPTED_ACCESS_TOKEN]
        return secureStore.decrypt(encrypted)?.takeIf { it.isNotBlank() }
    }

    suspend fun setAccountConnected(
        userId: String,
        displayName: String,
        accessToken: String,
    ) {
        val encrypted = secureStore.encrypt(accessToken)
        dataStore.edit { prefs ->
            prefs[ACCOUNT_CONNECTED] = true
            prefs[ACCOUNT_USER_ID] = userId.trim()
            prefs[ACCOUNT_DISPLAY_NAME] = displayName.trim().ifBlank { "Аккаунт" }
            prefs[ACCOUNT_UPDATED_AT] = System.currentTimeMillis()
            prefs[ENCRYPTED_ACCESS_TOKEN] = encrypted
        }
    }

    suspend fun updateAccessToken(accessToken: String) {
        val encrypted = secureStore.encrypt(accessToken)
        dataStore.edit { prefs ->
            prefs[ACCOUNT_CONNECTED] = true
            prefs[ACCOUNT_UPDATED_AT] = System.currentTimeMillis()
            prefs[ENCRYPTED_ACCESS_TOKEN] = encrypted
        }
    }

    suspend fun disconnectAccount() {
        dataStore.edit { prefs ->
            prefs[ACCOUNT_CONNECTED] = false
            prefs.remove(ACCOUNT_USER_ID)
            prefs.remove(ACCOUNT_DISPLAY_NAME)
            prefs.remove(ACCOUNT_UPDATED_AT)
            prefs.remove(ENCRYPTED_ACCESS_TOKEN)
        }
    }

    suspend fun setUsePoolInTurnplus(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[USE_POOL_IN_TURNPLUS] = enabled
        }
    }

    suspend fun setActiveSessionHash(hash: String?) {
        dataStore.edit { prefs ->
            if (hash.isNullOrBlank()) {
                prefs.remove(ACTIVE_SESSION_HASH)
            } else {
                prefs[ACTIVE_SESSION_HASH] = hash
            }
        }
    }

    suspend fun addCalls(
        hashes: List<String>,
        source: VkCallSource,
        replaceGenerated: Boolean = false,
        autoEnablePool: Boolean = true,
    ): List<VkPoolCall> {
        val normalized = hashes.mapNotNull { VkCallPoolLogic.normalizeInviteHash(it) }.distinct()
        if (normalized.isEmpty()) return emptyList()

        val added = mutableListOf<VkPoolCall>()
        dataStore.edit { prefs ->
            val current = decodeCalls(prefs[CALLS_JSON]).toMutableList()
            if (replaceGenerated) {
                current.removeAll { it.source == VkCallSource.GENERATED }
            }
            val existingHashes = current.map { it.hash }.toHashSet()
            var nextNum = current.size + 1
            for (h in normalized) {
                if (current.size >= MAX_POOL_SIZE) break
                if (existingHashes.contains(h)) continue
                val call = VkPoolCall(
                    id = UUID.randomUUID().toString(),
                    label = "Звонок #$nextNum",
                    hash = h,
                    // ОК-ссылка хранится целиком — она же и есть ссылка для копирования.
                    joinUrl = if (h.startsWith("http")) h else "https://vk.com/call/join/$h",
                    source = source,
                    status = VkCallStatus.UNKNOWN,
                )
                current.add(call)
                added.add(call)
                existingHashes.add(h)
                nextNum++
            }
            renumberDefaultLabels(current)
            prefs[CALLS_JSON] = encodeCalls(current)
            if (autoEnablePool && current.isNotEmpty()) {
                prefs[USE_POOL_IN_TURNPLUS] = true
            }
        }
        return added
    }

    suspend fun removeCall(callId: String) {
        dataStore.edit { prefs ->
            val current = decodeCalls(prefs[CALLS_JSON]).toMutableList()
            current.removeAll { it.id == callId }
            renumberDefaultLabels(current)
            prefs[CALLS_JSON] = encodeCalls(current)
            if (current.isEmpty()) {
                prefs.remove(ACTIVE_SESSION_HASH)
            }
        }
    }

    suspend fun markChecking(hashes: Set<String>) {
        if (hashes.isEmpty()) return
        dataStore.edit { prefs ->
            val current = decodeCalls(prefs[CALLS_JSON]).map { call ->
                if (hashes.contains(call.hash)) {
                    call.copy(status = VkCallStatus.CHECKING, lastError = null)
                } else {
                    call
                }
            }
            prefs[CALLS_JSON] = encodeCalls(current)
        }
    }

    suspend fun updateCheckResult(
        hash: String,
        status: VkCallStatus,
        totalMs: Long?,
        apiMs: Long?,
        turnMs: Long?,
        error: String?,
    ) {
        val now = System.currentTimeMillis()
        dataStore.edit { prefs ->
            val current = decodeCalls(prefs[CALLS_JSON]).map { call ->
                if (call.hash == hash) {
                    call.copy(
                        status = status,
                        connectLatencyMs = if (status == VkCallStatus.WORKING) totalMs else null,
                        apiLatencyMs = apiMs,
                        turnLatencyMs = turnMs,
                        lastCheckedAtMs = now,
                        lastError = error?.takeIf { it.isNotBlank() },
                        excludedUntilCheck = status != VkCallStatus.WORKING,
                    )
                } else {
                    call
                }
            }
            prefs[CALLS_JSON] = encodeCalls(current)
        }
    }

    suspend fun markRuntimeFailed(hash: String, reason: String) {
        val now = System.currentTimeMillis()
        dataStore.edit { prefs ->
            val current = decodeCalls(prefs[CALLS_JSON]).map { call ->
                if (call.hash == hash) {
                    call.copy(
                        status = VkCallStatus.UNREACHABLE,
                        lastError = reason.take(160).ifBlank { "Звонок не отвечает" },
                        lastCheckedAtMs = call.lastCheckedAtMs ?: now,
                        excludedUntilCheck = true,
                    )
                } else {
                    call
                }
            }
            prefs[CALLS_JSON] = encodeCalls(current)
            if (prefs[ACTIVE_SESSION_HASH] == hash) {
                prefs.remove(ACTIVE_SESSION_HASH)
            }
        }
    }

    private fun renumberDefaultLabels(calls: MutableList<VkPoolCall>) {
        val defaultPattern = Regex("^Звонок #\\d+$")
        calls.forEachIndexed { index, call ->
            if (defaultPattern.matches(call.label)) {
                calls[index] = call.copy(label = "Звонок #${index + 1}")
            }
        }
    }

    internal fun encodeCalls(calls: List<VkPoolCall>): String {
        val arr = JSONArray()
        for (c in calls) {
            val obj = JSONObject()
                .put("id", c.id)
                .put("label", c.label)
                .put("hash", c.hash)
                .put("join_url", c.joinUrl)
                .put("source", c.source.name)
                .put("status", c.status.name)
                .put("excluded", c.excludedUntilCheck)
                .put("created_at", c.createdAtMs)
            c.connectLatencyMs?.let { obj.put("latency_ms", it) }
            c.apiLatencyMs?.let { obj.put("api_ms", it) }
            c.turnLatencyMs?.let { obj.put("turn_ms", it) }
            c.lastCheckedAtMs?.let { obj.put("checked_at", it) }
            c.lastError?.let { obj.put("last_error", it) }
            arr.put(obj)
        }
        return arr.toString()
    }

    internal fun decodeCalls(raw: String?): List<VkPoolCall> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val result = ArrayList<VkPoolCall>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val hash = obj.optString("hash").trim()
                if (hash.isEmpty()) continue
                val source = runCatching {
                    VkCallSource.valueOf(obj.optString("source", VkCallSource.GENERATED.name))
                }.getOrDefault(VkCallSource.GENERATED)
                val status = runCatching {
                    VkCallStatus.valueOf(obj.optString("status", VkCallStatus.UNKNOWN.name))
                }.getOrDefault(VkCallStatus.UNKNOWN).let {
                    if (it == VkCallStatus.CHECKING) VkCallStatus.UNKNOWN else it
                }
                result.add(
                    VkPoolCall(
                        id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                        label = obj.optString("label").ifBlank { "Звонок #${i + 1}" },
                        hash = hash,
                        joinUrl = if (hash.startsWith("http")) {
                            hash
                        } else {
                            obj.optString("join_url").ifBlank { "https://vk.com/call/join/$hash" }
                        },
                        source = source,
                        status = status,
                        connectLatencyMs = if (obj.has("latency_ms")) obj.optLong("latency_ms") else null,
                        apiLatencyMs = if (obj.has("api_ms")) obj.optLong("api_ms") else null,
                        turnLatencyMs = if (obj.has("turn_ms")) obj.optLong("turn_ms") else null,
                        lastCheckedAtMs = if (obj.has("checked_at")) obj.optLong("checked_at") else null,
                        lastError = obj.optString("last_error").takeIf { it.isNotBlank() },
                        excludedUntilCheck = obj.optBoolean("excluded", false),
                        createdAtMs = obj.optLong("created_at", System.currentTimeMillis()),
                    ),
                )
            }
            result
        }.getOrDefault(emptyList())
    }
}
