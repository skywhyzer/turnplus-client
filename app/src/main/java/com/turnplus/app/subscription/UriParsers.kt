// TURNPLUS Client — app: разбор одиночных ссылок серверов и JSON-профилей.
// Чистые функции без Context: ручной разбор URI (устойчив к нестандартным
// символам, тестируется на JVM). Секреты в тексты исключений не попадают.
package com.turnplus.app.subscription

import com.turnplus.app.vk.VkCallPoolLogic
import com.turnplus.core.model.ProxyProtocol
import com.turnplus.core.model.ProxySpec
import com.turnplus.core.model.ServerEntry
import com.turnplus.core.model.WdttServer
import com.turnplus.core.subscription.SubscriptionParseException
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID

/** Порт по умолчанию для TLS-протоколов (vless/hysteria2). */
private const val DEFAULT_TLS_PORT = 443

/** DTLS-порт сервера WDTT по умолчанию. */
private const val DEFAULT_WDTT_DTLS_PORT = 56000

/** Локальный WireGuard-порт WDTT по умолчанию. */
private const val DEFAULT_WDTT_LISTEN_PORT = 9000

/** Воркеров на хеш по умолчанию (лимит протокола: 1..27). */
private const val DEFAULT_WDTT_WORKERS = 9

/** Максимум приглашений (VK-хешей / ОК-ссылок) на один сервер. */
private const val MAX_VK_HASHES = 6

/** Маркер VK-ссылки: всё до «/call/join/» срезается при нормализации хеша. */
private const val VK_CALL_JOIN_MARKER = "/call/join/"

/** Маркер ОК-ссылки: такое приглашение передаётся в Go целиком, без срезания префикса. */
private const val OK_CALL_JOIN_MARKER = "ok.ru/joincall/"

/** Ключи vless-параметров, попадающих в extras (uuid уходит в secret отдельно). */
private val VLESS_EXTRA_KEYS = listOf(
    "security", "sni", "fp", "pbk", "sid", "spsw", "type",
    "host", "path", "serviceName", "flow", "headerType",
    "mode", "extra", "alpn", "spx", "encryption",
)

/** Ключи hysteria2-параметров, попадающих в extras. */
private val HY2_EXTRA_KEYS = listOf("sni", "up", "down", "obfs", "obfs-password", "alpn")

/**
 * Маскирует секрет для безопасного упоминания в сообщениях/логах:
 * первые 3 символа + «…»; секреты короче 4 символов маскируются целиком.
 * Парсеры ниже устроены так, что секреты в тексты исключений вообще
 * не попадают; утилита задаёт общий стандарт для остальных слоёв приложения.
 */
fun maskSecret(secret: String): String =
    if (secret.length <= 3) "…" else secret.take(3) + "…"

/**
 * Детерминированный id сервера из содержимого: повторный импорт той же
 * ссылки/профиля даёт тот же id — серверный слой мёржит записи без дублей.
 */
private fun stableId(kind: String, seed: String): String =
    UUID.nameUUIDFromBytes("$kind:$seed".toByteArray(Charsets.UTF_8)).toString()

// ---------------------------------------------------------------------------
// Разбор URI (ручной: без java.net.URI и android.net.Uri)
// ---------------------------------------------------------------------------

/** Распарсенная ссылка scheme://[userinfo@]host[:port][?query][#fragment]. */
private class UriParts(
    val scheme: String,
    val userinfo: String,
    val host: String,
    val portText: String,
    val query: Map<String, String>,
    val fragment: String,
)

/**
 * Разбирает ссылку scheme://[userinfo@]host[:port][?query][#fragment].
 * Бросает [SubscriptionParseException] при отсутствии схемы.
 */
