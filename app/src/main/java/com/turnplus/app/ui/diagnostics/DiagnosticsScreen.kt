// TURNPLUS Client — UI: экран «Диагностика».
// Две вкладки:
// 1) «Подключение» — реальная пошаговая диагностика активного движка (WDTT или sing-box)
//    и выбранного сервера + формирование санитизированного отчёта в поддержку / GitHub Issues.
// 2) «Все серверы» — массовый сетевой тест всех профилей (ConnectionManager.testAll).
@file:OptIn(ExperimentalMaterial3Api::class)

package com.turnplus.app.ui.diagnostics

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.turnplus.app.diagnostics.ConnectionDiagnosticsRunner
import com.turnplus.app.diagnostics.DiagnosticCheckStatus
import com.turnplus.app.diagnostics.DiagnosticSnapshot
import com.turnplus.app.diagnostics.DiagnosticStepResult
import com.turnplus.app.servers.ServerRegistry
import com.turnplus.app.tunnel.ConnectionManager
import com.turnplus.app.ui.theme.TurnplusColors
import com.turnplus.core.engine.LatencyResult
import com.turnplus.core.engine.TestOutcome
import com.turnplus.core.model.AppMode
import com.turnplus.core.model.ProxyProtocol
import com.turnplus.core.model.ServerEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class DiagTab(val label: String) {
    CONNECTION("Подключение"),
    ALL_SERVERS("Все серверы"),
}

@Composable
fun DiagnosticsScreen(
    context: Context,
    onBack: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val registry = remember(context) { ServerRegistry(context) }

    val ui by ConnectionManager.uiState.collectAsStateWithLifecycle()
    val latestSnapshot by ConnectionDiagnosticsRunner.latestSnapshot.collectAsStateWithLifecycle()
    val servers by produceState(initialValue = emptyList<ServerEntry>()) {
        registry.servers().collect { value = it }
    }

    var activeTab by rememberSaveable { mutableStateOf(DiagTab.CONNECTION) }
    var diagRunning by remember { mutableStateOf(false) }
    var batchRunning by remember { mutableStateOf(false) }
    var batchResults by remember { mutableStateOf<Map<String, LatencyResult>>(emptyMap()) }
    var lastBatchAt by rememberSaveable { mutableStateOf<Long?>(null) }
    var showReportDialog by rememberSaveable { mutableStateOf(false) }

    fun runConnectionDiagnostics() {
        if (diagRunning) return
        diagRunning = true
        scope.launch {
            try {
                ConnectionDiagnosticsRunner.runSelectedDiagnostics(context)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Раньше исключение роняло приложение, а прогресс оставался «застрявшим».
                snackbarHostState.showSnackbar(e.message ?: "Не удалось выполнить диагностику")
            } finally {
                diagRunning = false
            }
        }
    }

    fun runBatchTest() {
        if (batchRunning) return
        batchRunning = true
        scope.launch {
            try {
                batchResults = ConnectionManager.testAll(context)
                lastBatchAt = System.currentTimeMillis()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                snackbarHostState.showSnackbar(e.message ?: "Не удалось проверить серверы")
            } finally {
                batchRunning = false
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            if (onBack != null) {
                TopAppBar(
                    title = { Text("Диагностика") },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = "Назад",
                            )
                        }
                    },
                    actions = {
                        IconButton(onClick = { showReportDialog = true }) {
                            Icon(
                                imageVector = Icons.Outlined.BugReport,
                                contentDescription = "Отчёт об ошибке",
                                tint = TurnplusColors.warning,
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                    ),
                )
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (onBack == null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Диагностика", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    IconButton(onClick = { showReportDialog = true }) {
                        Icon(Icons.Outlined.BugReport, contentDescription = "Отчёт", tint = TurnplusColors.warning)
                    }
                }
            }

            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                DiagTab.entries.forEachIndexed { index, tab ->
                    SegmentedButton(
                        selected = activeTab == tab,
                        onClick = { activeTab = tab },
                        shape = SegmentedButtonDefaults.itemShape(index, DiagTab.entries.size),
                    ) {
                        Text(tab.label, maxLines = 1, softWrap = false)
                    }
                }
            }

            when (activeTab) {
                DiagTab.CONNECTION -> ConnectionDiagTabContent(
                    ui = ui,
                    snapshot = latestSnapshot,
                    running = diagRunning,
                    onRun = { runConnectionDiagnostics() },
                    onOpenReport = { showReportDialog = true },
                )

                DiagTab.ALL_SERVERS -> AllServersDiagTabContent(
                    servers = servers,
                    results = batchResults,
                    lastRunAt = lastBatchAt,
                    running = batchRunning,
                    onRun = { runBatchTest() },
                    onOpenReport = { showReportDialog = true },
                )
            }
        }
    }

    if (showReportDialog) {
        DiagnosticReportDialog(
            context = context,
            triggerReason = latestSnapshot?.let {
                "Диагностика ${it.engineDisplayName}: ${it.verdictTitle}"
            } ?: "Отчёт из раздела «Диагностика»",
            batchResults = batchResults,
            onDismiss = { showReportDialog = false },
            onFeedback = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
        )
    }
}

