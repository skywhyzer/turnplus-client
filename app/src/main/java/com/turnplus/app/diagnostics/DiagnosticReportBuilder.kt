// TURNPLUS Client — app: генерация и экспорт диагностического отчёта без секретов.
package com.turnplus.app.diagnostics

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import androidx.core.content.FileProvider
import com.turnplus.app.BuildConfig
import com.turnplus.app.logging.AppLogger
import com.turnplus.app.logging.Level
import com.turnplus.app.logging.LogEntry
import com.turnplus.app.logging.LogSanitizer
import com.turnplus.app.servers.ServerRegistry
import com.turnplus.app.settings.AppSettings
import com.turnplus.app.tunnel.ConnectionManager
import com.turnplus.core.engine.EngineState
import com.turnplus.core.engine.LatencyResult
import com.turnplus.core.model.AppMode
import com.turnplus.core.model.ServerEntry
import com.turnplus.core.net.NetworkDns
import com.turnplus.engine.wdtt.WdttParamsCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Формирует подробный, полностью санитизированный отчёт об ошибке / диагностике
 * для отправки в поддержку или в GitHub Issues.
 */
object DiagnosticReportBuilder {

    const val GITHUB_NEW_ISSUE_URL = "https://github.com/skywhyzer/turnplus-client/issues/new"
    private const val REPORT_FILE_PREFIX = "turnplus-report-"
    private const val MAX_REPORT_FILES = 5
    private const val MAX_GITHUB_BODY_URL_CHARS = 3500

