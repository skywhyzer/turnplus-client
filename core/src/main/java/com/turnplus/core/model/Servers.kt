// TURNPLUS Client — core: единая модель серверов (WDTT и Universal).
package com.turnplus.core.model

import com.turnplus.core.engine.LatencyResult
import com.turnplus.core.engine.WdttConnectionMode
import com.turnplus.core.engine.WdttParams

/** Протокол Universal-режима. Новые протоколы добавляются сюда. */
enum class ProxyProtocol(val uriScheme: String) {
    VLESS("vless"),
    HYSTERIA2("hysteria2"),
    ;

    companion object {
        fun fromScheme(s: String): ProxyProtocol? = when (s.lowercase().trim()) {
            "vless" -> VLESS
            "hysteria2", "hy2" -> HYSTERIA2
            else -> null
        }
    }
}

/**
 * Сервер Universal VPN (одна ссылка vless:// или hysteria2://).
 * Поля, не вошедшие в явные, хранятся в [extras] и попадают в конфиг
 * движка; [rawUri] всегда сохраняется для повторного разбора/экспорта.
 */
data class ProxySpec(
    val id: String,
    val name: String,
    val protocol: ProxyProtocol,
    val host: String,
    val port: Int,
    /** Псевдоним endpoint'а (SNI/Host) и другие сетевые параметры. */
    val extras: Map<String, String> = emptyMap(),
    /** Оригинальная ссылка (без секретов в логах!). */
    val rawUri: String,
    /** Имя протокола в человекочитаемом виде для UI. */
    val protocolLabel: String = protocol.name,
    /** Секреты: uuid (VLESS) / auth (Hy2) — в хранилище шифруются отдельно. */
    val secret: String = "",
    /** Группа/подписка-владелец; null — добавлен вручную. */
    val subscriptionId: String? = null,
    /** Последняя реальная проверка. */
    val latencyMs: Long? = null,
    val lastCheckedAt: Long? = null,
    val lastError: String? = null,
    /** Двухбуквенный ISO-3166 код страны (например "DE") для отображения эмодзи-флага. */
    val countryCode: String = "",
)

/** Сервер WDTT (совместим с профилем qWDTT/ссылками qwdtt://config). */
data class WdttServer(
    val id: String,
    val name: String,
    /** Адрес VPS (IP/домен, опционально :порт; порт по умолчанию 56000). */
    val peer: String,
    /** Хеши VK-звонков (до 6). Пусто => использовать глобальные хеши настроек. */
    val vkHashes: String,
    /** Воркеров на хеш. */
    val workersPerHash: Int = 9,
    /** Локальный порт (режим VPN). */
    val listenPort: Int = 9000,
    /** Пароль подключения (шифруется при хранении). */
    val password: String,
    /** Ключ диагностики сервера (dk=, шифруется при хранении). */
    val diagKey: String = "",
    /** Порт raw-режима сервера (56003), если передан в ссылке (raw=). */
    val rawPort: Int = 0,
    /** Порт direct-режима сервера (56002), если передан (direct=). */
    val directPort: Int = 0,
    val subscriptionId: String? = null,
    val latencyMs: Long? = null,
    val lastCheckedAt: Long? = null,
    val lastError: String? = null,
    /** Двухбуквенный ISO-3166 код страны (например "DE") для отображения эмодзи-флага. */
    val countryCode: String = "",
) {
    /** Конфиг запуска WDTT-движка из модели + глобальные настройки. */
    fun toParams(
        deviceId: String,
        mode: WdttConnectionMode,
        obfsMode: String,
        noDtls: Boolean,
        turnTransport: String,
        turnHosts: String,
        goDns: String,
        vkAuthMode: String,
        vkAnonPath: String,
        captchaMode: String,
    ): WdttParams {
        val isRaw = mode == WdttConnectionMode.RAW_TUNNEL
        val effectiveNoDtls = !isRaw && noDtls
        val explicitDtlsPort = explicitPeerPort(peer) ?: 56000
        val effectiveDirectPort = directPort.takeIf { it in 1..65535 } ?: 56002
        val effectiveRawPort = rawPort.takeIf { it in 1..65535 } ?: 56003
        return WdttParams(
            peer = peer,
            vkHashes = vkHashes,
            password = password,
            workersPerHash = workersPerHash,
            listenPort = listenPort,
            connectionMode = mode,
            vkAuthMode = vkAuthMode,
            vkAnonPath = vkAnonPath,
            captchaMode = captchaMode,
            obfsMode = obfsMode,
            noDtls = effectiveNoDtls,
            turnTransport = turnTransport,
            turnHosts = turnHosts,
            goDns = goDns,
            diagKey = diagKey,
            diagPorts = "dtls=$explicitDtlsPort,direct=$effectiveDirectPort,raw=$effectiveRawPort",
            deviceId = deviceId,
            displayName = name,
        )
    }

    private fun explicitPeerPort(value: String): Int? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("[")) {
            val close = trimmed.indexOf(']')
            if (close == -1 || trimmed.length <= close + 1 || trimmed[close + 1] != ':') return null
            return trimmed.substring(close + 2).toIntOrNull()?.takeIf { it in 1..65535 }
        }
        val lastColon = trimmed.lastIndexOf(':')
        if (lastColon <= 0) return null
        val portPart = trimmed.substring(lastColon + 1)
        if (portPart.isEmpty() || !portPart.all(Char::isDigit)) return null
        return portPart.toIntOrNull()?.takeIf { it in 1..65535 }
    }
}

/**
 * Универсальная запись «сервер» для списков UI: объединяет серверы
 * обоих режимов, сохраняя исходную модель.
 */
sealed interface ServerEntry {
    val id: String
    val displayName: String
    val subscriptionId: String?
    val latencyMs: Long?
    val lastCheckedAt: Long?
    val lastError: String?
    val countryCode: String

    data class Wdtt(val server: WdttServer) : ServerEntry {
        override val id get() = server.id
        override val displayName get() = server.name
        override val subscriptionId get() = server.subscriptionId
        override val latencyMs get() = server.latencyMs
        override val lastCheckedAt get() = server.lastCheckedAt
        override val lastError get() = server.lastError
        override val countryCode get() = server.countryCode
    }

    data class Universal(val server: ProxySpec) : ServerEntry {
        override val id get() = server.id
        override val displayName get() = server.name
        override val subscriptionId get() = server.subscriptionId
        override val latencyMs get() = server.latencyMs
        override val lastCheckedAt get() = server.lastCheckedAt
        override val lastError get() = server.lastError
        override val countryCode get() = server.countryCode
    }
}

/** Режим работы приложения. */
enum class AppMode {
    /** Режим A: TURNPLUS / WDTT через VK TURN. */
    WDTT,

    /** Режим B: Universal VPN (VLESS / Hysteria2). */
    UNIVERSAL,
}

/** Выбранный к подключению сервер (безопасный для хранения выбор). */
data class ServerSelection(
    val mode: AppMode,
    /** id выбранного сервера соответствующего типа. */
    val serverId: String,
)

/** Сводный результат проверки списка серверов. */
data class ServerTestSummary(
    val total: Int,
    val testedAt: Long,
    val results: Map<String, LatencyResult>,
)