private fun splitUri(raw: String): UriParts {
    val trimmed = raw.trim()
    val schemeEnd = trimmed.indexOf("://")
    if (schemeEnd <= 0) {
        throw SubscriptionParseException("Некорректная ссылка: отсутствует схема (ожидается схема://...)")
    }
    val scheme = trimmed.substring(0, schemeEnd).lowercase()
    var rest = trimmed.substring(schemeEnd + 3)

    // Fragment (имя сервера) — до конца строки.
    var fragment = ""
    val hashIdx = rest.indexOf('#')
    if (hashIdx >= 0) {
        fragment = decodePercent(rest.substring(hashIdx + 1)).trim()
        rest = rest.substring(0, hashIdx)
    }

    // Query — между '?' и fragment.
    var queryText = ""
    val queryIdx = rest.indexOf('?')
    if (queryIdx >= 0) {
        queryText = rest.substring(queryIdx + 1)
        rest = rest.substring(0, queryIdx)
    }

    // Authority — до первого '/' (path этим парсерам не нужен).
    var authority = rest
    val slashIdx = rest.indexOf('/')
    if (slashIdx >= 0) authority = rest.substring(0, slashIdx)

    var userinfo = ""
    var hostPort = authority
    val atIdx = authority.lastIndexOf('@')
    if (atIdx >= 0) {
        userinfo = decodePercent(authority.substring(0, atIdx))
        hostPort = authority.substring(atIdx + 1)
    }

    var host = hostPort
    var portText = ""
    if (hostPort.startsWith("[")) {
        // IPv6: [адрес]:порт.
        val closeIdx = hostPort.indexOf(']')
        if (closeIdx < 0) {
            throw SubscriptionParseException("Некорректная ссылка: не закрыт IPv6-адрес [..]")
        }
        host = hostPort.substring(0, closeIdx + 1)
        val afterBrackets = hostPort.substring(closeIdx + 1)
        if (afterBrackets.startsWith(":")) portText = afterBrackets.substring(1)
    } else {
        val colonIdx = hostPort.lastIndexOf(':')
        if (colonIdx >= 0) {
            host = hostPort.substring(0, colonIdx)
            portText = hostPort.substring(colonIdx + 1)
        }
    }
    return UriParts(
        scheme = scheme,
        userinfo = userinfo.trim(),
        host = host.trim(),
        portText = portText.trim(),
        query = parseQueryParams(queryText),
        fragment = fragment,
    )
}

/**
 * Разбор query-строки в карту. Значения percent-decodятся; «+» НЕ превращается
 * в пробел — в паролях и хешах символ «+» валиден.
 */
private fun parseQueryParams(query: String): Map<String, String> {
    if (query.isEmpty()) return emptyMap()
    val result = LinkedHashMap<String, String>()
    for (pair in query.split('&')) {
        if (pair.isEmpty()) continue
        val eqIdx = pair.indexOf('=')
        val rawKey = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
        val rawValue = if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
        val key = decodePercent(rawKey).trim()
        if (key.isNotEmpty()) result[key] = decodePercent(rawValue).trim()
    }
    return result
}

/** Мягкий percent-decoding (UTF-8); некорректные последовательности остаются как есть. */
internal fun decodePercent(input: String): String {
    if (!input.contains('%')) return input
    val bytes = ArrayList<Byte>(input.length)
    var i = 0
    while (i < input.length) {
        val c = input[i]
        if (c == '%' && i + 2 < input.length) {
            val value = input.substring(i + 1, i + 3).toIntOrNull(16)
            if (value != null) {
                bytes.add(value.toByte())
                i += 3
                continue
            }
        }
        for (byte in c.toString().toByteArray(Charsets.UTF_8)) bytes.add(byte)
        i++
    }
    return bytes.toByteArray().toString(Charsets.UTF_8)
}

/** Порт из ссылки: default — если не указан; иначе число 1..65535. */
private fun parsePort(portText: String, default: Int): Int {
    if (portText.isEmpty()) return default
    val port = portText.toIntOrNull()
        ?: throw SubscriptionParseException("Некорректный порт сервера в ссылке (ожидалось число)")
    if (port !in 1..65535) {
        throw SubscriptionParseException("Порт сервера $port вне диапазона 1..65535")
    }
    return port
}

/** Дописывает порт к peer, если его там нет (наивная проверка по ':', как в qWDTT). */
private fun ensurePeerPort(peer: String, port: Int): String =
    if (peer.contains(':')) peer else "$peer:$port"

