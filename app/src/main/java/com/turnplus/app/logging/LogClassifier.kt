// TURNPLUS Client — app: классификация событий логов по движку, категории и направлению.
package com.turnplus.app.logging

/** К какому движку/подсистеме относится запись лога. */
enum class LogEngine(val label: String) {
    WDTT("WDTT"),
    SING_BOX("sing-box"),
    APP("Система"),
}

/** Логическая категория события. */
enum class LogCategory(val label: String) {
    CONNECTION("Подключение"),
    DNS("DNS"),
    VK_AUTH("Доступ"),
    TURN_RELAY("TURN"),
    HANDSHAKE("Шифрование"),
    WORKERS("Воркеры"),
    ROUTING("TUN / Маршруты"),
    TRAFFIC("Статистика"),
    DIAGNOSTICS("Диагностика"),
    SYSTEM("Система"),
}

/**
 * Реальное направление взаимодействия на этапе подключения (задаётся только тогда,
 * когда событие движка достоверно описывает обмен между двумя узлами).
 */
enum class FlowDirection(val label: String) {
    CLIENT_TO_DNS("Клиент → DNS"),
    CLIENT_TO_VK("Клиент → сервис"),
    VK_TO_CLIENT("Сервис → Клиент"),
    CLIENT_TO_SERVER("Клиент → Сервер"),
    SERVER_TO_CLIENT("Сервер → Клиент"),
    CLIENT_TUN("Клиент (TUN)"),
}

/** Результат классификации одной записи лога. */
data class ClassifiedLog(
    val engine: LogEngine,
    val category: LogCategory,
    val direction: FlowDirection?,
    val title: String,
    val message: String,
)

/**
 * Превращает сырые сообщения `WdttEngine`, `UniversalEngine` (`sing-box` / `xray`)
 * и оркестратора в структурированные метаданные без искажения исходной строки.
 */
object LogClassifier {

    fun classify(
        source: String,
        level: Level,
        message: String,
        rawMessage: String = message,
    ): ClassifiedLog {
        val src = source.trim()
        val engine = when {
            src.equals("WDTT", ignoreCase = true) -> LogEngine.WDTT
            src.equals("sing-box", ignoreCase = true) ||
                src.equals("Universal", ignoreCase = true) ||
                src.equals("xray", ignoreCase = true) -> LogEngine.SING_BOX
            else -> LogEngine.APP
        }

        return when (engine) {
            LogEngine.WDTT -> classifyWdtt(level, message, rawMessage)
            LogEngine.SING_BOX -> classifySingBox(level, message)
            LogEngine.APP -> classifyApp(src, level, message)
        }
    }

    private fun classifyWdtt(level: Level, message: String, rawMessage: String): ClassifiedLog {
        val lower = message.lowercase()
        val rawLower = rawMessage.lowercase()

        val category = when {
            "[статистика]" in lower -> LogCategory.TRAFFIC
            "[диаг]" in lower -> LogCategory.DIAGNOSTICS
            "dns" in lower || "login.vk.ru" in lower -> LogCategory.DNS
            "[капча" in lower || "[вк]" in lower || "[vk auth]" in lower || "креды" in lower -> LogCategory.VK_AUTH
            "[turn]" in lower || "relay" in lower -> LogCategory.TURN_RELAY
            "[dtls]" in lower || "[wrap]" in lower || "handshake" in lower || "aeAd".lowercase() in lower ->
                LogCategory.HANDSHAKE
            "[воркер" in lower || "[группа" in lower || "[сессия" in lower || "[дисп]" in lower -> LogCategory.WORKERS
            "[raw" in lower || "[vpn]" in lower || "[socks]" in lower || "туннель" in lower || "конфиг" in lower ->
                LogCategory.ROUTING
            "[стоп]" in lower || "переподключение" in lower || "процесс" in lower -> LogCategory.CONNECTION
            else -> LogCategory.SYSTEM
        }

        val direction = when {
            category == LogCategory.TRAFFIC || category == LogCategory.DIAGNOSTICS -> null
            "dns" in lower || "login.vk.ru" in lower -> FlowDirection.CLIENT_TO_DNS
            "получение учетных данных" in lower || "запрос кредов" in lower || "[капча" in lower ->
                FlowDirection.CLIENT_TO_VK
            "учетные данные проверены" in lower || "креды получены" in lower || "капча решена" in lower ||
                "turn-сервер" in lower && "ok" in lower -> FlowDirection.VK_TO_CLIENT
            "рукопожатие" in lower || "dtls" in lower && "установлено" !in lower || "[wrap]" in lower ->
                FlowDirection.CLIENT_TO_SERVER
            "dtls" in lower && "установлено" in lower ||
                "конфиг получен" in lower ||
                "raw-конфиг получен" in lower ||
                "неверный пароль" in lower ||
                "отклонил подключение" in lower ||
                "сбросил соединение" in lower -> FlowDirection.SERVER_TO_CLIENT
            "[raw]" in lower || "[vpn]" in lower || "[socks]" in lower || "wireguard" in lower ||
                "raw-diag" in rawLower -> FlowDirection.CLIENT_TUN
            else -> null
        }

        val title = cleanWdttTitle(message, level)
        return ClassifiedLog(
            engine = LogEngine.WDTT,
            category = category,
            direction = direction,
            title = title,
            message = message,
        )
    }

