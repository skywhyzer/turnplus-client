// TURNPLUS Client — UI: экран «Меню» (содержимое одноимённой вкладки).
// Быстрые переходы в «Диагностику»/«Настройки»/«Деплой» + список подписок
// с компактным добавлением через диалог (или сразу карточкой, если подписок ещё нет).
@file:OptIn(ExperimentalMaterial3Api::class)

package com.turnplus.app.ui.subscriptions

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.turnplus.app.settings.AppSettings
import com.turnplus.app.subscription.SubscriptionRepository
import com.turnplus.core.subscription.Subscription
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private suspend fun SnackbarHostState.notify(message: String) {
    showSnackbar(message)
}

private const val SYNC_TIME_FORMAT = "dd.MM HH:mm"

private fun shortenUrl(url: String, max: Int = 44): String =
    if (url.length > max) url.take(max) + "…" else url

/** Безопасное превью источника подписки/доступа без показа паролей, UUID и VK-хешей. */
internal fun formatSubscriptionSourcePreview(rawUrl: String): String {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return ""
    val lower = trimmed.lowercase()
    if (lower.startsWith("http://") || lower.startsWith("https://")) {
        return shortenUrl(trimmed)
    }
    val lines = trimmed.split('\n', '\r').map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
    if (lines.size > 1) return "Локальный список (${lines.size})"
    val single = lines.firstOrNull().orEmpty()
    val singleLower = single.lowercase()
    return when {
        singleLower.startsWith("wdtt://") -> {
            val host = single.substring(7).substringBefore(':').trim()
            if (host.isNotEmpty()) "wdtt://$host • прямой доступ" else "wdtt:// • прямой доступ"
        }
        singleLower.startsWith("qwdtt://") || singleLower.startsWith("qwdtt:config") -> {
            val queryPart = single.substringAfter('?', "")
            val peer = queryPart.split('&')
                .firstOrNull { it.startsWith("peer=", ignoreCase = true) }
                ?.substringAfter('=')
                ?.trim()
                .orEmpty()
            if (peer.isNotEmpty()) "qwdtt://$peer • прямой доступ" else "qwdtt:// • прямой доступ"
        }
        singleLower.startsWith("vless://") ||
            singleLower.startsWith("hysteria2://") ||
            singleLower.startsWith("hy2://") -> {
            val scheme = single.substringBefore("://").lowercase()
            val afterScheme = single.substringAfter("://").substringBefore('?').substringBefore('#')
            val hostPort = afterScheme.substringAfter('@').substringBefore('/').trim()
            if (hostPort.isNotEmpty()) "$scheme://$hostPort • прямой доступ" else "$scheme:// • прямой доступ"
        }
        else -> "Локальный импорт"
    }
}

