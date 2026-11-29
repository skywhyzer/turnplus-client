package com.turnplus.app.vk

import android.content.Context
import android.provider.Settings
import com.turnplus.app.logging.AppLogger
import com.turnplus.app.settings.AppSettings
import com.turnplus.core.net.NetworkDns
import com.turnplus.engine.wdtt.WdttEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

data class VkHashCheckOutcome(
    val hash: String,
    val status: VkCallStatus,
    val message: String,
    val totalMs: Long?,
    val apiMs: Long?,
    val turnMs: Long?,
)

/**
 * Проверка живучести ссылок VK-звонков (отдельно от полного теста туннеля до VPS):
 * 1) корректность приглашения,
 * 2) подключение к конференции (получение TURN-кредов VK),
 * 3) установление TURN-соединения (Allocate) и замер времени.
 */
object VkPoolHealthChecker {

    private const val SOURCE = "VkPoolCheck"

    suspend fun checkCalls(
        context: Context,
        targetHashes: List<String>? = null,
    ): Result<Map<String, VkHashCheckOutcome>> = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val store = VkCallPoolStore(appContext)
        val settings = AppSettings(appContext)

        val currentCalls = store.currentState().calls
        val hashesToCheck = (targetHashes ?: currentCalls.map { it.hash })
            .mapNotNull { VkCallPoolLogic.normalizeInviteHash(it) }
            .distinct()

        if (hashesToCheck.isEmpty()) {
            return@withContext Result.success(emptyMap())
        }

        val binaryPath = appContext.applicationInfo.nativeLibraryDir + "/libwdtt.so"
        if (!File(binaryPath).exists()) {
            return@withContext Result.failure(IllegalStateException("Бинарник libwdtt.so не найден"))
        }

        store.markChecking(hashesToCheck.toSet())

        val turnTransport = settings.turnTransport().first()
        val vkAnonPath = settings.vkAnonPath().first()
        val goDns = settings.goDnsPreset().first()
        val captchaMode = settings.captchaMode().first()
        val deviceId = Settings.Secure.getString(
            appContext.contentResolver,
            Settings.Secure.ANDROID_ID,
        )?.takeIf { it.isNotBlank() } ?: "unknown"

        val cmd = mutableListOf(
            binaryPath,
            "-check-hashes",
            "-check-turn=true",
            "-vk", hashesToCheck.joinToString(","),
            "-turn-transport", turnTransport,
            "-vk-auth", "anonymous",
            "-vk-anon-path", vkAnonPath,
            "-captcha-mode", captchaMode,
            "-go-dns", goDns,
            "-device-id", deviceId,
        )
        NetworkDns.current(appContext).takeIf { it.isNotEmpty() }?.let { dns ->
            cmd += listOf("-dns-fallback", dns.joinToString(","))
        }

        val process = ProcessBuilder(cmd)
            .directory(appContext.filesDir)
            .redirectErrorStream(true)
            .apply {
                environment()["LD_LIBRARY_PATH"] = appContext.applicationInfo.nativeLibraryDir
            }
            .start()

        val timedOut = AtomicBoolean(false)
        val timeoutMs = (hashesToCheck.size * 95_000L).coerceAtLeast(90_000L)
        val killer = Thread {
            try {
                Thread.sleep(timeoutMs)
                if (process.isAlive) {
                    timedOut.set(true)
                    process.destroyForcibly()
                }
            } catch (_: InterruptedException) {
            }
        }.apply {
            isDaemon = true
            start()
        }

        val results = linkedMapOf<String, VkHashCheckOutcome>()
        val captchaBridge = WdttEngine.getInstance(appContext).captchaBridge
        val writerLock = Any()

        try {
            val writer = process.outputStream.bufferedWriter(Charsets.UTF_8)
            val reader = BufferedReader(InputStreamReader(process.inputStream))

            while (currentCoroutineContext().isActive) {
                val line = reader.readLine() ?: break
                when {
                    line.startsWith("HASH_CHECK_START|") -> {
                        val hashPart = line.split("|", limit = 3).getOrNull(2).orEmpty().trim()
                        if (hashPart.isNotEmpty()) {
                            store.markChecking(setOf(hashPart))
                        }
                    }

                    line.startsWith("CAPTCHA_SOLVE|") -> {
                        val parts = line.substringAfter("CAPTCHA_SOLVE|").split("|", limit = 3)
                        val mode = parts.getOrNull(0).orEmpty()
                        val redirectUri = parts.getOrNull(1).orEmpty()
                        val sessionToken = parts.getOrNull(2).orEmpty()
                        launch {
                            val token = runCatching {
                                if (redirectUri.isNotBlank() && sessionToken.isNotBlank()) {
                                    captchaBridge.solveCaptcha(mode, redirectUri, sessionToken)
                                } else {
                                    null
                                }
                            }.getOrNull()
                            val reply = token ?: "error:no captcha solver"
                            synchronized(writerLock) {
                                runCatching {
                                    writer.write("CAPTCHA_RESULT|$reply\n")
                                    writer.flush()
                                }
                            }
                        }
                    }

                    line.startsWith("HASH_CHECK_V2|") -> {
                        val payload = line.substringAfter("HASH_CHECK_V2|")
                        val outcome = parseV2Outcome(payload)
                        if (outcome != null) {
                            results[outcome.hash] = outcome
                            store.updateCheckResult(
                                hash = outcome.hash,
                                status = outcome.status,
                                totalMs = outcome.totalMs,
                                apiMs = outcome.apiMs,
                                turnMs = outcome.turnMs,
                                error = if (outcome.status == VkCallStatus.WORKING) null else outcome.message,
                            )
                        }
                    }

                    line.startsWith("HASH_CHECK|") -> {
                        val parts = line.split("|", limit = 5)
                        if (parts.size >= 5) {
                            val hash = parts[2].trim()
                            if (hash.isNotEmpty() && !results.containsKey(hash)) {
                                val mapped = mapStatus(parts[3].trim())
                                val msg = parts[4].trim()
                                val outcome = VkHashCheckOutcome(
                                    hash = hash,
                                    status = mapped,
                                    message = msg,
                                    totalMs = null,
                                    apiMs = null,
                                    turnMs = null,
                                )
                                results[hash] = outcome
                                store.updateCheckResult(
                                    hash = hash,
                                    status = mapped,
                                    totalMs = null,
                                    apiMs = null,
                                    turnMs = null,
                                    error = if (mapped == VkCallStatus.WORKING) null else msg,
                                )
                            }
                        }
                    }
                }
            }
            process.waitFor()
        } catch (e: CancellationException) {
            process.destroyForcibly()
            throw e
        } catch (e: Exception) {
            AppLogger.warn(SOURCE, "Ошибка проверки пула VK: ${e.message ?: "unknown"}")
        } finally {
            killer.interrupt()
            if (process.isAlive) {
                runCatching { process.destroyForcibly() }
            }
        }

