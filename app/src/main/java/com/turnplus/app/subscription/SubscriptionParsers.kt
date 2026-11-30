// TURNPLUS Client — app: парсеры содержимого подписок (core-интерфейс SubscriptionParser).
// Форматы: qwdtt-json, uri-list (base64/plain), qwdtt-link; авто-детект — detectAndParse.
package com.turnplus.app.subscription

import com.turnplus.core.model.ServerEntry
import com.turnplus.core.subscription.ParsedSubscription
import com.turnplus.core.subscription.SubscriptionParseException
import com.turnplus.core.subscription.SubscriptionParser
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64

/** Имя подписки, если источник не передал метаданных. */
internal const val DEFAULT_SUBSCRIPTION_NAME = "Импорт"

/** Максимум уровней вложенного base64 при авто-детекте. */
private const val MAX_BASE64_DEPTH = 2

/** Результат авто-детекта: разобранная подписка + ключ распознанного формата. */
internal data class DetectedSubscription(
    val parsed: ParsedSubscription,
    val formatKey: String,
)

// ---------------------------------------------------------------------------
// qwdtt-json: JSON-подписка со всеми алиасами полей
// ---------------------------------------------------------------------------

/**
 * Парсер JSON-подписки qWDTT (объект с метаданными или корневой массив профилей).
 * Алиасы: profiles↔servers, password↔pass, hashes↔vkHashes, workers↔workersPerHash,
 * port↔listenPort, subscriptionName↔groupName, description↔info,
 * trafficUsedMb↔trafficMb, trafficLimitMb↔trafficLimit, updatedAt↔updated.
 * Пустой список профилей — исключение.
 */
object QwdttJsonParser : SubscriptionParser {
    override val formatKey: String = "qwdtt-json"

    override fun canParse(content: String, sourceUrl: String): Boolean {
        val trimmed = content.trimStart()
        return trimmed.startsWith("{") || trimmed.startsWith("[")
    }

    override fun parse(content: String, sourceUrl: String): ParsedSubscription =
        parseDetailed(content).parsed

    /** Полный разбор с ключом формата (используется авто-детектом). */
    internal fun parseDetailed(content: String): DetectedSubscription {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) throw SubscriptionParseException("Пустое содержимое подписки")
        val servers = mutableListOf<ServerEntry>()
        if (trimmed.startsWith("{")) {
            val root = try {
                JSONObject(trimmed)
            } catch (e: JSONException) {
                throw SubscriptionParseException("Некорректный JSON подписки: не удалось разобрать объект")
            }
            val profiles = root.optJSONArray("profiles") ?: root.optJSONArray("servers")
            if (profiles != null) {
                collectWdttServers(profiles, servers)
                requireNonEmpty(servers)
                return DetectedSubscription(
                    ParsedSubscription(
                        name = root.strField("subscriptionName", "groupName")
                            .ifEmpty { DEFAULT_SUBSCRIPTION_NAME },
                        description = root.strField("description", "info"),
                        trafficLimitMb = root.doubleField("trafficLimitMb", "trafficLimit"),
                        trafficUsedMb = root.doubleField("trafficUsedMb", "trafficMb"),
                        updatedAt = parseTimestampFlexible(root.strField("updatedAt", "updated")),
                        servers = servers.toList(),
                    ),
                    formatKey,
                )
            }
            val single = parseJsonProfile(trimmed)
                ?: throw SubscriptionParseException("В JSON-подписке нет списка профилей (profiles/servers)")
            return DetectedSubscription(
                ParsedSubscription(
                    name = single.displayName.ifEmpty { DEFAULT_SUBSCRIPTION_NAME },
                    servers = listOf(single),
                ),
                formatKey,
            )
        }
        // Корневой массив профилей; имя группы — из groupName первого элемента.
        val array = try {
            JSONArray(trimmed)
        } catch (e: JSONException) {
            throw SubscriptionParseException("Некорректный JSON подписки: не удалось разобрать массив")
        }
        val groupName = array.optJSONObject(0)
            ?.strField("groupName", "subscriptionName")
            .orEmpty()
        collectWdttServers(array, servers)
        requireNonEmpty(servers)
        return DetectedSubscription(
            ParsedSubscription(
                name = groupName.ifEmpty { DEFAULT_SUBSCRIPTION_NAME },
                servers = servers.toList(),
            ),
            formatKey,
        )
    }

    /** Профили без peer пропускаются (как в qWDTT SubscriptionImport). */
    private fun collectWdttServers(array: JSONArray, out: MutableList<ServerEntry>) {
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val server = wdttServerFromJsonObject(obj) ?: continue
            out.add(ServerEntry.Wdtt(server))
        }
    }

    private fun requireNonEmpty(servers: List<ServerEntry>) {
        if (servers.isEmpty()) {
            throw SubscriptionParseException("В подписке нет профилей (список пуст или профили без адреса peer)")
        }
    }
}

