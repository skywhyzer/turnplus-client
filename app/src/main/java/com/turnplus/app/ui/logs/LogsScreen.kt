// TURNPLUS Client — UI: переработанный экран «Журнал».
// Разделение по движкам (WDTT / sing-box / Система), два режима детализации
// (Обычный / Подробный), визуализация цепочки «Клиент → Сервер», умная автопрокрутка
// с паузой при чтении, цветовое кодирование уровней, фильтрация и раскрытие деталей записи.
@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.turnplus.app.ui.logs

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.turnplus.app.logging.AppLogger
import com.turnplus.app.logging.Level
import com.turnplus.app.logging.LogCategory
import com.turnplus.app.logging.LogEngine
import com.turnplus.app.logging.LogEntry
import com.turnplus.app.logging.LogEvent
import com.turnplus.app.settings.AppSettings
import com.turnplus.app.tunnel.ConnectionManager
import com.turnplus.app.ui.diagnostics.DiagnosticReportDialog
import com.turnplus.app.ui.theme.TurnplusColors
import com.turnplus.core.engine.EngineState
import com.turnplus.core.model.AppMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class EngineTabFilter(val label: String) {
    ALL("Все"),
    WDTT("WDTT"),
    SING_BOX("sing-box"),
}

private enum class LevelFilter(val label: String, val minSeverity: Int) {
    ALL("Все", 0),
    INFO_PLUS("Инфо+", 1),
    IMPORTANT("Важные", 3),
    ERRORS("Ошибки", 4),
}

private fun severity(level: Level): Int = when (level) {
    Level.DEBUG -> 0
    Level.INFO -> 1
    Level.SUCCESS -> 2
    Level.WARN -> 3
    Level.ERROR -> 4
}

/** Русские подписи уровня: в деталях записи раньше показывался enum (INFO/WARN/ERROR). */
private fun levelLabel(level: Level): String = when (level) {
    Level.DEBUG -> "Отладка"
    Level.INFO -> "Инфо"
    Level.SUCCESS -> "Успех"
    Level.WARN -> "Предупреждение"
    Level.ERROR -> "Ошибка"
}

