// TURNPLUS Client — UI: карточки управления сервером через HTTPS-агент turnplus-agent (сервер 0.4.0+).
//
// Службы (systemd), Reality/SNI, обновления компонентов и единые доступы TURNPLUS + Reality.
// Все сетевые вызовы делает ServerAdminView (DeployScreen.kt) — здесь только отрисовка и колбэки.
@file:OptIn(ExperimentalLayoutApi::class)

package com.turnplus.app.ui.deploy

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.SystemUpdateAlt
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.turnplus.app.deploy.AgentRealityInfo
import com.turnplus.app.deploy.AgentServiceInfo
import com.turnplus.app.deploy.AgentServicesInfo
import com.turnplus.app.deploy.AgentSniCandidate
import com.turnplus.app.deploy.AgentSniProbe
import com.turnplus.app.deploy.AgentTaskInfo
import com.turnplus.app.deploy.AgentUpdatesInfo
import com.turnplus.app.deploy.DeployMode
import com.turnplus.app.deploy.SniPhoneProbeResult
import com.turnplus.app.deploy.SniPhoneVerdict
import com.turnplus.app.deploy.UnifiedAccessItem
import com.turnplus.app.ui.theme.TurnplusColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ---------------------------------------------------------------------------------------------
// СЛУЖБЫ
// ---------------------------------------------------------------------------------------------

/**
 * Карточка «СЛУЖБЫ»: состояние systemd-сервисов turnplus-server и sing-box,
 * действия restart/start/stop/enable/disable, установка недостающих модулей
 * и индикация фоновой задачи агента.
 */
