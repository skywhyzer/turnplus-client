// TURNPLUS Client — UI: вкладка «Серверы».
// Список серверов WDTT/Universal с группировкой (сперва «Ручные», затем
// по подпискам), выбор сервера для подключения (радио), «Проверить все»
// (ConnectionManager.testAll) и «Авто-выбор лучшего» (autoSelectBest).
//
// ВАЖНО (договорённость): одиночного теста сервера в этом экране НЕТ —
// ConnectionManager не предоставляет тест одного сервера, а по ТЗ он
// живёт на вкладке «Диагностика» через «Проверить все серверы». Здесь
// вместо одиночного теста — действие «Авто-выбор лучшего».
package com.turnplus.app.ui.servers

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.turnplus.app.settings.AppSettings
import com.turnplus.app.servers.ServerRegistry
import com.turnplus.app.subscription.SubscriptionRepository
import com.turnplus.app.tunnel.ConnectionManager
import com.turnplus.app.ui.theme.TurnplusColors
import com.turnplus.core.model.AppMode
import com.turnplus.core.model.ProxyProtocol
import com.turnplus.core.model.ServerEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

@Composable
fun ServersScreen(context: Context) {
    val scope = rememberCoroutineScope()
    val settings = remember(context) { AppSettings(context) }
    val registry = remember(context) { ServerRegistry(context) }
    val subscriptionRepo = remember(context) { SubscriptionRepository(context) }

    // Текущий режим и выбранный сервер — от оркестратора (он слушает AppSettings).
    val ui by ConnectionManager.uiState.collectAsStateWithLifecycle()

    // Список серверов из реестра (Flow: обновляется после проверок).
    val servers by produceState(initialValue = emptyList<ServerEntry>()) {
        registry.servers().collect { value = it }
    }

    // Имена подписок для заголовков групп; без имени — «Подписка <id8>».
    // Репозиторий отдаёт Flow — собираем живое отображение id → имя.
    val subscriptionNames by produceState(initialValue = emptyMap<String, String>()) {
        subscriptionRepo.subscriptions().collect { list ->
            value = list.associate { it.id to it.name }
        }
    }

    var testing by remember { mutableStateOf(false) }
    var autoSelecting by remember { mutableStateOf(false) }
    var infoMessage by remember { mutableStateOf<String?>(null) }

    // Группировка: сперва ручные, затем по подпискам.
    val manualServers = servers.filter { it.subscriptionId == null }
    val bySubscription = servers
        .filter { it.subscriptionId != null }
        .groupBy { it.subscriptionId!! }

    /**
     * Реальная проверка всех серверов. Результаты сохраняет реестр —
     * список обновится через его Flow (задержки/ошибки/время).
     */
    fun testAll() {
        if (testing) return
        testing = true
        infoMessage = "Проверка серверов…"
        scope.launch {
            try {
                val results = ConnectionManager.testAll(context)
                infoMessage = "Проверено серверов: ${results.size}"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Иначе исключение роняло приложение, а строка «Проверка серверов…» зависала.
                infoMessage = e.message ?: "Не удалось проверить серверы"
            } finally {
                testing = false
            }
        }
    }

    /** Авто-выбор лучшего сервера (по результатам проверок оркестратора). */
    fun autoSelectBest() {
        if (autoSelecting || testing) return
        autoSelecting = true
        scope.launch {
            try {
                val bestId = ConnectionManager.autoSelectBest(context)
                if (bestId == null) {
                    infoMessage = "Доступных серверов не найдено"
                } else {
                    // Оркестратор сам фиксирует выбор (AppSettings + рестарт-профиль
                    // TunnelService) — UI не дублирует запись, только показывает
                    // результат; подсветка строки обновится через uiState.
                    val best = registry.byId(bestId)
                    infoMessage = "Выбран лучший: ${best?.displayName ?: bestId}"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                infoMessage = e.message ?: "Не удалось выполнить авто-выбор"
            } finally {
                autoSelecting = false
            }
        }
    }

    /** Выбор сервера кликом: фиксация в AppSettings + переключение режима. */
    fun selectServer(entry: ServerEntry) {
        scope.launch {
            when (entry) {
                is ServerEntry.Wdtt -> {
                    settings.setSelectedWdttServerId(entry.id)
                    if (ui.mode != AppMode.WDTT) settings.setAppMode(AppMode.WDTT)
                }
                is ServerEntry.Universal -> {
                    settings.setSelectedProxyServerId(entry.id)
                    if (ui.mode != AppMode.UNIVERSAL) settings.setAppMode(AppMode.UNIVERSAL)
                }
            }
        }
    }

    /**
     * Выделение выбранной строки: сравнение с именем выбранного сервера из
     * UiState (id в UiState нет — только имя) + совпадение типа с режимом.
     */
    fun isSelected(entry: ServerEntry): Boolean {
        if (ui.selectedServerName.isBlank() || entry.displayName != ui.selectedServerName) {
            return false
        }
        return when (entry) {
            is ServerEntry.Wdtt -> ui.mode == AppMode.WDTT
            is ServerEntry.Universal -> ui.mode == AppMode.UNIVERSAL
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // ─── Шапка экрана: заголовок + действия ───
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Серверы",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f),
            )
            if (testing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                )
            } else {
                IconButton(onClick = { testAll() }) {
                    Icon(Icons.Outlined.Speed, contentDescription = "Проверить все")
                }
            }
            if (autoSelecting) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                )
            } else {
                IconButton(onClick = { autoSelectBest() }) {
                    Icon(Icons.Outlined.Bolt, contentDescription = "Авто-выбор лучшего")
                }
            }
        }

        infoMessage?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (servers.isEmpty()) {
                item {
                    Text(
                        text = "Нет серверов. Добавьте их во вкладке «Меню» (подписки и доступы).",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                if (manualServers.isNotEmpty()) {
                    item(key = "group:manual") { GroupHeader("Ручные") }
                    items(manualServers, key = { it.id }) { entry ->
                        ServerRow(
                            entry = entry,
                            selected = isSelected(entry),
                            onClick = { selectServer(entry) },
                        )
                    }
                }
                bySubscription.forEach { (subscriptionId, list) ->
                    val title = subscriptionNames[subscriptionId]
                        ?: "Подписка ${subscriptionId.take(8)}"
                    item(key = "group:$subscriptionId") { GroupHeader(title) }
                    items(list, key = { it.id }) { entry ->
                        ServerRow(
                            entry = entry,
                            selected = isSelected(entry),
                            onClick = { selectServer(entry) },
                        )
                    }
                }
            }
        }
    }
}