    private fun classifySingBox(level: Level, message: String): ClassifiedLog {
        val lower = message.lowercase()
        val category = when {
            "dns" in lower || "resolve" in lower || "lookup" in lower -> LogCategory.DNS
            "xray" in lower || "xhttp" in lower -> LogCategory.CONNECTION
            "tls" in lower || "reality" in lower || "handshake" in lower || "certificate" in lower ->
                LogCategory.HANDSHAKE
            "tun" in lower || "route" in lower || "inbound" in lower || "outbound" in lower ||
                "connection" in lower || "sniff" in lower -> LogCategory.ROUTING
            "запущен" in lower || "остановлен" in lower || "конфигурац" in lower -> LogCategory.CONNECTION
            else -> LogCategory.SYSTEM
        }

        val direction = when {
            category == LogCategory.DNS -> FlowDirection.CLIENT_TO_DNS
            "tun" in lower || "inbound/tun" in lower -> FlowDirection.CLIENT_TUN
            "tls" in lower || "handshake" in lower || "outbound" in lower || "dial" in lower ||
                "connect" in lower -> FlowDirection.CLIENT_TO_SERVER
            "запущен" in lower || "connected" in lower || "eof" in lower || "reset" in lower ->
                FlowDirection.SERVER_TO_CLIENT
            else -> null
        }

        val title = message
            .removePrefix("[sing-box]")
            .removePrefix("[Xray]")
            .trim()
            .ifBlank { message }

        return ClassifiedLog(
            engine = LogEngine.SING_BOX,
            category = category,
            direction = direction,
            title = title,
            message = message,
        )
    }

    private fun classifyApp(source: String, level: Level, message: String): ClassifiedLog {
        val lower = message.lowercase()
        val category = when {
            source.equals("subs", ignoreCase = true) || "подписк" in lower -> LogCategory.SYSTEM
            "проверка" in lower || "диагност" in lower -> LogCategory.DIAGNOSTICS
            "сеть" in lower || "network" in lower -> LogCategory.CONNECTION
            "туннель" in lower || "подключ" in lower || "останов" in lower -> LogCategory.CONNECTION
            else -> LogCategory.SYSTEM
        }
        return ClassifiedLog(
            engine = LogEngine.APP,
            category = category,
            direction = null,
            title = message,
            message = message,
        )
    }

    private fun cleanWdttTitle(message: String, level: Level): String {
        val stripped = message
            .replace(Regex("""^\[(Основной|СЕТЬ|КЛИЕНТ|ВК|КАПЧА(?: AUTO| RJS| WBV)?|DTLS|WRAP|TURN|RAW|VPN|SOCKS|ДИАГ|СТОП|ПОДСКАЗКА|Go)]\s*"""), "")
            .trim()
        return if (stripped.isNotBlank()) stripped else if (level == Level.ERROR) "Ошибка WDTT" else message
    }
}
