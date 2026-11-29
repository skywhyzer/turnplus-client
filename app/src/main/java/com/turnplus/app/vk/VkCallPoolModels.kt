package com.turnplus.app.vk

import java.util.UUID

enum class VkCallStatus {
    UNKNOWN,
    CHECKING,
    WORKING,
    UNREACHABLE,
    CAPTCHA,
    RATE_LIMITED,
}

enum class VkCallSource {
    GENERATED,
    MANUAL,
}

data class VkPoolCall(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val hash: String,
    val joinUrl: String = "https://vk.com/call/join/$hash",
    val source: VkCallSource = VkCallSource.GENERATED,
    val status: VkCallStatus = VkCallStatus.UNKNOWN,
    val connectLatencyMs: Long? = null,
    val apiLatencyMs: Long? = null,
    val turnLatencyMs: Long? = null,
    val lastCheckedAtMs: Long? = null,
    val lastError: String? = null,
    val excludedUntilCheck: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis(),
) {
    val isAvailableForSession: Boolean
        get() = !excludedUntilCheck && status == VkCallStatus.WORKING
}

data class VkAccountState(
    val connected: Boolean = false,
    val userId: String = "",
    val displayName: String = "",
    val updatedAtMs: Long = 0L,
)

data class VkPoolState(
    val account: VkAccountState = VkAccountState(),
    val calls: List<VkPoolCall> = emptyList(),
    val usePoolInTurnplus: Boolean = false,
    val activeSessionHash: String? = null,
) {
    val availableCalls: List<VkPoolCall>
        get() = calls.filter { it.isAvailableForSession }

    val availableCount: Int
        get() = availableCalls.size

    val totalCount: Int
        get() = calls.size
}

object VkCallPoolLogic {

    private val VALID_HASH_REGEX = Regex("^[A-Za-z0-9_-]{6,128}$")

    /**
     * Извлекает и проверяет хеш приглашения VK из ссылки вида
     * https://vk.com/call/join/<hash> или сырого хеша.
     * Возвращает null, если строка не похожа на корректное приглашение.
     */
    fun normalizeInviteHash(rawInput: String): String? {
        var s = rawInput.trim().trim('<', '>', '"', '\'')
        if (s.isEmpty()) return null

        val lower = s.lowercase()
        val marker = "/call/join/"
        val idx = lower.indexOf(marker)
        if (idx >= 0) {
            s = s.substring(idx + marker.length)
        } else if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return null
        }

        val cut = s.indexOfAny(charArrayOf('?', '#', '/'))
        if (cut >= 0) s = s.substring(0, cut)
        s = s.trim().trim('/')
        return s.takeIf { VALID_HASH_REGEX.matches(it) }
    }

    fun parseInviteHashes(rawInput: String): List<String> =
        rawInput.split(',', ';', ' ', '\t', '\n', '\r')
            .mapNotNull { normalizeInviteHash(it) }
            .distinct()

    /**
     * Отбирает упорядоченный список хешей для запуска/переключения сессии:
     * 1) Сначала все проверенные WORKING звонки (не исключённые), отсортированные
     *    по возрастанию времени подключения (connectLatencyMs).
     * 2) Если проверенных рабочих звонков ещё нет и [includeUncheckedFallback] == true,
     *    берем непроверенные (UNKNOWN / RATE_LIMITED / CAPTCHA) как резерв, но
     *    никогда не берём UNREACHABLE или excludedUntilCheck == true.
     */
    fun selectHashesForSession(
        calls: List<VkPoolCall>,
        includeUncheckedFallback: Boolean = true,
    ): List<String> {
        val eligible = calls.filter { !it.excludedUntilCheck && it.status != VkCallStatus.UNREACHABLE }
        val working = eligible
            .filter { it.status == VkCallStatus.WORKING }
            .sortedWith(compareBy<VkPoolCall> { it.connectLatencyMs ?: Long.MAX_VALUE }.thenBy { it.createdAtMs })
            .map { it.hash }
            .distinct()
        if (working.isNotEmpty() || !includeUncheckedFallback) {
            return working
        }
        return eligible
            .filter { it.status != VkCallStatus.CHECKING }
            .map { it.hash }
            .distinct()
    }
}