// ---------------------------------------------------------------------------
// VLESS
// ---------------------------------------------------------------------------

/**
 * Разбор одиночной ссылки vless://UUID@host:port?...#name.
 * Ключи extras: security, sni, fp, pbk, sid, spsw, type, host, path,
 * serviceName, flow, allowInsecure (нормализуется true/false), headerType.
 * UUID попадает в [ProxySpec.secret]. Порт по умолчанию — 443.
 */
fun parseVlessUri(uri: String): ProxySpec {
    val raw = uri.trim()
    if (raw.isEmpty()) throw SubscriptionParseException("Пустая ссылка vless://")
    val parts = splitUri(raw)
    if (parts.scheme != "vless") {
        throw SubscriptionParseException("Ожидалась ссылка vless://, получена схема \"${parts.scheme}\"")
    }
    if (parts.host.isEmpty()) {
        throw SubscriptionParseException("В ссылке vless:// не указан сервер (host)")
    }
    val uuid = parts.userinfo
    if (uuid.isEmpty()) {
        throw SubscriptionParseException("В ссылке vless:// не указан UUID пользователя (uuid@host)")
    }
    val extras = LinkedHashMap<String, String>()
    for (key in VLESS_EXTRA_KEYS) {
        val value = parts.query[key]
        if (!value.isNullOrEmpty()) extras[key] = value
    }
    if (parts.query.containsKey("allowInsecure")) {
        val flag = parts.query["allowInsecure"].orEmpty().lowercase()
        extras["allowInsecure"] = if (flag == "1" || flag == "true") "true" else "false"
    }
    return ProxySpec(
        id = stableId("vless", raw),
        name = parts.fragment.ifEmpty { "VLESS ${parts.host}" },
        protocol = ProxyProtocol.VLESS,
        host = parts.host,
        port = parsePort(parts.portText, DEFAULT_TLS_PORT),
        extras = extras,
        rawUri = raw,
        protocolLabel = "VLESS",
        secret = uuid,
    )
}

// ---------------------------------------------------------------------------
// Hysteria2
// ---------------------------------------------------------------------------

/**
 * Разбор одиночной ссылки hysteria2://... или hy2://...
 * Пароль: userinfo до '@' (формат «:pass@host» — с пустым именем пользователя)
 * либо параметр auth=. Ключи extras: sni, insecure (нормализуется true/false),
 * up, down, obfs, obfs-password, alpn. Порт по умолчанию — 443.
 */
fun parseHysteria2Uri(uri: String): ProxySpec {
    val raw = uri.trim()
    if (raw.isEmpty()) throw SubscriptionParseException("Пустая ссылка hysteria2://")
    val parts = splitUri(raw)
    if (parts.scheme != "hysteria2" && parts.scheme != "hy2") {
        throw SubscriptionParseException(
            "Ожидалась ссылка hysteria2:// или hy2://, получена схема \"${parts.scheme}\""
        )
    }
    if (parts.host.isEmpty()) {
        throw SubscriptionParseException("В ссылке hysteria2:// не указан сервер (host)")
    }
    var auth = parts.userinfo
    if (auth.startsWith(":")) auth = auth.substring(1) // «:pass@host» — пустое имя пользователя
    if (auth.isEmpty()) auth = parts.query["auth"].orEmpty()
    if (auth.isEmpty()) {
        throw SubscriptionParseException("В ссылке hysteria2:// не указан пароль авторизации (auth= или :pass@host)")
    }
    val extras = LinkedHashMap<String, String>()
    for (key in HY2_EXTRA_KEYS) {
        val value = parts.query[key]
        if (!value.isNullOrEmpty()) extras[key] = value
    }
    if (parts.query.containsKey("insecure")) {
        val flag = parts.query["insecure"].orEmpty().lowercase()
        extras["insecure"] = if (flag == "1" || flag == "true") "true" else "false"
    }
    return ProxySpec(
        id = stableId("hysteria2", raw),
        name = parts.fragment.ifEmpty { "Hysteria2 ${parts.host}" },
        protocol = ProxyProtocol.HYSTERIA2,
        host = parts.host,
        port = parsePort(parts.portText, DEFAULT_TLS_PORT),
        extras = extras,
        rawUri = raw,
        protocolLabel = "Hysteria2",
        secret = auth,
    )
}