/** Заголовок группы серверов. */
@Composable
private fun GroupHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 8.dp),
    )
}

/**
 * Строка сервера: имя, чип протокола (WDTT/VLESS/HY2), задержка,
 * статусная точка (зелёная — успешная проверка, красная — ошибка,
 * серая — не проверялся) и подстрока последней ошибки.
 */
@Composable
private fun ServerRow(
    entry: ServerEntry,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val protocolLabel = when (entry) {
        is ServerEntry.Wdtt -> "WDTT"
        is ServerEntry.Universal -> when (entry.server.protocol) {
            ProxyProtocol.VLESS -> "VLESS"
            ProxyProtocol.HYSTERIA2 -> "HY2"
        }
    }
    val dotColor = when {
        entry.lastError != null -> TurnplusColors.terminalRed
        entry.lastCheckedAt != null -> TurnplusColors.terminalGreen
        else -> TurnplusColors.idle
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surface
            },
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected, onClick = onClick)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = entry.displayName.ifBlank { entry.id },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .background(dotColor, CircleShape),
                    )
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Text(
                            text = protocolLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                        )
                    }
                    Text(
                        text = if (entry.latencyMs != null) "${entry.latencyMs} мс" else "—",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                entry.lastError?.let { error ->
                    Text(
                        text = error.take(48) + if (error.length > 48) "…" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = TurnplusColors.terminalRed,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
