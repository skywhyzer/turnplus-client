// TURNPLUS Client — UI: экран «Настройки» (Material 3, тёмная тема).
// Все значения — через AppSettings (DataStore): чтение флоу-геттерами,
// запись suspend set-функциями из корутин. Экран только отображает
// состояние и пишет изменения, движки читают настройки сами.
@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.turnplus.app.ui.settings

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.turnplus.app.settings.AppSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Значения DNS, выбираемые чипами; всё остальное — «Свой». */
private val KNOWN_DNS = listOf("yandex", "cloudflare", "google", "operator")

@Composable
fun SettingsScreen(
    context: Context,
    onBack: (() -> Unit)? = null,
) {
    val appSettings = remember { AppSettings(context) }
    val scope = rememberCoroutineScope()

    // Чтение: все настройки как состояние из флоу.
    val connectionMode by remember(appSettings) { appSettings.connectionMode() }.collectAsState(initial = "")
    val obfs by remember(appSettings) { appSettings.obfsMode() }.collectAsState(initial = "")
    val noDtls by remember(appSettings) { appSettings.noDtls() }.collectAsState(initial = false)
    val turnTransport by remember(appSettings) { appSettings.turnTransport() }.collectAsState(initial = "")
    val turnHosts by remember(appSettings) { appSettings.turnHosts() }.collectAsState(initial = "")
    val goDns by remember(appSettings) { appSettings.goDnsPreset() }.collectAsState(initial = "")
    val globalVkHashes by remember(appSettings) { appSettings.globalVkHashes() }.collectAsState(initial = "")
    val vkAnonPath by remember(appSettings) { appSettings.vkAnonPath() }.collectAsState(initial = "")
    val appFilterMode by remember(appSettings) { appSettings.appFilterMode() }.collectAsState(initial = "")
    val appPackages by remember(appSettings) { appSettings.appPackages() }.collectAsState(initial = "")
    val bypassRules by remember(appSettings) { appSettings.bypassRules() }.collectAsState(initial = "")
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
    var showAppsPicker by remember { mutableStateOf(false) }

    Scaffold(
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
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (onBack == null) {
                Text("Настройки", style = MaterialTheme.typography.headlineSmall)
            }

            // ——— Режим WDTT ———
            SectionCard("Режим WDTT") {
                ChoiceRow(
                    label = "Режим подключения",
                    subtitle = "Как поднимается туннель на устройстве",
                    options = listOf("vpn" to "VPN", "rawtun" to "Raw TUN", "socks" to "SOCKS"),
                    selected = connectionMode,
                ) { value -> appSettings.setConnectionMode(value) }

                ChoiceRow(
                    label = "Обфускация RTP",
                    subtitle = "Тип медиа-трафика для маскировки",
                    options = listOf("audio" to "Audio", "video" to "Video"),
                    selected = obfs,
                ) { value -> appSettings.setObfsMode(value) }

                SwitchRow(
                    title = "Без DTLS",
                    subtitle = "Прямой режим, без DTLS-рукопожатия",
                    checked = noDtls,
                ) { checked -> appSettings.setNoDtls(checked) }

                ChoiceRow(
                    label = "Транспорт TURN",
                    options = listOf("udp" to "UDP", "tcp" to "TCP"),
                    selected = turnTransport,
                ) { value -> appSettings.setTurnTransport(value) }

                SettingsTextField(
                    label = "TURN-хосты",
                    value = turnHosts,
                    placeholder = "хосты TURN, через запятую",
                ) { value -> appSettings.setTurnHosts(value) }

                DnsRow(current = goDns) { value -> appSettings.setGoDnsPreset(value) }

                SettingsTextField(
                    label = "VK-хеши (глобальные)",
                    value = globalVkHashes,
                    placeholder = "хеш звонка VK, по одному на строку (до 6)",
                    multiline = true,
                ) { value -> appSettings.setGlobalVkHashes(value) }

                ChoiceRow(
                    label = "Путь анонимного VK",
                    subtitle = "Способ получения анонимного токена",
                    options = listOf("vkcalls" to "VK Calls", "legacy" to "Legacy"),
                    selected = vkAnonPath,
                ) { value -> appSettings.setVkAnonPath(value) }

                // Капча решается Go-клиентом — только отображение.
                ReadOnlyRow(title = "Режим капчи", subtitle = "Авто (Go) · решается движком автоматически")
            }

            // ——— Split tunneling ———
            SectionCard("Split tunneling") {
                val filterHint = if (appFilterMode == "whitelist") {
                    "Выбранные приложения пойдут ЧЕРЕЗ VPN"
                } else {
                    "Выбранные приложения пойдут МИМО VPN"
                }
                ChoiceRow(
                    label = "Фильтр приложений",
                    subtitle = filterHint,
                    options = listOf(
                        "blacklist" to "Чёрный список",
                        "whitelist" to "Белый список",
                    ),
                    selected = appFilterMode,
                ) { value -> appSettings.setAppFilterMode(value) }

                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { showAppsPicker = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Выбрать приложения…") }
                    Text(
                        "Выбрано: $selectedAppCount",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                SettingsTextField(
                    label = "Bypass-правила",
                    value = bypassRules,
                    placeholder = "домены/IP/CIDR — по одному правилу на строку",
                    multiline = true,
                ) { value -> appSettings.setBypassRules(value) }

                SwitchRow(
                    title = "Автообновление bypass",
                    subtitle = "Периодически обновлять резолв доменных правил",
                    checked = bypassAutoRefresh,
                ) { checked -> appSettings.setBypassAutoRefresh(checked) }
            }

            // ——— Подписки ———
            SectionCard("Подписки") {
                val hoursOptions = listOf(
                    "0" to "Выкл", "2" to "2 ч", "4" to "4 ч",
                    "6" to "6 ч", "12" to "12 ч", "24" to "24 ч",
                )
                val selectedHours =
                    if (autoRefreshHours in listOf(0, 2, 4, 6, 12, 24)) autoRefreshHours.toString() else ""
                ChoiceRow(
                    label = "Автообновление подписок",
                    subtitle = "Как часто обновлять подписки в фоне",
                    options = hoursOptions,
                    selected = selectedHours,
                ) { value -> appSettings.setSubscriptionsAutoRefreshHours(value.toInt()) }
            }

            // ——— Подключение ———
            SectionCard("Подключение") {
                SwitchRow(
                    title = "Автоподключение",
                    subtitle = "Подключаться при запуске приложения",
                    checked = autoConnect,
                ) { checked -> appSettings.setAutoConnect(checked) }

                SwitchRow(
                    title = "Автовыбор сервера",
                    subtitle = "Выбирать лучший сервер автоматически",
                    checked = autoSelectBest,
                ) { checked -> appSettings.setAutoSelectBest(checked) }

                SwitchRow(
                    title = "Открывать логи при подключении",
                    subtitle = "После нажатия «Подключить» сразу переходить в логи",
                    checked = openLogsOnConnect,
                ) { checked -> appSettings.setOpenLogsOnConnect(checked) }
            }

            // ——— Логи ———
            SectionCard("Логи") {
                LogLimitRow(current = logMaxEntries) { value -> appSettings.setLogMaxEntries(value) }
                SwitchRow(
                    title = "Подробные логи",
                    subtitle = "Debug-записи движков и протоколов",
                    checked = detailedLogs,
                ) { checked -> appSettings.setDetailedLogs(checked) }
            }

            Spacer(Modifier.height(8.dp))
        }
    }

    // Диалог выбора приложений (split tunneling).
    if (showAppsPicker) {
        AppsPickerDialog(
            context = context,
            appSettings = appSettings,
            onDismiss = { showAppsPicker = false },
        )
    }
}

/** Секция настроек: тёмная карточка с заголовком. */
@Composable
private fun SectionCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                title.uppercase(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            content()
        }
    }
}