        // Для тех звонков, по которым процесс завершился до отчёта (например, по таймауту)
        for (h in hashesToCheck) {
            if (!results.containsKey(h)) {
                val msg = if (timedOut.get()) "Таймаут проверки соединения" else "Не удалось проверить звонок"
                val fallback = VkHashCheckOutcome(
                    hash = h,
                    status = VkCallStatus.UNREACHABLE,
                    message = msg,
                    totalMs = null,
                    apiMs = null,
                    turnMs = null,
                )
                results[h] = fallback
                store.updateCheckResult(
                    hash = h,
                    status = VkCallStatus.UNREACHABLE,
                    totalMs = null,
                    apiMs = null,
                    turnMs = null,
                    error = msg,
                )
            }
        }

        val okCount = results.values.count { it.status == VkCallStatus.WORKING }
        AppLogger.info(SOURCE, "Проверка пула VK завершена: доступно $okCount из ${results.size}")
        Result.success(results)
    }

    internal fun parseV2Outcome(jsonPayload: String): VkHashCheckOutcome? {
        val fields = parseFlatJsonFields(jsonPayload) ?: return null
        val hash = fields["hash"]?.trim().orEmpty()
        if (hash.isEmpty()) return null
        val rawStatus = fields["status"]?.trim().orEmpty()
        val status = mapStatus(rawStatus)
        val message = fields["message"]?.trim().orEmpty()
        val totalMs = fields["total_ms"]?.toLongOrNull()?.takeIf { it >= 0L }
        val apiMs = fields["api_ms"]?.toLongOrNull()?.takeIf { it >= 0L }
        val turnMs = fields["turn_ms"]?.toLongOrNull()?.takeIf { it >= 0L }
        return VkHashCheckOutcome(
            hash = hash,
            status = status,
            message = message,
            totalMs = totalMs,
            apiMs = apiMs,
            turnMs = turnMs,
        )
    }

    private fun parseFlatJsonFields(raw: String): Map<String, String>? {
        val text = raw.trim()
        if (!text.startsWith("{") || !text.endsWith("}")) return null
        val out = LinkedHashMap<String, String>()
        val len = text.length
        var i = 1

        fun skipWs() {
            while (i < len - 1 && text[i].isWhitespace()) i++
        }

        fun readQuoted(): String? {
            if (i >= len || text[i] != '"') return null
            i++
            val sb = StringBuilder()
            while (i < len) {
                val ch = text[i++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= len) return null
                        when (val esc = text[i++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > len) return null
                                val code = text.substring(i, i + 4).toIntOrNull(16) ?: return null
                                sb.append(code.toChar())
                                i += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            return null
        }

        while (i < len - 1) {
            skipWs()
            if (i < len - 1 && text[i] == ',') {
                i++
                continue
            }
            if (i >= len - 1 || text[i] == '}') break
            val key = readQuoted() ?: return null
            skipWs()
            if (i >= len - 1 || text[i] != ':') return null
            i++
            skipWs()
            val value = if (i < len - 1 && text[i] == '"') {
                readQuoted() ?: return null
            } else {
                val start = i
                while (i < len - 1 && text[i] != ',' && text[i] != '}') i++
                text.substring(start, i).trim()
            }
            out[key] = value
        }
        return out
    }

    internal fun mapStatus(rawStatus: String): VkCallStatus = when (rawStatus.lowercase()) {
        "ok", "working" -> VkCallStatus.WORKING
        "captcha" -> VkCallStatus.CAPTCHA
        "limited" -> VkCallStatus.RATE_LIMITED
        "dead", "invalid", "turn_error", "network", "error" -> VkCallStatus.UNREACHABLE
        else -> VkCallStatus.UNREACHABLE
    }
}