@Composable
fun LogsScreen(
    context: Context,
    onOpenDiagnostics: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val appSettings = remember(context) { AppSettings(context) }
    val timeShortFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    val timeDetailFormat = remember { SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()) }
    val listState = rememberLazyListState()

    var events by remember { mutableStateOf(AppLogger.eventsSnapshot()) }
    LaunchedEffect(Unit) {
        AppLogger.events.conflate().collect {
            events = AppLogger.eventsSnapshot()
            delay(120)
        }
    }

    val ui by ConnectionManager.uiState.collectAsStateWithLifecycle()
    val detailedMode by remember(appSettings) { appSettings.detailedLogs() }
        .collectAsState(initial = false)

    var engineFilter by rememberSaveable { mutableStateOf(EngineTabFilter.ALL) }
    var levelFilter by rememberSaveable { mutableStateOf(LevelFilter.ALL) }
    var categoryFilter by rememberSaveable { mutableStateOf<LogCategory?>(null) }
    var showFilterBar by rememberSaveable { mutableStateOf(false) }
    var showPipelineCard by rememberSaveable { mutableStateOf(true) }
    var query by rememberSaveable { mutableStateOf("") }
    var autoScroll by rememberSaveable { mutableStateOf(true) }
    var expandedSeq by rememberSaveable { mutableStateOf<Long?>(null) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    var showReportDialog by rememberSaveable { mutableStateOf(false) }

    val wdttCount = remember(events, detailedMode) {
        events.count { ev ->
            ev.entry.engine == LogEngine.WDTT && (detailedMode || isNormalVisible(ev.entry))
        }
    }
    val singBoxCount = remember(events, detailedMode) {
        events.count { ev ->
            ev.entry.engine == LogEngine.SING_BOX && (detailedMode || isNormalVisible(ev.entry))
        }
    }

    val filtered = remember(events, detailedMode, engineFilter, levelFilter, categoryFilter, query) {
        val q = query.trim()
        events.filter { ev ->
            val e = ev.entry
            if (!detailedMode && !isNormalVisible(e)) return@filter false
            val engineOk = when (engineFilter) {
                EngineTabFilter.ALL -> true
                EngineTabFilter.WDTT -> e.engine == LogEngine.WDTT || e.engine == LogEngine.APP
                EngineTabFilter.SING_BOX -> e.engine == LogEngine.SING_BOX || e.engine == LogEngine.APP
            }
            if (!engineOk) return@filter false
            if (severity(e.level) < levelFilter.minSeverity) return@filter false
            if (categoryFilter != null && e.category != categoryFilter) return@filter false
            if (q.isNotBlank()) {
                val match = e.title.contains(q, ignoreCase = true) ||
                    e.message.contains(q, ignoreCase = true) ||
                    e.rawMessage.contains(q, ignoreCase = true) ||
                    e.source.contains(q, ignoreCase = true)
                if (!match) return@filter false
            }
            true
        }
    }

    // Определяем, находится ли список в самом низу; если пользователь прокрутил вверх,
    // ставим автопрокрутку на паузу, чтобы экран не прыгал при чтении.
    val isAtBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            info.totalItemsCount == 0 || lastVisible >= info.totalItemsCount - 2
        }
    }
    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress && !isAtBottom && autoScroll) {
            autoScroll = false
        }
    }
    LaunchedEffect(filtered.size, autoScroll) {
        if (autoScroll && filtered.isNotEmpty()) {
            listState.scrollToItem(filtered.lastIndex)
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // ─── Шапка экрана ───
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Журнал",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = if (detailedMode) "Подробный режим (raw + debug)" else "Обычный режим (ключевые события)",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (detailedMode) TurnplusColors.terminalBlue else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                // Переключатель Обычный / Подробный
                FilterChip(
                    selected = detailedMode,
                    onClick = { scope.launch { appSettings.setDetailedLogs(!detailedMode) } },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Tune,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    label = {
                        Text(
                            text = if (detailedMode) "Подробно" else "Обычный",
                            maxLines = 1,
                            softWrap = false,
                        )
                    },
                )
            }

            // ─── Панель действий и переключатель движков ───
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                SingleChoiceSegmentedButtonRow(modifier = Modifier.weight(1f)) {
                    EngineTabFilter.entries.forEachIndexed { idx, tab ->
                        val label = when (tab) {
                            EngineTabFilter.ALL -> "Все"
                            EngineTabFilter.WDTT -> if (wdttCount > 0) "WDTT ($wdttCount)" else "WDTT"
                            EngineTabFilter.SING_BOX -> if (singBoxCount > 0) "sing-box ($singBoxCount)" else "sing-box"
                        }
                        SegmentedButton(
                            selected = engineFilter == tab,
                            onClick = { engineFilter = tab },
                            shape = SegmentedButtonDefaults.itemShape(idx, EngineTabFilter.entries.size),
                        ) {
                            Text(
                                label,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                fontSize = 12.sp,
                            )
                        }
                    }
                }
            }

            // ─── Панель быстрых кнопок ───
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { showFilterBar = !showFilterBar }, modifier = Modifier.size(36.dp)) {
                        Icon(
                            imageVector = if (showFilterBar) Icons.Outlined.Close else Icons.Outlined.Search,
                            contentDescription = "Фильтр и поиск",
                            tint = if (showFilterBar || query.isNotBlank() || categoryFilter != null || levelFilter != LevelFilter.ALL) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    IconButton(
                        onClick = {
                            autoScroll = !autoScroll
                            if (autoScroll && filtered.isNotEmpty()) {
                                scope.launch { listState.scrollToItem(filtered.lastIndex) }
                            }
                        },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = if (autoScroll) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                            contentDescription = if (autoScroll) "Пауза автопрокрутки" else "Включить автопрокрутку",
                            tint = if (autoScroll) TurnplusColors.terminalGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    IconButton(
                        onClick = { showReportDialog = true },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.BugReport,
                            contentDescription = "Отчёт об ошибке",
                            tint = TurnplusColors.warning,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = {
                            val latest = filtered.takeLast(500)
                            if (latest.isEmpty()) {
                                scope.launch { snackbarHostState.showSnackbar("Нет записей для копирования") }
                                return@IconButton
                            }
                            val clipboard =
                                context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val text = AppLogger.export(latest.map { it.entry })
                            clipboard.setPrimaryClip(ClipData.newPlainText("TURNPLUS Logs", text))
                            scope.launch { snackbarHostState.showSnackbar("Скопировано записей: ${latest.size}") }
                        },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ContentCopy,
                            contentDescription = "Копировать",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    IconButton(
                        onClick = {
                            scope.launch {
                                try {
                                    val file = AppLogger.saveExport(context, filtered.map { it.entry })
                                    shareLogFile(context, file)
                                } catch (e: Exception) {
                                    snackbarHostState.showSnackbar(e.message ?: "Не удалось экспортировать логи")
                                }
                            }
                        },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Share,
                            contentDescription = "Экспорт",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    IconButton(
                        onClick = {
                            if (events.isNotEmpty()) {
                                confirmClear = true
                            } else {
                                // Раньше клик по «Очистить» на пустом журнале не давал никакой реакции.
                                scope.launch { snackbarHostState.showSnackbar("Журнал уже пуст") }
                            }
                        },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Delete,
                            contentDescription = "Очистить",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            // ─── Сворачиваемая панель фильтрации ───
            AnimatedVisibility(visible = showFilterBar) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        label = { Text("Поиск по сообщениям и raw-логам") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        LevelFilter.entries.forEach { lf ->
                            FilterChip(
                                selected = levelFilter == lf,
                                onClick = { levelFilter = lf },
                                label = { Text(lf.label, maxLines = 1) },
                            )
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FilterChip(
                            selected = categoryFilter == null,
                            onClick = { categoryFilter = null },
                            label = { Text("Все категории", maxLines = 1) },
                        )
                        LogCategory.entries.forEach { cat ->
                            FilterChip(
                                selected = categoryFilter == cat,
                                onClick = { categoryFilter = if (categoryFilter == cat) null else cat },
                                label = { Text(cat.label, maxLines = 1) },
                            )
                        }
                    }
                }
            }

            // ─── Визуализация «Клиент → Сервер» на базе реального состояния движка ───
            ConnectionFlowCard(
                ui = ui,
                events = events,
                expanded = showPipelineCard,
                onToggleExpand = { showPipelineCard = !showPipelineCard },
                onOpenDiagnostics = onOpenDiagnostics,
                onOpenReport = { showReportDialog = true },
            )

            // ─── Список логов ───
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    shape = RoundedCornerShape(16.dp),
                    color = TurnplusColors.terminalBg,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    if (filtered.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(28.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.Notes,
                                    contentDescription = null,
                                    modifier = Modifier.size(52.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                )
                                Text(
                                    text = if (events.isEmpty()) "Журнал пуст" else "Нет записей по фильтру",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                                Text(
                                    text = if (events.isEmpty()) {
                                        "Запустите подключение или диагностику — здесь появятся события движков"
                                    } else if (!detailedMode) {
                                        "Попробуйте переключиться в «Подробно» или изменить фильтр"
                                    } else {
                                        "Попробуйте очистить строку поиска или сбросить фильтры"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(filtered, key = { it.seq }) { ev ->
                                LogEventRow(
                                    event = ev,
                                    detailedMode = detailedMode,
                                    expanded = expandedSeq == ev.seq,
                                    timeFormat = if (detailedMode) timeDetailFormat else timeShortFormat,
                                    onToggle = {
                                        expandedSeq = if (expandedSeq == ev.seq) null else ev.seq
                                    },
                                    onCopySingle = { text ->
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("TURNPLUS Log Entry", text))
                                        scope.launch { snackbarHostState.showSnackbar("Запись скопирована") }
                                    },
                                )
                            }
                        }
                    }
                }

                if (!autoScroll && filtered.isNotEmpty()) {
                    SmallFloatingActionButton(
                        onClick = {
                            autoScroll = true
                            scope.launch { listState.scrollToItem(filtered.lastIndex) }
                        },
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(12.dp),
                    ) {
                        Icon(Icons.Outlined.ArrowDownward, contentDescription = "К новым записям")
                    }
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Очистить журнал?") },
            text = { Text("Все накопленные записи будут удалены.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        AppLogger.clear()
                        events = emptyList()
                        confirmClear = false
                        scope.launch { snackbarHostState.showSnackbar("Журнал очищен") }
                    },
                ) { Text("Очистить") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Отмена") }
            },
        )
    }

    if (showReportDialog) {
        DiagnosticReportDialog(
            context = context,
            triggerReason = if (ui.engineState is EngineState.Failed) {
                "Ошибка подключения (${(ui.engineState as EngineState.Failed).message})"
            } else {
                "Отчёт из журнала событий"
            },
            onDismiss = { showReportDialog = false },
            onFeedback = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
        )
    }
}

private fun isNormalVisible(entry: LogEntry): Boolean =
    entry.level != Level.DEBUG && entry.category != LogCategory.TRAFFIC && entry.weight > 0

private enum class StageStatus { IDLE, ACTIVE, OK, WARN, FAIL }

private data class PipelineStage(
    val title: String,
    val status: StageStatus,
)

@Composable
private fun ConnectionFlowCard(
    ui: ConnectionManager.UiState,
    events: List<LogEvent>,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenReport: () -> Unit,
) {
    val isWdtt = ui.mode == AppMode.WDTT
    val engineName = if (isWdtt) "WDTT" else "sing-box"
    val state = ui.engineState

    val stages = remember(ui.mode, state, events.size) {
        buildRealPipelineStages(ui.mode, state, events)
    }

    val statusColor = when (state) {
        EngineState.Connected -> TurnplusColors.terminalGreen
        is EngineState.Connecting -> TurnplusColors.terminalBlue
        is EngineState.Failed -> TurnplusColors.terminalRed
        EngineState.Idle, EngineState.Stopped -> TurnplusColors.idle
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (state is EngineState.Failed) {
                TurnplusColors.terminalRed.copy(alpha = 0.55f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
        ),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onToggleExpand),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(statusColor),
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    val serverTitle = ui.selectedServerName.ifBlank { "сервер не выбран" }
                    Text(
                        text = "$engineName · $serverTitle",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val summaryLine = when (state) {
                        EngineState.Connected -> ui.stats?.summary?.takeIf { it.isNotBlank() } ?: "Туннель активен"
                        is EngineState.Connecting -> "Подключение: ${state.step.ifBlank { "инициализация" }}"
                        is EngineState.Failed -> "Ошибка: ${state.message}"
                        EngineState.Idle, EngineState.Stopped -> "Туннель остановлен"
                    }
                    Text(
                        text = summaryLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state is EngineState.Failed) TurnplusColors.terminalRed else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.padding(top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        stages.forEachIndexed { index, stage ->
                            val chipColor = when (stage.status) {
                                StageStatus.OK -> TurnplusColors.terminalGreen
                                StageStatus.ACTIVE -> TurnplusColors.terminalBlue
                                StageStatus.WARN -> TurnplusColors.warning
                                StageStatus.FAIL -> TurnplusColors.terminalRed
                                StageStatus.IDLE -> TurnplusColors.idle
                            }
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = chipColor.copy(alpha = if (stage.status == StageStatus.IDLE) 0.10f else 0.18f),
                                border = BorderStroke(1.dp, chipColor.copy(alpha = 0.45f)),
                            ) {
                                Text(
                                    text = stage.title,
                                    color = chipColor,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                            if (index < stages.lastIndex) {
                                Text(
                                    text = "→",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 12.sp,
                                )
                            }
                        }
                    }

                    if (state is EngineState.Failed) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = onOpenDiagnostics,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            ) {
                                Icon(Icons.Outlined.Speed, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Диагностика", maxLines = 1, fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = onOpenReport,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            ) {
                                Icon(Icons.Outlined.BugReport, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Отчёт в поддержку", maxLines = 1, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun buildRealPipelineStages(
    mode: AppMode,
    state: EngineState,
    events: List<LogEvent>,
): List<PipelineStage> {
    if (mode == AppMode.WDTT) {
        if (state is EngineState.Connected) {
            return listOf(
                PipelineStage("Клиент", StageStatus.OK),
                PipelineStage("DNS", StageStatus.OK),
                PipelineStage("VK TURN", StageStatus.OK),
                PipelineStage("Сервер", StageStatus.OK),
                PipelineStage("TUN", StageStatus.OK),
            )
        }
        if (state is EngineState.Idle || state is EngineState.Stopped) {
            return listOf(
                PipelineStage("Клиент", StageStatus.IDLE),
                PipelineStage("DNS", StageStatus.IDLE),
                PipelineStage("VK TURN", StageStatus.IDLE),
                PipelineStage("Сервер", StageStatus.IDLE),
                PipelineStage("TUN", StageStatus.IDLE),
            )
        }
        val step = (state as? EngineState.Connecting)?.step.orEmpty().lowercase()
        val recent = events.takeLast(30).map { it.entry }
        val hasDnsErr = recent.any { it.category == LogCategory.DNS && it.level == Level.ERROR }
        val hasVkErr = recent.any { it.category == LogCategory.VK_AUTH && it.level == Level.ERROR }
        val hasServerErr = recent.any {
            (it.category == LogCategory.HANDSHAKE || it.category == LogCategory.WORKERS || it.category == LogCategory.TURN_RELAY) &&
                it.level == Level.ERROR
        }

        return when {
            state is EngineState.Failed -> listOf(
                PipelineStage("Клиент", StageStatus.OK),
                PipelineStage("DNS", if (hasDnsErr) StageStatus.FAIL else StageStatus.OK),
                PipelineStage("VK TURN", if (hasVkErr) StageStatus.FAIL else if (hasDnsErr) StageStatus.IDLE else StageStatus.WARN),
                PipelineStage("Сервер", if (hasServerErr) StageStatus.FAIL else StageStatus.IDLE),
                PipelineStage("TUN", StageStatus.IDLE),
            )

            "dns" in step -> listOf(
                PipelineStage("Клиент", StageStatus.OK),
                PipelineStage("DNS", StageStatus.ACTIVE),
                PipelineStage("VK TURN", StageStatus.IDLE),
                PipelineStage("Сервер", StageStatus.IDLE),
                PipelineStage("TUN", StageStatus.IDLE),
            )

            "vk" in step || "капча" in step -> listOf(
                PipelineStage("Клиент", StageStatus.OK),
                PipelineStage("DNS", StageStatus.OK),
                PipelineStage("VK TURN", StageStatus.ACTIVE),
                PipelineStage("Сервер", StageStatus.IDLE),
                PipelineStage("TUN", StageStatus.IDLE),
            )

            "wrap" in step || "turn" in step || "dtls" in step || "потоки" in step -> listOf(
                PipelineStage("Клиент", StageStatus.OK),
                PipelineStage("DNS", StageStatus.OK),
                PipelineStage("VK TURN", StageStatus.OK),
                PipelineStage("Сервер", StageStatus.ACTIVE),
                PipelineStage("TUN", StageStatus.IDLE),
            )

            else -> listOf(
                PipelineStage("Клиент", StageStatus.OK),
                PipelineStage("DNS", StageStatus.OK),
                PipelineStage("VK TURN", StageStatus.OK),
                PipelineStage("Сервер", StageStatus.OK),
                PipelineStage("TUN", StageStatus.ACTIVE),
            )
        }
    }

    // sing-box
    return when (state) {
        EngineState.Connected -> listOf(
            PipelineStage("Клиент", StageStatus.OK),
            PipelineStage("Конфиг", StageStatus.OK),
            PipelineStage("TUN", StageStatus.OK),
            PipelineStage("Сервер", StageStatus.OK),
        )

        EngineState.Idle, EngineState.Stopped -> listOf(
            PipelineStage("Клиент", StageStatus.IDLE),
            PipelineStage("Конфиг", StageStatus.IDLE),
            PipelineStage("TUN", StageStatus.IDLE),
            PipelineStage("Сервер", StageStatus.IDLE),
        )

        is EngineState.Failed -> listOf(
            PipelineStage("Клиент", StageStatus.OK),
            PipelineStage("Конфиг", StageStatus.WARN),
            PipelineStage("TUN", StageStatus.IDLE),
            PipelineStage("Сервер", StageStatus.FAIL),
        )

        is EngineState.Connecting -> {
            val s = state.step.lowercase()
            when {
                "конфиг" in s || "xray" in s -> listOf(
                    PipelineStage("Клиент", StageStatus.OK),
                    PipelineStage("Конфиг", StageStatus.ACTIVE),
                    PipelineStage("TUN", StageStatus.IDLE),
                    PipelineStage("Сервер", StageStatus.IDLE),
                )

                "vpn" in s || "tun" in s -> listOf(
                    PipelineStage("Клиент", StageStatus.OK),
                    PipelineStage("Конфиг", StageStatus.OK),
                    PipelineStage("TUN", StageStatus.ACTIVE),
                    PipelineStage("Сервер", StageStatus.IDLE),
                )

                else -> listOf(
                    PipelineStage("Клиент", StageStatus.OK),
                    PipelineStage("Конфиг", StageStatus.OK),
                    PipelineStage("TUN", StageStatus.OK),
                    PipelineStage("Сервер", StageStatus.ACTIVE),
                )
            }
        }
    }
}

@Composable
private fun LogEventRow(
    event: LogEvent,
    detailedMode: Boolean,
    expanded: Boolean,
    timeFormat: SimpleDateFormat,
    onToggle: () -> Unit,
    onCopySingle: (String) -> Unit,
) {
    val entry = event.entry
    val levelColor = when (entry.level) {
        Level.SUCCESS -> TurnplusColors.terminalGreen
        Level.INFO -> TurnplusColors.terminalBlue
        Level.WARN -> TurnplusColors.warning
        Level.ERROR -> TurnplusColors.terminalRed
        Level.DEBUG -> TurnplusColors.idle
    }
    val engineColor = when (entry.engine) {
        LogEngine.WDTT -> TurnplusColors.terminalBlue
        LogEngine.SING_BOX -> Color(0xFFAB7DF8)
        LogEngine.APP -> TurnplusColors.idle
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onToggle),
        shape = RoundedCornerShape(10.dp),
        color = if (entry.level == Level.ERROR) {
            TurnplusColors.terminalRed.copy(alpha = 0.10f)
        } else {
            MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (expanded) levelColor.copy(alpha = 0.55f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
        ) {
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .fillMaxHeight()
                    .background(levelColor),
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = timeFormat.format(Date(entry.timestampMs)),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                    Surface(
                        shape = RoundedCornerShape(5.dp),
                        color = engineColor.copy(alpha = 0.18f),
                    ) {
                        Text(
                            text = entry.engine.label,
                            color = engineColor,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                    entry.direction?.let { dir ->
                        Surface(
                            shape = RoundedCornerShape(5.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                        ) {
                            Text(
                                text = dir.label,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 10.sp,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    when (entry.level) {
                        Level.SUCCESS -> Icon(
                            Icons.Outlined.CheckCircle,
                            contentDescription = null,
                            tint = levelColor,
                            modifier = Modifier.size(14.dp),
                        )
                        Level.WARN -> Icon(
                            Icons.Outlined.WarningAmber,
                            contentDescription = null,
                            tint = levelColor,
                            modifier = Modifier.size(14.dp),
                        )
                        Level.ERROR -> Icon(
                            Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = levelColor,
                            modifier = Modifier.size(14.dp),
                        )
                        else -> Unit
                    }
                }

                Text(
                    text = if (detailedMode) entry.message else entry.title,
                    color = if (entry.level == Level.DEBUG) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        TurnplusColors.terminalText
                    },
                    fontSize = 13.sp,
                    fontFamily = if (detailedMode) FontFamily.Monospace else FontFamily.Default,
                    fontWeight = if (entry.level == Level.ERROR) FontWeight.SemiBold else FontWeight.Normal,
                    lineHeight = 18.sp,
                    // Свёрнутая запись с длинным raw-сообщением не растягивает карточку
                    // на десятки строк; полный текст — по тапу (разворачивание).
                    maxLines = if (expanded) Int.MAX_VALUE else 6,
                    overflow = TextOverflow.Ellipsis,
                )

                AnimatedVisibility(visible = expanded) {
                    Column(
                        modifier = Modifier.padding(top = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                        Text(
                            text = "Источник: ${entry.source} · Категория: ${entry.category.label} · Уровень: ${levelLabel(entry.level)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (entry.rawMessage.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = TurnplusColors.background,
                            ) {
                                Text(
                                    text = entry.rawMessage,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(8.dp),
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            TextButton(
                                onClick = {
                                    onCopySingle(
                                        "[${timeFormat.format(Date(entry.timestampMs))}] " +
                                            "[${entry.engine.label}/${entry.category.label}] ${entry.rawMessage}",
                                    )
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Копировать", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun shareLogFile(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, file.name)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = Intent.createChooser(sendIntent, "Отправить логи")
    if (context !is Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(chooser) }
}
