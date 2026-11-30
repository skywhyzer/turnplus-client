// TURNPLUS Client — UI: экран администрирования «агентского» VPS (turnplus-agent, сервер 0.4.0+).
//
// Показывается вместо старого ServerAdminView, когда у сервера есть agentPort: службы,
// Reality/SNI, обновления и единые доступы TURNPLUS + Reality. Старые серверы (agentPort == 0)
// продолжают работать через прежний экран без изменений.
package com.turnplus.app.ui.deploy

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.turnplus.app.deploy.AgentCallContext
import com.turnplus.app.deploy.AgentRealityInfo
import com.turnplus.app.deploy.AgentServicesInfo
import com.turnplus.app.deploy.AgentSniProbe
import com.turnplus.app.deploy.AgentUpdatesInfo
import com.turnplus.app.deploy.ManagedServersStore
import com.turnplus.app.deploy.ManagedVpsServer
import com.turnplus.app.deploy.ServerAdminClient
import com.turnplus.app.deploy.ServerEngineInfo
import com.turnplus.app.deploy.SniPhoneProbe
import com.turnplus.app.deploy.SniPhoneProbeResult
import com.turnplus.app.deploy.SniPhoneVerdict
import com.turnplus.app.deploy.UnifiedAccessItem
import com.turnplus.app.servers.ServerRegistry
import com.turnplus.app.settings.AppSettings
import com.turnplus.app.subscription.parseQwdttUri
import com.turnplus.app.subscription.parseVlessUri
import com.turnplus.core.model.AppMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/** Период автообновления, пока агент выполняет фоновую задачу (установка/обновление). */
private const val AGENT_TASK_POLL_MS = 3_000L

