// TURNPLUS Client — UI: главный экран (вкладка «Подключение»).
// Сверху — статусная карточка с бейджем активного движка (WDTT / sing-box),
// живым uptime сессии и компактной статистикой; ниже — фильтр по подписке
// (чипы «Все» + подписки) и список серверов активного режима с группировкой
// «Ручные»/подписки. Смена сервера запрещена при активном туннеле, а после
// явного отключения «Подключить» на 2 секунды блокируется (ui.disconnectAtMs).
@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)

package com.turnplus.app.ui.home

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.turnplus.app.deploy.ManagedServersStore
import com.turnplus.app.servers.GeoIpResolver
import com.turnplus.app.servers.ServerRegistry
import com.turnplus.app.settings.AppSettings
import com.turnplus.app.subscription.SubscriptionRepository
import com.turnplus.app.subscription.normalizeVkHashes
import com.turnplus.app.tunnel.ConnectionManager
import com.turnplus.app.tunnel.TunnelService
import com.turnplus.app.ui.diagnostics.DiagnosticReportDialog
import com.turnplus.app.ui.theme.TurnplusColors
import com.turnplus.app.vk.VkCallPoolLogic
import com.turnplus.app.vk.VkCallPoolStore
import com.turnplus.app.vk.VkPoolState
import com.turnplus.core.engine.EngineState
import com.turnplus.core.model.AppMode
import com.turnplus.core.model.ProxyProtocol
import com.turnplus.core.model.ServerEntry
import com.turnplus.core.model.WdttServer
import com.turnplus.core.model.formatServerTitle
import com.turnplus.core.model.hasLeadingFlagEmoji
import com.turnplus.core.subscription.Subscription
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
fun HomeScreen(
    context: Context,
    onVpnPermissionNeeded: () -> Unit,
    onOpenDiagnostics: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onOpenSubscriptions: () -> Unit = {},
    onOpenDeploy: () -> Unit = {},
    onOpenVkCalls: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val settings = remember(context) { AppSettings(context) }
    val registry = remember(context) { ServerRegistry(context) }
    val subscriptionRepo = remember(context) { SubscriptionRepository(context) }
    val vkPoolStore = remember(context) { VkCallPoolStore(context) }
    val vkPoolState by remember(vkPoolStore) { vkPoolStore.state }
        .collectAsStateWithLifecycle(initialValue = VkPoolState())

    val ui by ConnectionManager.uiState.collectAsStateWithLifecycle()
    val engineState = ui.engineState
    val stats = ui.stats

    val mode by remember(settings) { settings.appMode() }
        .collectAsStateWithLifecycle(initialValue = ui.mode)
    val selectedWdttId by remember(settings) { settings.selectedWdttServerId() }
        .collectAsStateWithLifecycle(initialValue = "")
    val selectedProxyId by remember(settings) { settings.selectedProxyServerId() }
        .collectAsStateWithLifecycle(initialValue = "")
    val globalVkHashes by remember(settings) { settings.globalVkHashes() }
        .collectAsStateWithLifecycle(initialValue = "")
    val managedStore = remember(context) { ManagedServersStore(context) }
    val managedServers by produceState(initialValue = emptyList<com.turnplus.app.deploy.ManagedVpsServer>(), managedStore) {
        managedStore.servers().collect { value = it }
    }

    val allServers by produceState(initialValue = emptyList<ServerEntry>(), registry) {
        registry.servers().collect { value = it }
    }
    // Подписки держим списком (порядок репозитория = порядок чипов фильтра);
    // имена — для групповых подписей и чипов.
    val subscriptions by produceState(initialValue = emptyList<Subscription>(), subscriptionRepo) {
        subscriptionRepo.subscriptions().collect { value = it }
    }
    val subscriptionNames = remember(subscriptions) { subscriptions.associate { it.id to it.name } }

    var testing by remember { mutableStateOf(false) }
    var autoSelecting by remember { mutableStateOf(false) }
    var serverHint by remember { mutableStateOf<String?>(null) }
    var editingWdtt by remember { mutableStateOf<WdttServer?>(null) }
    var showErrorReportDialog by remember { mutableStateOf(false) }
    // Ручной сервер, для которого открыт диалог удаления (долгое нажатие на карточке).
    var deletingServer by remember { mutableStateOf<ServerEntry?>(null) }
    // Фильтр серверов по активной подписке: FILTER_ALL или id подписки.
    // rememberSaveable переживает поворот экрана; кроме того, выбор сохраняется
    // в AppSettings и восстанавливается при новом запуске приложения.
    var subscriptionFilter by rememberSaveable { mutableStateOf(FILTER_ALL) }

    // Единая точка смены фильтра: локальное состояние + запись в настройки.
    fun applySubscriptionFilter(value: String) {
        subscriptionFilter = value
        scope.launch { settings.setSelectedSubscriptionFilter(value) }
    }

    // Восстановление сохранённого фильтра при старте экрана.
    LaunchedEffect(Unit) {
        val saved = settings.selectedSubscriptionFilter().first()
        if (saved.isNotBlank() && saved != subscriptionFilter) subscriptionFilter = saved
    }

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

    // ─── Uptime сессии: считаем от process-level метки connectedAtMs из UiState, ───
    // чтобы длительность не обнулялась при уходе с вкладки/пересоздании экрана.
    val isTunnelConnected = engineState is EngineState.Connected
    val connectedAtMs = ui.connectedAtMs
    val uptimeText by produceState<String?>(initialValue = null, connectedAtMs, isTunnelConnected) {
        val startedAt = connectedAtMs
        if (startedAt == null || !isTunnelConnected) {
            // Не Connected (Idle/Connecting/Failed/Stopped) — длительность не показываем.
            value = null
        } else {
            while (true) {
                val elapsedSeconds = ((System.currentTimeMillis() - startedAt) / 1_000L).coerceAtLeast(0L)
                value = formatUptime(elapsedSeconds)
                delay(UPTIME_TICK_MS)
            }
        }
    }

    // ─── КД на «Подключить» после явного отключения: ui.disconnectAtMs + 2 секунды. ───
    // Остаток пересчитывается только пока он положителен (тик 250 мс), затем тикер засыпает.
    val disconnectAtMs = ui.disconnectAtMs
    val cooldownLeftMs by produceState(
        initialValue = disconnectCooldownLeftMs(disconnectAtMs),
        disconnectAtMs,
    ) {
        var left = disconnectCooldownLeftMs(disconnectAtMs)
        while (left > 0L) {
            value = left
            delay(COOLDOWN_TICK_MS)
            left = disconnectCooldownLeftMs(disconnectAtMs)
        }
        value = 0L
    }
    // КД относится только к «Подключить»: «Отключить»/«Отменить подключение» всегда доступны.
    val connectOnCooldown = cooldownLeftMs > 0L && !isOn

    // Показываем переключатель режима только если есть серверы обоих типов (WDTT и Universal).
    val hasWdtt = remember(allServers) { allServers.any { it is ServerEntry.Wdtt } }
    val hasUniversal = remember(allServers) { allServers.any { it is ServerEntry.Universal } }
    val showModeSwitcher = hasWdtt && hasUniversal

    LaunchedEffect(hasWdtt, hasUniversal, mode) {
        if (hasWdtt && !hasUniversal && mode != AppMode.WDTT) {
            settings.setAppMode(AppMode.WDTT)
        } else if (!hasWdtt && hasUniversal && mode != AppMode.UNIVERSAL) {
            settings.setAppMode(AppMode.UNIVERSAL)
        }
    }

    // На Главной показываем серверы активного режима подключения.
    val visibleServers = remember(allServers, mode) {
        when (mode) {
            AppMode.WDTT -> allServers.filterIsInstance<ServerEntry.Wdtt>()
            AppMode.UNIVERSAL -> allServers.filterIsInstance<ServerEntry.Universal>()
        }
    }
    val activeSelectedId = if (mode == AppMode.WDTT) selectedWdttId else selectedProxyId
    val manualServers = remember(visibleServers) { visibleServers.filter { it.subscriptionId == null } }
    val bySubscription = remember(visibleServers) {
        visibleServers.filter { it.subscriptionId != null }.groupBy { it.subscriptionId!! }
    }
    val selectedEntry = remember(visibleServers, allServers, activeSelectedId, ui.selectedServerName) {
        visibleServers.firstOrNull { it.id == activeSelectedId }
            ?: allServers.firstOrNull { it.displayName == ui.selectedServerName }
    }

    // ─── Фильтр серверов по активной подписке ───
    // id подписок, у которых есть серверы текущего режима (в порядке списка серверов).
    val subscriptionIdsWithServers = remember(visibleServers) {
        visibleServers.mapNotNull { it.subscriptionId }.distinct()
    }
    // Чипы показываем только для подписок с серверами режима; порядок — как в репозитории.
    // «Осиротевшие» id (серверы есть, подписки в репо уже нет) добавляем в конец с fallback-именем.
    val filterableSubscriptionIds = remember(subscriptions, subscriptionIdsWithServers) {
        if (subscriptionIdsWithServers.isEmpty()) {
            emptyList<String>()
        } else {
            val knownIds = subscriptions.map { it.id }
            knownIds.filter { it in subscriptionIdsWithServers } +
                subscriptionIdsWithServers.filterNot { it in knownIds }
        }
    }
    // «Все» — видим все серверы режима, иначе — только серверы выбранной подписки.
    val filteredServers = remember(visibleServers, subscriptionFilter) {
        if (subscriptionFilter == FILTER_ALL) visibleServers
        else visibleServers.filter { it.subscriptionId == subscriptionFilter }
    }
    // Выбранная подписка исчезла из репозитория (удалена) — сбрасываем фильтр на «Все».
    LaunchedEffect(subscriptions, subscriptionFilter) {
        if (subscriptionFilter != FILTER_ALL && subscriptions.none { it.id == subscriptionFilter }) {
            applySubscriptionFilter(FILTER_ALL)
        }
    }
    // Имя подписки для чипов и групп: из репозитория, иначе короткий технический fallback.
    fun subscriptionDisplayName(id: String): String =
        subscriptionNames[id]?.takeIf { it.isNotBlank() } ?: "Подписка ${id.take(8)}"

    // Автоматически определяем и кэшируем код страны для серверов без флага.
    val missingCountryKey = remember(allServers) {
        allServers.filter { it.countryCode.isBlank() && !hasLeadingFlagEmoji(it.displayName) }
            .joinToString(",") { it.id }
    }
    LaunchedEffect(missingCountryKey) {
        val pending = allServers.filter { it.countryCode.isBlank() && !hasLeadingFlagEmoji(it.displayName) }
        if (pending.isEmpty()) return@LaunchedEffect
        val resolved = coroutineScope {
            pending.chunked(6).flatMap { batch ->
                batch.map { entry ->
                    async {
                        val host = when (entry) {
                            is ServerEntry.Wdtt -> entry.server.peer
                            is ServerEntry.Universal -> entry.server.host
                        }
                        val cc = GeoIpResolver.resolveCountryCode(host)
                        if (cc.isNotEmpty()) entry.id to cc else null
                    }
                }.awaitAll().filterNotNull()
            }.toMap()
        }
        if (resolved.isNotEmpty()) {
            registry.updateCountryCodes(resolved)
        }
    }

    fun selectServer(entry: ServerEntry) {
        // При активном туннеле сервер не меняем: иначе «Отключить» уйдёт не на тот сервер,
        // а движок продолжит работать со старым. Пользователю показываем подсказку.
        if (isOn) {
            serverHint = "Отключите туннель, чтобы сменить сервер"
            return
        }
        scope.launch {
            when (entry) {
                is ServerEntry.Wdtt -> settings.setSelectedWdttServerId(entry.id)
                is ServerEntry.Universal -> settings.setSelectedProxyServerId(entry.id)
            }
        }
    }

    // Долгое нажатие на карточке РУЧНОГО сервера: подтверждение и удаление из реестра.
    // Ручные записи (subscriptionId == null) больше нигде не управляются — это
    // единственная точка удаления «призраков», оставшихся после чистки подписок.
    fun requestDeleteManualServer(entry: ServerEntry) {
        if (isOn) {
            serverHint = "Отключите туннель, чтобы удалить сервер"
            return
        }
        deletingServer = entry
    }

    fun confirmDeleteManualServer(entry: ServerEntry) {
        deletingServer = null
        scope.launch {
            when (entry) {
                is ServerEntry.Wdtt -> {
                    registry.removeWdttServer(entry.id)
                    if (activeSelectedId == entry.id) settings.setSelectedWdttServerId("")
                }
                is ServerEntry.Universal -> {
                    registry.removeProxyServer(entry.id)
                    if (activeSelectedId == entry.id) settings.setSelectedProxyServerId("")
                }
            }
            serverHint = "Сервер «${entry.displayName}» удалён"
        }
    }

    fun runQuickTest() {
        if (testing) return
        testing = true
        serverHint = "Проверка серверов…"
        scope.launch {
            try {
                val results = ConnectionManager.testAll(context)
                serverHint = "Проверено: ${results.size}"
            } finally {
                testing = false
            }
        }
    }

    fun runAutoSelectBest() {
        if (autoSelecting || testing) return
        autoSelecting = true
        scope.launch {
            try {
                val bestId = ConnectionManager.autoSelectBest(context)
                if (bestId == null) {
                    serverHint = "Сначала выполните тест серверов"
                } else {
                    val best = registry.byId(bestId)
                    serverHint = "Выбран лучший: ${best?.displayName ?: bestId}"
                }
            } finally {
                autoSelecting = false
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ─── Самый верх: шапка + переключатель режима подключения ───
            item(key = "header") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(statusColor),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = "TURNPLUS",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = onOpenDeploy) {
                            Icon(
                                imageVector = Icons.Outlined.CloudUpload,
                                contentDescription = "Свой сервер",
                            )
                        }
                        IconButton(onClick = onOpenDiagnostics) {
                            Icon(
                                imageVector = Icons.Outlined.Speed,
                                contentDescription = "Диагностика",
                            )
                        }
                        IconButton(onClick = onOpenSettings) {
                            Icon(
                                imageVector = Icons.Outlined.Settings,
                                contentDescription = "Настройки",
                            )
                        }
                    }

                    if (showModeSwitcher) {
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            SegmentedButton(
                                selected = mode == AppMode.WDTT,
                                onClick = {
                                    if (mode != AppMode.WDTT) {
                                        scope.launch { settings.setAppMode(AppMode.WDTT) }
                                    }
                                },
                                shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                            ) { Text("WDTT", maxLines = 1, softWrap = false) }
                            SegmentedButton(
                                selected = mode == AppMode.UNIVERSAL,
                                onClick = {
                                    if (mode != AppMode.UNIVERSAL) {
                                        scope.launch { settings.setAppMode(AppMode.UNIVERSAL) }
                                    }
                                },
                                shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                            ) { Text("sing-box", maxLines = 1, softWrap = false) }
                        }
                    }
                }
            }

            // ─── Карточка состояния и статистики ───
            item(key = "status_card") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (isOn) statusColor.copy(alpha = 0.45f) else MaterialTheme.colorScheme.outlineVariant,
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = statusText,
                                        style = MaterialTheme.typography.titleLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = statusColor,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    // Компактный бейдж: какой движок сейчас активен (WDTT / sing-box).
                                    EngineModeBadge(mode)
                                }
                                Text(
                                    text = selectedEntry?.let {
                                        formatServerTitle(it.displayName, it.countryCode, it.id)
                                    } ?: ui.selectedServerName.ifBlank { "Сервер не выбран" },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            ui.latencyMs?.let { ms ->
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                ) {
                                    Text(
                                        text = "$ms мс",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = latencyColor(ms),
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    )
                                }
                            }
                        }

                        if (engineState is EngineState.Connecting && engineState.step.isNotBlank()) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                )
                                Text(
                                    text = engineState.step,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TurnplusColors.terminalBlue,
                                )
                            }
                        }

                        if (engineState is EngineState.Failed && engineState.message.isNotBlank()) {
                            Text(
                                text = engineState.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = TurnplusColors.terminalRed,
                            )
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
                                    Text("Диагностика", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                                }
                                OutlinedButton(
                                    onClick = { showErrorReportDialog = true },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                ) {
                                    Icon(Icons.Outlined.BugReport, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Отчёт", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                                }
                            }
                        }

                        val activeWdtt = (visibleServers.firstOrNull { it.id == activeSelectedId } as? ServerEntry.Wdtt)?.server
                        val activeHasManagedHash = activeWdtt != null && managedServers.any {
                            (it.clientServerId == activeWdtt.id || it.host.equals(activeWdtt.peer.substringBefore(':'), ignoreCase = true)) &&
                                normalizeVkHashes(it.vkHashes).isNotBlank()
                        }
                        val poolReadyHashes = if (vkPoolState.usePoolInTurnplus) {
                            VkCallPoolLogic.selectHashesForSession(vkPoolState.calls)
                        } else {
                            emptyList()
                        }
                        if (mode == AppMode.WDTT && vkPoolState.usePoolInTurnplus && vkPoolState.calls.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onOpenVkCalls() }
                                    .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (vkPoolState.availableCount > 0) TurnplusColors.terminalGreen
                                            else TurnplusColors.terminalRed,
                                        ),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = "Мои звонки: доступно ${vkPoolState.availableCount} из ${vkPoolState.totalCount}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = "Пул →",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TurnplusColors.terminalBlue,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                        if (mode == AppMode.WDTT &&
                            activeWdtt != null &&
                            poolReadyHashes.isEmpty() &&
                            normalizeVkHashes(activeWdtt.vkHashes).isBlank() &&
                            normalizeVkHashes(globalVkHashes).isBlank() &&
                            !activeHasManagedHash
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = onOpenVkCalls,
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                ) {
                                    Text("Мои звонки", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                                }
                                OutlinedButton(
                                    onClick = { editingWdtt = activeWdtt },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                ) {
                                    Icon(Icons.Outlined.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Указать вручную", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                                }
                            }
                        }

                        if (stats != null || isOn) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                // «Воркеры» осмысленны только для WDTT: в Universal показываем
                                // только трафик (непонятный тайл «Соединения» убран).
                                if (mode == AppMode.WDTT) {
                                    StatTile(
                                        label = "Воркеры",
                                        value = stats?.activeWorkers?.toString() ?: "—",
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                StatTile(
                                    label = "Принято",
                                    value = stats?.let { formatMb(it.downMb) } ?: "—",
                                    modifier = Modifier.weight(1f),
                                )
                                StatTile(
                                    label = "Отправлено",
                                    value = stats?.let { formatMb(it.upMb) } ?: "—",
                                    modifier = Modifier.weight(1f),
                                )
                                // Длительность сессии — только в Connected (в Connecting сессии ещё нет).
                                if (isTunnelConnected) {
                                    uptimeText?.let { uptime ->
                                        StatTile(
                                            label = "Длительность",
                                            value = uptime,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // ─── Заголовок секции серверов ───
            item(key = "servers_header") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            // Счётчик показывает число серверов после фильтра по подписке.
                            text = "Серверы · ${filteredServers.size}",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f),
                        )
                        if (testing) {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .padding(horizontal = 10.dp)
                                    .size(18.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            IconButton(
                                onClick = { runQuickTest() },
                                enabled = visibleServers.isNotEmpty(),
                            ) {
                                Icon(Icons.Outlined.Speed, contentDescription = "Проверить все")
                            }
                        }
                        if (autoSelecting) {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .padding(horizontal = 10.dp)
                                    .size(18.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            IconButton(
                                onClick = { runAutoSelectBest() },
                                enabled = visibleServers.isNotEmpty(),
                            ) {
                                Icon(Icons.Outlined.Bolt, contentDescription = "Лучший сервер")
                            }
                        }
                    }
                    serverHint?.let { msg ->
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // ─── Чипы фильтра по подписке (между заголовком «Серверы» и списком) ───
            // Показываем только если есть хотя бы одна подписка с серверами текущего режима;
            // при нуле подписок секция выглядит как раньше (без фильтра).
            if (visibleServers.isNotEmpty() && filterableSubscriptionIds.isNotEmpty()) {
                item(key = "subscription_filter") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(
                            selected = subscriptionFilter == FILTER_ALL,
                            onClick = { applySubscriptionFilter(FILTER_ALL) },
                            label = { Text("Все", maxLines = 1) },
                        )
                        filterableSubscriptionIds.forEach { subscriptionId ->
                            FilterChip(
                                selected = subscriptionFilter == subscriptionId,
                                onClick = { applySubscriptionFilter(subscriptionId) },
                                label = {
                                    Text(
                                        text = subscriptionDisplayName(subscriptionId),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 180.dp),
                                    )
                                },
                            )
                        }
                    }
                }
            }

            // ─── Пустое состояние / список серверов на Главной ───
            when {
                visibleServers.isEmpty() -> {
                    item(key = "servers_empty") {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surface,
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                val modeLabel = if (mode == AppMode.WDTT) "WDTT" else "sing-box"
                                Text(
                                    text = if (allServers.isEmpty()) {
                                        "Серверов пока нет. Добавьте подписку, чтобы начать работу."
                                    } else {
                                        "Нет серверов для режима $modeLabel."
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    // Вкладка подписок теперь называется «Меню».
                                    OutlinedButton(onClick = onOpenSubscriptions) {
                                        Text("Меню")
                                    }
                                    OutlinedButton(onClick = onOpenDeploy) {
                                        Text("Свой VPS")
                                    }
                                }
                            }
                        }
                    }
                }

                // Выбрана подписка, у которой нет серверов текущего режима
                // (например, после переключения WDTT ↔ sing-box).
                filteredServers.isEmpty() -> {
                    item(key = "filter_empty") {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surface,
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                val modeLabel = if (mode == AppMode.WDTT) "WDTT" else "sing-box"
                                Text(
                                    text = "В этой подписке нет серверов для режима $modeLabel.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                OutlinedButton(onClick = { applySubscriptionFilter(FILTER_ALL) }) {
                                    Text("Другая подписка")
                                }
                            }
                        }
                    }
                }

                // Фильтр по одной подписке: прежние карточки, групповая подпись не нужна.
                subscriptionFilter != FILTER_ALL -> {
                    items(filteredServers, key = { it.id }) { entry ->
                        CompactServerCard(
                            entry = entry,
                            selected = entry.id == activeSelectedId,
                            onClick = { selectServer(entry) },
                            onEditWdtt = if (entry is ServerEntry.Wdtt) {
                                { editingWdtt = entry.server }
                            } else null,
                        )
                    }
                }

                // «Все»: прежнее поведение — группы «Ручные» и по подпискам.
                else -> {
                    if (manualServers.isNotEmpty()) {
                        item(key = "group:manual") {
                            ServerGroupLabel("Ручные · долгий тап — удаление")
                        }
                        items(manualServers, key = { it.id }) { entry ->
                            CompactServerCard(
                                entry = entry,
                                selected = entry.id == activeSelectedId,
                                onClick = { selectServer(entry) },
                                onEditWdtt = if (entry is ServerEntry.Wdtt) {
                                    { editingWdtt = entry.server }
                                } else null,
                                onDeleteManual = { requestDeleteManualServer(entry) },
                            )
                        }
                    }
                    bySubscription.forEach { (subscriptionId, list) ->
                        item(key = "group:$subscriptionId") {
                            ServerGroupLabel(subscriptionDisplayName(subscriptionId))
                        }
                        items(list, key = { it.id }) { entry ->
                            CompactServerCard(
                                entry = entry,
                                selected = entry.id == activeSelectedId,
                                onClick = { selectServer(entry) },
                                onEditWdtt = if (entry is ServerEntry.Wdtt) {
                                    { editingWdtt = entry.server }
                                } else null,
                            )
                        }
                    }
                }
            }
        }

        // ─── Закреплённая внизу кнопка Подключить / Отключить ───
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.background)
                .padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            Button(
                onClick = {
                    if (isOn) {
                        scope.launch {
                            ConnectionManager.disconnect()
                            TunnelService.stop(context)
                        }
                    } else {
                        onVpnPermissionNeeded()
                    }
                },
                // КД после явного отключения блокирует только «Подключить»;
                // «Отключить»/«Отменить подключение» остаются доступными.
                enabled = !connectOnCooldown,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isOn) TurnplusColors.terminalRed else TurnplusColors.terminalGreen,
                    contentColor = Color.White,
                    // Приглушённый, но всё ещё «зелёный» вид в состоянии КД.
                    disabledContainerColor = (if (isOn) TurnplusColors.terminalRed else TurnplusColors.terminalGreen)
                        .copy(alpha = 0.35f),
                    disabledContentColor = Color.White.copy(alpha = 0.7f),
                ),
            ) {
                if (engineState is EngineState.Connecting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = Color.White,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Outlined.PowerSettingsNew,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = when {
                        engineState is EngineState.Connecting -> "Отменить подключение"
                        engineState is EngineState.Connected -> "Отключить"
                        connectOnCooldown -> "Подождите…"
                        else -> "Подключить"
                    },
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }

    editingWdtt?.let { target ->
        var editName by remember(target.id) { mutableStateOf(target.name) }
        var editHash by remember(target.id) {
            mutableStateOf(
                target.vkHashes.ifBlank {
                    val peerHost = target.peer.substringBefore(':').trim()
                    managedServers.firstOrNull {
                        it.clientServerId == target.id || it.host.trim().equals(peerHost, ignoreCase = true)
                    }?.vkHashes.orEmpty()
                },
            )
        }
        var editWorkers by remember(target.id) { mutableStateOf(target.workersPerHash.coerceIn(9, 162)) }
        AlertDialog(
            onDismissRequest = { editingWdtt = null },
            title = { Text("Настройки сервера WDTT") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = editName,
                        onValueChange = { editName = it },
                        label = { Text("Название") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = editHash,
                        onValueChange = { editHash = it },
                        label = { Text("Ссылка на звонок или хеш") },
                        placeholder = { Text("https://vk.com/call/join/... или https://ok.ru/joincall/...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "Потоков (воркеров)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(9, 18, 27, 36).forEach { count ->
                            FilterChip(
                                selected = editWorkers == count,
                                onClick = { editWorkers = count },
                                label = { Text(count.toString()) },
                            )
                        }
                    }
                    Text(
                        text = "На 1 звонок работает до 27 потоков; 36 требует от 2 звонков.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val normalized = normalizeVkHashes(editHash)
                        val updated = target.copy(
                            name = editName.trim().ifBlank { target.name },
                            vkHashes = normalized,
                            workersPerHash = editWorkers,
                        )
                        editingWdtt = null
                        scope.launch {
                            runCatching {
                                registry.updateWdttServer(updated)
                                val peerHost = target.peer.substringBefore(':').trim()
                                managedServers.firstOrNull {
                                    it.clientServerId == target.id || it.host.trim().equals(peerHost, ignoreCase = true)
                                }?.let { m ->
                                    managedStore.upsert(m.copy(name = updated.name, vkHashes = normalized))
                                }
                            }.onSuccess {
                                serverHint = if (normalized.isNotBlank()) "Настройки сохранены ($editWorkers потоков)" else "Сервер обновлён"
                            }.onFailure { err ->
                                // Отмена корутины — не ошибка сохранения: не глотаем.
                                if (err is CancellationException) throw err
                                serverHint = "Не удалось сохранить настройки: ${err.message ?: "ошибка"}"
                            }
                        }
                    },
                ) { Text("Сохранить") }
            },
            dismissButton = {
                TextButton(onClick = { editingWdtt = null }) { Text("Отмена") }
            },
        )
    }

    // Диалог удаления ручного сервера (долгое нажатие на карточке группы «Ручные»).
    deletingServer?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingServer = null },
            title = { Text("Удалить сервер?") },
            text = {
                Text(
                    text = "«${formatServerTitle(target.displayName, target.countryCode, target.id)}» " +
                        "будет удалён из ручных серверов.",
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmDeleteManualServer(target) }) {
                    Text("Удалить", color = TurnplusColors.terminalRed)
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingServer = null }) { Text("Отмена") }
            },
        )
    }

    if (showErrorReportDialog) {
        val errMsg = (engineState as? EngineState.Failed)?.message ?: ui.lastErrorMessage.orEmpty()
        DiagnosticReportDialog(
            context = context,
            triggerReason = if (errMsg.isNotBlank()) "Ошибка подключения: $errMsg" else "Ошибка подключения",
            onDismiss = { showErrorReportDialog = false },
            onFeedback = { msg -> serverHint = msg },
        )
    }
}

