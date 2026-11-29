// TURNPLUS Client — app: центральный логгер приложения.
// Единая точка записи логов: движки эмитят EngineLogEvent, а ConnectionManager
// (и все остальные источники) обязаны писать сюда ТОЛЬКО через AppLogger —
// секреты маскируются принудительно на каждом log().
package com.turnplus.app.logging

import android.content.Context
import com.turnplus.core.engine.EngineLogEvent
import com.turnplus.core.engine.EngineLogLevel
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
enum class Level { DEBUG, INFO, SUCCESS, WARN, ERROR }

/** Одна запись лога (снапшот в кольцевом буфере). */
data class LogEntry(
    val timestampMs: Long,
    val level: Level,
    val source: String,
    val message: String,
    val engine: LogEngine = LogEngine.APP,
    val category: LogCategory = LogCategory.SYSTEM,
    val direction: FlowDirection? = null,
    val title: String = message,
    val rawMessage: String = message,
    val weight: Int = 10,
    val dedupKey: String? = null,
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
 * Секреты (пароли/токены/UUID/VK-хеши/подписки) принудительно маскируются
 * через [LogSanitizer.sanitize] при каждой записи и перед экспортом.
 */
object AppLogger {

    /** Лимит буфера по умолчанию (= AppSettings.DEFAULT_LOG_MAX_ENTRIES). */
    const val DEFAULT_MAX_ENTRIES = 2000
    private const val MIN_MAX_ENTRIES = 100
    private const val REPLAY = 256
    private const val EXPORT_FILE_PREFIX = "turnplus-log-"
    private const val MAX_EXPORT_FILES = 10

    private val lock = Any()
    private val buffer = ArrayDeque<LogEvent>()
    private val exportFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault())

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

    /** Основная точка записи. [message] и [rawMessage] принудительно проходят [sanitize]. */
    fun log(
        level: Level,
        source: String,
        message: String,
        rawMessage: String = message,
        weight: Int = defaultWeight(level),
        dedupKey: String? = null,
    ) {
        val sanitizedMsg = sanitize(message)
        val sanitizedRaw = sanitize(rawMessage)
        val classified = LogClassifier.classify(
            source = source,
            level = level,
            message = sanitizedMsg,
            rawMessage = sanitizedRaw,
        )
        val timestamp = System.currentTimeMillis()
        val event = synchronized(lock) {
            val e = LogEntry(
                timestampMs = timestamp,
                level = level,
                source = source,
                message = classified.message,
                engine = classified.engine,
                category = classified.category,
                direction = classified.direction,
                title = classified.title,
                rawMessage = sanitizedRaw,
                weight = weight,
                dedupKey = dedupKey,
            )
            val s = ++seq
            val ev = LogEvent(e, s)
            buffer.addLast(ev)
            while (buffer.size > maxEntries) buffer.removeFirst()
            ev
        }
        _events.tryEmit(event)
    }

    /** Запись структурированного события от движка ([VpnEngine.logEvents]). */
    fun logEngineEvent(source: String, event: EngineLogEvent) {
        val level = when (event.level) {
            EngineLogLevel.ERROR -> Level.ERROR
            EngineLogLevel.WARN -> Level.WARN
            EngineLogLevel.SUCCESS -> Level.SUCCESS
            EngineLogLevel.DEBUG -> Level.DEBUG
            EngineLogLevel.INFO -> Level.INFO
        }
        log(
            level = level,
            source = source,
            message = event.message,
            rawMessage = event.rawMessage,
            weight = event.weight,
            dedupKey = event.key,
        )
    }

    fun debug(source: String, message: String) = log(Level.DEBUG, source, message)

    fun info(source: String, message: String) = log(Level.INFO, source, message)

    fun success(source: String, message: String) = log(Level.SUCCESS, source, message)

    fun warn(source: String, message: String) = log(Level.WARN, source, message)

    fun error(source: String, message: String) = log(Level.ERROR, source, message)

    /** Снимок буфера в хронологическом порядке. */
    fun entries(): List<LogEntry> = synchronized(lock) { buffer.map { it.entry } }

    /** Снимок событий с монотонным seq для стабильных ключей LazyColumn. */
    fun eventsSnapshot(): List<LogEvent> = synchronized(lock) { buffer.toList() }

    // Очистить буфер (UI «Очистить логи»). Replay-хвост SharedFlow не откатывается.
    fun clear() = synchronized(lock) { buffer.clear() }

    fun sanitize(message: String): String = LogSanitizer.sanitize(message)

    /** TXT-экспорт буфера (всегда санитизированный, с исходными строками движка). */
    fun export(entriesList: List<LogEntry> = entries()): String = entriesList.joinToString("\n") { e ->
        val dir = e.direction?.let { " [${it.label}]" }.orEmpty()
        val body = if (e.rawMessage.isNotBlank() && e.rawMessage != e.message) {
            "${e.message} | raw: ${e.rawMessage}"
        } else {
            e.message
        }
        "${exportFormat.format(Instant.ofEpochMilli(e.timestampMs))} " +
            "[${e.level}] [${e.engine.label}/${e.category.label}]$dir ${sanitize(body)}"
    }

    // Пишет export() в filesDir/logs/turnplus-log-<ts>.txt (FileProvider отдаёт наружу).
    // Держит не более MAX_EXPORT_FILES последних файлов, старые удаляет.
    suspend fun saveExport(context: Context, entriesList: List<LogEntry> = entries()): File =
        withContext(Dispatchers.IO) {
            val dir = File(context.applicationContext.filesDir, "logs").apply { mkdirs() }
            val file = File(dir, "${EXPORT_FILE_PREFIX}${System.currentTimeMillis()}.txt")
            file.writeText(export(entriesList), Charsets.UTF_8)
            cleanupOldExports(dir)
            file
        }

    private fun defaultWeight(level: Level): Int = when (level) {
        Level.DEBUG -> 0
        Level.INFO -> 10
        Level.SUCCESS -> 25
        Level.WARN -> 50
        Level.ERROR -> 90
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