/**
 * Экран управления сервером через HTTPS-агент: службы, Reality/SNI, обновления, единые доступы.
 * Транспорт (TUNNEL → DIRECT → EMERGENCY_VK) прозрачен: контекст собирается в
 * [buildAgentCallContext], аварийный канал поднимает [openTemporaryTunnelForAdmin]
 * через зарегистрированный провайдер.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ServerAdminAgentView(
    context: Context,
    server: ManagedVpsServer,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
) {
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    var loading by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf<ServerEngineInfo?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    var agentLoading by remember { mutableStateOf(false) }
    var agentError by remember { mutableStateOf<String?>(null) }
    var services by remember { mutableStateOf<AgentServicesInfo?>(null) }
    var reality by remember { mutableStateOf<AgentRealityInfo?>(null) }
    var updates by remember { mutableStateOf<AgentUpdatesInfo?>(null) }
    var accesses by remember { mutableStateOf<List<UnifiedAccessItem>>(emptyList()) }
    var lastProbes by remember { mutableStateOf<List<AgentSniProbe>>(emptyList()) }
    var manualSni by remember { mutableStateOf("") }
    var phoneProbe by remember { mutableStateOf<SniPhoneProbeResult?>(null) }
    var phoneProbeBusy by remember { mutableStateOf(false) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var createdAccess by remember { mutableStateOf<UnifiedAccessItem?>(null) }

    fun copyText(text: String, message: String) {
        if (text.isBlank()) return
        clipboard.setText(AnnotatedString(text))
        scope.launch { snackbar.showSnackbar(message) }
    }

    suspend fun callCtx(): AgentCallContext = buildAgentCallContext(appContext, server)

    suspend fun loadAgentData(showErrors: Boolean) {
        var firstError: String? = null
        val ctx = callCtx()
        ServerAdminClient.agentServices(server, ctx)
            .onSuccess { services = it }
            .onFailure { if (firstError == null) firstError = it.message }
        ServerAdminClient.agentRealityInfo(server, ctx)
            .onSuccess { reality = it }
            .onFailure { /* Reality-модуль может быть не установлен — это не ошибка экрана */ }
        ServerAdminClient.agentUpdates(server, ctx)
            .onSuccess { updates = it }
            .onFailure { if (firstError == null) firstError = it.message }
        ServerAdminClient.agentListAccess(server, ctx)
            .onSuccess { accesses = it }
            .onFailure { if (firstError == null) firstError = it.message }
        if (showErrors) agentError = firstError
    }

    fun refresh() {
        if (loading) return
        loading = true
        errorMsg = null
        agentError = null
        scope.launch {
            try {
                ServerAdminClient.fetchInfo(server)
                    .onSuccess { fetched ->
                        info = fetched
                        val ver = fetched.version.trim()
                        if (ver.isNotBlank() && ver != "?" && ver != server.serverVersion) {
                            runCatching {
                                ManagedServersStore(appContext).upsert(server.copy(serverVersion = ver))
                            }
                        }
                    }
                    .onFailure { /* Reality-only сервер: телеметрия движка недоступна, это нормально */ }
                agentLoading = true
                loadAgentData(showErrors = true)
            } finally {
                loading = false
                agentLoading = false
            }
        }
    }

    /** Запускает одно агентское действие с единым индикатором и snackbar-фидбеком. */
    fun runAgentAction(block: suspend () -> Result<*>, successMessage: String) {
        if (agentLoading) return
        agentLoading = true
        agentError = null
        scope.launch {
            try {
                block()
                    .onSuccess {
                        snackbar.showSnackbar(successMessage)
                        loadAgentData(showErrors = false)
                    }
                    .onFailure { snackbar.showSnackbar(it.message ?: "Ошибка агента") }
            } finally {
                agentLoading = false
            }
        }
    }

    /**
     * Проверяет SNI прямым зондом с телефона (по физической сети, не через туннель):
     * не режется ли соединение к выбранному домену отсечкой ТСПУ (16–20 КБ).
     */
    fun probeSniFromPhone(sni: String) {
        if (phoneProbeBusy || sni.isBlank()) return
        phoneProbeBusy = true
        scope.launch {
            try {
                val result = SniPhoneProbe.probe(appContext, sni)
                phoneProbe = result
                val verdict = when (result.verdict) {
                    SniPhoneVerdict.PASS -> "SNI $sni с телефона: ок, отсечки нет"
                    SniPhoneVerdict.THROTTLED -> "SNI $sni РЕЖЕТСЯ ТСПУ: обрыв после ${result.bytes} байт"
                    SniPhoneVerdict.INCONCLUSIVE_SMALL -> "SNI $sni: ответ мал — проверьте повторно"
                    SniPhoneVerdict.UNREACHABLE -> "SNI $sni недоступен с телефона"
                    SniPhoneVerdict.NO_NETWORK -> "Проверка невозможна: нет сети или канал глушится целиком"
                }
                snackbar.showSnackbar(verdict)
            } catch (e: Exception) {
                snackbar.showSnackbar("Проверка SNI с телефона: ${e.message ?: "ошибка"}")
            } finally {
                phoneProbeBusy = false
            }
        }
    }

    fun rotateSni(manual: String?) {
        if (agentLoading) return
        agentLoading = true
        scope.launch {
            try {
                val ctx = callCtx()
                ServerAdminClient.agentRotateSni(server, ctx, manual)
                    .onSuccess { result ->
                        // Ручное применение не стирает список проб (сервер присылает
                        // probed только для авто-подбора).
                        if (result.probed.isNotEmpty()) lastProbes = result.probed
                        if (result.sni.isNotBlank()) manualSni = result.sni
                        snackbar.showSnackbar(
                            if (manual.isNullOrBlank()) {
                                "SNI обновлён: ${result.sni.ifBlank { "—" }}"
                            } else {
                                "SNI применён: ${result.sni.ifBlank { manual }}"
                            },
                        )
                        loadAgentData(showErrors = false)
                        // Авто-проверка применённого SNI с телефона (выбранный режим).
                        if (result.sni.isNotBlank()) probeSniFromPhone(result.sni)
                    }
                    .onFailure { snackbar.showSnackbar(it.message ?: "Не удалось обновить SNI") }
            } finally {
                agentLoading = false
            }
        }
    }

    fun serviceAction(name: String, action: String) {
        if (agentLoading) return
        agentLoading = true
        scope.launch {
            try {
                val ctx = callCtx()
                ServerAdminClient.agentServiceAction(server, ctx, name, action)
                    .onSuccess {
                        val verb = when (action) {
                            "restart" -> "перезапущен"
                            "start" -> "запущен"
                            "stop" -> "остановлен"
                            "enable" -> "автозапуск включён"
                            "disable" -> "автозапуск выключен"
                            else -> action
                        }
                        snackbar.showSnackbar("$name: $verb")
                        loadAgentData(showErrors = false)
                    }
                    .onFailure { snackbar.showSnackbar(it.message ?: "Ошибка службы") }
            } finally {
                agentLoading = false
            }
        }
    }

    fun installModule(module: String) {
        runAgentAction(
            block = {
                val ctx = callCtx()
                ServerAdminClient.agentInstallModule(server, ctx, module)
            },
            successMessage = "Установка запущена: $module",
        )
    }

    fun checkUpdates() {
        runAgentAction(
            block = {
                val ctx = callCtx()
                ServerAdminClient.agentUpdates(server, ctx)
            },
            successMessage = "Обновления проверены",
        )
    }

    fun startUpdate(target: String) {
        runAgentAction(
            block = {
                val ctx = callCtx()
                ServerAdminClient.agentStartUpdate(server, ctx, target)
            },
            successMessage = "Обновление запущено",
        )
    }

    fun createAccess(label: String, days: Int) {
        if (agentLoading) return
        agentLoading = true
        scope.launch {
            try {
                val ctx = callCtx()
                ServerAdminClient.agentCreateAccess(server, ctx, label, days)
                    .onSuccess { created ->
                        showCreateDialog = false
                        createdAccess = created
                        snackbar.showSnackbar("Доступ создан")
                        loadAgentData(showErrors = false)
                    }
                    .onFailure { snackbar.showSnackbar(it.message ?: "Не удалось создать доступ") }
            } finally {
                agentLoading = false
            }
        }
    }

    fun deleteAccess(item: UnifiedAccessItem) {
        if (agentLoading) return
        agentLoading = true
        scope.launch {
            try {
                val ctx = callCtx()
                ServerAdminClient.agentDeleteAccess(server, ctx, item.id)
                    .onSuccess {
                        snackbar.showSnackbar("Доступ удалён")
                        loadAgentData(showErrors = false)
                    }
                    .onFailure { snackbar.showSnackbar(it.message ?: "Ошибка удаления") }
            } finally {
                agentLoading = false
            }
        }
    }

    LaunchedEffect(server.id) { refresh() }

    // Авто-refresh каждые ~3с, пока агент выполняет фоновую задачу (install/update).
    val taskRunning = services?.task?.state?.equals("running", ignoreCase = true) == true ||
        updates?.task?.state?.equals("running", ignoreCase = true) == true
    LaunchedEffect(server.id, taskRunning) {
        while (taskRunning) {
            delay(AGENT_TASK_POLL_MS)
            loadAgentData(showErrors = false)
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {
                    Text("${server.effectiveName} · Агент", maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Назад")
                    }
                },
                actions = {
                    IconButton(onClick = { refresh() }, enabled = !loading && !agentLoading) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Обновить")
                    }
                    IconButton(onClick = { showCreateDialog = true }, enabled = !agentLoading) {
                        Icon(Icons.Outlined.Add, contentDescription = "Выдать доступ")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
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
            if (loading || agentLoading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

            errorMsg?.let { err ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                ) {
                    Text(
                        text = err,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            agentError?.let { err ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                ) {
                    Text(
                        text = "Агент: $err",
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            val engineInfo = info
            if (engineInfo != null) {
                DeployCard("Телеметрия движка") {
                    Text(
                        text = "Версия сервера: ${engineInfo.engine} v${engineInfo.version}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "Аптайм: ${formatAdminUptime(engineInfo.uptimeSec)} · Онлайн: ${engineInfo.activeDevices} (всего ${engineInfo.totalDevices}) · Потоки: ${engineInfo.activeConns} · RAM: ${engineInfo.memAllocBytes / (1024 * 1024)} МБ",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Трафик: ↓ ${formatAdminBytes(engineInfo.totalDownBytes)} / ↑ ${formatAdminBytes(engineInfo.totalUpBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Порты: DTLS ${engineInfo.dtlsPort} · Direct ${engineInfo.directPort} · Raw ${engineInfo.rawPort}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            AgentServicesCard(
                info = services,
                busy = agentLoading,
                onServiceAction = { name, action -> serviceAction(name, action) },
                onInstallModule = { module -> installModule(module) },
            )

            reality?.takeIf { it.installed }?.let { realityInfo ->
                AgentRealityCard(
                    reality = realityInfo,
                    probes = lastProbes,
                    candidates = realityInfo.candidates,
                    phoneProbe = phoneProbe,
                    phoneProbeBusy = phoneProbeBusy,
                    manualSni = manualSni,
                    onManualSniChange = { manualSni = it },
                    busy = agentLoading,
                    onRotate = { rotateSni(null) },
                    onApplySni = { rotateSni(manualSni.trim()) },
                    onSelectCandidate = { host -> rotateSni(host) },
                    onProbeFromPhone = { probeSniFromPhone(realityInfo.sni) },
                    onCopyVless = {
                        val uri = accesses.firstOrNull { it.vlessUri.isNotBlank() }?.vlessUri.orEmpty()
                        if (uri.isBlank()) {
                            scope.launch { snackbar.showSnackbar("Сначала создайте доступ ниже") }
                        } else {
                            copyText(uri, "Ссылка vless:// скопирована")
                        }
                    },
                )
            }

            AgentUpdatesCard(
                updates = updates,
                busy = agentLoading,
                onCheck = { checkUpdates() },
                onUpdate = { target -> startUpdate(target) },
            )

            AgentUnifiedAccessCard(
                accesses = accesses,
                busy = agentLoading,
                canToggle = { item ->
                    // Отключение идёт через старый Admin API движка (по паролю), поэтому только
                    // для turnplus-части и когда сохранены admin-токен и TLS-пин.
                    item.turnplus && item.password.isNotBlank() &&
                        server.adminApiToken.isNotBlank() && server.adminCertPin.isNotBlank()
                },
                onCopyLinks = { item ->
                    val text = listOfNotNull(
                        item.wdttUri.takeIf { it.isNotBlank() },
                        item.vlessUri.takeIf { it.isNotBlank() },
                    ).joinToString("\n")
                    if (text.isBlank()) {
                        scope.launch { snackbar.showSnackbar("У доступа нет ссылок") }
                    } else {
                        copyText(text, "Ссылки скопированы")
                    }
                },
                onAddToClient = { item ->
                    scope.launch {
                        runCatching {
                            var added = false
                            if (item.wdttUri.isNotBlank()) {
                                val parsed = parseQwdttUri(item.wdttUri)
                                val id = ServerRegistry(appContext).addWdttServer(parsed)
                                AppSettings(appContext).apply {
                                    setSelectedWdttServerId(id)
                                    setAppMode(AppMode.WDTT)
                                }
                                added = true
                            }
                            if (item.vlessUri.isNotBlank()) {
                                ServerRegistry(appContext).addProxyServer(parseVlessUri(item.vlessUri))
                                added = true
                            }
                            if (!added) error("У доступа нет ссылок для импорта")
                        }.onSuccess {
                            snackbar.showSnackbar("Добавлено в клиент")
                        }.onFailure {
                            snackbar.showSnackbar(it.message ?: "Ошибка импорта")
                        }
                    }
                },
                onToggle = { item ->
                    if (!agentLoading) {
                        agentLoading = true
                        scope.launch {
                            try {
                                ServerAdminClient.setDeactivated(server, item.password, true)
                                    .onSuccess {
                                        snackbar.showSnackbar("Доступ отключён")
                                        loadAgentData(showErrors = false)
                                    }
                                    .onFailure { snackbar.showSnackbar(it.message ?: "Ошибка") }
                            } finally {
                                agentLoading = false
                            }
                        }
                    }
                },
                onDelete = { item -> deleteAccess(item) },
                onCreate = { showCreateDialog = true },
            )
        }
    }

    if (showCreateDialog) {
        AgentCreateAccessDialog(
            busy = agentLoading,
            onDismiss = { showCreateDialog = false },
            onCreate = { label, days -> createAccess(label, days) },
        )
    }

    createdAccess?.let { created ->
        AgentCreatedAccessDialog(
            item = created,
            onCopy = { text, message -> copyText(text, message) },
            onDismiss = { createdAccess = null },
        )
    }
}

private fun formatAdminUptime(sec: Long): String {
    val d = sec / 86400
    val h = (sec % 86400) / 3600
    val m = (sec % 3600) / 60
    return buildString {
        if (d > 0) append("${d}д ")
        if (h > 0 || d > 0) append("${h}ч ")
        append("${m}м")
    }
}

private fun formatAdminBytes(bytes: Long): String {
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> String.format(Locale.US, "%.2f ГБ", gb)
        mb >= 1.0 -> String.format(Locale.US, "%.1f МБ", mb)
        else -> "${kb.toLong()} КБ"
    }
}
