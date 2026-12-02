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
    val joinUrl: String = if (hash.startsWith("http")) hash else "https://vk.com/call/join/$hash",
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

    /** Маркер ОК-ссылки приглашения в звонок (гостевой вход Одноклассников). */
    private const val OK_JOIN_MARKER = "ok.ru/joincall/"

    /** Канонический вид ОК-ссылки: хранится и передаётся в Go целиком. */
    private const val OK_JOIN_PREFIX = "https://ok.ru/joincall/"

    /** Хост ОК-ссылки: сам ok.ru или поддомен (m.ok.ru), схема http/https. */
    private val OK_HOST_PREFIX_REGEX = Regex("^(?:https?://)?(?:[a-z0-9-]+\\.)*$")

    /** Токен ОК-ссылки: буквы/цифры/-/_ (длина в контракте не ограничена). */
    private val OK_TOKEN_REGEX = Regex("^[A-Za-z0-9_-]+$")

    /**
     * Извлекает и проверяет приглашение из ссылки VK (https://vk.com/call/join/<hash>),
     * ссылки ОК (https://ok.ru/joincall/<token>) или сырого VK-хеша.
     * Для ОК возвращает КАНОНИЧЕСКУЮ полную ссылку — в таком виде она хранится
     * в пуле и передаётся в Go-движок (`-vk`). Иначе — VK-хеш.
     * Возвращает null, если строка не похожа на корректное приглашение.
     */
    fun normalizeInviteHash(rawInput: String): String? {
        var s = rawInput.trim().trim('<', '>', '"', '\'')
        if (s.isEmpty()) return null

        val lower = s.lowercase()

        // ОК-ссылка: приглашение гостевого входа в звонок Одноклассников.
        val okIdx = lower.indexOf(OK_JOIN_MARKER)
        if (okIdx >= 0 && OK_HOST_PREFIX_REGEX.matches(lower.substring(0, okIdx))) {
            var okToken = s.substring(okIdx + OK_JOIN_MARKER.length)
            val okCut = okToken.indexOfAny(charArrayOf('?', '#', '/'))
            if (okCut >= 0) okToken = okToken.substring(0, okCut)
            return okToken.trim().takeIf { OK_TOKEN_REGEX.matches(it) }
                ?.let { OK_JOIN_PREFIX + it }
        }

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
