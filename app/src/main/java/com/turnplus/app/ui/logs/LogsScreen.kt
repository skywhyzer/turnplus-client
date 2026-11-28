// TURNPLUS Client — UI: экран «Лог событий» (в стиле терминальной карточки qWDTT).
// Заголовок с иконками действий (поиск/фильтр, очистить, копировать, экспорт),
// большая скруглённая карточка терминала с закреплённой шапкой состояния туннеля,
// пустым состоянием как в qWDTT и цветным моноширинным выводом записей.
@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.turnplus.app.ui.logs

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import com.turnplus.app.logging.LogEntry
import com.turnplus.app.logging.LogEvent
import com.turnplus.app.tunnel.ConnectionManager
import com.turnplus.app.ui.theme.TurnplusColors
import com.turnplus.core.engine.EngineState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private suspend fun SnackbarHostState.notify(message: String) {
    showSnackbar(message)
}

private fun severity(level: Level): Int = when (level) {
    Level.DEBUG -> 0
    Level.INFO -> 1
    Level.WARN -> 2
    Level.ERROR -> 3
}

@Composable
fun LogsScreen(context: Context) {
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    val listState = rememberLazyListState()

    var events by remember { mutableStateOf(AppLogger.eventsSnapshot()) }
    LaunchedEffect(Unit) {
        AppLogger.events.conflate().collect {
            events = AppLogger.eventsSnapshot()
            delay(100)
        }
    }

    val ui by ConnectionManager.uiState.collectAsStateWithLifecycle()
    val pinnedBanner = remember(ui.engineState, ui.stats) {
        when (val s = ui.engineState) {
            is EngineState.Connected -> ui.stats?.summary?.takeIf { it.isNotBlank() }
                ?: "Туннель активен${ui.selectedServerName.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""}"

            is EngineState.Connecting -> s.step.ifBlank { "Подключение…" }
            else -> null
        }
    }

    var showFilterBar by remember { mutableStateOf(false) }
    var minLevel by remember { mutableStateOf(0) }
    var query by remember { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }

    val filtered = remember(events, minLevel, query) {
        val q = query.trim()
        events.filter { ev ->
            val entry = ev.entry
            severity(entry.level) >= minLevel && (
                q.isBlank() ||
                    entry.message.contains(q, ignoreCase = true) ||
                    entry.source.contains(q, ignoreCase = true)
                )
        }
    }

    LaunchedEffect(filtered.size) {
        if (filtered.isNotEmpty()) {
            listState.scrollToItem(filtered.lastIndex)
        }
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbarHostState) }) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
        ) {
            // ─── Шапка в стиле qWDTT: заголовок слева, иконки справа ───
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Лог событий",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { showFilterBar = !showFilterBar }) {
                        Icon(
                            imageVector = if (showFilterBar) Icons.Outlined.Close else Icons.Outlined.Search,
                            contentDescription = "Фильтр и поиск",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                    IconButton(onClick = { if (events.isNotEmpty()) confirmClear = true }) {
                        Icon(
                            imageVector = Icons.Outlined.Delete,
                            contentDescription = "Очистить",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                    IconButton(
                        onClick = {
                            val latest = filtered.takeLast(500)
                            if (latest.isEmpty()) {
                                scope.launch { snackbarHostState.notify("Нет записей для копирования") }
                                return@IconButton
                            }
                            val clipboard =
                                context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val text = latest.joinToString("\n") { ev ->
                                val entry = ev.entry
                                "[${timeFormat.format(Date(entry.timestampMs))}] " +
                                    "[${entry.source}] ${entry.level} ${entry.message}"
                            }
                            clipboard.setPrimaryClip(ClipData.newPlainText("TURNPLUS Logs", text))
                            scope.launch { snackbarHostState.notify("Скопировано строк: ${latest.size}") }
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ContentCopy,
                            contentDescription = "Копировать",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                    IconButton(
                        onClick = {
                            scope.launch {
                                try {
                                    val file = AppLogger.saveExport(context)
                                    shareLogFile(context, file)
                                } catch (e: Exception) {
                                    snackbarHostState.notify(e.message ?: "Не удалось экспортировать логи")
                                }
                            }
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Share,
                            contentDescription = "Экспорт логов",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            // ─── Скрываемая панель поиска и фильтрации ───
            AnimatedVisibility(visible = showFilterBar) {
                Column(
                    modifier = Modifier.padding(bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        label = { Text("Поиск по логам") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(0 to "Все", 1 to "Info", 2 to "Warn", 3 to "Error").forEach { (level, label) ->
                            FilterChip(
                                selected = minLevel == level,
                                onClick = { minLevel = level },
                                label = { Text(label) },
                            )
                        }
                    }
                }
            }

            // ─── Большая скруглённая карточка терминала как в qWDTT ───
            Card(
                modifier = Modifier.fillMaxSize(),
                colors = CardDefaults.cardColors(containerColor = TurnplusColors.terminalBg),
                shape = RoundedCornerShape(20.dp),
                elevation = CardDefaults.cardElevation(defaultElevation = 6.dp),
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    if (pinnedBanner != null) {
                        Surface(
                            color = TurnplusColors.terminalBlue.copy(alpha = 0.16f),
                            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = pinnedBanner,
                                color = TurnplusColors.terminalBlue,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            )
                        }
                        HorizontalDivider(
                            color = TurnplusColors.terminalBlue.copy(alpha = 0.35f),
                            thickness = 1.dp,
                        )
                    }

                    if (filtered.isEmpty() && pinnedBanner == null) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(32.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.Notes,
                                    contentDescription = null,
                                    modifier = Modifier.size(64.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                )
                                Text(
                                    text = "Логи пусты",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                                Text(
                                    text = if (events.isEmpty()) {
                                        "Здесь будут отображаться события туннеля"
                                    } else {
                                        "По текущему фильтру записей не найдено"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            contentPadding = PaddingValues(bottom = 12.dp),
                        ) {
                            items(filtered, key = { it.seq }) { ev ->
                                TerminalLogLine(entry = ev.entry, timeFormat = timeFormat)
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Очистить логи?") },
            text = { Text("Записи будут удалены безвозвратно.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        AppLogger.clear()
                        events = emptyList()
                        confirmClear = false
                        scope.launch { snackbarHostState.notify("Логи очищены") }
                    },
                ) { Text("Очистить") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Отмена") }
            },
        )
    }
}

@Composable
private fun TerminalLogLine(
    entry: LogEntry,
    timeFormat: SimpleDateFormat,
) {
    val color = when (entry.level) {
        Level.DEBUG -> MaterialTheme.colorScheme.onSurfaceVariant
        Level.INFO -> TurnplusColors.terminalText
        Level.WARN -> TurnplusColors.warning
        Level.ERROR -> TurnplusColors.terminalRed
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Surface(
            color = TurnplusColors.terminalBlue.copy(alpha = 0.16f),
            shape = RoundedCornerShape(8.dp),
        ) {
            Text(
                text = timeFormat.format(Date(entry.timestampMs)),
                color = TurnplusColors.terminalBlue,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = "[${entry.source}] ${entry.message}",
            color = color,
            fontSize = 13.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = if (entry.level == Level.ERROR) FontWeight.Bold else FontWeight.Normal,
            lineHeight = 18.sp,
            modifier = Modifier.weight(1f),
        )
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
