// Перенесено из qWDTT (SpaceNeuroX/proxy-turn-vk-android), GPL-3.0. Адаптация: TURNPLUS Client.
package com.turnplus.engine.wdtt

import com.turnplus.core.engine.WdttConnectionMode
import com.turnplus.core.engine.WdttParams
import com.turnplus.engine.wdtt.tunnel.TunFdBridge
import java.io.File

/**
 * Сборка CLI-команды запуска libwdtt.so из [WdttParams] — дословный перенос
 * блоков TunnelManager.start() оригинала (строки 388-570) и воркер-лимитов
 * из SettingsStore (MAX_VK_HASHES / maxAnonymousWorkers / VK_ACCOUNT_MAX_WORKERS).
 * Вынесено из WdttEngine, чтобы движок оставался тонким.
 *
 * Адаптация TURNPLUS (только привязки, логика не менялась):
 * - SettingsStore не читается: все значения приходят в [WdttParams];
 * - -device-id берётся из params.deviceId (ANDROID_ID резолвит WdttEngine
 *   до вызова [buildCommandLine]);
 * - -dns-fallback добавляет WdttEngine после сборки (нужен NetworkDns
 *   текущей сети, которого нет на этом уровне);
 * - -tun-fd-sock добавляет WdttEngine через [addTunFdSockArg] (имя сокета
 *   генерируется заново на каждый запуск);
 * - -vk-creds-file не добавляется: режим аккаунта VK не поддерживается
 *   (см. WdttEngine.handleVkAuthRequired — VK_AUTH_REQUIRED от Go);
 * - бинарник — libwdtt.so (в qWDTT — libclient.so).
 */
object WdttParamsCodec {

    /** Макс. потоков при входе через аккаунт VK (лимит TURN relay на звонок). */
    const val VK_ACCOUNT_MAX_WORKERS = 4

    /** Потоков в одной группе Go-клиента (workersPerGroup). */
    const val WORKERS_PER_VK_GROUP = 9

    /** Максимум VK-хешей в одной команде -vk. */
    const val MAX_VK_HASHES = 6

    /** Потолок потоков Go-клиента (go_client/main.go, maxWorkers). */
    const val MAX_TOTAL_WORKERS = 162

    /** Порт DTLS-листенера wdtt-server по умолчанию (для -ping-only и VPN/SOCKS). */
    const val DEFAULT_PEER_PORT = 56000

    /** Порт Direct-листенера (RTP-obfs без DTLS) по умолчанию. */
    const val DEFAULT_DIRECT_PORT = 56002

    /** Порт Raw-листенера (Raw IP поверх RTP-obfs) по умолчанию. */
    const val DEFAULT_RAW_PORT = 56003

    /** Результат расчёта лимитов воркеров (перенос строк 418-425 оригинала). */
    data class WorkerLimits(
        /** Число хешей после нормализации. */
        val hashCount: Int,
        /** Итоговое значение -n (воркеров на хеш, после clamp). */
        val totalWorkers: Int,
    )

    /**
     * Robust hash parsing: split by comma, newline, or whitespace
     * (дословно из start() оригинала).
     */
    fun parseVkHashes(raw: String): List<String> = raw
        .split(Regex("[,\\s\\n]+"))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .take(MAX_VK_HASHES)

    /** Макс. потоков: 27 на каждый хеш (1→27, 2→54 … 6→162). */
    fun maxAnonymousWorkers(hashCount: Int): Int {
        val n = hashCount.coerceIn(1, MAX_VK_HASHES)
        return (n * WORKERS_PER_VK_GROUP * 3).coerceAtMost(MAX_TOTAL_WORKERS)
    }

    /**
     * Лимиты воркеров из [WdttParams]: null — хеши пусты (валидация
     * «Хеш не указан» из оригинала). Иначе — hashCount + totalWorkers
     * (workersPerHash.coerceIn(1, maxWorkers), где maxWorkers = 4 для
     * аккаунт-режима и maxAnonymousWorkers(hashCount) для анонимного).
     */
    fun parseWorkerLimits(vkHashes: String, workersPerHash: Int, vkAuthMode: String): WorkerLimits? {
        val hashList = parseVkHashes(vkHashes)
        if (hashList.isEmpty()) return null
        val hashCount = hashList.size.coerceIn(1, MAX_VK_HASHES)
        val accountMode = !vkAuthMode.equals("anonymous", ignoreCase = true)
        val maxWorkers = if (accountMode) {
            VK_ACCOUNT_MAX_WORKERS
        } else {
            maxAnonymousWorkers(hashCount)
        }
        val totalWorkers = workersPerHash.coerceIn(1, maxWorkers)
        return WorkerLimits(hashCount, totalWorkers)
    }

