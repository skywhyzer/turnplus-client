// TURNPLUS Client — UI: экран «Логи» (Material 3, тёмная тема).
// Полный буфер AppLogger при входе + инкрементальные события из logEvents.
// Новые записи сверху (reverseLayout), фильтры уровня и поиск,
// копирование в буфер обмена, экспорт через FileProvider, очистка.
@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.turnplus.app.ui.logs

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.turnplus.app.logging.AppLogger
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Цвет уровня WARN (амбер, консервативная тёмная палитра). */
private val WARN_COLOR = Color(0xFFFFC400)

/** Показ snackbar-сообщения из корутины. */
private suspend fun SnackbarHostState.notify(message: String) {
    showSnackbar(message)
}

/** Порядковый вес уровня по имени (устойчив к enum и строке). */
private fun severity(levelName: String): Int = when (levelName.uppercase()) {
    "DEBUG" -> 0
    "INFO" -> 1
    "WARN", "WARNING" -> 2
    "ERROR" -> 3
    else -> 1
}

@Composable
fun LogsScreen(context: Context) {
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    // Полный буфер при входе; при новом событии перечитываем буфер (исключает дубли replay).
    var entries by remember { mutableStateOf(AppLogger.entries()) }
    LaunchedEffect(Unit) {
        AppLogger.events.collect { entries = AppLogger.entries() }
    }

    var minLevel by remember { mutableStateOf(0) }
    var query by remember { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }

    val filtered = remember(entries, minLevel, query) {
        val q = query.trim()
        entries.filter { entry ->
            val level = severity(entry.level.toString())
            level >= minLevel && (q.isBlank() ||
                entry.message.contains(q, ignoreCase = true) ||
                entry.source.contains(q, ignoreCase = true))
        }
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbarHostState) }) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Логи", style = MaterialTheme.typography.headlineSmall)

                // Фильтр по уровню.
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0 to "Все", 1 to "Info", 2 to "Warn", 3 to "Error").forEach { (level, label) ->
                        FilterChip(
                            selected = minLevel == level,
                            onClick = { minLevel = level },
                            label = { Text(label) },
                        )
                    }
                }

                // Поиск по тексту/источнику.
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    label = { Text("Поиск") },
                    modifier = Modifier.fillMaxWidth(),
                )

                // Действия: копировать / экспорт / очистить.
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            val clipboard =
                                context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val latest = filtered.takeLast(500)
                            if (latest.isEmpty()) {
                                scope.launch { snackbarHostState.notify("Нет записей для копирования") }
                                return@OutlinedButton
                            }
                            val text = latest.joinToString("\n") { entry ->
                                "[${timeFormat.format(Date(entry.timestampMs))}] " +
                                    "[${entry.source}] ${entry.level.toString().uppercase()} ${entry.message}"
                            }
                            clipboard.setPrimaryClip(ClipData.newPlainText("TURNPLUS logs", text))
                            scope.launch { snackbarHostState.notify("Скопировано строк: ${latest.size}") }
                        }
                    ) { Text("Копировать") }

                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                try {
                                    val file = AppLogger.saveExport(context)
                                    shareLogFile(context, file)
                                } catch (e: Exception) {
                                    snackbarHostState.notify(e.message ?: "Не удалось экспортировать логи")
                                }
                            }
                        }
                    ) { Text("Экспорт") }

                    OutlinedButton(onClick = { confirmClear = true }) { Text("Очистить") }
                }

                Text(
                    "Записей: ${filtered.size}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Список: моно-шрифт, новые сверху (reverseLayout, старые → новые).
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                reverseLayout = true,
                contentPadding = PaddingValues(vertical = 8.dp),
            ) {
                items(filtered) { entry ->
                    val levelName = entry.level.toString().uppercase()
                    val color = when (severity(levelName)) {
                        0 -> MaterialTheme.colorScheme.onSurfaceVariant
                        1 -> MaterialTheme.colorScheme.onSurface
                        2 -> WARN_COLOR
                        else -> MaterialTheme.colorScheme.error
                    }
                    Text(
                        text = "[${timeFormat.format(Date(entry.timestampMs))}] " +
                            "[${entry.source}] $levelName ${entry.message}",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = color,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }

    // Подтверждение очистки.
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Очистить логи?") },
            text = { Text("Записи будут удалены безвозвратно.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        AppLogger.clear()
                        entries = AppLogger.entries()
                        confirmClear = false
                        scope.launch { snackbarHostState.notify("Логи очищены") }
                    }
                ) { Text("Очистить") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Отмена") }
            },
        )
    }
}

/** Шаринг файла логов через FileProvider (authority = "<packageName>.fileprovider"). */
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
