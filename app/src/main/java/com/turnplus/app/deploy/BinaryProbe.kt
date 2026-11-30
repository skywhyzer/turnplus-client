// TURNPLUS Client — app: проверки совместимости бинарника turnplus-server с контрактом приложения.
package com.turnplus.app.deploy

import java.io.File
import java.io.InputStream

/**
 * Агентский режим появился в turnplus-server 0.4.0: флаг `-agent-listen` есть в
 * таблице строк только у таких сборок. Проверяем именно флаг, а не версию:
 * пересобранный бинарник со старым `-version` тоже должен быть отсеян.
 *
 * Клиент использует это перед заливкой бинарника на VPS: старый GitHub latest
 * (0.2.x/0.3.x) не умеет `--agent`, и юнит turnplus-agent уходит в auto-restart,
 * который установщик видит как «status=activating».
 */
object BinaryProbe {

    /** Имя флага агентского контракта в таблице строк Go-бинарника. */
    private val AGENT_FLAG = "-agent-listen".toByteArray(Charsets.US_ASCII)

    /** true, если бинарник умеет `--agent` (turnplus-server v0.4.0+). */
    fun supportsAgentMode(file: File): Boolean =
        runCatching { file.inputStream().buffered().use { supportsAgentMode(it) } }.getOrDefault(false)

    /** То же для произвольного потока; поток не закрывается. */
    fun supportsAgentMode(input: InputStream): Boolean {
        val chunk = ByteArray(64 * 1024)
        val overlap = AGENT_FLAG.size - 1
        var carry = ByteArray(0)
        while (true) {
            val read = input.read(chunk)
            if (read <= 0) return false
            val window = carry + chunk.copyOf(read)
            if (window.indexOfSubArray(AGENT_FLAG) >= 0) return true
            carry = window.copyOfRange(maxOf(0, window.size - overlap), window.size)
        }
    }

    /** true, если версия [version] старее [than]; компоненты сравниваются числово. */
    fun isOlderThan(version: String, than: String): Boolean {
        val left = version.trim().removePrefix("v").split('.', '-', '+')
        val right = than.trim().removePrefix("v").split('.', '-', '+')
        for (i in 0 until maxOf(left.size, right.size)) {
            val a = left.getOrNull(i)?.toIntOrNull() ?: 0
            val b = right.getOrNull(i)?.toIntOrNull() ?: 0
            if (a != b) return a < b
        }
        return false
    }
}

private fun ByteArray.indexOfSubArray(needle: ByteArray): Int {
    if (needle.isEmpty() || size < needle.size) return -1
    outer@ for (i in 0..size - needle.size) {
        for (j in needle.indices) {
            if (this[i + j] != needle[j]) continue@outer
        }
        return i
    }
    return -1
}
