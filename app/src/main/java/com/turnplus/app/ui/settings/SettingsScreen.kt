// TURNPLUS Client — UI: экран «Настройки» с чётким разделением движков (WDTT / sing-box / Общие).
@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.turnplus.app.ui.settings

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.turnplus.app.settings.AppSettings
import com.turnplus.app.settings.WhitelistBypassMode
import com.turnplus.app.settings.WhitelistDomainsPreset
import com.turnplus.app.tunnel.ConnectionManager
import com.turnplus.app.vk.VkCallPoolStore
import com.turnplus.app.vk.VkPoolState
import com.turnplus.core.model.AppMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val KNOWN_DNS = listOf("yandex", "cloudflare", "google", "operator")

private enum class SettingsTab(val label: String) {
    WDTT("WDTT"),
    SING_BOX("sing-box"),
    COMMON("Общие"),
}

@Composable
fun SettingsScreen(
    context: Context,
    onBack: (() -> Unit)? = null,
    onOpenVkCalls: () -> Unit = {},
) {
    val appSettings = remember { AppSettings(context) }
    val vkPoolStore = remember(context) { VkCallPoolStore(context) }
    val vkPoolState by remember(vkPoolStore) { vkPoolStore.state }.collectAsState(initial = VkPoolState())

    val connectionMode by remember(appSettings) { appSettings.connectionMode() }.collectAsState(initial = "rawtun")
    val obfs by remember(appSettings) { appSettings.obfsMode() }.collectAsState(initial = "audio")
    val noDtls by remember(appSettings) { appSettings.noDtls() }.collectAsState(initial = true)
    val turnTransport by remember(appSettings) { appSettings.turnTransport() }.collectAsState(initial = "")
    val turnHosts by remember(appSettings) { appSettings.turnHosts() }.collectAsState(initial = "")
    val goDns by remember(appSettings) { appSettings.goDnsPreset() }.collectAsState(initial = "")
    val globalVkHashes by remember(appSettings) { appSettings.globalVkHashes() }.collectAsState(initial = "")
    val vkAnonPath by remember(appSettings) { appSettings.vkAnonPath() }.collectAsState(initial = "")
    val workersOverride by remember(appSettings) { appSettings.wdttWorkersOverride() }.collectAsState(initial = 9)
    val singBoxLogLevel by remember(appSettings) { appSettings.singBoxLogLevel() }.collectAsState(initial = "info")
    val appFilterMode by remember(appSettings) { appSettings.appFilterMode() }.collectAsState(initial = "")
    val appPackages by remember(appSettings) { appSettings.appPackages() }.collectAsState(initial = "")
    val bypassRules by remember(appSettings) { appSettings.bypassRules() }.collectAsState(initial = "")
    val bypassWhitelistMode by remember(appSettings) { appSettings.bypassWhitelistMode() }.collectAsState(initial = WhitelistBypassMode.OFF)
    val bypassWhitelistCustom by remember(appSettings) { appSettings.bypassWhitelistCustom() }.collectAsState(initial = "")
    val bypassWhitelistUpdatedAt by remember(appSettings) { appSettings.bypassWhitelistUpdatedAt() }.collectAsState(initial = 0L)
    val bypassAutoRefresh by remember(appSettings) { appSettings.bypassAutoRefresh() }.collectAsState(initial = false)
    val autoRefreshHours by remember(appSettings) { appSettings.subscriptionsAutoRefreshHours() }.collectAsState(initial = -1)
    val autoConnect by remember(appSettings) { appSettings.autoConnect() }.collectAsState(initial = false)
    val autoSelectBest by remember(appSettings) { appSettings.autoSelectBest() }.collectAsState(initial = false)
    val openLogsOnConnect by remember(appSettings) { appSettings.openLogsOnConnect() }.collectAsState(initial = false)
    val logMaxEntries by remember(appSettings) { appSettings.logMaxEntries() }.collectAsState(initial = 0)
    val detailedLogs by remember(appSettings) { appSettings.detailedLogs() }.collectAsState(initial = false)

    val selectedAppCount = remember(appPackages) {
        appPackages.split(',').count { it.isNotBlank() }
    }
    val bypassCount = remember(bypassRules) {
        bypassRules.lines().count { it.isNotBlank() }
    }
    val activeWhitelistDomains = remember(bypassWhitelistMode, bypassWhitelistCustom) {
        WhitelistDomainsPreset.domainsForMode(bypassWhitelistMode, bypassWhitelistCustom)
    }
    val fullWhitelistDomains = remember(bypassWhitelistCustom) {
        WhitelistDomainsPreset.domainsForMode(WhitelistBypassMode.FULL, bypassWhitelistCustom)
    }
    val libboxVersion = remember(context) {
        ConnectionManager.universalEngine(context).coreVersion()
    }

    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var selectedTab by rememberSaveable {
        mutableStateOf(
            if (ConnectionManager.uiState.value.mode == AppMode.UNIVERSAL) {
                SettingsTab.SING_BOX
            } else {
                SettingsTab.WDTT
            },
        )
    }
    var showAppsPicker by rememberSaveable { mutableStateOf(false) }
    var showWhitelistDialog by rememberSaveable { mutableStateOf(false) }
    var updatingWhitelist by remember { mutableStateOf(false) }
    var wdttExpanded by remember { mutableStateOf(false) }
    var bypassExpanded by remember { mutableStateOf(false) }
    var extraExpanded by remember { mutableStateOf(false) }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            if (onBack != null) {
                TopAppBar(
                    title = { Text("Настройки") },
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
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (onBack == null) {
                Text("Настройки", style = MaterialTheme.typography.headlineSmall)
            }

            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                SettingsTab.entries.forEachIndexed { idx, tab ->
                    SegmentedButton(
                        selected = selectedTab == tab,
                        onClick = { selectedTab = tab },
                        shape = SegmentedButtonDefaults.itemShape(idx, SettingsTab.entries.size),
                    ) {
                        Text(tab.label, maxLines = 1, softWrap = false)
                    }
                }
            }

            when (selectedTab) {
                SettingsTab.WDTT -> {
                    SectionCard("Движок WDTT (turn-server)") {
                        ChoiceRow(
                            label = "Транспорт на устройстве",
                            subtitle = "VPN (WireGuard) — стандартный, Raw TUN — быстрее и легче",
                            options = listOf("vpn" to "VPN", "rawtun" to "Raw TUN", "socks" to "SOCKS"),
                            selected = connectionMode,
                        ) { value -> appSettings.setConnectionMode(value) }

                        SwitchRow(
                            title = "Быстрый режим (без DTLS)",
                            subtitle = "Убирает двойное шифрование (порт 56002) — выше скорость на слабых VPS",
                            checked = noDtls,
                        ) { checked -> appSettings.setNoDtls(checked) }

                        ChoiceRow(
                            label = "Количество потоков (воркеров)",
                            subtitle = "Больше потоков — выше пропускная способность. До 27 на 1 звонок (36 — от 2 звонков).",
                            options = listOf("0" to "Авто", "9" to "9", "18" to "18", "27" to "27", "36" to "36"),
                            selected = workersOverride.toString(),
                        ) { value -> appSettings.setWdttWorkersOverride(value.toIntOrNull() ?: 0) }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Мои звонки (пул)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                val poolDesc = when {
                                    vkPoolState.calls.isEmpty() -> "Пул не создан — добавьте ссылки на звонки"
                                    vkPoolState.usePoolInTurnplus -> "Активен · доступно ${vkPoolState.availableCount} из ${vkPoolState.totalCount}"
                                    else -> "Создано: ${vkPoolState.totalCount} (выключен)"
                                }
                                Text(
                                    text = poolDesc,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(onClick = onOpenVkCalls) {
                                Text("Открыть")
                            }
                        }

                        SettingsTextField(
                            label = "Общие ссылки на звонки (запасные)",
                            value = globalVkHashes,
                            placeholder = "ссылка ok.ru/joincall/... либо хеш",
                            multiline = false,
                        ) { value -> appSettings.setGlobalVkHashes(value) }

                        val wdttSummary = buildString {
                            append(if (obfs == "video") "Video" else "Audio")
                            append(" · ")
                            append(if (turnTransport == "tcp") "TCP" else "UDP")
                            if (goDns.isNotBlank()) append(" · $goDns")
                        }
                        ExpandableSubsection(
                            title = "Тонкая настройка протокола WDTT",
                            summary = wdttSummary,
                            expanded = wdttExpanded,
                            onToggle = { wdttExpanded = !wdttExpanded },
                        ) {
                            ChoiceRow(
                                label = "Обфускация RTP",
                                subtitle = "Тип медиа-трафика для маскировки",
                                options = listOf("audio" to "Audio", "video" to "Video"),
                                selected = obfs,
                            ) { value -> appSettings.setObfsMode(value) }

                            ChoiceRow(
                                label = "Транспорт TURN",
                                options = listOf("udp" to "UDP", "tcp" to "TCP"),
                                selected = turnTransport,
                            ) { value -> appSettings.setTurnTransport(value) }

                            SettingsTextField(
                                label = "Свои TURN-хосты",
                                value = turnHosts,
                                placeholder = "хосты через запятую (необязательно)",
                            ) { value -> appSettings.setTurnHosts(value) }

                            DnsRow(current = goDns) { value -> appSettings.setGoDnsPreset(value) }

                            ChoiceRow(
                                label = "Путь анонимного входа",
                                options = listOf("vkcalls" to "Основной", "legacy" to "Резервный"),
                                selected = vkAnonPath,
                            ) { value -> appSettings.setVkAnonPath(value) }

                            ReadOnlyRow(title = "Режим капчи", subtitle = "Авто (Go) · решается движком")
                        }
                    }

                    SectionCard("Примечание по архитектуре WDTT") {
                        ReadOnlyRow(
                            title = "Лимит потоков на сервер и звонок",
                            subtitle = "«Авто» берёт число потоков из профиля сервера (по умолчанию 9). На 1 звонок доступно до 27 потоков, с 2+ звонками — 36 и выше (до 162).",
                        )
                    }
                }

                SettingsTab.SING_BOX -> {
                    SectionCard("Движок sing-box") {
                        ChoiceRow(
                            label = "Уровень логирования ядра",
                            subtitle = "Влияет на детализацию событий libbox и Xray XHTTP при подключении",
                            options = listOf("warn" to "Warn", "info" to "Info", "debug" to "Debug"),
                            selected = singBoxLogLevel,
                        ) { value -> appSettings.setSingBoxLogLevel(value) }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        ReadOnlyRow(
                            title = "Версия ядра libbox",
                            subtitle = libboxVersion,
                        )
                        ReadOnlyRow(
                            title = "Поддерживаемые протоколы",
                            subtitle = "VLESS (TCP/WS/gRPC/HTTPUpgrade/TLS/Reality), Hysteria2, VLESS XHTTP (через мост libxray.so)",
                        )
                        ReadOnlyRow(
                            title = "TUN и маршрутизация",
                            subtitle = "TUN MTU 1400 · системный DNS через Android DnsResolver · общие правила фильтрации из раздела «Общие»",
                        )
                    }

                    SectionCard("Границы настроек") {
                        ReadOnlyRow(
                            title = "Параметры WDTT не влияют на sing-box",
                            subtitle = "Воркеры, ссылки на звонки, RTP-обфускация, DTLS и TURN-транспорт относятся только к движку WDTT.",
                        )
                    }
                }

                SettingsTab.COMMON -> {
                    SectionCard("Приложения и маршруты (оба движка)") {
                        val filterHint = if (appFilterMode == "whitelist") {
                            "Только выбранные приложения пойдут через VPN"
                        } else {
                            "Выбранные приложения пойдут напрямую (мимо VPN)"
                        }
                        ChoiceRow(
                            label = "Фильтр приложений",
                            subtitle = filterHint,
                            options = listOf(
                                "blacklist" to "Исключить",
                                "whitelist" to "Только выбранные",
                            ),
                            selected = appFilterMode,
                        ) { value -> appSettings.setAppFilterMode(value) }

                        OutlinedButton(
                            onClick = { showAppsPicker = true },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text("Выбрать приложения · $selectedAppCount")
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        val whitelistHint = when (bypassWhitelistMode) {
                            WhitelistBypassMode.OFF -> "Весь трафик идёт в VPN, если не заданы свои bypass-правила"
                            WhitelistBypassMode.BASIC -> "Исключено ${WhitelistDomainsPreset.BASIC_DOMAINS.size} БС-доменов (Госуслуги, VK, Яндекс, банки, маркетплейсы)"
                            WhitelistBypassMode.FULL -> "Исключено ${fullWhitelistDomains.size} БС-доменов (+ операторы, доставка, ритейл, медиа)"
                        }
                        ChoiceRow(
                            label = "Исключить БС-домены (Белый список РФ)",
                            subtitle = whitelistHint,
                            options = listOf(
                                WhitelistBypassMode.OFF.key to "Выкл",
                                WhitelistBypassMode.BASIC.key to "Базовый (${WhitelistDomainsPreset.BASIC_DOMAINS.size})",
                                WhitelistBypassMode.FULL.key to "Полный (${fullWhitelistDomains.size})",
                            ),
                            selected = bypassWhitelistMode.key,
                        ) { value ->
                            appSettings.setBypassWhitelistMode(WhitelistBypassMode.fromKey(value))
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = { showWhitelistDialog = true },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            ) {
                                Text(
                                    text = if (bypassWhitelistMode == WhitelistBypassMode.OFF) {
                                        "Список доменов"
                                    } else {
                                        "Домены (${activeWhitelistDomains.size})"
                                    },
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    if (updatingWhitelist) return@OutlinedButton
                                    updatingWhitelist = true
                                    scope.launch {
                                        try {
                                            WhitelistDomainsPreset.fetchLatestFromGitHub()
                                                .onSuccess { fetched ->
                                                    appSettings.setBypassWhitelistCustom(fetched)
                                                    if (bypassWhitelistMode == WhitelistBypassMode.OFF) {
                                                        appSettings.setBypassWhitelistMode(WhitelistBypassMode.FULL)
                                                    }
                                                    snackbarHostState.showSnackbar("БС-список обновлён: ${fetched.size} доменов")
                                                }
                                                .onFailure { err ->
                                                    snackbarHostState.showSnackbar(err.message ?: "Не удалось обновить список")
                                                }
                                        } finally {
                                            updatingWhitelist = false
                                        }
                                    }
                                },
                                enabled = !updatingWhitelist,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            ) {
                                if (updatingWhitelist) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                } else {
                                    Text("Из GitHub", maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelLarge)
                                }
                            }
                        }

                        val bypassSummary = buildList {
                            if (bypassWhitelistMode != WhitelistBypassMode.OFF) {
                                add("БС: ${bypassWhitelistMode.label} (${activeWhitelistDomains.size})")
                            }
                            if (bypassCount > 0) add("своих: $bypassCount")
                        }.joinToString(" · ").ifBlank { "нет своих правил" }

                        ExpandableSubsection(
                            title = "Исключения по доменам / IP (Bypass)",
                            summary = bypassSummary,
                            expanded = bypassExpanded,
                            onToggle = { bypassExpanded = !bypassExpanded },
                        ) {
                            SettingsTextField(
                                label = "Bypass-правила",
                                value = bypassRules,
                                placeholder = "домены/IP/CIDR — по одному на строку",
                                multiline = true,
                            ) { value -> appSettings.setBypassRules(value) }

                            SwitchRow(
                                title = "Автообновление bypass",
                                subtitle = "Периодически обновлять DNS-резолв доменов",
                                checked = bypassAutoRefresh,
                            ) { checked -> appSettings.setBypassAutoRefresh(checked) }
                        }
                    }

                    SectionCard("Поведение и журнал") {
                        SwitchRow(
                            title = "Автоподключение",
                            subtitle = "Подключаться автоматически при запуске",
                            checked = autoConnect,
                        ) { checked -> appSettings.setAutoConnect(checked) }

                        SwitchRow(
                            title = "Автовыбор лучшего сервера",
                            subtitle = "По результатам последней проверки задержки",
                            checked = autoSelectBest,
                        ) { checked -> appSettings.setAutoSelectBest(checked) }

                        SwitchRow(
                            title = "Открывать журнал при подключении",
                            subtitle = "Сразу переходить во вкладку «Логи»",
                            checked = openLogsOnConnect,
                        ) { checked -> appSettings.setOpenLogsOnConnect(checked) }

                        SwitchRow(
                            title = "Подробный режим журнала",
                            subtitle = "Показывать Debug-сообщения, raw-строки и статистику в ленте",
                            checked = detailedLogs,
                        ) { checked -> appSettings.setDetailedLogs(checked) }

                        val extraSummary = buildString {
                            append(if (autoRefreshHours <= 0) "Подписки: выкл" else "Подписки: ${autoRefreshHours}ч")
                            if (logMaxEntries > 0) append(" · Лимит логов: $logMaxEntries")
                        }
                        ExpandableSubsection(
                            title = "Подписки и хранение логов",
                            summary = extraSummary,
                            expanded = extraExpanded,
                            onToggle = { extraExpanded = !extraExpanded },
                        ) {
                            val hoursOptions = listOf(
                                "0" to "Выкл", "2" to "2 ч", "4" to "4 ч",
                                "6" to "6 ч", "12" to "12 ч", "24" to "24 ч",
                            )
                            val selectedHours =
                                if (autoRefreshHours in listOf(0, 2, 4, 6, 12, 24)) autoRefreshHours.toString() else ""
                            ChoiceRow(
                                label = "Автообновление подписок",
                                options = hoursOptions,
                                selected = selectedHours,
                            ) { value -> appSettings.setSubscriptionsAutoRefreshHours(value.toInt()) }

                            LogLimitRow(current = logMaxEntries) { value -> appSettings.setLogMaxEntries(value) }
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
        }
    }

    if (showAppsPicker) {
        AppsPickerDialog(
            context = context,
            appSettings = appSettings,
            onDismiss = { showAppsPicker = false },
        )
    }

    if (showWhitelistDialog) {
        val previewMode = if (bypassWhitelistMode == WhitelistBypassMode.OFF) {
            WhitelistBypassMode.BASIC
        } else {
            bypassWhitelistMode
        }
        val previewDomains = WhitelistDomainsPreset.domainsForMode(previewMode, bypassWhitelistCustom)
        AlertDialog(
            onDismissRequest = { showWhitelistDialog = false },
            title = { Text("БС-домены · ${previewMode.label} (${previewDomains.size})") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        // heightIn, а не height: в ландшафте фиксированные 340dp не помещаются
                        // в диалог и список доменов обрезался бы вместе с кнопками.
                        .heightIn(max = 340.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = if (bypassWhitelistUpdatedAt > 0L && previewMode == WhitelistBypassMode.FULL && bypassWhitelistCustom.isNotBlank()) {
                            "Синхронизирован с GitHub (hxehex / kort0881)"
                        } else {
                            "Встроенный актуальный список БС-ресурсов РФ (работают мимо VPN)"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text(
                        text = previewDomains.joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                if (bypassWhitelistMode == WhitelistBypassMode.OFF) {
                    TextButton(
                        onClick = {
                            showWhitelistDialog = false
                            scope.launch { appSettings.setBypassWhitelistMode(WhitelistBypassMode.BASIC) }
                        },
                    ) { Text("Включить (Базовый)") }
                } else {
                    TextButton(onClick = { showWhitelistDialog = false }) { Text("Закрыть") }
                }
            },
            dismissButton = {
                if (bypassWhitelistCustom.isNotBlank()) {
                    TextButton(
                        onClick = {
                            scope.launch {
                                appSettings.clearBypassWhitelistCustom()
                                snackbarHostState.showSnackbar("Сброшено к встроенному списку")
                            }
                        },
                    ) { Text("Сбросить кэш") }
                } else if (bypassWhitelistMode == WhitelistBypassMode.OFF) {
                    TextButton(onClick = { showWhitelistDialog = false }) { Text("Закрыть") }
                }
            },
        )
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                title.uppercase(),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
            content()
        }
    }
}

@Composable
private fun ExpandableSubsection(
    title: String,
    summary: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onToggle)
                .padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                if (!expanded && summary.isNotBlank()) {
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Icon(
                imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                contentDescription = if (expanded) "Свернуть" else "Развернуть",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun ReadOnlyRow(title: String, subtitle: String) {
    Column(Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        Text(
            subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: suspend (Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = { checkedValue -> scope.launch { onCheckedChange(checkedValue) } },
        )
    }
}

@Composable
private fun ChoiceRow(
    label: String,
    options: List<Pair<String, String>>,
    selected: String,
    subtitle: String? = null,
    onSelect: suspend (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        if (subtitle != null) {
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { (value, optionLabel) ->
                FilterChip(
                    selected = selected == value,
                    onClick = { scope.launch { onSelect(value) } },
                    label = { Text(optionLabel, maxLines = 1) },
                )
            }
        }
    }
}

@Composable
private fun DnsRow(current: String, onSet: suspend (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val isCustom = current.isNotBlank() && current !in KNOWN_DNS
    // «Свой» — локальный режим ввода: сам чип не пишет заглушку «custom» в настройки,
    // иначе в DNS движка уходила бы строка «custom» до ввода реального адреса.
    var customMode by remember(current) { mutableStateOf(isCustom) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("DNS движка", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = current == "yandex",
                onClick = { customMode = false; scope.launch { onSet("yandex") } },
                label = { Text("Yandex") },
            )
            FilterChip(
                selected = current == "cloudflare",
                onClick = { customMode = false; scope.launch { onSet("cloudflare") } },
                label = { Text("Cloudflare") },
            )
            FilterChip(
                selected = current == "google",
                onClick = { customMode = false; scope.launch { onSet("google") } },
                label = { Text("Google") },
            )
            FilterChip(
                selected = current == "operator",
                onClick = { customMode = false; scope.launch { onSet("operator") } },
                label = { Text("Оператор") },
            )
            FilterChip(
                selected = customMode,
                onClick = { customMode = true },
                label = { Text("Свой") },
            )
        }
        if (customMode) {
            SettingsTextField(
                label = "Свой DNS",
                // Старое значение-заглушка «custom» не показывается как введённый адрес.
                value = if (isCustom && current != "custom") current else "",
                placeholder = "например, 77.88.8.8",
            ) { value ->
                val cleaned = value.trim()
                if (cleaned.isNotEmpty() && cleaned != "custom") onSet(cleaned)
            }
        }
    }
}

@Composable
private fun SettingsTextField(
    label: String,
    value: String,
    placeholder: String = "",
    multiline: Boolean = false,
    onCommit: suspend (String) -> Unit,
) {
    var text by remember { mutableStateOf(value) }
    var edited by remember { mutableStateOf(false) }
    LaunchedEffect(value) {
        if (!edited) text = value
    }
    LaunchedEffect(text) {
        if (!edited || text == value) return@LaunchedEffect
        delay(400)
        onCommit(text)
    }
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it
            edited = true
        },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        placeholder = {
            if (placeholder.isNotBlank()) Text(placeholder)
        },
        singleLine = !multiline,
        minLines = if (multiline) 3 else 1,
        maxLines = if (multiline) 6 else 1,
    )
}

@Composable
private fun LogLimitRow(current: Int, onCommit: suspend (Int) -> Unit) {
    val scope = rememberCoroutineScope()
    var sliderValue by remember(current) {
        mutableStateOf(current.toFloat().coerceIn(500f, 5000f))
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth()) {
            Text(
                "Хранить записей",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            val shown = (sliderValue / 500f).roundToInt() * 500
            Text(
                shown.toString(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Slider(
            value = sliderValue,
            onValueChange = { sliderValue = it },
            onValueChangeFinished = {
                val snapped = (sliderValue / 500f).roundToInt() * 500
                scope.launch { onCommit(snapped) }
            },
            valueRange = 500f..5000f,
            steps = 8,
        )
    }
}
