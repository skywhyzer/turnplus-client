// TURNPLUS Client — app: модели и парсеры ответов HTTPS-агента turnplus-agent (сервер 0.4.0+;
// поля pool/in_pool/candidates появились в 0.4.0 — на старых серверах их нет, дефолты безопасные).
//
// Контракт JSON (snake_case, как у Admin API движка; camelCase-алиасы принимаются на всякий случай):
//   GET  /admin/services        -> {"mode":"combo","services":[{"name","active","enabled","version","uptime_sec","mem_bytes"}],"task":{...}}
//   GET  /admin/reality         -> {"installed","active","version","sni","public_key","short_id","port","users_count","config_ok","candidates":[{"host","pool"}]}
//   POST /admin/reality/rotate-sni -> {"ok","sni","pool","in_pool","applied","probed":[{"host","pool","tls13","h2","x25519","rtt_ms","err"}]}
//     (поле ошибки пробы сервер шлёт как "err" — тег json:"err,omitempty" в agent.SNIProbe;
//      парсер дополнительно принимает алиас "error")
//   GET  /admin/updates         -> {"targets":{"<target>":{"installed","latest","update_available"}},"task":{...}}
//   GET  /admin/access          -> {"accesses":[{"id","password","uuid","label","expires_at","wdtt_uri","vless_uri","turnplus","reality"}]}
//   POST /admin/access          -> тот же объект доступа (возможно в обёртке {"item":{...}})
//
// Файл намеренно НЕ использует android.util.Base64 и вообще android.* — парсеры чистые
// и пригодны для юнит-тестов на JVM.
package com.turnplus.app.deploy

import org.json.JSONArray
import org.json.JSONObject

/** Контекст вызова агента: внутренний адрес сервера в активном туннеле и возможность поднять аварийный канал. */
data class AgentCallContext(
    /** Внутренний IP сервера в активном туннеле (WG "10.66.66.1" или Raw "10.70.66.1"); null = туннеля на этот сервер нет. */
    val tunnelInnerHost: String? = null,
    /** Можно ли поднять кратковременный аварийный VK TURN-туннель до сервера. */
    val canElevateTunnel: Boolean = false,
)

/** Состояние одного systemd-сервиса на VPS. */
data class AgentServiceInfo(
    val name: String,
    val active: Boolean,
    val enabled: Boolean,
    val version: String,
    val uptimeSec: Long,
    val memBytes: Long,
)

/** Ответ GET /admin/services: режим сервера, список сервисов и текущая фоновая задача (если есть). */
data class AgentServicesInfo(
    val mode: String,
    val services: List<AgentServiceInfo>,
    val task: AgentTaskInfo?,
)

/** Долгая фоновая задача агента (установка модуля, обновление, ротация SNI и т.п.). */
data class AgentTaskInfo(
    val kind: String,
    val target: String,
    val state: String,
    val detail: String,
    val updatedAt: Long,
)

/** Ответ GET /admin/reality: состояние Reality-модуля (Xray/sing-box). */
data class AgentRealityInfo(
    val installed: Boolean,
    val active: Boolean,
    val version: String,
    val sni: String,
    val publicKey: String,
    val shortId: String,
    val port: Int,
    val usersCount: Int,
    val configOk: Boolean,
    /** Встроенный пул SNI Cheburcheck (сервер 0.4.0+); пуст на старых серверах. */
    val candidates: List<AgentSniCandidate> = emptyList(),
)

/** Кандидат SNI из встроенного пула Cheburcheck (GET /admin/reality -> candidates[]). */
data class AgentSniCandidate(
    val host: String,
    /** Метка пула: "global" | "ru"; пусто, если сервер не сообщил. */
    val pool: String = "",
)

/** Результат TLS-проверки одного SNI-кандидата. */
data class AgentSniProbe(
    val host: String,
    val tls13: Boolean,
    val h2: Boolean,
    val x25519: Boolean,
    val rttMs: Int,
    val error: String,
    /** Метка пула кандидата: "global" | "ru"; пусто для ручных SNI вне пула. */
    val pool: String = "",
)

/** Ответ POST /admin/reality/rotate-sni: выбранный SNI, применён ли конфиг и результаты проб. */
data class AgentRotateResult(
    val ok: Boolean,
    val sni: String,
    val applied: Boolean,
    val probed: List<AgentSniProbe>,
    /** Метка пула применённого SNI: "global" | "ru"; пусто для ручных SNI вне пула. */
    val pool: String = "",
    /** Применённый SNI входит в проверенный белый список Cheburcheck. */
    val inPool: Boolean = false,
)