    /** "tls" из прошлой сборки становится TCP: VK не поддерживает TURN по TLS. */
    fun normalizeTurnTransport(transport: String?): String = when {
        transport.equals("tcp", ignoreCase = true) -> "tcp"
        transport.equals("tls", ignoreCase = true) -> "tcp"
        else -> "udp"
    }

    fun normalizeObfsMode(mode: String?): String =
        if (mode.equals("video", ignoreCase = true)) "video" else "audio"

    fun obfsModeDisplay(mode: String): String =
        if (normalizeObfsMode(mode) == "video") "Видеозвонок (H.264)" else "Аудиозвонок (OPUS)"

    /**
     * Валидация SOCKS5-авторизации (перенос строк 407-416 оригинала):
     * null — ок; иначе — человекочитаемая причина отказа запуска.
     */
    fun socksAuthErrorMessage(params: WdttParams): String? {
        if (params.connectionMode != WdttConnectionMode.SOCKS || !params.socksAuthEnabled) return null
        val userTooLong = params.socksUsername.toByteArray().size > 255
        val passTooLong = params.socksPassword.toByteArray().size > 255
        return if (params.socksUsername.isBlank() || params.socksPassword.isBlank() ||
            userTooLong || passTooLong
        ) {
            "Не заполнены данные авторизации SOCKS5"
        } else {
            null
        }
    }

    // ==================== PeerAddress (перенос network/PeerAddress.kt) ====================

