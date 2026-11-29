// TURNPLUS Client — :engine-universal: управление дочерним процессом libxray.so
package com.turnplus.engine.universal

import android.content.Context
import com.turnplus.core.engine.EngineLogLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Запускает ELF-бинарник `libxray.so` из `nativeLibraryDir` с временным JSON-конфигом,
 * ждёт открытия локального SOCKS5-порта на `127.0.0.1` и гарантирует чистое завершение процесса.
 */
internal class XrayProcessRunner private constructor(
    private val process: Process,
    private val configFile: File,
    private val readerThread: Thread,
) {

    val isAlive: Boolean
        get() = process.isAlive

    /** Останавливает `libxray.so` и удаляет временный файл конфигурации. */
    fun stop() {
        runCatching {
            if (process.isAlive) {
                process.destroy()
                if (!process.waitFor(STOP_GRACE_MS, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                    process.waitFor(STOP_FORCE_MS, TimeUnit.MILLISECONDS)
                }
            }
        }
        runCatching { readerThread.join(STOP_GRACE_MS) }
        runCatching { configFile.delete() }
    }

    companion object {
        private const val BINARY_NAME = "libxray.so"
        private const val STARTUP_TIMEOUT_MS = 5_000L
        private const val PORT_POLL_INTERVAL_MS = 40L
        private const val SOCKET_CONNECT_TIMEOUT_MS = 200
        private const val STOP_GRACE_MS = 500L
        private const val STOP_FORCE_MS = 500L
        private const val MAX_TAIL_LINES = 25

        /**
         * Запускает `libxray.so` и дожидается готовности SOCKS5-порта `127.0.0.1:[socksPort]`.
         * При ошибке конфигурации или раннем выходе процесса бросает исключение и убирает артефакты.
         */
        suspend fun start(
            context: Context,
            configJson: String,
            socksPort: Int,
            onLog: (line: String, level: EngineLogLevel) -> Unit = { _, _ -> },
        ): XrayProcessRunner {
            val nativeDir = context.applicationInfo.nativeLibraryDir
            val binaryFile = File(nativeDir, BINARY_NAME)
            if (!binaryFile.exists()) {
                throw IllegalArgumentException("Бинарник $BINARY_NAME не найден в $nativeDir")
            }

            val workDir = File(context.cacheDir, "xray").apply { mkdirs() }
            val configFile = File(workDir, "xray-${UUID.randomUUID()}.json")
            configFile.writeText(configJson, Charsets.UTF_8)

            var process: Process? = null
            var readerThread: Thread? = null
            val tailLines = ArrayDeque<String>(MAX_TAIL_LINES)
            val tailLock = Any()

            try {
                val pb = ProcessBuilder(binaryFile.absolutePath, "run", "-c", configFile.absolutePath)
                    .directory(workDir)
                    .redirectErrorStream(true)
                pb.environment()["LD_LIBRARY_PATH"] = nativeDir

                val proc = pb.start()
                process = proc

                readerThread = thread(start = true, isDaemon = true, name = "xray-log-reader") {
                    runCatching {
                        BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { br ->
                            while (true) {
                                val line = br.readLine() ?: break
                                val trimmed = line.trim()
                                if (trimmed.isEmpty()) continue
                                synchronized(tailLock) {
                                    if (tailLines.size >= MAX_TAIL_LINES) tailLines.removeFirst()
                                    tailLines.addLast(trimmed)
                                }
                                val level = when {
                                    trimmed.contains("[Error]", ignoreCase = true) ||
                                        trimmed.contains("Failed to start", ignoreCase = true) ||
                                        trimmed.contains("failed to", ignoreCase = true) -> EngineLogLevel.ERROR
                                    trimmed.contains("[Warning]", ignoreCase = true) -> EngineLogLevel.WARN
                                    trimmed.contains("[Debug]", ignoreCase = true) -> EngineLogLevel.DEBUG
                                    else -> EngineLogLevel.INFO
                                }
                                onLog(trimmed, level)
                            }
                        }
                    }
                }

                val deadline = System.currentTimeMillis() + STARTUP_TIMEOUT_MS
                while (System.currentTimeMillis() < deadline) {
                    if (!proc.isAlive) {
                        runCatching { readerThread.join(200) }
                        val exitCode = proc.exitValue()
                        val details = synchronized(tailLock) {
                            tailLines.takeLast(4).joinToString(" | ")
                        }.ifEmpty { "код выхода $exitCode" }
                        // Код 23 в Xray main/run.go — ошибка конфигурации.
                        if (exitCode == 23 || details.contains("Failed to", ignoreCase = true)) {
                            throw IllegalArgumentException("Ошибка Xray: $details")
                        }
                        throw IOException("Xray завершился преждевременно: $details")
                    }
                    if (isLocalPortAccepting(socksPort)) {
                        return XrayProcessRunner(proc, configFile, readerThread)
                    }
                    delay(PORT_POLL_INTERVAL_MS)
                }

                val details = synchronized(tailLock) {
                    tailLines.takeLast(4).joinToString(" | ")
                }
                throw IOException(
                    if (details.isNotEmpty()) "Xray не открыл SOCKS5 за $STARTUP_TIMEOUT_MS мс: $details"
                    else "Xray не открыл локальный SOCKS5-порт $socksPort",
                )
            } catch (e: CancellationException) {
                runCatching { process?.destroyForcibly() }
                runCatching { readerThread?.join(200) }
                runCatching { configFile.delete() }
                throw e
            } catch (e: Exception) {
                runCatching { process?.destroyForcibly() }
                runCatching { readerThread?.join(200) }
                runCatching { configFile.delete() }
                throw e
            }
        }

        private fun isLocalPortAccepting(port: Int): Boolean =
            runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", port), SOCKET_CONNECT_TIMEOUT_MS)
                }
                true
            }.getOrDefault(false)
    }
}