// ---------------------------------------------------------------------------
// uri-list: base64 или plain-список ссылок
// ---------------------------------------------------------------------------

/**
 * Парсер списка ссылок: base64 (стандартный и URL-safe, с паддингом и без,
 * с переносами строк) ИЛИ plain-список. Поддерживаемые строки: vless://,
 * hysteria2://, hy2://, qwdtt://, wdtt://. Имя подписки — из комментария
 * «#SUBSCRIBE <имя>», иначе «Импорт». Битые строки пропускаются, чтобы один
 * мусор не блокировал импорт остальных серверов.
 */
object UriListParser : SubscriptionParser {
    override val formatKey: String = "uri-list"

    override fun canParse(content: String, sourceUrl: String): Boolean {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.contains("://")) return true
        return looksLikeBase64(trimmed)
    }

    override fun parse(content: String, sourceUrl: String): ParsedSubscription {
        var text = content.trim()
        if (text.isEmpty()) throw SubscriptionParseException("Пустое содержимое подписки")
        // Base64-обёртка: внутри — список ссылок.
        if (!text.contains("://") && looksLikeBase64(text)) {
            tryDecodeBase64(text)?.let { decoded ->
                if (decoded.isNotBlank()) text = decoded
            }
        }
        var subscriptionName = ""
        val servers = mutableListOf<ServerEntry>()
        for (rawLine in text.split('\n', '\r')) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                // Комментарий-заголовок: «#SUBSCRIBE Имя подписки».
                if (line.lowercase().startsWith("#subscribe") && subscriptionName.isEmpty()) {
                    val label = line.drop("#subscribe".length)
                        .trimStart(':', '=', ' ', '\t')
                        .trim()
                    if (label.isNotEmpty()) subscriptionName = label
                }
                continue
            }
            val entry = try {
                parseServerLink(line)
            } catch (e: SubscriptionParseException) {
                null // битая строка — пропускаем, чтобы не ронять всю подписку
            }
            entry?.let { servers.add(it) }
        }
        if (servers.isEmpty()) {
            throw SubscriptionParseException(
                "В подписке нет поддерживаемых ссылок (ожидались vless://, hysteria2://, qwdtt://)"
            )
        }
        return ParsedSubscription(
            name = subscriptionName.ifEmpty { DEFAULT_SUBSCRIPTION_NAME },
            servers = servers.toList(),
        )
    }

    /** Разбор одной строки-ссылки; null — схема не поддерживается. */
    internal fun parseServerLink(line: String): ServerEntry? {
        val lower = line.lowercase()
        return when {
            lower.startsWith("vless://") -> ServerEntry.Universal(parseVlessUri(line))
            lower.startsWith("hysteria2://") || lower.startsWith("hy2://") ->
                ServerEntry.Universal(parseHysteria2Uri(line))
            lower.startsWith("qwdtt://config") || lower.startsWith("qwdtt:config") ||
                lower.startsWith("wdtt://") -> ServerEntry.Wdtt(parseQwdttUri(line))
            else -> null
        }
    }
}

// ---------------------------------------------------------------------------
// qwdtt-link: единственная ссылка qwdtt://config
// ---------------------------------------------------------------------------

/** Парсер единичной ссылки qwdtt://config — подписка из одного WDTT-сервера. */
object QwdttLinkParser : SubscriptionParser {
    override val formatKey: String = "qwdtt-link"

    override fun canParse(content: String, sourceUrl: String): Boolean {
        val trimmed = content.trim().lowercase()
        return trimmed.startsWith("qwdtt://config") || trimmed.startsWith("qwdtt:config") ||
            trimmed.startsWith("wdtt://")
    }