// ---------------------------------------------------------------------------
// qWDTT (конфиг-ссылка + legacy)
// ---------------------------------------------------------------------------

/**
 * Разбор ссылки qwdtt://config?name=..&peer=..&hashes=..&workers=..&port=..&pass=..
 * (&dk=..&raw=..&direct=..; алиасы: dtls_port/server_port — DTLS-порт для peer,
 * password — алиас pass, vkHashes — алиас hashes) и legacy-ссылки wdtt://ip:dtls:wg:local:pass:hash
 * (6 полей через ':', хеш — всё после 5-го ':').
 * peer без порта дополняется «:56000».
 */
fun parseQwdttUri(uri: String): WdttServer {
    val raw = uri.trim()
    if (raw.isEmpty()) throw SubscriptionParseException("Пустая ссылка qwdtt://")
    val lower = raw.lowercase()
    return when {
        lower.startsWith("wdtt://") -> parseLegacyWdttUri(raw)
        lower.startsWith("qwdtt://config") -> parseQwdttConfigUri(raw)
        lower.startsWith("qwdtt:config") ->
            // Короткая форма без «//» — нормализуем к qwdtt://config?...
            parseQwdttConfigUri("qwdtt://config" + raw.substring("qwdtt:config".length))
        else -> throw SubscriptionParseException(
            "Ожидалась ссылка qwdtt://config?... или legacy wdtt://ip:dtls:wg:порт:пароль:хеш"
        )
    }
}

private fun parseQwdttConfigUri(raw: String): WdttServer {
    val parts = splitUri(raw)
    val peerRaw = parts.query["peer"].orEmpty().trim()
    if (peerRaw.isEmpty()) {
        throw SubscriptionParseException("В ссылке qwdtt://config не указан адрес сервера (peer=)")
    }
    // DTLS-порт сервера: явный параметр (dtls_port/server_port) или 56000.
    val dtlsPortRaw = parts.query["dtls_port"] ?: parts.query["server_port"]
    val dtlsPort = if (dtlsPortRaw.isNullOrBlank()) {
        DEFAULT_WDTT_DTLS_PORT
    } else {
        val port = dtlsPortRaw.trim().toIntOrNull()
            ?: throw SubscriptionParseException("Некорректный DTLS-порт сервера (dtls_port должен быть числом)")
        if (port !in 1..65535) {
            throw SubscriptionParseException("DTLS-порт $port вне диапазона 1..65535")
        }
        port
    }
    val password = parts.query["pass"].orEmpty().ifEmpty { parts.query["password"].orEmpty() }
    if (password.isEmpty()) {
        throw SubscriptionParseException("В ссылке qwdtt://config не указан пароль подключения (pass=)")
    }
    return WdttServer(
        id = stableId("wdtt", raw),
        name = parts.query["name"].orEmpty().trim()
            .ifEmpty { "WDTT ${peerRaw.substringBefore(':')}" },
        peer = ensurePeerPort(peerRaw, dtlsPort),
        vkHashes = normalizeVkHashes(
            parts.query["hashes"].orEmpty().ifEmpty { parts.query["vkHashes"].orEmpty() },
        ),
        workersPerHash = queryWorkers(parts.query["workers"]),
        listenPort = queryPort(parts.query, "port", DEFAULT_WDTT_LISTEN_PORT),
        password = password,
        diagKey = parts.query["dk"].orEmpty().trim(),
        rawPort = queryPort(parts.query, "raw", 0),
        directPort = queryPort(parts.query, "direct", 0),
    )
}

/**
 * Legacy-формат: wdtt://ip:dtls:wg:local:pass:hash — 6 полей через ':',
 * хеш — всё после 5-го ':' (может сам содержать ':'); wg-порт (3-е поле)
 * клиентом не используется.
 */