@Composable
private fun ConnectionDiagTabContent(
    ui: ConnectionManager.UiState,
    snapshot: DiagnosticSnapshot?,
    running: Boolean,
    onRun: () -> Unit,
    onOpenReport: () -> Unit,
) {
    val engineName = if (ui.mode == AppMode.WDTT) "WDTT" else "sing-box"
    val serverLabel = ui.selectedServerName.ifBlank { "сервер не выбран" }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item(key = "diag_header_card") {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Движок: $engineName",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "Сервер: $serverLabel",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                        ) {
                            Text(
                                text = if (ui.mode == AppMode.WDTT) "VK TURN / DTLS" else "libbox / Xray",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = onRun,
                            enabled = !running,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            if (running) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("Проверка…", maxLines = 1)
                            } else {
                                Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Запустить", maxLines = 1)
                            }
                        }

                        OutlinedButton(
                            onClick = onOpenReport,
                            modifier = Modifier.height(48.dp),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(Icons.Outlined.BugReport, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Отчёт", maxLines = 1)
                        }
                    }
                }
            }
        }

        if (snapshot == null) {
            item(key = "diag_empty") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "Что проверяет диагностика ($engineName):",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (ui.mode == AppMode.WDTT) {
                                "• Физическую сеть, системные DNS, VPN-разрешение и фон\n" +
                                    "• Доступность DNS до VK (login.vk.ru)\n" +
                                    "• Получение TURN relay от VK и ответ сервера через VK TURN\n" +
                                    "• Проверку пароля, прохождение пакетов 1100 Б и резервных портов"
                            } else {
                                "• Физическую сеть, системные DNS, VPN-разрешение и фон\n" +
                                    "• Валидность конфигурации ядра sing-box / Xray\n" +
                                    "• DNS-резолв и TCP-доступность (для VLESS; Hysteria2 использует UDP)\n" +
                                    "• Реальную сквозную прокси-пробу через эфемерный sing-box"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            // Ориентируемся на локальный флаг запуска: если прогон отменён уходом с экрана,
            // в снапшоте остаётся running = true и индикаторы «крутились» бы вечно.
            if (!running && snapshot.verdictTitle.isNotBlank()) {
                item(key = "diag_verdict") {
                    VerdictCard(snapshot = snapshot, onOpenReport = onOpenReport)
                }
            }

            items(snapshot.steps, key = { it.id }) { step ->
                DiagStepCard(step = step, active = running)
            }
        }
    }
}

