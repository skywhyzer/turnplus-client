// TURNPLUS Client — UI: диалог выбора приложений (split tunneling).
// Показывает launchable-приложения (CATEGORY_LAUNCHER) с поиском
// и множественным выбором; выбранные пакеты сохраняются в AppSettings CSV.
@file:OptIn(ExperimentalMaterial3Api::class)

package com.turnplus.app.ui.settings

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.turnplus.app.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Компактная строка приложения для списка (без иконок: имя + пакет). */
private data class AppRow(
    val packageName: String,
    val label: String,
)

/** Saver выбранных пакетов: выбор и поиск переживают поворот экрана. */
private val SelectedPackagesSaver = listSaver<Set<String>, String>(
    save = { it.toList() },
    restore = { it.toSet() },
)

@Composable
fun AppsPickerDialog(
    context: Context,
    appSettings: AppSettings,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val pm = context.packageManager

    // Запускабельные приложения (эквивалент getInstalledApplications(0)
    // с фильтром CATEGORY_LAUNCHER, но быстрее и точнее по лаунчеру).
    val installed by produceState<List<AppRow>?>(initialValue = null, context) {
        value = withContext(Dispatchers.Default) {
            runCatching {
                val launcher = Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                val byPackage = LinkedHashMap<String, String>()
                pm.queryIntentActivities(launcher, 0).forEach { info ->
                    val activity = info.activityInfo ?: return@forEach
                    val pkg = activity.packageName
                    if (pkg.isNotBlank() && !byPackage.containsKey(pkg)) {
                        val label = runCatching {
                            activity.applicationInfo.loadLabel(pm).toString()
                        }.getOrElse { pkg }
                        byPackage[pkg] = label
                    }
                }
                byPackage.map { AppRow(it.key, it.value) }
                    .sortedWith(compareBy({ it.label.lowercase() }, { it.packageName }))
            }.getOrDefault(emptyList())
        }
    }

    // Предвыбранные пакеты из настроек (CSV). initial = null отличает «ещё не прочитано»
    // от «список пуст»: иначе первый же пустой emission сбрасывает уже сделанный выбор.
    val savedCsv by remember(appSettings) { appSettings.appPackages() }.collectAsState(initial = null)
    var selected by rememberSaveable(stateSaver = SelectedPackagesSaver) {
        mutableStateOf(emptySet<String>())
    }
    var selectionInitialized by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(savedCsv) {
        if (selectionInitialized) return@LaunchedEffect
        val csv = savedCsv ?: return@LaunchedEffect
        // Не перетираем выбор, если пользователь успел что-то отметить до чтения настроек.
        if (selected.isEmpty()) {
            selected = csv.split(',').filter { it.isNotBlank() }.toSet()
        }
        selectionInitialized = true
    }
    var query by rememberSaveable { mutableStateOf("") }

    val list = remember(installed, query) {
        val q = query.trim().lowercase()
        installed.orEmpty().filter { app ->
            q.isBlank() ||
                app.label.lowercase().contains(q) ||
                app.packageName.lowercase().contains(q)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Выбрать приложения") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    label = { Text("Поиск") },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (installed == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(240.dp),
                        contentAlignment = Alignment.Center,
                    ) { CircularProgressIndicator() }
                } else {
                    Text(
                        "Выбрано: ${selected.size}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp),
                    ) {
                        items(list, key = { it.packageName }) { app ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        selected =
                                            if (app.packageName in selected) selected - app.packageName
                                            else selected + app.packageName
                                    },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = app.packageName in selected,
                                    onCheckedChange = { checked ->
                                        selected =
                                            if (checked) selected + app.packageName
                                            else selected - app.packageName
                                    },
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        app.label,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        app.packageName,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        if (list.isEmpty()) {
                            item {
                                Text(
                                    text = "Приложения не найдены",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(vertical = 8.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    scope.launch {
                        appSettings.setAppPackages(selected.joinToString(","))
                        onDismiss()
                    }
                }
            ) { Text("Сохранить") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        },
    )
}