    /** В адресе peer явно указан порт (host:port или [v6]:port)? */
    fun hasExplicitPort(peer: String): Boolean {
        val trimmed = peer.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("[")) {
            val close = trimmed.indexOf(']')
            return close != -1 && trimmed.length > close + 1 && trimmed[close + 1] == ':'
        }
        val lastColon = trimmed.lastIndexOf(':')
        if (lastColon <= 0) return false
        val portPart = trimmed.substring(lastColon + 1)
        return portPart.isNotEmpty() && portPart.all(Char::isDigit)
    }

    fun peerHost(peer: String): String {
        val trimmed = peer.trim()
        if (!hasExplicitPort(trimmed)) return trimmed
        if (trimmed.startsWith("[")) {
            val close = trimmed.indexOf(']')
            return trimmed.substring(1, close)
        }
        return trimmed.substring(0, trimmed.lastIndexOf(':'))
    }

    fun peerPort(peer: String): Int? {
        val trimmed = peer.trim()
        if (!hasExplicitPort(trimmed)) return null
        return trimmed.substringAfterLast(':').toIntOrNull()
    }

    /** peer без порта получает [defaultPort] (для -ping-only). */
    fun ensurePeerPort(peer: String, defaultPort: Int = DEFAULT_PEER_PORT): String {
        val trimmed = peer.trim()
        if (trimmed.isEmpty()) return trimmed
        if (hasExplicitPort(trimmed)) return trimmed
        val formattedHost = if (trimmed.contains(':') && !trimmed.startsWith("[")) "[$trimmed]" else trimmed
        return "$formattedHost:$defaultPort"
    }

    /** Заменяет порт у [peer] на [newPort], сохраняя хост (в т.ч. IPv6 в скобках). */
    fun withPeerPort(peer: String, newPort: Int): String {
        val trimmed = peer.trim()
        if (trimmed.isEmpty()) return trimmed
        val host = peerHost(trimmed)
        val formattedHost = if (host.contains(':')) "[$host]" else host
        return "$formattedHost:$newPort"
    }

    /** Извлекает порт из diagPorts вида "dtls=56000,direct=56002,raw=56003". */
    fun parseDiagPort(diagPorts: String, key: String): Int? {
        if (diagPorts.isBlank()) return null
        val target = key.trim().lowercase()
        return diagPorts.split(',')
            .asSequence()
            .mapNotNull { entry ->
                val parts = entry.split('=', limit = 2)
                if (parts.size == 2 && parts[0].trim().lowercase() == target) {
                    parts[1].trim().toIntOrNull()?.takeIf { it in 1..65535 }
                } else {
                    null
                }
            }
            .firstOrNull()
    }

    /** Итоговый -peer с портом нужного слушателя сервера (raw=56003 / direct=56002 / dtls=56000). */
    fun effectivePeer(params: WdttParams): String {
        val trimmed = params.peer.trim()
        if (trimmed.isEmpty()) return trimmed
        return when {
            params.connectionMode == WdttConnectionMode.RAW_TUNNEL ->
                withPeerPort(trimmed, parseDiagPort(params.diagPorts, "raw") ?: DEFAULT_RAW_PORT)
            params.noDtls ->
                withPeerPort(trimmed, parseDiagPort(params.diagPorts, "direct") ?: DEFAULT_DIRECT_PORT)
            else ->
                ensurePeerPort(trimmed, parseDiagPort(params.diagPorts, "dtls") ?: DEFAULT_PEER_PORT)
        }
    }

    // ==================== Сборка CLI (перенос строк 446-570) ====================

    /**
     * Собирает argv запуска Go-клиента. Порядок флагов и тексты — как в
     * оригинале; значения нормализуются так же (obfs/turn-transport/vk-auth).
     *
     * @throws IllegalStateException если хеши пусты (валидация «Хеш не указан»).
     */
    fun buildCommandLine(binaryPath: String, params: WdttParams, cacheDir: File): List<String> {
        val limits = parseWorkerLimits(params.vkHashes, params.workersPerHash, params.vkAuthMode)
            ?: throw IllegalStateException("Хеш не указан")
        val hashList = parseVkHashes(params.vkHashes)

        val cmd = mutableListOf(
            binaryPath,
            "-peer", effectivePeer(params),
            "-vk", hashList.joinToString(","),
            "-n", limits.totalWorkers.toString(),
            "-listen", "127.0.0.1:${params.listenPort}"
        )

        // В qWDTT ANDROID_ID читался на месте; TURNPLUS передаёт его в WdttParams.deviceId.
        cmd.add("-device-id")
        cmd.add(params.deviceId)

        cmd.add("-password")
        cmd.add(params.password)

        // Captcha mode: auto / wv / rjs
        cmd.add("-captcha-mode")
        cmd.add(params.captchaMode)

        cmd.add("-vk-auth")
        cmd.add(if (params.vkAuthMode.equals("anonymous", ignoreCase = true)) "anonymous" else "account")

        if (params.vkAuthMode.equals("anonymous", ignoreCase = true)) {
            cmd.add("-vk-anon-path")
            cmd.add(params.vkAnonPath)
        }

        cmd.add("-go-dns")
        cmd.add(params.goDns)
        // -dns-fallback добавляет WdttEngine (DNS текущей сети).

        cmd.add("-obfs")
        cmd.add(normalizeObfsMode(params.obfsMode))

        if (params.noDtls && params.connectionMode != WdttConnectionMode.RAW_TUNNEL) {
            cmd.add("-notls")
        }

        val turnTransport = normalizeTurnTransport(params.turnTransport)
        cmd.add("-turn-transport")
        cmd.add(turnTransport)
        val turnHosts = params.turnHosts.trim()
        if (turnHosts.isNotEmpty()) {
            cmd.add("-turn")
            cmd.add(turnHosts)
        }

        // Проверка соединения через VK: Go опрашивает файл-триггер раз в секунду;
        // создание/удаление файла делает WdttEngine (pendingManualDiag).
        val triggerFile = File(cacheDir, "diag.trigger")
        cmd.add("-diag-trigger")
        cmd.add(triggerFile.absolutePath)
        if (params.diagPorts.isNotBlank()) {
            cmd.add("-diag-ports")
            cmd.add(params.diagPorts)
        }
        if (params.diagKey.isNotBlank()) {
            cmd.add("-diag-key")
            cmd.add(params.diagKey)
        }

        when (params.connectionMode) {
            // rawtun: go_client понимает "-mode rawtun", TUN-fd прилетит позже
            // через unix-сокет (-tun-fd-sock добавляется [addTunFdSockArg]).
            WdttConnectionMode.RAW_TUNNEL -> {
                cmd.add("-mode")
                cmd.add("rawtun")
            }
            WdttConnectionMode.VPN -> {
                cmd.add("-mode")
                cmd.add("vpn")
            }
            WdttConnectionMode.SOCKS -> {
                cmd.add("-mode")
                cmd.add("socks")
                val socks = params.socksListenAddress
                cmd.add("-socks")
                cmd.add(socks)
                if (params.socksAuthEnabled) {
                    cmd.add("-socks-auth")
                    cmd.add("-socks-user")
                    cmd.add(params.socksUsername)
                    cmd.add("-socks-pass")
                    cmd.add(params.socksPassword)
                }
            }
        }

        return cmd
    }

    /**
     * Аргументы передачи TUN fd в rawtun-режиме (перенос строк 546-548):
     * имя сокета генерируется в start() движка, go_client слушает "@<name>".
     */
    fun addTunFdSockArg(cmd: MutableList<String>, sockName: String) {
        cmd.add("-tun-fd-sock")
        cmd.add(TunFdBridge.goSockPath(sockName))
    }
}