@Composable
private fun VerdictCard(
    snapshot: DiagnosticSnapshot,
    onOpenReport: () -> Unit,
) {
    val color = statusColor(snapshot.verdictSeverity)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = color.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.45f)),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusIcon(status = snapshot.verdictSeverity)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = snapshot.verdictTitle,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = color,
                    modifier = Modifier.weight(1f),
                )
                snapshot.finishedAtMs?.let { ts ->
                    Text(
                        text = formatTime(ts),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (snapshot.verdictDetail.isNotBlank()) {
                Text(
                    text = snapshot.verdictDetail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            if (snapshot.recommendations.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    snapshot.recommendations.forEach { rec ->
                        Text(
                            text = "• $rec",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (snapshot.verdictSeverity == DiagnosticCheckStatus.FAIL || snapshot.verdictSeverity == DiagnosticCheckStatus.WARN) {
                OutlinedButton(
                    onClick = onOpenReport,
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.Outlined.BugReport, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Отправить отчёт в поддержку / Issue", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun DiagStepCard(step: DiagnosticStepResult, active: Boolean) {
    // «Зависший» RUNNING (прогон отменён) показываем как PENDING, а не вечным спиннером.
    val status = if (!active && step.status == DiagnosticCheckStatus.RUNNING) {
        DiagnosticCheckStatus.PENDING
    } else {
        step.status
    }
    val color = statusColor(status)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Box(modifier = Modifier.padding(top = 2.dp)) {
                StatusIcon(status = status)
            }
            Spacer(Modifier.width(10.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = step.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                    )
                    step.latencyMs?.let { ms ->
                        Text(
                            text = "$ms мс",
                            style = MaterialTheme.typography.labelSmall,
                            color = color,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                Text(
                    text = step.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (status == DiagnosticCheckStatus.FAIL) color else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (step.detail.isNotBlank()) {
                    Text(
                        text = step.detail,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                    )
                }
            }
        }
    }
}

@Composable
private fun AllServersDiagTabContent(
    servers: List<ServerEntry>,
    results: Map<String, LatencyResult>,
    lastRunAt: Long?,
    running: Boolean,
    onRun: () -> Unit,
    onOpenReport: () -> Unit,
) {
    val testedServers = servers.filter { results.containsKey(it.id) }
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = onRun,
                // Без серверов проверка ничего не делает — не даём нажимать впустую.
                enabled = !running && servers.isNotEmpty(),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp),
                shape = RoundedCornerShape(12.dp),
            ) {
                if (running) {
                    // onPrimary: иначе спиннер цвета primary не виден на фоне primary-кнопки.
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Проверка…")
                } else {
                    Icon(Icons.Outlined.Speed, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Проверить все серверы")
                }
            }
            if (results.isNotEmpty()) {
                OutlinedButton(
                    onClick = onOpenReport,
                    modifier = Modifier.height(48.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Outlined.BugReport, contentDescription = null, modifier = Modifier.size(18.dp))
                }
            }
        }

        Text(
            text = "Последняя проверка: ${lastRunAt?.let { formatDateTime(it) } ?: "—"}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (testedServers.isEmpty()) {
            Text(
                text = if (servers.isEmpty()) {
                    "Серверов нет. Добавьте подписку или доступ во вкладке «Меню»."
                } else {
                    "Результатов пока нет. Нажмите «Проверить все серверы» — будет выполнена реальная сетевая проверка каждого профиля."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                items(testedServers, key = { it.id }) { entry ->
                    DiagRow(
                        entry = entry,
                        result = results.getValue(entry.id),
                        checkedAt = entry.lastCheckedAt,
                    )
                }
            }
        }
    }
}

@Composable
private fun DiagRow(
    entry: ServerEntry,
    result: LatencyResult,
    checkedAt: Long?,
) {
    val protocolLabel = when (entry) {
        is ServerEntry.Wdtt -> "WDTT"
        is ServerEntry.Universal -> when (entry.server.protocol) {
            ProxyProtocol.VLESS -> "VLESS"
            ProxyProtocol.HYSTERIA2 -> "HY2"
        }
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .background(outcomeColor(result.outcome), CircleShape),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = entry.displayName.ifBlank { entry.id },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Text(
                        text = protocolLabel,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (result.latencyMs != null) "${result.latencyMs} мс" else "—",
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = outcomeLabel(result.outcome),
                    style = MaterialTheme.typography.labelMedium,
                    color = outcomeColor(result.outcome),
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = checkedAt?.let { formatTime(it) } ?: "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (result.message.isNotBlank()) {
                Text(
                    text = result.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun StatusIcon(status: DiagnosticCheckStatus) {
    when (status) {
        DiagnosticCheckStatus.RUNNING -> CircularProgressIndicator(
            modifier = Modifier.size(18.dp),
            strokeWidth = 2.dp,
            color = TurnplusColors.terminalBlue,
        )
        DiagnosticCheckStatus.PASS -> Icon(
            Icons.Outlined.CheckCircle,
            contentDescription = null,
            tint = TurnplusColors.terminalGreen,
            modifier = Modifier.size(18.dp),
        )
        DiagnosticCheckStatus.WARN -> Icon(
            Icons.Outlined.WarningAmber,
            contentDescription = null,
            tint = TurnplusColors.warning,
            modifier = Modifier.size(18.dp),
        )
        DiagnosticCheckStatus.FAIL -> Icon(
            Icons.Outlined.ErrorOutline,
            contentDescription = null,
            tint = TurnplusColors.terminalRed,
            modifier = Modifier.size(18.dp),
        )
        DiagnosticCheckStatus.SKIPPED -> Icon(
            Icons.Outlined.Block,
            contentDescription = null,
            tint = TurnplusColors.idle,
            modifier = Modifier.size(18.dp),
        )
        DiagnosticCheckStatus.UNAVAILABLE, DiagnosticCheckStatus.PENDING -> Icon(
            Icons.AutoMirrored.Outlined.HelpOutline,
            contentDescription = null,
            tint = TurnplusColors.idle,
            modifier = Modifier.size(18.dp),
        )
    }
}

private fun statusColor(status: DiagnosticCheckStatus): Color = when (status) {
    DiagnosticCheckStatus.PASS -> TurnplusColors.terminalGreen
    DiagnosticCheckStatus.WARN -> TurnplusColors.warning
    DiagnosticCheckStatus.FAIL -> TurnplusColors.terminalRed
    DiagnosticCheckStatus.RUNNING -> TurnplusColors.terminalBlue
    DiagnosticCheckStatus.SKIPPED, DiagnosticCheckStatus.UNAVAILABLE, DiagnosticCheckStatus.PENDING -> TurnplusColors.idle
}

private fun outcomeLabel(outcome: TestOutcome): String = when (outcome) {
    TestOutcome.SUCCESS -> "Успех"
    TestOutcome.UNREACHABLE -> "Недоступен"
    TestOutcome.TIMEOUT -> "Таймаут"
    TestOutcome.CONFIG_ERROR -> "Ошибка конфигурации"
    TestOutcome.AUTH_ERROR -> "Ошибка авторизации"
    TestOutcome.TUNNEL_ERROR -> "Ошибка туннеля"
}

private fun outcomeColor(outcome: TestOutcome): Color = when (outcome) {
    TestOutcome.SUCCESS -> TurnplusColors.terminalGreen
    TestOutcome.TIMEOUT -> TurnplusColors.warning
    else -> TurnplusColors.terminalRed
}

private fun formatDateTime(timestampMs: Long): String =
    SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault()).format(Date(timestampMs))

private fun formatTime(timestampMs: Long): String =
    SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timestampMs))
