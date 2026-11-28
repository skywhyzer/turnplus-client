// TURNPLUS Client — UI: вкладка «Главная».
// Карточка статуса туннеля, большая кнопка подключения, выбранный сервер
// с задержкой, переключатель режима WDTT/Universal и реальная статистика
// движка. Подключение всегда идёт через колбэк onVpnPermissionNeeded
// (MainActivity владеет VpnService-флоу); отключение — напрямую через
// оркестратор. Никаких фиктивных статусов: только EngineState/EngineStats.
@file:OptIn(ExperimentalMaterial3Api::class)

package com.turnplus.app.ui.home

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.turnplus.app.settings.AppSettings
import com.turnplus.app.tunnel.ConnectionManager
import com.turnplus.app.tunnel.TunnelService
import com.turnplus.app.ui.theme.TurnplusColors
import com.turnplus.core.engine.EngineState
import com.turnplus.core.model.AppMode
import kotlinx.coroutines.launch

@Composable
fun HomeScreen(
    context: Context,
    /** Полный флоу подключения (VpnService-разрешение + connect) — реализация в MainActivity. */
    onVpnPermissionNeeded: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val settings = remember(context) { AppSettings(context) }

    // Реальное состояние оркестратора: движок, выбранный сервер, статистика.
    val ui by ConnectionManager.uiState.collectAsStateWithLifecycle()
    val engineState = ui.engineState
    val stats = ui.stats

    // Режим — напрямую из AppSettings (сюда же пишем setAppMode);
    // null — первое значение ещё не пришло из DataStore.
    val mode by settings.appMode().collectAsStateWithLifecycle<AppMode?>(initialValue = null)

    // Статус строго по EngineState: Подключено/Подключение…/Ошибка/Отключено.
    val statusColor: Color = when (engineState) {
        EngineState.Connected -> TurnplusColors.terminalGreen
        is EngineState.Connecting -> TurnplusColors.terminalBlue
        is EngineState.Failed -> TurnplusColors.terminalRed
        EngineState.Idle, EngineState.Stopped -> TurnplusColors.idle
    }
    val statusText: String = when (engineState) {
        EngineState.Connected -> "Подключено"
        is EngineState.Connecting -> "Подключение…"
        is EngineState.Failed -> "Ошибка"
        EngineState.Idle, EngineState.Stopped -> "Отключено"
    }

    val isOn = engineState is EngineState.Connected || engineState is EngineState.Connecting

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // ─── Статус туннеля ───
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.headlineMedium,
                    color = statusColor,
                )
                if (engineState is EngineState.Failed && engineState.message.isNotBlank()) {
                    Text(
                        text = engineState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = TurnplusColors.terminalRed,
                    )
                }
                // Пайплайн WDTT: один РЕАЛЬНЫЙ шаг из EngineState.Connecting(step)
                // + спиннер. Фиктивных шагов нет — движок сообщает сам.
                if (engineState is EngineState.Connecting && engineState.step.isNotBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Text(
                            text = engineState.step,
                            style = MaterialTheme.typography.bodySmall,
                            color = TurnplusColors.terminalBlue,
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                InfoRow(label = "Сервер", value = ui.selectedServerName.ifBlank { "не выбран" })
                InfoRow(label = "Задержка", value = ui.latencyMs?.let { "$it мс" } ?: "—")
            }
        }

        // ─── Большая кнопка подключения (64dp, во всю ширину) ───
        Button(
            onClick = {
                if (isOn) {
                    // Отключение: движок останавливаем всегда (stop идемпотентен
                    // по контракту движка), и в любом случае гасим foreground-сервис —
                    // STOP-ветка сервиса сама повторно вызовет disconnect, это безопасно.
                    scope.launch {
                        ConnectionManager.disconnect()
                        TunnelService.stop(context)
                    }
                } else {
                    onVpnPermissionNeeded()
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isOn) TurnplusColors.terminalRed else TurnplusColors.terminalGreen,
                contentColor = Color.White,
            ),
        ) {
            Text(
                text = if (isOn) "Отключить" else "Подключить",
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }

        // ─── Режим WDTT / Universal ───
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Режим подключения", style = MaterialTheme.typography.titleMedium)
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = mode == AppMode.WDTT,
                    onClick = {
                        if (mode != AppMode.WDTT) {
                            scope.launch { settings.setAppMode(AppMode.WDTT) }
                        }
                    },
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                ) { Text("WDTT") }
                SegmentedButton(
                    selected = mode == AppMode.UNIVERSAL,
                    onClick = {
                        if (mode != AppMode.UNIVERSAL) {
                            scope.launch { settings.setAppMode(AppMode.UNIVERSAL) }
                        }
                    },
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                ) { Text("Universal") }
            }
        }

        // ─── Статистика: только реальные данные EngineStats, иначе «—» ───
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Статистика", style = MaterialTheme.typography.titleMedium)
                InfoRow(label = "Воркеры", value = stats?.activeWorkers?.toString() ?: "—")
                InfoRow(label = "Принято (↓)", value = stats?.let { formatMb(it.downMb) } ?: "—")
                InfoRow(label = "Отправлено (↑)", value = stats?.let { formatMb(it.upMb) } ?: "—")
                val summary = stats?.summary
                if (!summary.isNullOrBlank()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** Строка «метка — значение» в карточках. */
@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** Мегабайты с одним знаком после запятой. */
private fun formatMb(mb: Double): String = "%.1f МБ".format(mb)