private fun parseLegacyWdttUri(raw: String): WdttServer {
    val body = raw.substring(raw.indexOf("://") + 3)
    val fields = body.split(':')
    if (fields.size < 6) {
        throw SubscriptionParseException(
            "Некорректная legacy-ссылка wdtt:// (ожидается wdtt://ip:dtls:wg:порт:пароль:хеш)"
        )
    }
    val ip = fields[0].trim()
    if (ip.isEmpty()) {
        throw SubscriptionParseException("В legacy-ссылке wdtt:// не указан адрес сервера")
    }
    val password = fields[4]
    if (password.isEmpty()) {
        throw SubscriptionParseException("В legacy-ссылке wdtt:// не указан пароль (5-е поле)")
    }
    val hash = fields.drop(5).joinToString(":")
    return WdttServer(
        id = stableId("wdtt", raw),
        name = "WDTT $ip",
        peer = ip + ":" + (fields[1].trim().toIntOrNull() ?: DEFAULT_WDTT_DTLS_PORT),
        vkHashes = normalizeVkHashes(hash),
        workersPerHash = DEFAULT_WDTT_WORKERS,
        listenPort = fields[3].trim().toIntOrNull() ?: DEFAULT_WDTT_LISTEN_PORT,
        password = password,
    )
}

/** Число воркеров из ссылки: по умолчанию 9, жёсткий лимит протокола 1..27. */
private fun queryWorkers(raw: String?): Int {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return DEFAULT_WDTT_WORKERS
    val value = text.toIntOrNull()
        ?: throw SubscriptionParseException("Некорректное число воркеров (workers должно быть числом)")
    return value.coerceIn(1, 27)
}

/** Порт из query-параметра: default — если параметра нет; иначе число 1..65535. */
private fun queryPort(query: Map<String, String>, key: String, default: Int): Int {
    val text = query[key]?.trim().orEmpty()
    if (text.isEmpty()) return default
    val value = text.toIntOrNull()
        ?: throw SubscriptionParseException("Некорректный порт в параметре \"$key\" (ожидалось число)")
    if (value !in 1..65535) {
        throw SubscriptionParseException("Порт в параметре \"$key\" вне диапазона 1..65535")
    }
    return value
}

/**
 * Нормализация приглашений в VK-звонки: каждый элемент может быть полной ссылкой
 * VK (https://vk.com/call/join/<hash>?...#...) — срезаем префикс до «/call/join/»,
 * query/fragment и хвостовые «/»; либо ОК-ссылкой (https://ok.ru/joincall/<token>) —
 * она канонизируется и сохраняется ЦЕЛИКОМ (в Go уходит как есть, см.
 * [VkCallPoolLogic.normalizeInviteHash]). Разделители входа:
 * запятая, точка с запятой, пробельные символы. Итог: максимум 6 приглашений,
 * склеенных запятой (формат поля vkHashes из WdttParams).
 */
fun normalizeVkHashes(input: String): String =
    input.split(',', ';', ' ', '\t', '\n', '\r')
        .mapNotNull { rawToken ->
            val token = rawToken.trim()
            if (token.isEmpty()) return@mapNotNull null
            // ОК-ссылку резать по VK-маркеру нельзя: канонизируем её как приглашение.
            if (token.contains(OK_CALL_JOIN_MARKER, ignoreCase = true)) {
                return@mapNotNull VkCallPoolLogic.normalizeInviteHash(token)
            }
            var hash = token
            val markerIdx = hash.indexOf(VK_CALL_JOIN_MARKER, ignoreCase = true)
            if (markerIdx >= 0) hash = hash.substring(markerIdx + VK_CALL_JOIN_MARKER.length)
            val queryIdx = hash.indexOf('?')
            if (queryIdx >= 0) hash = hash.substring(0, queryIdx)
            val fragIdx = hash.indexOf('#')
            if (fragIdx >= 0) hash = hash.substring(0, fragIdx)
            hash = hash.trim().trimEnd('/')
            if (hash.isEmpty()) null else hash
        }
        .distinct()
        .take(MAX_VK_HASHES)
        .joinToString(",")

