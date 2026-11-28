// TURNPLUS Client — app: центральный логгер приложения.
// Единая точка записи логов: движки эмитят EngineLogEvent, а ConnectionManager
// (и все остальные источники) обязаны писать сюда ТОЛЬКО через AppLogger —
// секреты маскируются здесь принудительно на каждом log().
package com.turnplus.app.logging

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Уровень записи. */
enum class Level { DEBUG, INFO, WARN, ERROR }

/** Одна запись лога (снапшот в кольцевом буфере). */
data class LogEntry(
    val timestampMs: Long,
    val level: Level,
    val source: String,
    val message: String,
)

/** Событие «добавлена запись» для UI-подписки ([AppLogger.events]). */
data class LogEvent(
    val entry: LogEntry,
    /** Монотонный порядковый номер записи — стабильный key для списков UI. */
    val seq: Long,
)

/**
 * Кольцевый буфер логов (ArrayDeque + Mutex) + SharedFlow для UI.
 *
 * Лимит буфера берётся из AppSettings.logMaxEntries (по умолчанию
 * [DEFAULT_MAX_ENTRIES]): Application подписывается на
 * `settings.logMaxEntries()` и вызывает [setMaxEntries] при изменении.
 *
 * Секреты (пароли/токены/UUID/q_-пароли) маскируются [sanitize] при каждой
 * записи — источники дополнительно маскируют до эмита, но AppLogger
 * страховает на случай утечки в сообщении.
 */
object AppLogger {

    /** Лимит буфера по умолчанию (= AppSettings.DEFAULT_LOG_MAX_ENTRIES). */
    const val DEFAULT_MAX_ENTRIES = 2000
    private const val MIN_MAX_ENTRIES = 100
    private const val REPLAY = 256
    private const val EXPORT_FILE_PREFIX = "turnplus-log-"
    private const val MAX_EXPORT_FILES = 10

    // ═══ sanitize: пароли/токены/UUID/секреты в форме key=value ═══
    private val KEY_VALUE_SECRET =
        Regex("""(?i)\b(pass|password|token|auth|uuid|secret|key)\s*=\s*\S+""")
    // ═══ sanitize: userinfo в ссылках vless://…@ и hysteria2://…@ ═══
    private val URI_USERINFO =
        Regex("""(?i)\b(vless|hysteria2|hy2)://[^\s@/]+@""")
    // ═══ sanitize: VK-пароли вида q_Abc123Xyz ═══
    private val Q_PASSWORD =
        Regex("""\bq_[A-Za-z0-9]{6,}\b""")

    private val lock = Any()
    private val buffer = ArrayDeque<LogEvent>()
    private val exportFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

    @Volatile
    private var maxEntries = DEFAULT_MAX_ENTRIES

    private var seq = 0L

    private val _events = MutableSharedFlow<LogEvent>(
        replay = REPLAY,
        extraBufferCapacity = REPLAY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Новые записи для UI (replay 256 — «живой хвост» экрана логов). */
    val events: SharedFlow<LogEvent> get() = _events

    /**
     * Применяет лимит буфера из настроек (AppSettings.logMaxEntries).
     * При уменьшении — немедленно обрезает буфер снизу.
     */
    fun setMaxEntries(value: Int) {
        val limited = value.coerceIn(MIN_MAX_ENTRIES, 100_000)
        synchronized(lock) {
            maxEntries = limited
            while (buffer.size > limited) buffer.removeFirst()
        }
    }

    /** Основная точка записи. [message] принудительно проходит [sanitize]. */
    fun log(level: Level, source: String, message: String) {
        val sanitized = sanitize(message)
        val timestamp = System.currentTimeMillis()
        val event = synchronized(lock) {
            val e = LogEntry(timestampMs = timestamp, level = level, source = source, message = sanitized)
            val s = ++seq
            val ev = LogEvent(e, s)
            buffer.addLast(ev)
            while (buffer.size > maxEntries) buffer.removeFirst()
            ev
        }
        _events.tryEmit(event)
    }

    fun debug(source: String, message: String) = log(Level.DEBUG, source, message)

    fun info(source: String, message: String) = log(Level.INFO, source, message)

    fun warn(source: String, message: String) = log(Level.WARN, source, message)

    fun error(source: String, message: String) = log(Level.ERROR, source, message)

    /** Снимок буфера (новые записи вверху списка добавляются, порядок хронологический). */
    fun entries(): List<LogEntry> = synchronized(lock) { buffer.map { it.entry } }

    /** Снимок событий с монотонным seq для стабильных ключей LazyColumn. */
    fun eventsSnapshot(): List<LogEvent> = synchronized(lock) { buffer.toList() }

    // Очистить буфер (UI «Очистить логи»). Replay-хвост SharedFlow не откатывается.
    fun clear() = synchronized(lock) { buffer.clear() }

    // Маскирует секреты в тексте сообщения:
    //  - (pass|password|token|auth|uuid|secret|key)=... -> ключ=***
    //  - vless://...@ / hysteria2://...@ (также hy2) -> scheme://***@
    //  - VK-пароли \bq_[A-Za-z0-9]{6,}\b -> q_***
    fun sanitize(message: String): String {
        var s = message
        if (s.isEmpty()) return s
        s = URI_USERINFO.replace(s, "$1://***@")
        s = KEY_VALUE_SECRET.replace(s, "$1=***")
        s = Q_PASSWORD.replace(s, "q_***")
        return s
    }

    // TXT-экспорт буфера: `2026-11-28 15:30:01 [WARN] [wdtt] сообщение` по строке.
    fun export(): String = entries().joinToString("\n") { e ->
        "${exportFormat.format(Instant.ofEpochMilli(e.timestampMs))} " +
            "[${e.level}] [${e.source}] ${e.message}"
    }

    // Пишет export() в filesDir/logs/turnplus-log-<ts>.txt (FileProvider отдаёт наружу).
    // Держит не более MAX_EXPORT_FILES последних файлов, старые удаляет.
    suspend fun saveExport(context: Context): File = withContext(Dispatchers.IO) {
        val dir = File(context.applicationContext.filesDir, "logs").apply { mkdirs() }
        val file = File(dir, "${EXPORT_FILE_PREFIX}${System.currentTimeMillis()}.txt")
        file.writeText(export(), Charsets.UTF_8)
        cleanupOldExports(dir)
        file
    }

    private fun cleanupOldExports(dir: File) {
        val exports = dir.listFiles { f ->
            f.isFile && f.name.startsWith(EXPORT_FILE_PREFIX) && f.name.endsWith(".txt")
        }.orEmpty()
        exports.sortedByDescending { it.lastModified() }
            .drop(MAX_EXPORT_FILES)
            .forEach { runCatching { it.delete() } }
    }
}