/** Строка «заголовок + описание» без управления (read-only). */
@Composable
private fun ReadOnlyRow(title: String, subtitle: String) {
    Column(Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        Text(
            subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Строка с Switch: подпись слева, выключатель справа. */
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
            Text(title, style = MaterialTheme.typography.bodyLarge)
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

/** Выбор одного значения из фиксированного набора (чипы). */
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
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge)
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
                    label = { Text(optionLabel) },
                )
            }
        }
    }
}

/** Выбор DNS: предустановки чипами + свой вариант в текстовом поле. */
@Composable
private fun DnsRow(current: String, onSet: suspend (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val isCustom = current.isNotBlank() && current !in KNOWN_DNS
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("DNS туннеля", style = MaterialTheme.typography.bodyLarge)
        Text(
            "Серверы, используемые внутри VPN",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = current == "yandex",
                onClick = { scope.launch { onSet("yandex") } },
                label = { Text("Yandex") },
            )
            FilterChip(
                selected = current == "cloudflare",
                onClick = { scope.launch { onSet("cloudflare") } },
                label = { Text("Cloudflare") },
            )
            FilterChip(
                selected = current == "google",
                onClick = { scope.launch { onSet("google") } },
                label = { Text("Google") },
            )
            FilterChip(
                selected = current == "operator",
                onClick = { scope.launch { onSet("operator") } },
                label = { Text("Операторский") },
            )
            FilterChip(
                selected = isCustom,
                onClick = { if (!isCustom) scope.launch { onSet("custom") } },
                label = { Text("Свой") },
            )
        }
        if (isCustom) {
            SettingsTextField(
                label = "Свой DNS",
                value = current,
                placeholder = "например, 77.88.8.8",
            ) { value -> onSet(value) }
        }
    }
}

/** Текстовая настройка с дебаунсом записи (400 мс после ввода).
 *  Пока поле не редактировалось, синхронизируется со значением из DataStore. */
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
    // Внешнее значение применяется только пока пользователь не начал ввод.
    LaunchedEffect(value) {
        if (!edited) text = value
    }
    // Запись в DataStore после паузы в вводе.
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
        maxLines = if (multiline) 8 else 1,
    )
}

/** Слайдер лимита записей лога: 500..5000 с шагом 500. */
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
                style = MaterialTheme.typography.bodyLarge,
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