/** Версии одного обновляемого компонента. */
data class AgentVersionInfo(
    val installed: String,
    val latest: String,
    val updateAvailable: Boolean,
)

/** Ответ GET /admin/updates: доступные обновления по компонентам + текущая задача. */
data class AgentUpdatesInfo(
    val targets: Map<String, AgentVersionInfo>,
    val task: AgentTaskInfo?,
)

/** Унифицированный доступ (turnplus-пароль и/или Reality UUID) из GET/POST /admin/access. */
data class UnifiedAccessItem(
    val id: String,
    val password: String,
    val uuid: String,
    val label: String,
    val expiresAt: Long,
    val wdttUri: String,
    val vlessUri: String,
    val turnplus: Boolean,
    val reality: Boolean,
)

// ---------------------------------------------------------------------------------------------
// Парсеры (чистые функции над org.json).
// ---------------------------------------------------------------------------------------------

/** Разбирает ответ GET /admin/services. Отсутствующие поля заполняются безопасными дефолтами. */
fun parseAgentServicesInfo(json: JSONObject): AgentServicesInfo {
    val src = unwrap(json, "data")
    val services = mutableListOf<AgentServiceInfo>()
    val arr = src.optJSONArray("services") ?: JSONArray()
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        services.add(
            AgentServiceInfo(
                name = o.optStringAny("name", "service"),
                active = o.optBooleanAny("active", "is_active"),
                enabled = o.optBooleanAny("enabled", "is_enabled"),
                version = o.optStringAny("version"),
                uptimeSec = o.optLongAny("uptime_sec", "uptime", "uptimeSec"),
                memBytes = o.optLongAny("mem_bytes", "mem", "memBytes"),
            ),
        )
    }
    return AgentServicesInfo(
        mode = src.optStringAny("mode"),
        services = services,
        task = parseAgentTaskInfo(src.optJSONObject("task")),
    )
}

/** Разбирает фоновая задача агента; null — задачи нет. */
fun parseAgentTaskInfo(json: JSONObject?): AgentTaskInfo? {
    if (json == null) return null
    val kind = json.optStringAny("kind")
    val target = json.optStringAny("target")
    val state = json.optStringAny("state", "status")
    val detail = json.optStringAny("detail")
    val updatedAt = json.optLongAny("updated_at", "updatedAt")
    if (kind.isBlank() && target.isBlank() && state.isBlank() && detail.isBlank() && updatedAt == 0L) return null
    return AgentTaskInfo(kind = kind, target = target, state = state, detail = detail, updatedAt = updatedAt)
}

/** Разбирает ответ GET /admin/reality. */
fun parseAgentRealityInfo(json: JSONObject): AgentRealityInfo {
    val src = unwrap(json, "reality", "data")
    val candidates = mutableListOf<AgentSniCandidate>()
    val candsArr = src.optJSONArray("candidates")
    if (candsArr != null) {
        for (i in 0 until candsArr.length()) {
            val o = candsArr.optJSONObject(i) ?: continue
            val host = o.optStringAny("host", "sni")
            if (host.isBlank()) continue
            candidates.add(AgentSniCandidate(host = host, pool = o.optStringAny("pool")))
        }
    }
    return AgentRealityInfo(
        installed = src.optBooleanAny("installed"),
        active = src.optBooleanAny("active", "is_active"),
        version = src.optStringAny("version"),
        sni = src.optStringAny("sni"),
        publicKey = src.optStringAny("public_key", "publicKey", "pbk"),
        shortId = src.optStringAny("short_id", "shortId", "sid"),
        port = src.optIntAny("port"),
        usersCount = src.optIntAny("users_count", "usersCount", "users"),
        configOk = src.optBooleanAny("config_ok", "configOk"),
        candidates = candidates,
    )
}

/** Разбирает ответ POST /admin/reality/rotate-sni. */
fun parseAgentRotateResult(json: JSONObject): AgentRotateResult {
    val src = unwrap(json, "result", "data")
    val probed = mutableListOf<AgentSniProbe>()
    val arr = src.optJSONArray("probed") ?: src.optJSONArray("probes") ?: JSONArray()
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        probed.add(
            AgentSniProbe(
                host = o.optStringAny("host", "sni"),
                tls13 = o.optBooleanAny("tls13", "tls_1_3", "tls13_ok"),
                h2 = o.optBooleanAny("h2", "http2"),
                x25519 = o.optBooleanAny("x25519", "curve25519"),
                rttMs = o.optIntAny("rtt_ms", "rttMs", "rtt"),
                error = o.optStringAny("err", "error"),
                pool = o.optStringAny("pool"),
            ),
        )
    }
    return AgentRotateResult(
        ok = src.optBooleanAny("ok", "success"),
        sni = src.optStringAny("sni"),
        applied = src.optBooleanAny("applied"),
        probed = probed,
        pool = src.optStringAny("pool"),
        inPool = src.optBooleanAny("in_pool", "inPool"),
    )
}

