// TURNPLUS Client — UI: экран «Диагностика».
// Реальная проверка всех серверов (ConnectionManager.testAll) и список
// результатов: исход (цвет+текст), задержка, сообщение, время проверки.
@file:OptIn(ExperimentalMaterial3Api::class)

package com.turnplus.app.ui.diagnostics

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.turnplus.app.servers.ServerRegistry
import com.turnplus.app.tunnel.ConnectionManager
import com.turnplus.app.ui.theme.TurnplusColors
import com.turnplus.core.engine.LatencyResult
import com.turnplus.core.engine.TestOutcome
import com.turnplus.core.model.ServerEntry
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DiagnosticsScreen(
    context: Context,
    onBack: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val registry = remember(context) { ServerRegistry(context) }

    // Список серверов — для имён и порядка результатов проверки.
    val servers by produceState(initialValue = emptyList<ServerEntry>()) {
        registry.servers().collect { value = it }
    }

    var running by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<Map<String, LatencyResult>>(emptyMap()) }
    var lastRunAt by remember { mutableStateOf<Long?>(null) }

    /** Реальная проверка всех серверов; кнопка заблокирована на время прогона. */
    fun runTest() {
        if (running) return
        running = true
        scope.launch {
            try {
                results = ConnectionManager.testAll(context)
                lastRunAt = System.currentTimeMillis()
            } finally {
                running = false
            }
        }
    }

    // Только серверы, у которых есть результат текущего прогона
    // (порядок — как в реестре).
    val testedServers = servers.filter { results.containsKey(it.id) }

    Scaffold(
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
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (onBack == null) {
                Text("Диагностика", style = MaterialTheme.typography.titleLarge)
            }

        Button(
            onClick = { runTest() },
            enabled = !running,
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
            shape = RoundedCornerShape(14.dp),
        ) {
            if (running) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text("Проверка…")
            } else {
                Text("Проверить все серверы")
            }
        }

        Text(
            text = "Последняя проверка: ${lastRunAt?.let { formatDateTime(it) } ?: "—"}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (testedServers.isEmpty()) {
            Text(
                text = "Результатов пока нет. Нажмите «Проверить все серверы» — " +
                    "будет выполнена реальная проверка доступности каждого сервера.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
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

/** Карточка результата одного сервера. */
@Composable
private fun DiagRow(
    entry: ServerEntry,
    result: LatencyResult,
    checkedAt: Long?,
) {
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
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = entry.displayName.ifBlank { entry.id },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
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

/** Человекочитаемая метка исхода проверки. */
private fun outcomeLabel(outcome: TestOutcome): String = when (outcome) {
    TestOutcome.SUCCESS -> "Успех"
    TestOutcome.UNREACHABLE -> "Недоступен"
    TestOutcome.TIMEOUT -> "Таймаут"
    TestOutcome.CONFIG_ERROR -> "Ошибка конфигурации"
    TestOutcome.AUTH_ERROR -> "Ошибка авторизации"
    TestOutcome.TUNNEL_ERROR -> "Ошибка туннеля"
}

/** Цвет исхода: успех — зелёный, таймаут — предупреждение, остальное — красный. */
private fun outcomeColor(outcome: TestOutcome): Color = when (outcome) {
    TestOutcome.SUCCESS -> TurnplusColors.terminalGreen
    TestOutcome.TIMEOUT -> TurnplusColors.warning
    else -> TurnplusColors.terminalRed
}

private fun formatDateTime(timestampMs: Long): String =
    SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault()).format(Date(timestampMs))

private fun formatTime(timestampMs: Long): String =
    SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timestampMs))