    override fun parse(content: String, sourceUrl: String): ParsedSubscription {
        val server = parseQwdttUri(content.trim())
        return ParsedSubscription(
            name = server.name,
            servers = listOf(ServerEntry.Wdtt(server)),
        )
    }
}

// ---------------------------------------------------------------------------
// Авто-детект формата
// ---------------------------------------------------------------------------

/**
 * Авто-детект формата и разбор содержимого подписки.
 * Порядок: HTML-ошибка → JSON → ссылки/список → base64 (до 2 уровней вложенности).
 * HTML-страница — ошибка: сервер должен отдавать машинный формат (format=json).
 */
fun detectAndParse(content: String, sourceUrl: String): ParsedSubscription =
    detectAndParseDetailed(content, sourceUrl).parsed

/** То же, но с ключом распознанного формата (репозиторий пишет его в kindLabel). */
internal fun detectAndParseDetailed(content: String, sourceUrl: String): DetectedSubscription =
    detectInternal(content, sourceUrl, depth = 0)

private fun detectInternal(content: String, sourceUrl: String, depth: Int): DetectedSubscription {
    val trimmed = content.trim()
    if (trimmed.isEmpty()) throw SubscriptionParseException("Получено пустое содержимое подписки")
    val lower = trimmed.lowercase()
    if (lower.startsWith("<!doctype") || lower.startsWith("<html")) {
        throw SubscriptionParseException("Получена HTML-страница, нужен машинный формат (format=json)")
    }
    // JSON — объект или массив.
    if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
        return QwdttJsonParser.parseDetailed(trimmed)
    }
    // Список ссылок или единственная ссылка.
    if (trimmed.contains("://")) {
        val lines = trimmed.split('\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size == 1 && QwdttLinkParser.canParse(lines[0], sourceUrl)) {
            return DetectedSubscription(
                QwdttLinkParser.parse(lines[0], sourceUrl),
                QwdttLinkParser.formatKey,
            )
        }
        return DetectedSubscription(
            UriListParser.parse(trimmed, sourceUrl),
            UriListParser.formatKey,
        )
    }
    // Возможно, base64-обёртка — декодируем и пробуем распознать ещё раз.
    if (depth < MAX_BASE64_DEPTH && looksLikeBase64(trimmed)) {
        val decoded = tryDecodeBase64(trimmed)
        if (decoded != null && decoded.trim() != trimmed) {
            return detectInternal(decoded, sourceUrl, depth + 1)
        }
    }
    throw SubscriptionParseException(
        "Не удалось распознать формат подписки (ожидались JSON, base64 или список ссылок vless/hysteria2/qwdtt)"
    )
}

// ---------------------------------------------------------------------------
// Вспомогательные функции
// ---------------------------------------------------------------------------

/** Быстрая проверка «похоже на base64»: только алфавит base64 (+URL-safe), «=» и пробельные. */
internal fun looksLikeBase64(text: String): Boolean {
    val compact = text.filterNot { it.isWhitespace() }
    if (compact.length < 8) return false
    for (c in compact) {
        val isBase64Char = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
            c == '+' || c == '/' || c == '=' || c == '-' || c == '_'
        if (!isBase64Char) return false
    }
    return true
}

/** Декодирование base64: стандартный и URL-safe, с/без паддинга, с переносами строк. */
internal fun tryDecodeBase64(text: String): String? {
    var normalized = text.filterNot { it.isWhitespace() }
    if (normalized.isEmpty()) return null
    // URL-safe алфавит приводим к стандартному.
    if (normalized.contains('-') || normalized.contains('_')) {
        normalized = normalized.replace('-', '+').replace('_', '/')
    }
    return try {
        // Mime-декодер пропускает переносы строк и не требует паддинга.
        String(Base64.getMimeDecoder().decode(normalized), Charsets.UTF_8)
    } catch (e: IllegalArgumentException) {
        null
    }
}

/**
 * Гибкий разбор метки времени из метаданных подписки:
 * число (мс или сек) | ISO-8601 instant | дата YYYY-MM-DD. null — не распознано.
 */
internal fun parseTimestampFlexible(value: String): Long? {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return null
    trimmed.toLongOrNull()?.let { number ->
        return if (number > 100_000_000_000L) number else number * 1000L
    }
    runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrNull()?.let { return it }
    runCatching {
        LocalDate.parse(trimmed).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    }.getOrNull()?.let { return it }
    return null
}