/** Разбирает ответ GET /admin/updates. */
fun parseAgentUpdatesInfo(json: JSONObject): AgentUpdatesInfo {
    val src = unwrap(json, "data")
    val targets = LinkedHashMap<String, AgentVersionInfo>()
    val obj = src.optJSONObject("targets")
    if (obj != null) {
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = obj.optJSONObject(key) ?: continue
            targets[key] = parseAgentVersionInfo(value)
        }
    } else {
        // Плоский вариант ответа: {"turnplus-server": {...}, "sing-box": {...}}
        for (key in listOf("turnplus-server", "sing-box", "reality")) {
            val value = src.optJSONObject(key) ?: continue
            targets[key] = parseAgentVersionInfo(value)
        }
    }
    return AgentUpdatesInfo(targets = targets, task = parseAgentTaskInfo(src.optJSONObject("task")))
}

/** Разбирает версии одного компонента. */
fun parseAgentVersionInfo(json: JSONObject): AgentVersionInfo = AgentVersionInfo(
    installed = json.optStringAny("installed", "current"),
    latest = json.optStringAny("latest", "available"),
    updateAvailable = json.optBooleanAny("update_available", "updateAvailable"),
)

/** Разбирает один элемент доступа (в т.ч. обёрнутый в {"item":{...}} / {"access":{...}}). */
fun parseUnifiedAccessItem(json: JSONObject): UnifiedAccessItem {
    val src = unwrap(json, "item", "access", "data")
    return UnifiedAccessItem(
        id = src.optStringAny("id"),
        password = src.optStringAny("password"),
        uuid = src.optStringAny("uuid"),
        label = src.optStringAny("label"),
        expiresAt = src.optLongAny("expires_at", "expiresAt"),
        wdttUri = src.optStringAny("wdtt_uri", "wdttUri", "turnplus_uri"),
        vlessUri = src.optStringAny("vless_uri", "vlessUri", "vless"),
        turnplus = src.optBooleanAny("turnplus", "wdtt"),
        reality = src.optBooleanAny("reality"),
    )
}

/** Разбирает список доступов из GET /admin/access (основной ключ "accesses", алиасы "access"/"items"/"passwords"). */
fun parseUnifiedAccessList(json: JSONObject): List<UnifiedAccessItem> {
    val src = unwrap(json, "data")
    val arr = src.optJSONArray("accesses")
        ?: src.optJSONArray("access")
        ?: src.optJSONArray("items")
        ?: src.optJSONArray("passwords")
        ?: JSONArray()
    return (0 until arr.length()).mapNotNull { idx ->
        arr.optJSONObject(idx)?.let { parseUnifiedAccessItem(it) }
    }
}

// ---------------------------------------------------------------------------------------------
// Внутренние помощники чтения JSON (snake_case + camelCase-алиасы).
// ---------------------------------------------------------------------------------------------

/** Разворачивает ответ, обёрнутый в один из ключей (например {"data":{...}}), иначе возвращает исходный объект. */
private fun unwrap(json: JSONObject, vararg keys: String): JSONObject {
    for (key in keys) {
        val nested = json.optJSONObject(key)
        if (nested != null) return nested
    }
    return json
}

private fun JSONObject.optStringAny(vararg keys: String): String {
    for (key in keys) {
        if (!has(key) || isNull(key)) continue
        val value = optString(key)
        if (value.isNotEmpty()) return value
    }
    return ""
}

private fun JSONObject.optIntAny(vararg keys: String): Int {
    for (key in keys) {
        if (has(key) && !isNull(key)) return optInt(key)
    }
    return 0
}

private fun JSONObject.optLongAny(vararg keys: String): Long {
    for (key in keys) {
        if (has(key) && !isNull(key)) return optLong(key)
    }
    return 0L
}

private fun JSONObject.optBooleanAny(vararg keys: String): Boolean {
    for (key in keys) {
        if (has(key) && !isNull(key)) return optBoolean(key)
    }
    return false
}
