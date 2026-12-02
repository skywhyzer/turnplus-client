// TURNPLUS Client — app: единая санитизация чувствительных данных для логов и отчётов.
package com.turnplus.app.logging

/**
 * Очищает пароли, токены, ключи шифрования/диагностики, секреты ссылок
 * (`vless://`, `hysteria2://`, `qwdtt://`), VK-хеши, приватные ключи и
 * идентификаторы устройств перед записью в лог или формированием отчёта.
 */
object LogSanitizer {

    private val PEM_PRIVATE_KEY = Regex(
        """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----""",
    )
    private val URI_USERINFO = Regex("""(?i)\b(vless|hysteria2|hy2|trojan|ss|socks5?)://[^\s@/'"]+(@)""")
    private val QWDTT_SENSITIVE_QUERY = Regex(
        """(?i)([?&](?:pass|password|dk|hashes|vk|token|auth|secret|key)=)[^&\s"'<>]+""",
    )
    private val WDTT_LEGACY_URI = Regex("""(?i)\bwdtt://[^\s"'<>]+""")
    private val KEY_VALUE_SECRET = Regex(
        """(?i)\b(pass|password|token|auth|uuid|secret|key|diag_?key|admin_?(?:api_)?token|pbk|sid|obfs-password|private_?key|passphrase|device_?id)\s*[:=]\s*("[^"]*"|'[^']*'|[^\s,;\]|)}]+)""",
    )
    private val CLI_FLAG_SECRET = Regex(
        """(?i)(?:^|\s)(-password|-vk|-diag-key|-socks-pass|-socks-user|-device-id)\s+("[^"]*"|'[^']*'|\S+)""",
    )
    private val VK_CALL_URL = Regex("""(?i)(vk\.com/call/join/)[A-Za-z0-9_-]+""")
    private val OK_CALL_URL = Regex("""(?i)(ok\.ru/joincall/)[A-Za-z0-9_-]+""")
    private val VK_HASH_PHRASE = Regex("""(?i)(хеш(?:а|и|ей)?\s*[:=]\s*)([A-Za-z0-9_-]{6,})""")
    private val PIPE_SECRET_CMD = Regex(
        """(?i)\b(TURN_CREDS|CAPTCHA_RESULT|VK_AUTH_REQUIRED|GETCONF|GETCONF_RAW|AUTH)\|[^\r\n]+""",
    )
    private val SUB_URL_TOKEN = Regex("""(?i)(https?://[^\s/]+/(?:sub|s|api/sub)/)[^\s?#"'<>]+""")
    private val Q_PASSWORD = Regex("""\bq_[A-Za-z0-9]{6,}\b""")
    private val BEARER_HEADER = Regex("""(?i)\b(Bearer|Authorization)\s+[A-Za-z0-9._~+/=-]{8,}""")

    /** Маскирует все секреты в произвольном тексте лога или диагностического отчёта. */
    fun sanitize(message: String): String {
        if (message.isEmpty()) return message
        var s = message
        s = PEM_PRIVATE_KEY.replace(s, "[PRIVATE_KEY_REDACTED]")
        s = URI_USERINFO.replace(s) { m -> "${m.groupValues[1]}://***@" }
        s = WDTT_LEGACY_URI.replace(s, "wdtt://***")
        s = QWDTT_SENSITIVE_QUERY.replace(s) { m -> "${m.groupValues[1]}***" }
        s = VK_CALL_URL.replace(s) { m -> "${m.groupValues[1]}***" }
        s = OK_CALL_URL.replace(s) { m -> "${m.groupValues[1]}***" }
        s = SUB_URL_TOKEN.replace(s) { m -> "${m.groupValues[1]}***" }
        s = PIPE_SECRET_CMD.replace(s) { m -> "${m.groupValues[1]}|***" }
        s = CLI_FLAG_SECRET.replace(s) { m ->
            val prefix = if (m.value.startsWith(" ")) " " else ""
            "$prefix${m.groupValues[1]} ***"
        }
        s = KEY_VALUE_SECRET.replace(s) { m -> "${m.groupValues[1]}=***" }
        s = VK_HASH_PHRASE.replace(s) { m -> "${m.groupValues[1]}***" }
        s = BEARER_HEADER.replace(s) { m -> "${m.groupValues[1]} ***" }
        s = Q_PASSWORD.replace(s, "q_***")
        return s
    }

    /** Маскирует URL подписки, оставляя схему и домен без пути-токена и query-параметров. */
    fun sanitizeSubscriptionUrl(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return ""
        val withoutQuery = trimmed.substringBefore('?').substringBefore('#')
        val schemeIdx = withoutQuery.indexOf("://")
        if (schemeIdx < 0) return "***"
        val slashAfterHost = withoutQuery.indexOf('/', schemeIdx + 3)
        return if (slashAfterHost < 0) withoutQuery else "${withoutQuery.substring(0, slashAfterHost)}/***"
    }

    /** Маскирует короткий секрет/токен/ID: первые 2-3 символа + `…` или `***`. */
    fun maskToken(value: String): String {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return "нет"
        if (trimmed.length <= 4) return "***"
        return trimmed.take(3) + "…"
    }

    /**
     * Частично маскирует IP или домен сервера (сохраняет префикс/TLD для диагностики,
     * не раскрывая личный VPS при публикации в GitHub Issues).
     */
    fun maskHost(host: String): String {
        val cleaned = host.trim().removePrefix("[").removeSuffix("]")
        if (cleaned.isEmpty()) return "не задан"
        val octets = cleaned.split('.')
        if (octets.size == 4 && octets.all { it.toIntOrNull() in 0..255 }) {
            return "${octets[0]}.${octets[1]}.*.*"
        }
        if (':' in cleaned) {
            val head = cleaned.substringBefore(':')
            return if (head.isNotEmpty()) "$head::***" else "***"
        }
        val parts = cleaned.split('.')
        return if (parts.size >= 2) {
            val first = parts.first().take(2) + "***"
            "$first.${parts.last()}"
        } else {
            cleaned.take(2) + "***"
        }
    }
}