    private val tsFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z").withZone(ZoneId.systemDefault())
    private val logTsFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault())

    data class GeneratedReport(
        val title: String,
        val markdown: String,
        val createdAtMs: Long,
        val engineName: String,
    )

    suspend fun buildReport(
        context: Context,
        triggerReason: String = "Ручной отчёт",
        batchResults: Map<String, LatencyResult> = emptyMap(),
    ): GeneratedReport = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val settings = AppSettings(appContext)
        val registry = ServerRegistry(appContext)
        val ui = ConnectionManager.uiState.value
        val mode = ui.mode
        val engineName = if (mode == AppMode.WDTT) "WDTT" else "sing-box"
        val nowMs = System.currentTimeMillis()

        val selectedId = if (mode == AppMode.WDTT) {
            settings.selectedWdttServerId().first()
        } else {
            settings.selectedProxyServerId().first()
        }
        val selectedEntry = if (selectedId.isNotBlank()) registry.byId(selectedId) else null
        val diagSnap = ConnectionDiagnosticsRunner.latestSnapshot.value

        val rawText = buildRawReport(
            appContext = appContext,
            settings = settings,
            mode = mode,
            engineName = engineName,
            ui = ui,
            selectedEntry = selectedEntry,
            diagSnap = diagSnap,
            batchResults = batchResults,
            triggerReason = triggerReason,
            nowMs = nowMs,
        )

        val sanitized = LogSanitizer.sanitize(rawText)
        val issueTitle = buildIssueTitle(engineName, ui)
        GeneratedReport(
            title = issueTitle,
            markdown = sanitized,
            createdAtMs = nowMs,
            engineName = engineName,
        )
    }

    private suspend fun buildRawReport(
        appContext: Context,
        settings: AppSettings,
        mode: AppMode,
        engineName: String,
        ui: ConnectionManager.UiState,
        selectedEntry: ServerEntry?,
        diagSnap: DiagnosticSnapshot?,
        batchResults: Map<String, LatencyResult>,
        triggerReason: String,
        nowMs: Long,
    ): String {
        val sb = StringBuilder(4096)
        sb.appendLine("# TURNPLUS Diagnostic Report")
        sb.appendLine("- **Сформирован:** ${tsFormat.format(Instant.ofEpochMilli(nowMs))}")
        sb.appendLine("- **Причина:** $triggerReason")
        sb.appendLine()

        // 1. Приложение и устройство
        sb.appendLine("## 1. Среда")
        sb.appendLine("- **Приложение:** ${BuildConfig.APPLICATION_ID} v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}, ${BuildConfig.BUILD_TYPE})")
        sb.appendLine("- **Android:** ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        sb.appendLine("- **Устройство:** ${Build.MANUFACTURER} ${Build.MODEL} (ABI: ${Build.SUPPORTED_ABIS.joinToString()})")
        sb.appendLine()

        // 2. Движок и параметры
        sb.appendLine("## 2. Движок и настройки")
        sb.appendLine("- **Активный движок:** $engineName")
        when (mode) {
            AppMode.WDTT -> {
                val wdtt = settings.wdttOverrideParams()
                val globalHashesCount = WdttParamsCodec.parseVkHashes(settings.globalVkHashes().first()).size
                sb.appendLine("- **Транспорт на устройстве:** ${wdtt.connectionMode.cliValue}")
                sb.appendLine("- **noDtls:** ${wdtt.noDtls}")
                sb.appendLine("- **RTP obfs:** ${wdtt.obfsMode}")
                sb.appendLine("- **TURN транспорт:** ${wdtt.turnTransport}")
                sb.appendLine("- **Свои TURN-хосты:** ${if (wdtt.turnHosts.isBlank()) "нет" else "заданы (${wdtt.turnHosts.split(',').size} шт., скрыто)"}")
                sb.appendLine("- **DNS движка:** ${wdtt.goDns}")
                sb.appendLine("- **Путь анонимного входа:** ${wdtt.vkAnonPath}")
                sb.appendLine("- **Глобальных ссылок на звонки:** $globalHashesCount")
            }

            AppMode.UNIVERSAL -> {
                val libboxVer = ConnectionManager.universalEngine(appContext).coreVersion()
                val sbLogLevel = settings.singBoxLogLevel().first()
                sb.appendLine("- **Ядро libbox:** $libboxVer")
                sb.appendLine("- **Уровень логов sing-box:** $sbLogLevel")
            }
        }
        val tun = settings.tunParams()
        sb.appendLine("- **Фильтр приложений:** ${tun.appFilterMode.name} (выбрано пакетов: ${tun.appPackages.size})")
        sb.appendLine("- **Bypass-правил:** ${tun.bypassRules.lines().count { it.isNotBlank() }} (autoRefresh=${tun.bypassAutoRefresh})")
        sb.appendLine()

        // 3. Выбранный сервер (без секретов)
        sb.appendLine("## 3. Выбранный сервер")
        when (selectedEntry) {
            null -> sb.appendLine("- **Статус:** не выбран")
            is ServerEntry.Wdtt -> {
                val s = selectedEntry.server
                val host = WdttParamsCodec.peerHost(s.peer)
                val port = WdttParamsCodec.peerPort(s.peer) ?: WdttParamsCodec.DEFAULT_PEER_PORT
                val hashCount = WdttParamsCodec.parseVkHashes(s.vkHashes).size
                sb.appendLine("- **Имя:** ${s.name.ifBlank { s.id }}")
                sb.appendLine("- **Тип:** WDTT (маск. адрес ${LogSanitizer.maskHost(host)}:$port)")
                sb.appendLine("- **Порты:** direct=${if (s.directPort > 0) s.directPort else 56002}, raw=${if (s.rawPort > 0) s.rawPort else 56003}, local=${s.listenPort}")
                sb.appendLine("- **Воркеров на хеш:** ${s.workersPerHash}")
                sb.appendLine("- **Ссылок на звонки у сервера:** $hashCount")
                sb.appendLine("- **Пароль задан:** ${s.password.isNotBlank()}, **diagKey:** ${s.diagKey.isNotBlank()}")
                sb.appendLine("- **Последняя проверка:** latency=${s.latencyMs?.let { "$it мс" } ?: "—"}, error=${s.lastError ?: "нет"}")
            }

            is ServerEntry.Universal -> {
                val s = selectedEntry.server
                sb.appendLine("- **Имя:** ${s.name.ifBlank { s.id }}")
                sb.appendLine("- **Протокол:** ${s.protocolLabel} (маск. адрес ${LogSanitizer.maskHost(s.host)}:${s.port})")
                sb.appendLine("- **Транспорт:** ${s.extras["type"] ?: "tcp"}, **security:** ${s.extras["security"] ?: "none"}")
                sb.appendLine("- **Секрет задан:** ${s.secret.isNotBlank()}")
                sb.appendLine("- **Последняя проверка:** latency=${s.latencyMs?.let { "$it мс" } ?: "—"}, error=${s.lastError ?: "нет"}")
            }
        }
        sb.appendLine()

        // 4. Состояние подключения и ошибка
        sb.appendLine("## 4. Состояние подключения")
        sb.appendLine("- **Текущее состояние:** ${formatState(ui.engineState)}")
        ui.stats?.let { st ->
            sb.appendLine("- **Статистика:** ${st.summary} (active=${st.activeWorkers ?: "—"}, ↓${"%.2f".format(st.downMb)} МБ / ↑${"%.2f".format(st.upMb)} МБ)")
        }
        if (ui.lastErrorAtMs != null && !ui.lastErrorMessage.isNullOrBlank()) {
            sb.appendLine("- **Время последней ошибки:** ${tsFormat.format(Instant.ofEpochMilli(ui.lastErrorAtMs))}")
            sb.appendLine("- **Последняя ошибка (${ui.lastErrorEngine?.let { if (it == AppMode.WDTT) "WDTT" else "sing-box" } ?: engineName}):** ${ui.lastErrorMessage}")
        }
        sb.appendLine()

        // 5. Сеть и разрешения
        sb.appendLine("## 5. Сеть и разрешения")
        val vpnOk = VpnService.prepare(appContext) == null
        val batteryIgnored = runCatching {
            appContext.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(appContext.packageName)
        }.getOrNull()
        val netDesc = diagSnap?.networkSummary ?: describeNetwork(appContext)
        val dnsList = diagSnap?.dnsServers ?: NetworkDns.current(appContext)
        sb.appendLine("- **Сеть:** $netDesc")
        sb.appendLine("- **Системные DNS:** ${if (dnsList.isEmpty()) "нет" else dnsList.joinToString(", ")}")
        sb.appendLine("- **VpnService разрешение:** $vpnOk")
        sb.appendLine("- **Исключение батареи:** ${batteryIgnored?.toString() ?: "недоступно"}")
        sb.appendLine()

        // 6. Результаты диагностики
        sb.appendLine("## 6. Диагностика")
        if (diagSnap != null) {
            sb.appendLine("- **Движок прогона:** ${diagSnap.engineDisplayName} (${tsFormat.format(Instant.ofEpochMilli(diagSnap.startedAtMs))})")
            sb.appendLine("- **Вердикт:** [${diagSnap.verdictSeverity}] ${diagSnap.verdictTitle}")
            if (diagSnap.verdictDetail.isNotBlank()) {
                sb.appendLine("- **Детали вердикта:** ${diagSnap.verdictDetail.replace('\n', ' ')}")
            }
            diagSnap.steps.forEach { step ->
                val lat = step.latencyMs?.let { " ($it мс)" }.orEmpty()
                sb.appendLine("  - [${step.status}] ${step.title}: ${step.summary}$lat")
            }
        } else {
            sb.appendLine("- Глубокая диагностика ещё не запускалась.")
        }
        if (batchResults.isNotEmpty()) {
            sb.appendLine("- **Массовый тест серверов:** проверено ${batchResults.size}")
            batchResults.entries.take(15).forEach { (id, res) ->
                sb.appendLine("  - `${id.take(8)}`: ${res.outcome} (${res.latencyMs?.let { "$it мс" } ?: "—"}) ${res.message}")
            }
        }
        sb.appendLine()

        // 7. Релевантные логи
        val allEntries = AppLogger.entries()
        val relevant = selectRelevantLogs(allEntries, ui.lastErrorAtMs)
        sb.appendLine("## 7. Логи (${relevant.size} из ${allEntries.size} записей, секреты удалены)")
        sb.appendLine("```text")
        if (relevant.isEmpty()) {
            sb.appendLine("(журнал пуст)")
        } else {
            relevant.forEach { entry ->
                val ts = logTsFormat.format(Instant.ofEpochMilli(entry.timestampMs))
                val dir = entry.direction?.let { " [${it.label}]" }.orEmpty()
                val rawSuffix = if (entry.rawMessage.isNotBlank() && entry.rawMessage != entry.message) {
                    " || raw: ${entry.rawMessage}"
                } else {
                    ""
                }
                sb.appendLine("$ts [${entry.level}] [${entry.engine.label}/${entry.category.label}]$dir ${entry.message}$rawSuffix")
            }
        }
        sb.appendLine("```")
        return sb.toString()
    }

    private fun selectRelevantLogs(entries: List<LogEntry>, errorAtMs: Long?): List<LogEntry> {
        if (entries.isEmpty()) return emptyList()
        if (errorAtMs != null) {
            val window = entries.filter { it.timestampMs in (errorAtMs - 120_000L)..(errorAtMs + 30_000L) }
            if (window.isNotEmpty()) {
                val importantOutside = entries.filter {
                    it.level == Level.ERROR || it.level == Level.WARN
                }.takeLast(30)
                return (importantOutside + window)
                    .distinctBy { "${it.timestampMs}:${it.message}" }
                    .takeLast(180)
            }
        }
        return entries.takeLast(180)
    }

    private fun buildIssueTitle(engineName: String, ui: ConnectionManager.UiState): String {
        val err = when (val st = ui.engineState) {
            is EngineState.Failed -> st.message
            else -> ui.lastErrorMessage.orEmpty()
        }.take(60)
        return if (err.isNotBlank()) {
            "[$engineName] Ошибка подключения: $err"
        } else {
            "[$engineName] Проблема с подключением (Android ${Build.VERSION.RELEASE})"
        }
    }

    private fun formatState(state: EngineState): String = when (state) {
        EngineState.Idle -> "Idle"
        is EngineState.Connecting -> "Connecting (${state.step})"
        EngineState.Connected -> "Connected"
        is EngineState.Failed -> "Failed (fatal=${state.fatal}): ${state.message}"
        EngineState.Stopped -> "Stopped"
    }

    private fun describeNetwork(context: Context): String {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return "неизвестно"
        val net = cm.activeNetwork ?: return "нет активной сети"
        val caps = cm.getNetworkCapabilities(net) ?: return "нет данных о сети"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Мобильная сеть"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Другая"
        }
    }

    /** Сохраняет санитизированный отчёт в filesDir/logs/ (покрыто FileProvider). */
    suspend fun saveReportFile(context: Context, reportText: String): File = withContext(Dispatchers.IO) {
        val dir = File(context.applicationContext.filesDir, "logs").apply { mkdirs() }
        val file = File(dir, "${REPORT_FILE_PREFIX}${System.currentTimeMillis()}.txt")
        file.writeText(LogSanitizer.sanitize(reportText), Charsets.UTF_8)
        dir.listFiles { f -> f.isFile && f.name.startsWith(REPORT_FILE_PREFIX) && f.name.endsWith(".txt") }
            .orEmpty()
            .sortedByDescending { it.lastModified() }
            .drop(MAX_REPORT_FILES)
            .forEach { runCatching { it.delete() } }
        file
    }

    fun copyToClipboard(context: Context, reportText: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("TURNPLUS Diagnostic Report", LogSanitizer.sanitize(reportText)))
    }

    /** Отправка в поддержку через системное меню «Поделиться» (.txt-вложение + краткое описание). */
    suspend fun shareReportToSupport(context: Context, report: GeneratedReport): Result<Unit> = runCatching {
        val file = saveReportFile(context, report.markdown)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, report.title)
            putExtra(
                Intent.EXTRA_TEXT,
                "Диагностический отчёт TURNPLUS (${report.engineName}). Секреты очищены автоматически.",
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(sendIntent, "Отправить отчёт в поддержку")
        if (context !is Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    }

    /**
     * Копирует полный отчёт в буфер обмена и открывает GitHub New Issue
     * с предзаполненным заголовком и безопасным телом (в рамках лимита URL).
     */
    fun openGitHubIssue(context: Context, report: GeneratedReport): Result<Unit> = runCatching {
        copyToClipboard(context, report.markdown)
        val bodyText = if (report.markdown.length <= MAX_GITHUB_BODY_URL_CHARS) {
            report.markdown
        } else {
            report.markdown.take(MAX_GITHUB_BODY_URL_CHARS) +
                "\n\n... (полный отчёт скопирован в буфер обмена — вставьте его сюда через Ctrl+V / Вставить)"
        }
        val encTitle = URLEncoder.encode(report.title, "UTF-8")
        val encBody = URLEncoder.encode(bodyText, "UTF-8")
        val url = "$GITHUB_NEW_ISSUE_URL?title=$encTitle&body=$encBody"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}
