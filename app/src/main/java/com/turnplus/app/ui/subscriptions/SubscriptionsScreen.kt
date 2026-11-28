// TURNPLUS Client — UI: экран «Подписки» (Material 3, тёмная тема).
// Вся работа с данными идёт через SubscriptionRepository: HTML/format=json
// обрабатывается на уровне репозитория, сюда приходят уже человекочитаемые
// ошибки. Серверы подписки удаляются автоматически слушателем репозитория.
@file:OptIn(ExperimentalMaterial3Api::class)

package com.turnplus.app.ui.subscriptions

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.turnplus.app.settings.AppSettings
import com.turnplus.app.subscription.SubscriptionRepository
import com.turnplus.core.subscription.Subscription
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Показ snackbar-сообщения из корутины. */
private suspend fun SnackbarHostState.notify(message: String) {
    showSnackbar(message)
}

/** Формат времени последней синхронизации: «28.11 15:30». */
private const val SYNC_TIME_FORMAT = "dd.MM HH:mm"

/** Обрезка URL для компактного показа в карточке. */
private fun shortenUrl(url: String, max: Int = 40): String =
    if (url.length > max) url.take(max) + "…" else url

@Composable
fun SubscriptionsScreen(context: Context) {
    val scope = rememberCoroutineScope()
    val repo = remember { SubscriptionRepository(context) }
    val appSettings = remember { AppSettings(context) }
    val snackbarHostState = remember { SnackbarHostState() }
    val syncTimeFormat = remember { SimpleDateFormat(SYNC_TIME_FORMAT, Locale.getDefault()) }

    // Список подписок: Flow из репозитория → состояние UI.
    val subscriptions by produceState<List<Subscription>>(initialValue = emptyList(), repo) {
        repo.subscriptions().collect { value = it }
    }

    // Индикатор автообновления — только отображение настройки;
    // старт/стоп SubscriptionsAutoUpdater выполняет слой приложения.
    val autoHours by remember(appSettings) { appSettings.subscriptionsAutoRefreshHours() }
        .collectAsState(initial = -1)

    var newUrl by remember { mutableStateOf("") }
    var newName by remember { mutableStateOf("") }
    var adding by remember { mutableStateOf(false) }
    var refreshingAll by remember { mutableStateOf(false) }
    var refreshingIds by remember { mutableStateOf(setOf<String>()) }
    var renaming by remember { mutableStateOf<Subscription?>(null) }
    var deleting by remember { mutableStateOf<Subscription?>(null) }

    Scaffold(snackbarHost = { SnackbarHost(snackbarHostState) }) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Подписки", style = MaterialTheme.typography.headlineSmall)

            // Шапка: индикатор автообновления + кнопка «Обновить все».
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = when (autoHours) {
                        -1 -> ""
                        0 -> "Автообновление: выключено"
                        else -> "Авто: каждые $autoHours ч"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                OutlinedButton(
                    onClick = {
                        if (refreshingAll || subscriptions.isEmpty()) return@OutlinedButton
                        scope.launch {
                            refreshingAll = true
                            var ok = 0
                            var failed = 0
                            subscriptions.forEach { sub ->
                                try {
                                    repo.refreshSubscription(sub.id)
                                    ok++
                                } catch (e: Exception) {
                                    failed++
                                }
                            }
                            refreshingAll = false
                            snackbarHostState.notify(
                                if (failed == 0) "Обновлены все подписки ($ok)"
                                else "Обновлено: $ok, с ошибками: $failed"
                            )
                        }
                    },
                    enabled = !refreshingAll && subscriptions.isNotEmpty(),
                ) { Text("Обновить все") }
            }
            if (refreshingAll) LinearProgressIndicator(Modifier.fillMaxWidth())

            // Форма добавления новой подписки.
            OutlinedTextField(
                value = newUrl,
                onValueChange = { newUrl = it },
                label = { Text("URL подписки") },
                placeholder = { Text("https://turnplus.xyz/sub/…") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = newName,
                onValueChange = { newName = it },
                label = { Text("Имя (необязательно)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = {
                    val url = newUrl.trim()
                    if (url.isEmpty()) {
                        scope.launch { snackbarHostState.notify("Введите URL подписки") }
                        return@Button
                    }
                    scope.launch {
                        adding = true
                        try {
                            val sub = repo.addSubscription(newName.trim(), url)
                            newUrl = ""
                            newName = ""
                            snackbarHostState.notify("«${sub.name}»: серверов ${sub.serverCount}")
                        } catch (e: Exception) {
                            snackbarHostState.notify(e.message ?: "Не удалось добавить подписку")
                        } finally {
                            adding = false
                        }
                    }
                },
                enabled = !adding,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (adding) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                } else {
                    Text("Добавить")
                }
            }

            if (subscriptions.isEmpty()) {
                Text(
                    "Пока нет подписок — добавьте первую по URL.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            subscriptions.forEach { sub ->
                SubscriptionCard(
                    sub = sub,
                    refreshing = sub.id in refreshingIds,
                    syncTimeFormat = syncTimeFormat,
                    onRefresh = {
                        if (sub.id in refreshingIds) return@SubscriptionCard
                        scope.launch {
                            refreshingIds = refreshingIds + sub.id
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

    // Диалог переименования (repo.renameSubscription — контракт репозитория).
    renaming?.let { target ->
        RenameDialog(
            initial = target.name,
            onDismiss = { renaming = null },
            onSave = { value ->
                scope.launch {
                    try {
                        repo.renameSubscription(target.id, value)
                    } catch (e: Exception) {
                        snackbarHostState.notify(e.message ?: "Не удалось переименовать")
                    } finally {
                        renaming = null
                    }
                }
            },
        )
    }

    // Диалог подтверждения удаления: серверы подписки подчистит слушатель репозитория.
    deleting?.let { target ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Удалить подписку?") },
            text = { Text("«${target.name}» будет удалена вместе с её серверами.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch {
                            try {
                                repo.removeSubscription(target.id)
                                snackbarHostState.notify("Подписка удалена")
                            } catch (e: Exception) {
                                snackbarHostState.notify(e.message ?: "Не удалось удалить подписку")
                            } finally {
                                deleting = null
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

/** Карточка одной подписки: имя, url, счётчик серверов, время синхронизации,
 *  последняя ошибка (красным) и действия «Обновить / Изменить / Удалить». */
@Composable
private fun SubscriptionCard(
    sub: Subscription,
    refreshing: Boolean,
    syncTimeFormat: SimpleDateFormat,
    onRefresh: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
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
                }
            }
            val displayUrl = shortenUrl(sub.url)
            if (displayUrl.isNotBlank()) {
                Text(
                    displayUrl,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "Серверов: ${sub.serverCount}",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (sub.kindLabel.isNotBlank()) {
                    Text(
                        sub.kindLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    if (sub.lastSyncAt > 0L) {
                        syncTimeFormat.format(Date(sub.lastSyncAt))
                    } else {
                        "Ещё не обновлялась"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (sub.lastSyncError.isNotBlank()) {
                Text(
                    "Ошибка: ${sub.lastSyncError}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onRefresh, enabled = !refreshing) {
                    Text("Обновить")
                }
                OutlinedButton(onClick = onRename) { Text("Изменить") }
                TextButton(onClick = onDelete) { Text("Удалить") }
            }
        }
    }
}

/** Диалог переименования подписки. */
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
                onClick = {
                    val value = text.trim()
                    if (value.isNotEmpty()) onSave(value) else onDismiss()
                }
            ) { Text("Сохранить") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        },
    )
}
