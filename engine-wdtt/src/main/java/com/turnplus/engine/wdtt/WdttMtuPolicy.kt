package com.turnplus.engine.wdtt

/**
 * T11: единая политика MTU для WDTT (Raw TUN + WireGuard).
 *
 * Держит в одном месте значения, которые раньше были размазаны магическими
 * числами по WdttEngine/WgTunnelHelper, и даёт чистые функции для юнит-тестов.
 */
object WdttMtuPolicy {

    /** Fallback Raw MTU, если сервер не прислал числовой MTU (было 1350). */
    const val DEFAULT_RAW_MTU_FALLBACK = 1280

    /** Минимальный WG MTU, который принимаем от сервера (проблемные мобильные сети). */
    const val MIN_WG_MTU = 1200

    /** WG MTU по умолчанию, если сервер не прислал MTU. */
    const val DEFAULT_WG_MTU = 1280

    /** Результат разбора сырой строки `RAWCONF:<ip>|<dns>|<mtu>`. */
    data class RawConfData(val ip: String, val dnsCsv: String, val mtu: Int)

    /**
     * Clamp серверного WG MTU: разрешаем спускать до [MIN_WG_MTU], но не ниже
     * (раньше был clamp 1280, из-за чего 1220..1240 терялись).
     */
    fun clampWgMtu(serverMtu: Int): Int = serverMtu.coerceAtLeast(MIN_WG_MTU)

    /**
     * Разбор сырой строки `RAWCONF:ip|dns|mtu` (формат main.go до печати рамки).
     * Возвращает null при некорректном формате/пустом IP; нечисловой MTU
     * заменяется на [DEFAULT_RAW_MTU_FALLBACK].
     */
    fun parseRawConfLine(rawConf: String): RawConfData? {
        // Вызывающий обычно уже срезал префикс "RAWCONF:", но парсер терпим и к нему.
        var payload = rawConf.trim()
        if (payload.startsWith("RAWCONF:")) {
            payload = payload.substringAfter("RAWCONF:").trim()
        }
        val parts = payload.split("|")
        if (parts.size != 3) return null
        val ip = parts[0].trim()
        if (ip.isEmpty()) return null
        val dnsCsv = parts[1].trim()
        val mtu = parts[2].trim().toIntOrNull() ?: DEFAULT_RAW_MTU_FALLBACK
        return RawConfData(ip, dnsCsv, mtu)
    }
}