@Composable
internal fun AgentServicesCard(
    info: AgentServicesInfo?,
    busy: Boolean,
    onServiceAction: (name: String, action: String) -> Unit,
    onInstallModule: (module: String) -> Unit,
) {
    DeployCard("Службы") {
        if (info == null) {
            Text(
                text = "Агент ещё не ответил. Потяните «Обновить» или проверьте соединение с сервером.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            if (info.services.isEmpty()) {
                Text(
                    text = "Сервисы не установлены — выберите модуль ниже.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            info.services.forEachIndexed { index, svc ->
                AgentServiceRow(svc, busy, onServiceAction)
                if (index < info.services.lastIndex) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }

            val modeId = info.mode.trim().lowercase()
            val hasTurnplus = info.services.any { it.name.contains("turnplus", ignoreCase = true) }
            val hasSingBox = info.services.any {
                val n = it.name.lowercase()
                n.contains("sing-box") || n.contains("singbox") || n.contains("xray")
            }
            if (!hasSingBox && modeId != DeployMode.REALITY.id) {
                OutlinedButton(
                    onClick = { onInstallModule("reality") },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Установить Reality", maxLines = 1)
                }
            }
            if (!hasTurnplus && modeId != DeployMode.TURNPLUS.id) {
                OutlinedButton(
                    onClick = { onInstallModule("turnplus") },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Установить TURNPLUS", maxLines = 1)
                }
            }

            info.task?.let { task ->
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                AgentTaskRow(task)
            }
        }
    }
}

@Composable
private fun AgentServiceRow(
    svc: AgentServiceInfo,
    busy: Boolean,
    onAction: (name: String, action: String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = "${svc.name} — ${if (svc.active) "активен" else "остановлен"}",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = if (svc.active) MaterialTheme.colorScheme.onSurface else TurnplusColors.terminalRed,
        )
        val details = buildString {
            if (svc.version.isNotBlank()) append("v${svc.version}")
            if (svc.active && svc.uptimeSec > 0L) {
                if (isNotEmpty()) append(" · ")
                append("аптайм ${formatAgentUptime(svc.uptimeSec)}")
            }
            if (svc.active && svc.memBytes > 0L) {
                if (isNotEmpty()) append(" · ")
                append("RAM ${svc.memBytes / (1024 * 1024)} МБ")
            }
            if (isNotEmpty()) append(" · ")
            append(if (svc.enabled) "автозапуск вкл" else "автозапуск выкл")
        }
        Text(
            text = details,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            IconButton(onClick = { onAction(svc.name, "restart") }, enabled = !busy) {
                Icon(Icons.Outlined.Refresh, contentDescription = "Перезапустить ${svc.name}", modifier = Modifier.size(20.dp))
            }
            if (svc.active) {
                IconButton(onClick = { onAction(svc.name, "stop") }, enabled = !busy) {
                    Icon(Icons.Outlined.Stop, contentDescription = "Остановить ${svc.name}", modifier = Modifier.size(20.dp))
                }
            } else {
                IconButton(onClick = { onAction(svc.name, "start") }, enabled = !busy) {
                    Icon(Icons.Outlined.PlayArrow, contentDescription = "Запустить ${svc.name}", modifier = Modifier.size(20.dp))
                }
            }
            if (svc.enabled) {
                IconButton(onClick = { onAction(svc.name, "disable") }, enabled = !busy) {
                    Icon(
                        Icons.Outlined.PowerSettingsNew,
                        contentDescription = "Выключить автозапуск ${svc.name}",
                        modifier = Modifier.size(20.dp),
                        tint = TurnplusColors.terminalBlue,
                    )
                }
            } else {
                IconButton(onClick = { onAction(svc.name, "enable") }, enabled = !busy) {
                    Icon(
                        Icons.Outlined.PowerSettingsNew,
                        contentDescription = "Включить автозапуск ${svc.name}",
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** Строка индикации фоновой задачи агента: «Задача: install reality · выполняется». */
@Composable
internal fun AgentTaskRow(task: AgentTaskInfo) {
    val running = task.state.equals("running", ignoreCase = true) ||
        task.state.equals("in_progress", ignoreCase = true)
    val failed = task.state.equals("failed", ignoreCase = true) ||
        task.state.equals("error", ignoreCase = true)
    val tint = when {
        failed -> TurnplusColors.terminalRed
        running -> TurnplusColors.terminalBlue
        else -> TurnplusColors.terminalGreen
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (running) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(6.dp))
            }
            val target = if (task.target.isNotBlank()) " ${task.target}" else ""
            Text(
                text = "Задача: ${task.kind.ifBlank { "операция" }}$target · ${agentTaskStateLabel(task.state)}",
                style = MaterialTheme.typography.bodySmall,
                color = tint,
                fontWeight = FontWeight.Medium,
            )
        }
        if (task.detail.isNotBlank()) {
            Text(
                text = task.detail,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------
// REALITY (VLESS)
// ---------------------------------------------------------------------------------------------

/** Сколько кандидатов SNI показывать списком в карточке. */
private const val SNI_CANDIDATE_ROWS = 10

/**
 * Карточка «REALITY (VLESS)»: SNI, публичный ключ, Short ID, автоподбор SNI по TLS-пробам,
 * кликабельные кандидаты из белого списка Cheburcheck (тап — применить через агента),
 * проверка «не режется ли SNI ТСПУ» с телефона, ручное применение SNI и копирование
 * готовой ссылки vless:// из единых доступов.
 */
@Composable
internal fun AgentRealityCard(
    reality: AgentRealityInfo,
    probes: List<AgentSniProbe>,
    candidates: List<AgentSniCandidate>,
    phoneProbe: SniPhoneProbeResult?,
    phoneProbeBusy: Boolean,
    manualSni: String,
    onManualSniChange: (String) -> Unit,
    busy: Boolean,
    onRotate: () -> Unit,
    onApplySni: () -> Unit,
    onSelectCandidate: (host: String) -> Unit,
    onProbeFromPhone: () -> Unit,
    onCopyVless: () -> Unit,
) {
    DeployCard("Reality (VLESS)") {
        Text(
            text = "SNI: ${reality.sni.ifBlank { "не задан" }}",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
        )
        Text(
            text = "Публичный ключ: ${shortenRealityKey(reality.publicKey)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = "Short ID: ${reality.shortId.ifBlank { "—" }}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = buildString {
                append("Порт: ${reality.port}")
                append(" · Пользователей: ${reality.usersCount}")
                if (reality.version.isNotBlank()) append(" · v${reality.version}")
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!reality.active) {
            Text(
                text = "Reality-модуль остановлен — запустите sing-box в карточке «СЛУЖБЫ».",
                style = MaterialTheme.typography.bodySmall,
                color = TurnplusColors.terminalRed,
            )
        }
        if (!reality.configOk) {
            Text(
                text = "Конфиг Reality не прошёл проверку — подберите SNI заново.",
                style = MaterialTheme.typography.bodySmall,
                color = TurnplusColors.terminalRed,
            )
        }

        OutlinedButton(
            onClick = onRotate,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
        ) {
            Icon(Icons.Outlined.Tune, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("Подобрать лучший SNI", maxLines = 1)
        }

        OutlinedButton(
            onClick = onProbeFromPhone,
            enabled = !busy && !phoneProbeBusy && reality.sni.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
        ) {
            if (phoneProbeBusy) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            } else {
                Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
            }
            Spacer(Modifier.width(6.dp))
            Text(
                if (phoneProbeBusy) "Проверяем SNI с телефона…" else "Проверить SNI с телефона",
                maxLines = 1,
            )
        }

        phoneProbe?.let { probe ->
            val (label, tint) = phoneProbeLabel(probe)
            Text(
                text = "С телефона (${probe.networkType}): $label",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = tint,
            )
            if (probe.bytes > 0 || probe.httpStatus > 0 || probe.error.isNotBlank()) {
                Text(
                    text = "получено ${probe.bytes} байт за ${probe.elapsedMs} мс · HTTP ${probe.httpStatus}" +
                        (probe.error.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = manualSni,
                onValueChange = onManualSniChange,
                label = { Text("SNI вручную") },
                placeholder = { Text("google.com") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            OutlinedButton(
                onClick = onApplySni,
                enabled = !busy && manualSni.isNotBlank(),
                shape = RoundedCornerShape(10.dp),
            ) { Text("Применить SNI", maxLines = 1) }
        }

        if (probes.isNotEmpty()) {
            Text(
                text = "Пропингованные кандидаты (тап — применить):",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val sorted = probes.sortedBy { if (it.error.isNotBlank()) Int.MAX_VALUE else it.rttMs }
            sorted.take(SNI_CANDIDATE_ROWS).forEach { probe ->
                AgentSniCandidateRow(
                    text = formatAgentProbe(probe),
                    pool = probe.pool,
                    selected = probe.error.isBlank() && probe.host.equals(reality.sni, ignoreCase = true),
                    enabled = !busy,
                    onClick = { onSelectCandidate(probe.host) },
                )
            }
            if (sorted.size > SNI_CANDIDATE_ROWS) {
                Text(
                    text = "… и ещё ${sorted.size - SNI_CANDIDATE_ROWS} ниже по списку",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else if (candidates.isNotEmpty()) {
            Text(
                text = "Кандидаты SNI из белого списка (тап — применить):",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            candidates.take(SNI_CANDIDATE_ROWS).forEach { candidate ->
                AgentSniCandidateRow(
                    text = candidate.host,
                    pool = candidate.pool,
                    selected = candidate.host.equals(reality.sni, ignoreCase = true),
                    enabled = !busy,
                    onClick = { onSelectCandidate(candidate.host) },
                )
            }
            if (candidates.size > SNI_CANDIDATE_ROWS) {
                Text(
                    text = "… и ещё ${candidates.size - SNI_CANDIDATE_ROWS}: полный список — через «Подобрать лучший SNI» или поле выше",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        OutlinedButton(
            onClick = onCopyVless,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
        ) {
            Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("Скопировать vless://", maxLines = 1)
        }
    }
}

/** Строка кандидата SNI: кликабельная, с меткой пула (global/ru) и подсветкой применённого. */
@Composable
private fun AgentSniCandidateRow(
    text: String,
    pool: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer
        else MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (selected) "✓ $text" else text,
                style = MaterialTheme.typography.bodySmall,
                color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer
                else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (pool.isNotBlank()) {
                Spacer(Modifier.width(6.dp))
                Text(
                    text = pool,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Человекочитаемый вердикт телефонного зонда SNI + цвет. */
private fun phoneProbeLabel(probe: SniPhoneProbeResult): Pair<String, Color> = when (probe.verdict) {
    SniPhoneVerdict.PASS -> "ок — прямое соединение не режется" to TurnplusColors.terminalGreen
    SniPhoneVerdict.THROTTLED -> "РЕЖЕТСЯ ТСПУ (обрыв после ${probe.bytes} байт)" to TurnplusColors.terminalRed
    SniPhoneVerdict.INCONCLUSIVE_SMALL -> "малый ответ — ни доказал, ни опроверг" to TurnplusColors.terminalBlue
    SniPhoneVerdict.UNREACHABLE -> "недоступен: TLS/HTTP не поднялся" to TurnplusColors.terminalRed
    SniPhoneVerdict.NO_NETWORK -> "нет сети либо глушится весь канал" to TurnplusColors.terminalBlue
}

// ---------------------------------------------------------------------------------------------
// ОБНОВЛЕНИЯ
// ---------------------------------------------------------------------------------------------

/** Карточка «ОБНОВЛЕНИЯ»: версии компонентов, проверка и запуск обновления на каждом таргете. */
@Composable
internal fun AgentUpdatesCard(
    updates: AgentUpdatesInfo?,
    busy: Boolean,
    onCheck: () -> Unit,
    onUpdate: (target: String) -> Unit,
) {
    DeployCard("Обновления") {
        if (updates == null) {
            Text(
                text = "Нажмите «Проверить», чтобы узнать доступные обновления компонентов.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (updates.targets.isEmpty()) {
            Text(
                text = "Агент не сообщил список обновляемых компонентов.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            updates.targets.forEach { (target, ver) ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = target,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = if (ver.updateAvailable) {
                                "v${ver.installed.ifBlank { "?" }} (доступна v${ver.latest.ifBlank { "?" }})"
                            } else {
                                "v${ver.installed.ifBlank { "?" }} (обновлений нет)"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (ver.updateAvailable) TurnplusColors.terminalBlue
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (ver.updateAvailable) {
                        OutlinedButton(
                            onClick = { onUpdate(target) },
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Icon(Icons.Outlined.SystemUpdateAlt, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Обновить")
                        }
                    }
                }
            }
            updates.task?.let { task ->
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                AgentTaskRow(task)
            }
        }

        OutlinedButton(
            onClick = onCheck,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
        ) {
            Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("Проверить обновления", maxLines = 1)
        }
    }
}

// ---------------------------------------------------------------------------------------------
// ЕДИНЫЕ ДОСТУПЫ
// ---------------------------------------------------------------------------------------------

/**
 * Карточка «ЕДИНЫЕ ДОСТУПЫ»: список доступов агента (TURNPLUS-пароль + Reality-UUID),
 * копирование обеих ссылок одной кнопкой, импорт в клиент, отключение и удаление.
 */
@Composable
internal fun AgentUnifiedAccessCard(
    accesses: List<UnifiedAccessItem>,
    busy: Boolean,
    canToggle: (UnifiedAccessItem) -> Boolean,
    onCopyLinks: (UnifiedAccessItem) -> Unit,
    onAddToClient: (UnifiedAccessItem) -> Unit,
    onToggle: (UnifiedAccessItem) -> Unit,
    onDelete: (UnifiedAccessItem) -> Unit,
    onCreate: () -> Unit,
) {
    DeployCard("Единые доступы") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Выдано · ${accesses.size}",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = onCreate,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                shape = RoundedCornerShape(10.dp),
            ) {
                Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Выдать")
            }
        }

        if (accesses.isEmpty()) {
            Text(
                text = "Доступов пока нет. Нажмите «Выдать», чтобы создать общий доступ TURNPLUS + Reality.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            val dateFmt = remember { SimpleDateFormat("dd.MM.yy", Locale.getDefault()) }
            accesses.forEach { item ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = item.label.ifBlank { "Доступ" },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val expiry = if (item.expiresAt > 0L) {
                            "до ${dateFmt.format(Date(item.expiresAt * 1000))}"
                        } else {
                            "бессрочно"
                        }
                        val parts = buildList {
                            if (item.turnplus) add("TURNPLUS")
                            if (item.reality) add("Reality")
                        }.joinToString(" + ")
                        Text(
                            text = if (parts.isEmpty()) expiry else "$expiry · $parts",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            OutlinedButton(
                                onClick = { onCopyLinks(item) },
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Ссылки")
                            }
                            OutlinedButton(
                                onClick = { onAddToClient(item) },
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Icon(Icons.Outlined.Link, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("В клиент")
                            }
                            if (canToggle(item)) {
                                OutlinedButton(
                                    onClick = { onToggle(item) },
                                    enabled = !busy,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    shape = RoundedCornerShape(10.dp),
                                ) { Text("Откл") }
                            }
                            IconButton(onClick = { onDelete(item) }, enabled = !busy) {
                                Icon(
                                    Icons.Outlined.DeleteOutline,
                                    contentDescription = "Удалить доступ",
                                    tint = TurnplusColors.terminalRed,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Диалог создания единого доступа: только имя/заметка и срок (без физических лимитов устройств). */
@Composable
internal fun AgentCreateAccessDialog(
    busy: Boolean,
    onDismiss: () -> Unit,
    onCreate: (label: String, days: Int) -> Unit,
) {
    var label by remember { mutableStateOf("") }
    var days by remember { mutableStateOf("30") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Выдать новый доступ") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("Имя / заметка") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = days,
                    onValueChange = { days = it.filter(Char::isDigit) },
                    label = { Text("Дней") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "Доступ единый: TURNPLUS + Reality, без ограничения числа устройств.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onCreate(label.trim(), days.toIntOrNull()?.coerceIn(1, 3650) ?: 30)
                },
                enabled = !busy,
            ) { Text("Создать") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        },
    )
}

/** Диалог-результат создания доступа: обе ссылки с отдельными и общей кнопкой копирования. */
@Composable
internal fun AgentCreatedAccessDialog(
    item: UnifiedAccessItem,
    onCopy: (text: String, message: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val both = buildList {
        if (item.wdttUri.isNotBlank()) add(item.wdttUri)
        if (item.vlessUri.isNotBlank()) add(item.vlessUri)
    }.joinToString("\n")
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Доступ создан") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Доступ «${item.label.ifBlank { "Без имени" }}» готов. Скопируйте ссылки для клиента.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (item.wdttUri.isNotBlank()) {
                    Text("qwdtt://", style = MaterialTheme.typography.labelMedium)
                    Text(
                        text = item.wdttUri,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    OutlinedButton(
                        onClick = { onCopy(item.wdttUri, "Ссылка qwdtt:// скопирована") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Копировать qwdtt://")
                    }
                }
                if (item.vlessUri.isNotBlank()) {
                    Text("vless://", style = MaterialTheme.typography.labelMedium)
                    Text(
                        text = item.vlessUri,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    OutlinedButton(
                        onClick = { onCopy(item.vlessUri, "Ссылка vless:// скопирована") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Копировать vless://")
                    }
                }
                if (both.isNotBlank()) {
                    Button(
                        onClick = { onCopy(both, "Ссылки скопированы") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                    ) { Text("Скопировать обе") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Готово") }
        },
    )
}

// ---------------------------------------------------------------------------------------------
// Помощники форматирования (локальные, чтобы не тянуть зависимости из DeployScreen.kt)
// ---------------------------------------------------------------------------------------------

internal fun agentTaskStateLabel(state: String): String = when (state.trim().lowercase()) {
    "running", "in_progress" -> "выполняется"
    "failed", "error" -> "ошибка"
    "rolled_back" -> "откачено обратно"
    "done", "ok", "success", "completed" -> "завершено"
    else -> state.ifBlank { "—" }
}

private fun formatAgentUptime(sec: Long): String {
    val d = sec / 86400
    val h = (sec % 86400) / 3600
    val m = (sec % 3600) / 60
    return buildString {
        if (d > 0) append("${d}д ")
        if (h > 0 || d > 0) append("${h}ч ")
        append("${m}м")
    }
}

/** Обрезка публичного ключа Reality: полный ключ не нужен в списке, но нужен в ссылке vless. */
private fun shortenRealityKey(key: String): String =
    if (key.length <= 20) key.ifBlank { "—" } else key.take(16) + "…"

/** Строка зонда SNI: «dl.google.com · 41 мс · TLS 1.3 · h2». */
private fun formatAgentProbe(probe: AgentSniProbe): String = buildString {
    append(probe.host.ifBlank { "?" })
    if (probe.error.isNotBlank()) {
        append(" · ")
        append(probe.error)
        return@buildString
    }
    append(" · ${probe.rttMs} мс")
    if (probe.tls13) append(" · TLS 1.3")
    if (probe.h2) append(" · h2")
    if (probe.x25519) append(" · x25519")
}