@Composable
private fun UnifiedAddAccessFields(
    url: String,
    onUrlChange: (String) -> Unit,
    name: String,
    onNameChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = url,
            onValueChange = onUrlChange,
            label = { Text("Подписка или ключ доступа") },
            placeholder = { Text("https://… (TURNPLUS / VLESS), wdtt://… или qwdtt://…") },
            supportingText = {
                Text("Поддерживаются: TURNPLUS / VLESS / Hysteria2 (URL, base64, JSON) и прямые ссылки wdtt://, qwdtt://, vless://")
            },
            minLines = 1,
            maxLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = name,
            onValueChange = onNameChange,
            label = { Text("Имя (необязательно)") },
            placeholder = { Text("Авто — имя подписки или по стране") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
fun SubscriptionsScreen(
    context: Context,
    onOpenDiagnostics: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onOpenDeploy: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val repo = remember { SubscriptionRepository(context) }
    val appSettings = remember { AppSettings(context) }
    val snackbarHostState = remember { SnackbarHostState() }
    val syncTimeFormat = remember { SimpleDateFormat(SYNC_TIME_FORMAT, Locale.getDefault()) }

    val subscriptions by produceState<List<Subscription>>(initialValue = emptyList(), repo) {
        repo.subscriptions().collect { value = it }
    }
    val autoHours by remember(appSettings) { appSettings.subscriptionsAutoRefreshHours() }
        .collectAsState(initial = -1)

    // rememberSaveable: введённые ссылка/имя и открытый диалог переживают поворот экрана.
    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    var newUrl by rememberSaveable { mutableStateOf("") }
    var newName by rememberSaveable { mutableStateOf("") }
    var adding by remember { mutableStateOf(false) }
    var refreshingAll by remember { mutableStateOf(false) }
    var refreshingIds by remember { mutableStateOf(setOf<String>()) }
    var renaming by remember { mutableStateOf<Subscription?>(null) }
    var deleting by remember { mutableStateOf<Subscription?>(null) }

    fun submitAdd(onSuccess: () -> Unit = {}) {
        if (adding) return
        val url = newUrl.trim()
        if (url.isEmpty()) {
            scope.launch { snackbarHostState.notify("Вставьте ссылку подписки или ключ доступа") }
            return
        }
        // Флаг ставим до запуска корутины: иначе два быстрых тапа по «Добавить»
        // успевают запустить два импорта.
        adding = true
        scope.launch {
            try {
                val sub = repo.addSubscription(newName.trim(), url)
                newUrl = ""
                newName = ""
                onSuccess()
                snackbarHostState.notify("«${sub.name}»: серверов ${sub.serverCount}")
            } catch (e: Exception) {
                snackbarHostState.notify(e.message ?: "Не удалось добавить подписку или доступ")
            } finally {
                adding = false
            }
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
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ─── Шапка: заголовок + действия ───
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Меню",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (autoHours >= 0) {
                        Text(
                            text = if (autoHours == 0) "Автообновление: выкл" else "Автообновление: каждые $autoHours ч",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                IconButton(
                    onClick = {
                        if (refreshingAll || subscriptions.isEmpty()) return@IconButton
                        refreshingAll = true
                        scope.launch {
                            var ok = 0
                            var failed = 0
                            subscriptions.forEach { sub ->
                                try {
                                    repo.refreshSubscription(sub.id)
                                    ok++
                                } catch (_: Exception) {
                                    failed++
                                }
                            }
                            refreshingAll = false
                            snackbarHostState.notify(
                                if (failed == 0) "Обновлено подписок: $ok"
                                else "Обновлено: $ok, с ошибками: $failed"
                            )
                        }
                    },
                    enabled = !refreshingAll && subscriptions.isNotEmpty(),
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "Обновить все")
                }
                FilledTonalButton(
                    onClick = { showAddDialog = true },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Добавить", maxLines = 1, softWrap = false)
                }
            }

            if (refreshingAll) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            // ─── Быстрый доступ: Диагностика и Настройки ───
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ToolButtonCard(
                    title = "Диагностика",
                    subtitle = "Проверка и отчёты",
                    icon = Icons.Outlined.Speed,
                    onClick = onOpenDiagnostics,
                    modifier = Modifier.weight(1f),
                )
                ToolButtonCard(
                    title = "Настройки",
                    subtitle = "WDTT, sing-box, фильтры",
                    icon = Icons.Outlined.Settings,
                    onClick = onOpenSettings,
                    modifier = Modifier.weight(1f),
                )
            }

            ToolButtonCard(
                title = "Свой сервер (Деплой)",
                subtitle = "Установка turnplus-server на VPS по SSH и выдача доступов",
                icon = Icons.Outlined.CloudUpload,
                onClick = onOpenDeploy,
                modifier = Modifier.fillMaxWidth(),
            )

            // Если подписок ещё нет — форма сразу на экране для быстрого старта.
            if (subscriptions.isEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "Добавьте подписку или доступ",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        UnifiedAddAccessFields(
                            url = newUrl,
                            onUrlChange = { newUrl = it },
                            name = newName,
                            onNameChange = { newName = it },
                        )
                        Button(
                            onClick = { submitAdd() },
                            enabled = !adding,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            if (adding) {
                                // onPrimary: иначе спиннер цвета primary сливается с фоном кнопки.
                                CircularProgressIndicator(
                                    Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                            } else {
                                Text("Добавить")
                            }
                        }
                    }
                }
            } else {
                // Экран теперь называется «Меню»: подпись отделяет список подписок
                // от карточек-инструментов выше.
                Text(
                    text = "Подписки и доступы",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
                subscriptions.forEach { sub ->
                    SubscriptionCard(
                        sub = sub,
                        refreshing = sub.id in refreshingIds,
                        syncTimeFormat = syncTimeFormat,
                        onRefresh = {
                            if (sub.id in refreshingIds) return@SubscriptionCard
                            // Занимаем карточку до запуска корутины — защита от двойного тапа.
                            refreshingIds = refreshingIds + sub.id
                            scope.launch {
                                try {
                                    val parsed = repo.refreshSubscription(sub.id)
                                    snackbarHostState.notify("«${sub.name}»: серверов ${parsed.servers.size}")
                                } catch (e: Exception) {
                                    snackbarHostState.notify(e.message ?: "Не удалось обновить подписку")
                                } finally {
                                    refreshingIds = refreshingIds - sub.id
                                }
                            }
                        },
                        onRename = { renaming = sub },
                        onDelete = { deleting = sub },
                    )
                }
            }
        }
    }

    if (showAddDialog) {
        AlertDialog(
            onDismissRequest = { if (!adding) showAddDialog = false },
            title = { Text("Добавить подписку или доступ") },
            text = {
                UnifiedAddAccessFields(
                    url = newUrl,
                    onUrlChange = { newUrl = it },
                    name = newName,
                    onNameChange = { newName = it },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { submitAdd { showAddDialog = false } },
                    enabled = !adding,
                ) {
                    if (adding) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Text("Добавить")
                    }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showAddDialog = false },
                    enabled = !adding,
                ) { Text("Отмена") }
            },
        )
    }

    renaming?.let { target ->
        RenameDialog(
            initial = target.name,
            onDismiss = { renaming = null },
            onSave = { value ->
                renaming = null
                scope.launch {
                    try {
                        repo.renameSubscription(target.id, value)
                    } catch (e: Exception) {
                        snackbarHostState.notify(e.message ?: "Не удалось переименовать")
                    }
                }
            },
        )
    }

    deleting?.let { target ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Удалить подписку?") },
            text = { Text("«${target.name}» будет удалена вместе с её серверами.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        // Закрываем диалог сразу, чтобы повторный тап не запустил удаление дважды.
                        deleting = null
                        scope.launch {
                            try {
                                repo.removeSubscription(target.id)
                                snackbarHostState.notify("Подписка удалена")
                            } catch (e: Exception) {
                                snackbarHostState.notify(e.message ?: "Не удалось удалить подписку")
                            }
                        }
                    }
                ) { Text("Удалить") }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text("Отмена") }
            },
        )
    }
}