// ---------------------------------------------------------------------------
// JSON-профиль WDTT
// ---------------------------------------------------------------------------

/**
 * Разбор одиночного JSON-профиля WDTT (name, peer, hashes|vkHashes,
 * workers|workersPerHash, port|listenPort, password|pass, diagKey|dk,
 * rawPort|directPort). Возвращает null, если JSON корректен, но это не профиль
 * (нет peer). Невалидный JSON — исключение с понятной причиной.
 */
fun parseJsonProfile(json: String): ServerEntry? {
    val trimmed = json.trim()
    if (trimmed.isEmpty()) throw SubscriptionParseException("Пустой JSON-профиль")
    val obj = try {
        JSONObject(trimmed)
    } catch (e: JSONException) {
        throw SubscriptionParseException("Некорректный JSON-профиль: не удалось разобрать JSON")
    }
    val server = wdttServerFromJsonObject(obj) ?: return null
    return ServerEntry.Wdtt(server)
}

/**
 * Разбор JSON-объекта профиля WDTT со всеми алиасами полей:
 * password↔pass, hashes↔vkHashes, workersPerHash↔workers, listenPort↔port,
 * diagKey↔dk, rawPort↔raw, directPort↔direct.
 * null — профиль без peer (непригоден; вызывающий его пропускает).
 */
internal fun wdttServerFromJsonObject(obj: JSONObject, fallbackName: String = ""): WdttServer? {
    val peer = obj.strField("peer")
    if (peer.isEmpty()) return null
    val hashes = normalizeVkHashes(obj.strField("hashes", "vkHashes"))
    val workers = obj.intField("workersPerHash", "workers", default = DEFAULT_WDTT_WORKERS)
        .coerceIn(1, 27)
    val listenPort = obj.intField("listenPort", "port", default = DEFAULT_WDTT_LISTEN_PORT)
        .let { if (it in 1..65535) it else DEFAULT_WDTT_LISTEN_PORT }
    val password = obj.strField("password", "pass")
    val diagKey = obj.strField("diagKey", "dk")
    return WdttServer(
        id = stableId(
            "wdtt-json",
            "$peer|$hashes|$workers|$listenPort|$password|$diagKey",
        ),
        name = obj.strField("name")
            .ifEmpty { fallbackName }
            .ifEmpty { "WDTT ${peer.substringBefore(':')}" },
        peer = peer,
        vkHashes = hashes,
        workersPerHash = workers,
        listenPort = listenPort,
        password = password,
        diagKey = diagKey,
        rawPort = obj.intField("rawPort", "raw", default = 0),
        directPort = obj.intField("directPort", "direct", default = 0),
    )
}

/** Первое непустое строковое значение из списка алиасов ключей ("" — если нет). */
internal fun JSONObject.strField(vararg keys: String): String {
    for (key in keys) {
        if (!has(key)) continue
        val value = opt(key) ?: continue
        if (value === JSONObject.NULL) continue
        val text = value.toString().trim()
        if (text.isNotEmpty() && text != "null") return text
    }
    return ""
}

/** Первое числовое значение из списка алиасов (число или числовая строка). */
internal fun JSONObject.intField(vararg keys: String, default: Int): Int {
    for (key in keys) {
        if (!has(key)) continue
        val value = opt(key) ?: continue
        if (value === JSONObject.NULL) continue
        if (value is Number) return value.toInt()
        value.toString().trim().toIntOrNull()?.let { return it }
    }
    return default
}

/** Первое числовое (Double) значение из списка алиасов; null — если поля нет. */
internal fun JSONObject.doubleField(vararg keys: String): Double? {
    for (key in keys) {
        if (!has(key)) continue
        val value = opt(key) ?: continue
        if (value === JSONObject.NULL) continue
        if (value is Number) return value.toDouble()
        value.toString().trim().toDoubleOrNull()?.let { return it }
    }
    return null
}