@Composable
private fun StatTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Компактный бейдж активного движка рядом со статусом: «WDTT» или «sing-box».
 * Нужен, чтобы пользователь всегда видел, какой режим реально включён.
 */
@Composable
private fun EngineModeBadge(mode: AppMode) {
    val label = if (mode == AppMode.WDTT) "WDTT" else "sing-box"
    val container = if (mode == AppMode.WDTT) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val content = if (mode == AppMode.WDTT) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = container,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = content,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun ServerGroupLabel(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp, start = 2.dp),
    )
}

@Composable
private fun CompactServerCard(
    entry: ServerEntry,
    selected: Boolean,
    onClick: () -> Unit,
    onEditWdtt: (() -> Unit)? = null,
    onDeleteManual: (() -> Unit)? = null,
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

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = onDeleteManual,
            ),
        shape = RoundedCornerShape(14.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Spacer(Modifier.width(12.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = formatServerTitle(entry.displayName, entry.countryCode, entry.id),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val subtitle = when {
                    entry.lastError != null -> entry.lastError
                    entry is ServerEntry.Wdtt && entry.server.vkHashes.isBlank() -> "Нажмите карандаш, чтобы задать ссылку на звонок"
                    entry is ServerEntry.Wdtt -> entry.server.peer.substringBefore(':')
                    else -> null
                }
                subtitle?.let { sub ->
                    Text(
                        text = sub,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (entry.lastError != null) TurnplusColors.terminalRed else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (onEditWdtt != null) {
                IconButton(
                    onClick = onEditWdtt,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Edit,
                        contentDescription = "Изменить ссылку на звонок",
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(4.dp))
            }
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Text(
                    text = protocolLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = entry.latencyMs?.let { "$it мс" } ?: "—",
                style = MaterialTheme.typography.labelMedium,
                color = entry.latencyMs?.let { latencyColor(it) }
                    ?: MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun latencyColor(ms: Long): Color = when {
    ms < 350 -> TurnplusColors.terminalGreen
    ms < 800 -> TurnplusColors.warning
    else -> TurnplusColors.terminalRed
}

private fun formatMb(mb: Double): String = "%.1f МБ".format(mb)

// ═══ Константы главного экрана ═══

/** Значение фильтра «Все подписки» (сам фильтр — id подписки либо этот сентинел). */
private const val FILTER_ALL = "all"

/** Период тика живого uptime сессии. */
private const val UPTIME_TICK_MS = 1_000L

/** КД на «Подключить» после явного отключения (по контракту ui.disconnectAtMs). */
private const val DISCONNECT_COOLDOWN_MS = 2_000L

/** Период опроса остатка КД: тикаем только пока КД активен. */
private const val COOLDOWN_TICK_MS = 250L

/** Остаток КД на «Подключить» в мс; 0 — КД нет (таймер не нужен). */
private fun disconnectCooldownLeftMs(disconnectAtMs: Long?): Long {
    val disconnectedAt = disconnectAtMs ?: return 0L
    return (disconnectedAt + DISCONNECT_COOLDOWN_MS - System.currentTimeMillis()).coerceAtLeast(0L)
}

/** Uptime сессии: «ММ:СС» до часа и «ЧЧ:ММ:СС» после. */
private fun formatUptime(totalSeconds: Long): String {
    val safeSeconds = totalSeconds.coerceAtLeast(0L)
    val hours = safeSeconds / 3_600L
    val minutes = (safeSeconds % 3_600L) / 60L
    val seconds = safeSeconds % 60L
    return if (hours > 0L) {
        "${twoDigits(hours)}:${twoDigits(minutes)}:${twoDigits(seconds)}"
    } else {
        "${twoDigits(minutes)}:${twoDigits(seconds)}"
    }
}

/** Двузначное представление (часы тоже дополняем до двух цифр). */
private fun twoDigits(value: Long): String = if (value < 10L) "0$value" else value.toString()