@Composable
private fun ToolButtonCard(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp),
            )
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SubscriptionCard(
    sub: Subscription,
    refreshing: Boolean,
    syncTimeFormat: SimpleDateFormat,
    onRefresh: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = sub.name.ifBlank { "Подписка" },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (refreshing) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                } else {
                    IconButton(onClick = onRefresh, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Обновить", modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = onRename, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Outlined.Edit, contentDescription = "Переименовать", modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = onDelete, modifier = Modifier.size(34.dp)) {
                        Icon(
                            Icons.Outlined.DeleteOutline,
                            contentDescription = "Удалить",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            val displayUrl = formatSubscriptionSourcePreview(sub.url)
            if (displayUrl.isNotBlank()) {
                Text(
                    text = displayUrl,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Text(
                        text = "Серверов: ${sub.serverCount}",
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
                if (sub.kindLabel.isNotBlank()) {
                    Text(
                        text = sub.kindLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        // weight(1f, fill = false): длинная метка источника ужимается,
                        // не выдавливая дату синхронизации за границу карточки.
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                Text(
                    text = if (sub.lastSyncAt > 0L) {
                        syncTimeFormat.format(Date(sub.lastSyncAt))
                    } else {
                        "Ещё не обновлялась"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            if (sub.lastSyncError.isNotBlank()) {
                Text(
                    text = "Ошибка: ${sub.lastSyncError}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun RenameDialog(
    initial: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var text by remember(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Переименовать подписку") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                label = { Text("Имя") },
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                // Пустое имя не сохраняем и не закрываем диалог молча: кнопка неактивна.
                onClick = { onSave(text.trim()) },
                enabled = text.isNotBlank(),
            ) { Text("Сохранить") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        },
    )
}
