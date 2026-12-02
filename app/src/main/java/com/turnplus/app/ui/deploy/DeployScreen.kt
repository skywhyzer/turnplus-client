// TURNPLUS Client — UI: самостоятельный деплой движка turnplus-server на VPS по SSH и управление доступами.
@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.turnplus.app.ui.deploy

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.turnplus.app.deploy.BinarySourceMode
import com.turnplus.app.deploy.DeployMode
import com.turnplus.app.deploy.DeployState
import com.turnplus.app.deploy.ManagedServersStore
import com.turnplus.app.deploy.ManagedVpsServer
import com.turnplus.app.deploy.ServerAccessItem
import com.turnplus.app.deploy.ServerAdminClient
import com.turnplus.app.deploy.ServerEngineInfo
import com.turnplus.app.deploy.SshDeployer
import com.turnplus.app.servers.GeoIpResolver
import com.turnplus.app.servers.ServerRegistry
import com.turnplus.app.settings.AppSettings
import com.turnplus.app.subscription.normalizeVkHashes
import com.turnplus.app.subscription.parseQwdttUri
import com.turnplus.app.ui.theme.TurnplusColors
import com.turnplus.app.vk.VkAuthActivity
import com.turnplus.app.vk.VkAuthExpiredException
import com.turnplus.app.vk.VkCallPoolLogic
import com.turnplus.app.vk.VkCallPoolStore
import com.turnplus.app.vk.VkCallSource
import com.turnplus.app.vk.VkOAuthClient
import com.turnplus.app.vk.VkPoolHealthChecker
import com.turnplus.app.vk.VkPoolState
import com.turnplus.core.model.AppMode
import com.turnplus.core.model.formatServerTitle
import com.turnplus.core.model.hasLeadingFlagEmoji
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class DeploySubView { LIST, EDITOR, ADMIN }

@Composable
fun DeployScreen(
    context: Context,
    onBack: () -> Unit,
    onOpenVkCalls: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val store = remember(context) { ManagedServersStore(context) }
    val snackbar = remember { SnackbarHostState() }

    // Аварийный транспорт агента (уровень EMERGENCY_VK): живёт, пока открыт экран деплоя.
    AdminEmergencyTunnelEffect(context)

    val servers by produceState(initialValue = emptyList<ManagedVpsServer>(), store) {
        store.servers().collect { value = it }
    }
    val deployState by SshDeployer.state.collectAsStateWithLifecycle()

    var subView by remember { mutableStateOf(DeploySubView.LIST) }
    var editingServer by remember { mutableStateOf<ManagedVpsServer?>(null) }
    var adminServer by remember { mutableStateOf<ManagedVpsServer?>(null) }
    var deleteConfirm by remember { mutableStateOf<ManagedVpsServer?>(null) }

    val missingCountriesKey = remember(servers) {
        servers.filter { it.host.isNotBlank() && it.countryCode.isBlank() && !hasLeadingFlagEmoji(it.effectiveName) }
            .joinToString(",") { "${it.id}:${it.host}" }
    }
    LaunchedEffect(missingCountriesKey) {
        servers.filter { it.host.isNotBlank() && it.countryCode.isBlank() && !hasLeadingFlagEmoji(it.effectiveName) }
            .forEach { srv ->
                val cc = GeoIpResolver.resolveCountryCode(srv.host)
                if (cc.isNotEmpty()) {
                    store.upsert(srv.copy(countryCode = cc))
                }
            }
    }

    BackHandler(enabled = subView != DeploySubView.LIST) {
        subView = when (subView) {
            DeploySubView.ADMIN -> if (editingServer != null) DeploySubView.EDITOR else DeploySubView.LIST
            DeploySubView.EDITOR -> DeploySubView.LIST
            DeploySubView.LIST -> DeploySubView.LIST
        }
    }

    when (subView) {
        DeploySubView.LIST -> {
            DeployListView(
                servers = servers,
                snackbar = snackbar,
                onBack = onBack,
                onAddNew = {
                    editingServer = ManagedVpsServer()
                    subView = DeploySubView.EDITOR
                },
                onEdit = { srv ->
                    editingServer = srv
                    subView = DeploySubView.EDITOR
                },
                onOpenAdmin = { srv ->
                    adminServer = srv
                    subView = DeploySubView.ADMIN
                },
                onDelete = { srv -> deleteConfirm = srv },
            )
        }

        DeploySubView.EDITOR -> {
            val initial = editingServer ?: ManagedVpsServer()
            DeployEditorView(
                context = context,
                initialServer = initial,
                deployState = deployState,
                snackbar = snackbar,
                store = store,
                onBack = { subView = DeploySubView.LIST },
                onSaved = { editingServer = it },
                onOpenAdmin = { srv ->
                    editingServer = srv
                    adminServer = srv
                    subView = DeploySubView.ADMIN
                },
                onOpenVkCalls = onOpenVkCalls,
            )
        }

        DeploySubView.ADMIN -> {
            val srv = adminServer
            if (srv == null) {
                subView = DeploySubView.LIST
            } else {
                val goBack = {
                    subView = if (editingServer != null) DeploySubView.EDITOR else DeploySubView.LIST
                }
                if (isAgentAdminReady(srv)) {
                    // Сервер 0.3.0+: панель управления через HTTPS-агент (службы/Reality/доступы).
                    ServerAdminAgentView(
                        context = context,
                        server = srv,
                        snackbar = snackbar,
                        onBack = goBack,
                    )
                } else {
                    // Агент отсутствует или неполный (нет токена/пина) — мёртвую агентскую панель
                    // не открываем, показываем legacy-экран движка (Admin API).
                    ServerAdminView(
                        context = context,
                        server = srv,
                        snackbar = snackbar,
                        onBack = goBack,
                    )
                }
            }
        }
    }

    deleteConfirm?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteConfirm = null },
            title = { Text("Удалить сервер из списка?") },
            text = { Text("Запись «${target.effectiveName}» будет удалена из приложения. Сервис на самом VPS при этом продолжит работать.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteConfirm = null
                        scope.launch {
                            store.remove(target.id)
                            snackbar.showSnackbar("Запись удалена")
                        }
                    },
                ) { Text("Удалить", color = TurnplusColors.terminalRed) }
            },
            dismissButton = {
                TextButton(onClick = { deleteConfirm = null }) { Text("Отмена") }
            },
        )
    }
}

@Composable
private fun DeployListView(
    servers: List<ManagedVpsServer>,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onAddNew: () -> Unit,
    onEdit: (ManagedVpsServer) -> Unit,
    onOpenAdmin: (ManagedVpsServer) -> Unit,
    onDelete: (ManagedVpsServer) -> Unit,
) {
    val dateFmt = remember { SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()) }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text("Свои серверы") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Назад")
                    }
                },
                actions = {
                    IconButton(onClick = onAddNew) {
                        Icon(Icons.Outlined.Add, contentDescription = "Добавить VPS")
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
            if (servers.isEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("Разверните свой VPS", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "Движок turnplus-server устанавливается по SSH за минуту (Ubuntu/Debian/RHEL/Arch), настраивает NAT/BBR и сразу добавляется в клиент.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            onClick = onAddNew,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Добавить VPS")
                        }
                    }
                }
            } else {
                servers.forEach { srv ->
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { onEdit(srv) },
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Outlined.Dns,
                                    contentDescription = null,
                                    tint = TurnplusColors.terminalBlue,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = formatServerTitle(srv.effectiveName, srv.countryCode),
                                        style = MaterialTheme.typography.titleMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val sub = buildString {
                                        append("${srv.host}:${srv.sshPort}")
                                        if (srv.serverVersion.isNotBlank()) {
                                            append(" · v${srv.serverVersion}")
                                        }
                                        if (srv.lastDeployedAt > 0L) {
                                            append(" · ")
                                            append(dateFmt.format(Date(srv.lastDeployedAt)))
                                        }
                                        if (srv.lastDeployStatus.isNotBlank()) {
                                            append(" · ")
                                            append(srv.lastDeployStatus)
                                        }
                                    }
                                    Text(
                                        text = sub,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                IconButton(onClick = { onDelete(srv) }) {
                                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Удалить")
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = { onEdit(srv) },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Icon(Icons.Outlined.CloudUpload, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Деплой")
                                }
                                if (hasAdminAccess(srv)) {
                                    OutlinedButton(
                                        onClick = { onOpenAdmin(srv) },
                                        modifier = Modifier.weight(1f),
                                        shape = RoundedCornerShape(10.dp),
                                    ) {
                                        Icon(Icons.Outlined.AdminPanelSettings, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Доступы")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeployEditorView(
    context: Context,
    initialServer: ManagedVpsServer,
    deployState: DeployState,
    snackbar: SnackbarHostState,
    store: ManagedServersStore,
    onBack: () -> Unit,
    onSaved: (ManagedVpsServer) -> Unit,
    onOpenAdmin: (ManagedVpsServer) -> Unit,
    onOpenVkCalls: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val hasBundled = remember { SshDeployer.hasAnyBundledBinary(context) }
    val vkPoolStore = remember(context) { VkCallPoolStore(context) }
    val vkPoolState by remember(vkPoolStore) { vkPoolStore.state }
        .collectAsStateWithLifecycle(initialValue = VkPoolState())

    var server by remember(initialServer.id) { mutableStateOf(initialServer) }
    var name by remember(initialServer.id) { mutableStateOf(initialServer.name) }
    var host by remember(initialServer.id) { mutableStateOf(initialServer.host) }
    var sshPort by remember(initialServer.id) { mutableStateOf(initialServer.sshPort.toString()) }
    var sshLogin by remember(initialServer.id) { mutableStateOf(initialServer.sshLogin) }
    var sshPassword by remember(initialServer.id) { mutableStateOf(initialServer.sshPassword) }
    var sshUseKey by remember(initialServer.id) { mutableStateOf(initialServer.sshUseKey) }
    var sshPrivateKey by remember(initialServer.id) { mutableStateOf(initialServer.sshPrivateKey) }
    var sshKeyPassphrase by remember(initialServer.id) { mutableStateOf(initialServer.sshKeyPassphrase) }
    var sshKeyName by remember(initialServer.id) { mutableStateOf(initialServer.sshKeyName) }
    var ownerPassword by remember(initialServer.id) { mutableStateOf(initialServer.ownerPassword) }
    var vkHashes by remember(initialServer.id) { mutableStateOf(initialServer.vkHashes) }
    var dns1 by remember(initialServer.id) { mutableStateOf(initialServer.dns1) }
    var dns2 by remember(initialServer.id) { mutableStateOf(initialServer.dns2) }
    var manualPorts by remember(initialServer.id) { mutableStateOf(initialServer.manualPorts) }
    var dtlsPort by remember(initialServer.id) { mutableStateOf(initialServer.dtlsPort.toString()) }
    var wgPort by remember(initialServer.id) { mutableStateOf(initialServer.wgPort.toString()) }
    var directPort by remember(initialServer.id) { mutableStateOf(initialServer.directPort.toString()) }
    var rawPort by remember(initialServer.id) { mutableStateOf(initialServer.rawPort.toString()) }
    var adminPort by remember(initialServer.id) { mutableStateOf(initialServer.adminPort.toString()) }
    var binarySource by remember(initialServer.id) {
        mutableStateOf(initialBinarySource(initialServer, hasBundled))
    }
    var binaryUrl by remember(initialServer.id) { mutableStateOf(initialServer.binaryUrl) }
    var uploadViaPhone by remember(initialServer.id) { mutableStateOf(initialServer.uploadViaPhone) }
    // Деплой временно доступен только в режиме TURNPLUS: COMBO и REALITY скрыты до готовности.
    var deployMode by remember(initialServer.id) { mutableStateOf(DeployMode.TURNPLUS) }

    var showAdvanced by remember { mutableStateOf(false) }
    var pickedBinaryUri by remember { mutableStateOf<Uri?>(null) }
    var pickedBinaryName by remember { mutableStateOf("") }
    var checkingStatus by remember { mutableStateOf(false) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var showUninstallDialog by remember { mutableStateOf(false) }
    var showGeneratePrompt by remember { mutableStateOf(false) }
    var generatingVkCalls by remember { mutableStateOf(false) }
    var deployAfterGenerate by remember { mutableStateOf(false) }
    var latestReleaseVer by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        if (!hasBundled) {
            latestReleaseVer = SshDeployer.fetchLatestReleaseVersion()
        }
    }

    val sshKeyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (text.isNotBlank()) {
                sshPrivateKey = text
                sshKeyName = resolveDisplayName(context, uri)
            }
        }.onFailure {
            scope.launch { snackbar.showSnackbar("Не удалось прочитать SSH-ключ") }
        }
    }

    val binaryPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        pickedBinaryUri = uri
        pickedBinaryName = resolveDisplayName(context, uri)
    }

    fun buildCurrentModel(): ManagedVpsServer = server.copy(
        name = name.trim(),
        host = host.trim(),
        sshPort = sshPort.toIntOrNull()?.coerceIn(1, 65535) ?: 22,
        sshLogin = sshLogin.trim().ifBlank { "root" },
        sshPassword = sshPassword,
        sshUseKey = sshUseKey,
        sshPrivateKey = sshPrivateKey,
        sshKeyPassphrase = sshKeyPassphrase,
        sshKeyName = sshKeyName,
        ownerPassword = ownerPassword.trim(),
        // ОК-ссылки принимаются как есть и канонизируются (VK-хеши — как раньше).
        vkHashes = normalizeVkHashes(vkHashes),
        dns1 = dns1.trim().ifBlank { "1.1.1.1" },
        dns2 = dns2.trim().ifBlank { "1.0.0.1" },
        manualPorts = manualPorts,
        dtlsPort = dtlsPort.toIntOrNull()?.coerceIn(1, 65535) ?: 56000,
        wgPort = wgPort.toIntOrNull()?.coerceIn(1, 65535) ?: 56001,
        directPort = directPort.toIntOrNull()?.coerceIn(1, 65535) ?: 56002,
        rawPort = rawPort.toIntOrNull()?.coerceIn(1, 65535) ?: 56003,
        adminPort = adminPort.toIntOrNull()?.coerceIn(1, 65535) ?: 56002,
        binarySource = binarySource,
        binaryUrl = binaryUrl.trim().ifBlank { ManagedVpsServer.DEFAULT_BINARY_URL },
        uploadViaPhone = uploadViaPhone,
        deployMode = deployMode,
    )

    suspend fun saveAndSync(): Result<ManagedVpsServer> = runCatching {
        var model = store.upsert(buildCurrentModel())
        if (model.host.isNotBlank() && model.ownerPassword.isNotBlank()) {
            val clientId = SshDeployer.syncToClientRegistry(context, model)
            if (clientId != model.clientServerId) {
                model = store.upsert(model.copy(clientServerId = clientId))
            }
        }
        server = model
        onSaved(model)
        model
    }.onFailure { err ->
        // Отмена корутины — не ошибка сохранения: не глотаем и не показываем snackbar.
        if (err is CancellationException) throw err
    }

    fun startDeploy(overrideHashes: String? = null) {
        scope.launch {
            val baseModel = buildCurrentModel()
            val model = if (overrideHashes != null) baseModel.copy(vkHashes = overrideHashes) else baseModel
            val res = SshDeployer.deployServer(
                context = context,
                inputServer = model,
                localBinaryUri = pickedBinaryUri,
                alsoAddToClient = true,
            )
            res.onSuccess { updated ->
                server = updated
                ownerPassword = updated.ownerPassword
                onSaved(updated)
                // В REALITY-режиме WDTT-сервер в клиент не добавляется (нет движка на VPS):
                // доступ выдаётся VLESS-ссылкой из панели агента — иначе текст вводит в заблуждение.
                snackbar.showSnackbar(
                    if (updated.deployMode == DeployMode.REALITY) {
                        "Сервер установлен. Подключение — через VLESS-ссылку на вкладке «Доступы»"
                    } else {
                        "Сервер установлен и добавлен в клиент"
                    },
                )
            }.onFailure { err ->
                snackbar.showSnackbar(err.message ?: "Ошибка деплоя")
            }
        }
    }

    fun generatePoolForDeploy(andThenDeploy: Boolean) {
        if (generatingVkCalls) return
        generatingVkCalls = true
        scope.launch {
            try {
                val res = VkOAuthClient.createCalls(
                    context = context,
                    store = vkPoolStore,
                    count = VkCallPoolStore.DEFAULT_GENERATE_COUNT,
                )
                res.onSuccess { hashes ->
                    vkPoolStore.addCalls(
                        hashes = hashes,
                        source = VkCallSource.GENERATED,
                        replaceGenerated = false,
                        autoEnablePool = true,
                    )
                    val joined = hashes.take(6).joinToString(",")
                    vkHashes = joined
                    generatingVkCalls = false
                    snackbar.showSnackbar("Создано ${hashes.size} звонков")
                    launch { VkPoolHealthChecker.checkCalls(context, hashes) }
                    if (andThenDeploy) {
                        startDeploy(joined)
                    }
                }.onFailure { err ->
                    generatingVkCalls = false
                    if (err is VkAuthExpiredException) {
                        vkPoolStore.disconnectAccount()
                    }
                    snackbar.showSnackbar(err.message ?: "Не удалось создать звонки")
                }
            } catch (e: Exception) {
                generatingVkCalls = false
                snackbar.showSnackbar(e.message ?: "Ошибка генерации звонков")
            }
        }
    }

    val vkAuthLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val shouldDeploy = deployAfterGenerate
            deployAfterGenerate = false
            generatePoolForDeploy(andThenDeploy = shouldDeploy)
        } else {
            deployAfterGenerate = false
        }
    }

    fun triggerGenerateOrAuth(andThenDeploy: Boolean) {
        if (vkPoolState.account.connected) {
            generatePoolForDeploy(andThenDeploy = andThenDeploy)
        } else {
            deployAfterGenerate = andThenDeploy
            vkAuthLauncher.launch(VkAuthActivity.createIntent(context))
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(server.effectiveName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Назад")
                    }
                },
                actions = {
                    TextButton(
                        onClick = {
                            scope.launch {
                                saveAndSync()
                                    .onSuccess { snackbar.showSnackbar("Сохранено и синхронизировано с клиентом") }
                                    .onFailure { err ->
                                        snackbar.showSnackbar(err.message ?: "Не удалось сохранить сервер")
                                    }
                            }
                        },
                    ) { Text("Сохранить") }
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
            if (deployState.isRunning) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, TurnplusColors.terminalBlue.copy(alpha = 0.5f)),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = deployState.step.ifBlank { "Выполнение..." },
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { SshDeployer.cancelCurrent() }) {
                                Text("Отмена", color = TurnplusColors.terminalRed)
                            }
                        }
                        LinearProgressIndicator(
                            progress = { deployState.progress },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            deployState.lastError?.takeIf { !deployState.isRunning }?.let { err ->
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

            deployState.lastSuccess?.takeIf { !deployState.isRunning && deployState.activeServerId == server.id }?.let { okMsg ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = TurnplusColors.terminalGreen.copy(alpha = 0.16f),
                    border = BorderStroke(1.dp, TurnplusColors.terminalGreen.copy(alpha = 0.5f)),
                ) {
                    Text(
                        text = okMsg,
                        color = TurnplusColors.terminalGreen,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            statusBanner?.let { banner ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Text(
                        text = banner,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            if (server.host.isNotBlank() || hasBundled) {
                val installedVer = server.serverVersion.trim()
                val targetVer = if (hasBundled) ManagedVpsServer.BUNDLED_SERVER_VERSION else latestReleaseVer
                val updateAvailable = !targetVer.isNullOrBlank() && installedVer.isNotBlank() && installedVer != targetVer
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(
                        1.dp,
                        if (updateAvailable) TurnplusColors.terminalBlue.copy(alpha = 0.6f)
                        else MaterialTheme.colorScheme.outlineVariant,
                    ),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "Версия на VPS: ${if (installedVer.isNotBlank()) "v$installedVer" else "неизвестна (нажмите «Статус»)"}",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                            )
                            val subText = when {
                                hasBundled && updateAvailable ->
                                    "В приложении доступна новая версия v$targetVer — нажмите «Установить / Обновить»"
                                hasBundled ->
                                    "Встроенный бинарник в приложении: v$targetVer"
                                !latestReleaseVer.isNullOrBlank() && updateAvailable ->
                                    "На GitHub доступен новый релиз v$latestReleaseVer — нажмите «Установить / Обновить»"
                                !latestReleaseVer.isNullOrBlank() ->
                                    "Последний релиз на GitHub: v$latestReleaseVer"
                                else ->
                                    "Источник бинарника: GitHub Releases (latest)"
                            }
                            Text(
                                text = subText,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (updateAvailable) TurnplusColors.terminalBlue else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // ─── Главное: только 3 базовых поля ───
            DeployCard("Быстрая настройка VPS") {
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    label = { Text("IP или домен VPS") },
                    placeholder = { Text("185.10.20.30") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                if (!sshUseKey) {
                    OutlinedTextField(
                        value = sshPassword,
                        onValueChange = { sshPassword = it },
                        label = { Text("SSH пароль (${sshLogin.ifBlank { "root" }})") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    OutlinedButton(
                        onClick = { sshKeyPicker.launch(arrayOf("*/*")) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Outlined.Key, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = when {
                                sshKeyName.isNotBlank() -> "SSH-ключ: $sshKeyName"
                                sshPrivateKey.isNotBlank() -> "SSH-ключ загружен"
                                else -> "Выбрать файл SSH-ключа"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                OutlinedTextField(
                    value = vkHashes,
                    onValueChange = { vkHashes = it },
                    label = { Text("Ссылка на звонок или хеш") },
                    placeholder = { Text("https://vk.com/call/join/... или https://ok.ru/joincall/...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (vkPoolState.calls.isEmpty()) {
                        OutlinedButton(
                            onClick = { triggerGenerateOrAuth(andThenDeploy = false) },
                            enabled = !generatingVkCalls && !deployState.isRunning,
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            if (generatingVkCalls) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(6.dp))
                                Text("Создаём 5 звонков…", style = MaterialTheme.typography.labelMedium)
                            } else {
                                Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Создать 5 звонков", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    } else {
                        val poolHashes = VkCallPoolLogic.selectHashesForSession(vkPoolState.calls)
                        if (poolHashes.isNotEmpty()) {
                            OutlinedButton(
                                onClick = { vkHashes = poolHashes.take(6).joinToString(",") },
                                enabled = !deployState.isRunning,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    "Из пула (${vkPoolState.availableCount}/${vkPoolState.totalCount})",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                    TextButton(
                        onClick = onOpenVkCalls,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    ) {
                        Text("Мои звонки", style = MaterialTheme.typography.labelMedium)
                    }
                }

                // Сворачиваемая секция дополнительных настроек
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { showAdvanced = !showAdvanced }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Дополнительные параметры",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        if (!showAdvanced) {
                            val srcLabel = when (binarySource) {
                                BinarySourceMode.BUNDLED_ASSET -> "встроенный v${ManagedVpsServer.BUNDLED_SERVER_VERSION}"
                                BinarySourceMode.RELEASE_URL -> "GitHub / URL"
                                BinarySourceMode.LOCAL_FILE -> "файл"
                            }
                            Text(
                                text = "${sshLogin.ifBlank { "root" }}:${sshPort.ifBlank { "22" }} · $srcLabel · порты ${if (manualPorts) "вручную" else "авто"} · ${deployModeTitle(deployMode)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Icon(
                        imageVector = if (showAdvanced) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                AnimatedVisibility(visible = showAdvanced) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it },
                            label = { Text("Название сервера") },
                            placeholder = { Text("Мой VPS") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = sshLogin,
                                onValueChange = { sshLogin = it },
                                label = { Text("SSH логин") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = sshPort,
                                onValueChange = { sshPort = it.filter(Char::isDigit) },
                                label = { Text("SSH порт") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.width(110.dp),
                            )
                        }

                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = !sshUseKey,
                                onClick = { sshUseKey = false },
                                label = { Text("По паролю") },
                            )
                            FilterChip(
                                selected = sshUseKey,
                                onClick = { sshUseKey = true },
                                label = { Text("По SSH-ключу") },
                            )
                        }

                        if (sshUseKey) {
                            OutlinedTextField(
                                value = sshKeyPassphrase,
                                onValueChange = { sshKeyPassphrase = it },
                                label = { Text("Passphrase ключа (если есть)") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        Text(
                            text = "Источник бинарника turnplus-server",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (hasBundled) {
                                FilterChip(
                                    selected = binarySource == BinarySourceMode.BUNDLED_ASSET,
                                    onClick = { binarySource = BinarySourceMode.BUNDLED_ASSET },
                                    label = { Text("Встроенный (v${ManagedVpsServer.BUNDLED_SERVER_VERSION})", maxLines = 1) },
                                )
                            }
                            FilterChip(
                                selected = binarySource == BinarySourceMode.RELEASE_URL,
                                onClick = { binarySource = BinarySourceMode.RELEASE_URL },
                                label = { Text("URL / Релиз", maxLines = 1) },
                            )
                            FilterChip(
                                selected = binarySource == BinarySourceMode.LOCAL_FILE,
                                onClick = { binarySource = BinarySourceMode.LOCAL_FILE },
                                label = { Text("Файл с телефона", maxLines = 1) },
                            )
                        }

                        when (binarySource) {
                            BinarySourceMode.RELEASE_URL -> {
                                OutlinedTextField(
                                    value = binaryUrl,
                                    onValueChange = { binaryUrl = it },
                                    label = { Text("URL бинарника ({arch} → amd64/arm64)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "Скачать через телефон (SFTP)",
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Switch(checked = uploadViaPhone, onCheckedChange = { uploadViaPhone = it })
                                }
                            }

                            BinarySourceMode.LOCAL_FILE -> {
                                OutlinedButton(
                                    onClick = { binaryPicker.launch(arrayOf("*/*")) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = pickedBinaryName.ifBlank { "Выбрать бинарник turnplus-server" },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }

                            BinarySourceMode.BUNDLED_ASSET -> Unit
                        }

                        OutlinedTextField(
                            value = ownerPassword,
                            onValueChange = { ownerPassword = it },
                            label = { Text("Пароль владельца (пусто → авто)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = dns1,
                                onValueChange = { dns1 = it },
                                label = { Text("DNS 1") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = dns2,
                                onValueChange = { dns2 = it },
                                label = { Text("DNS 2") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Порты вручную", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    text = "Авто: DTLS 56000 · Direct/Admin 56002 · Raw 56003",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(checked = manualPorts, onCheckedChange = { manualPorts = it })
                        }

                        if (manualPorts) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = dtlsPort,
                                    onValueChange = { dtlsPort = it.filter(Char::isDigit) },
                                    label = { Text("DTLS") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedTextField(
                                    value = directPort,
                                    onValueChange = { directPort = it.filter(Char::isDigit) },
                                    label = { Text("Direct") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedTextField(
                                    value = rawPort,
                                    onValueChange = { rawPort = it.filter(Char::isDigit) },
                                    label = { Text("Raw") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = wgPort,
                                    onValueChange = { wgPort = it.filter(Char::isDigit) },
                                    label = { Text("WG") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedTextField(
                                    value = adminPort,
                                    onValueChange = { adminPort = it.filter(Char::isDigit) },
                                    label = { Text("Admin HTTPS") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }

            // ─── Пресеты установки ───
            DeployCard("Режим установки") {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FilterChip(
                        selected = deployMode == DeployMode.TURNPLUS,
                        onClick = { deployMode = DeployMode.TURNPLUS },
                        label = { Text("Только TURNPLUS", maxLines = 1) },
                    )
                    // COMBO и REALITY временно недоступны для деплоя: показываем, но не даём выбрать.
                    FilterChip(
                        selected = false,
                        enabled = false,
                        onClick = {},
                        label = { Text("Комбо: TURNPLUS + Reality — недоступно", maxLines = 1) },
                    )
                    FilterChip(
                        selected = false,
                        enabled = false,
                        onClick = {},
                        label = { Text("Только VLESS Reality — недоступно", maxLines = 1) },
                    )
                }
                Text(
                    text = "Деплой временно доступен только для turnplus-server (WDTT/DTLS через TURN). " +
                        "Режимы «комбо» и «только Reality» появятся позже.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // ─── Кнопки действий ───
            Button(
                onClick = {
                    val hasTypedHashes = vkHashes.isNotBlank()
                    val hasPoolHashes = vkPoolState.calls.isNotEmpty()
                    if (deployMode == DeployMode.REALITY) {
                        // Reality не требует VK-звонков: ставим сразу.
                        startDeploy()
                    } else if (!hasTypedHashes && !hasPoolHashes) {
                        showGeneratePrompt = true
                    } else {
                        startDeploy()
                    }
                },
                enabled = !deployState.isRunning && !generatingVkCalls,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
                shape = RoundedCornerShape(12.dp),
            ) {
                Icon(Icons.Outlined.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Установить / Обновить на VPS")
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        if (checkingStatus) return@OutlinedButton
                        checkingStatus = true
                        scope.launch {
                            try {
                                val model = buildCurrentModel()
                                SshDeployer.checkVpsStatus(model)
                                    .onSuccess { statusOut ->
                                        statusBanner = "VPS статус: $statusOut"
                                        val parsedVer = SshDeployer.extractVersionFromStatus(statusOut)
                                        if (parsedVer.isNotBlank() && parsedVer != server.serverVersion) {
                                            val updated = store.upsert(server.copy(serverVersion = parsedVer))
                                            server = updated
                                            onSaved(updated)
                                        }
                                    }
                                    .onFailure { snackbar.showSnackbar(it.message ?: "Ошибка SSH") }
                            } finally {
                                checkingStatus = false
                            }
                        }
                    },
                    enabled = !deployState.isRunning && !checkingStatus,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    if (checkingStatus) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Text("Статус", maxLines = 1)
                    }
                }

                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val model = buildCurrentModel()
                            if (model.host.isBlank() || model.ownerPassword.isBlank()) {
                                snackbar.showSnackbar("Укажите IP/домен и пароль владельца")
                                return@launch
                            }
                            saveAndSync()
                                .onSuccess {
                                    // REALITY-режим не создаёт WDTT-сервер в клиенте (см. syncToClientRegistry).
                                    snackbar.showSnackbar(
                                        if (model.deployMode == DeployMode.REALITY) {
                                            "Сервер сохранён. В режиме Reality подключение — через VLESS-ссылку в «Доступах»"
                                        } else {
                                            "Сервер обновлён в клиенте"
                                        },
                                    )
                                }
                                .onFailure { err ->
                                    snackbar.showSnackbar(err.message ?: "Не удалось сохранить сервер")
                                }
                        }
                    },
                    enabled = !deployState.isRunning,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text("В клиент", maxLines = 1)
                }

                if (hasAdminAccess(server)) {
                    OutlinedButton(
                        onClick = { onOpenAdmin(buildCurrentModel()) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text("Доступы", maxLines = 1)
                    }
                }
            }

            if (server.host.isNotBlank()) {
                TextButton(
                    onClick = { showUninstallDialog = true },
                    enabled = !deployState.isRunning,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                ) {
                    Text("Удалить turnplus-server с VPS", color = TurnplusColors.terminalRed)
                }
            }
        }
    }

    if (showGeneratePrompt) {
        AlertDialog(
            onDismissRequest = { showGeneratePrompt = false },
            title = { Text("Создать пул звонков?") },
            text = {
                Text(
                    "У вас пока нет созданных звонков для этого сервера. Сгенерировать пул из 5 звонков перед установкой? (У других пользователей останутся свои ссылки.)",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showGeneratePrompt = false
                        triggerGenerateOrAuth(andThenDeploy = true)
                    },
                ) { Text("Создать 5 звонков") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = {
                            showGeneratePrompt = false
                            onOpenVkCalls()
                        },
                    ) { Text("Мои звонки") }
                    TextButton(
                        onClick = {
                            showGeneratePrompt = false
                            startDeploy()
                        },
                    ) { Text("Без хеша") }
                }
            },
        )
    }

    if (showUninstallDialog) {
        AlertDialog(
            onDismissRequest = { showUninstallDialog = false },
            title = { Text("Удалить сервер с VPS?") },
            text = { Text("Сервис turnplus-server, бинарник и правила firewall будут удалены с ${host.trim()}. Конфиги в /etc/turnplus сохранятся.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showUninstallDialog = false
                        scope.launch {
                            SshDeployer.uninstallServer(context, buildCurrentModel())
                                .onSuccess { updated ->
                                    server = updated
                                    onSaved(updated)
                                    snackbar.showSnackbar("Сервис удалён с VPS")
                                }
                                .onFailure { snackbar.showSnackbar(it.message ?: "Ошибка удаления") }
                        }
                    },
                ) { Text("Удалить", color = TurnplusColors.terminalRed) }
            },
            dismissButton = {
                TextButton(onClick = { showUninstallDialog = false }) { Text("Отмена") }
            },
        )
    }
}

@Composable
private fun ServerAdminView(
    context: Context,
    server: ManagedVpsServer,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    var loading by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf<ServerEngineInfo?>(null) }
    var items by remember { mutableStateOf<List<ServerAccessItem>>(emptyList()) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var showCreateDialog by remember { mutableStateOf(false) }

    fun refresh() {
        if (loading) return
        loading = true
        errorMsg = null
        scope.launch {
            try {
                ServerAdminClient.fetchInfo(server)
                    .onSuccess { fetched ->
                        info = fetched
                        val ver = fetched.version.trim()
                        if (ver.isNotBlank() && ver != "?" && ver != server.serverVersion) {
                            runCatching {
                                ManagedServersStore(context).upsert(server.copy(serverVersion = ver))
                            }
                        }
                    }
                    .onFailure { errorMsg = it.message }
                ServerAdminClient.listPasswords(server)
                    .onSuccess { items = it }
                    .onFailure { if (errorMsg == null) errorMsg = it.message }
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(server.id) { refresh() }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text("${server.effectiveName} · Админ", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Назад")
                    }
                },
                actions = {
                    IconButton(onClick = { refresh() }, enabled = !loading) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Обновить")
                    }
                    IconButton(onClick = { showCreateDialog = true }) {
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
            if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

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

            // Сервер без агента (0.2.x): агентские карточки недоступны, экран работает как раньше.
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Text(
                    text = "Установите/обновите сервер, чтобы получить панель управления агентом: службы, Reality/SNI, обновления и единые доступы.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(12.dp),
                )
            }

            val currentVer = info?.version?.takeIf { it.isNotBlank() && it != "?" } ?: server.serverVersion
            DeployCard("Телеметрия движка") {
                Text(
                    text = if (currentVer.isNotBlank()) {
                        "Версия сервера: ${info?.engine ?: "turnplus-server"} v$currentVer"
                    } else {
                        "Версия сервера: неизвестна"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                val st = info
                if (st != null) {
                    Text(
                        text = "Аптайм: ${formatUptime(st.uptimeSec)} · Онлайн: ${st.activeDevices} (всего ${st.totalDevices}) · Потоки: ${st.activeConns} · RAM: ${st.memAllocBytes / (1024 * 1024)} МБ",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Трафик: ↓ ${formatBytes(st.totalDownBytes)} / ↑ ${formatBytes(st.totalUpBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Порты: DTLS ${st.dtlsPort} · Direct ${st.directPort} · Raw ${st.rawPort}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        text = "Встроенная версия в приложении: v${ManagedVpsServer.BUNDLED_SERVER_VERSION}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Выданные доступы · ${items.size}",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = { showCreateDialog = true },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Выдать")
                }
            }

            if (items.isEmpty() && !loading) {
                Text(
                    text = "Гостевых доступов пока нет. Нажмите «Выдать», чтобы создать ссылку qwdtt:// для другого устройства.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val dateFmt = remember { SimpleDateFormat("dd.MM.yy", Locale.getDefault()) }
                items.forEach { item ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = item.label.ifBlank { "Доступ" },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            val expText = if (item.expiresAt > 0L) dateFmt.format(Date(item.expiresAt * 1000)) else "бессрочно"
                            val stateLabel = if (item.isDeactivated) "Отключён" else "Активен"
                            // Сервер отдаёт EffectiveMaxDevices: отрицательное значение = безлимит.
                            val devicesLabel = if (item.maxDevices < 0) {
                                "${item.deviceIds.size} (безлимит)"
                            } else {
                                "${item.deviceIds.size}/${item.maxDevices}"
                            }
                            Text(
                                text = "$stateLabel · до $expText · устр. $devicesLabel (онлайн ${item.activeDevices})",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (item.isDeactivated) TurnplusColors.terminalRed else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "↓ ${formatBytes(item.downBytes)} · ↑ ${formatBytes(item.upBytes)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (item.configUri.isNotBlank()) {
                                    OutlinedButton(
                                        onClick = {
                                            clipboard.setText(AnnotatedString(item.configUri))
                                            scope.launch { snackbar.showSnackbar("Ссылка qwdtt:// скопирована") }
                                        },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    ) {
                                        Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Ссылка")
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                runCatching {
                                                    val parsed = parseQwdttUri(item.configUri)
                                                    val id = ServerRegistry(context).addWdttServer(parsed)
                                                    AppSettings(context).apply {
                                                        setSelectedWdttServerId(id)
                                                        setAppMode(AppMode.WDTT)
                                                    }
                                                }.onSuccess {
                                                    snackbar.showSnackbar("Добавлено в клиент")
                                                }.onFailure {
                                                    snackbar.showSnackbar(it.message ?: "Ошибка импорта")
                                                }
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    ) { Text("В клиент") }
                                }
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            ServerAdminClient.setDeactivated(server, item.password, !item.isDeactivated)
                                                .onSuccess { refresh() }
                                                .onFailure { snackbar.showSnackbar(it.message ?: "Ошибка") }
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                ) { Text(if (item.isDeactivated) "Вкл" else "Откл") }
                                IconButton(
                                    onClick = {
                                        scope.launch {
                                            ServerAdminClient.deletePassword(server, item.password)
                                                .onSuccess { refresh() }
                                                .onFailure { snackbar.showSnackbar(it.message ?: "Ошибка") }
                                        }
                                    },
                                ) {
                                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Удалить", tint = TurnplusColors.terminalRed)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        var label by remember { mutableStateOf("") }
        var days by remember { mutableStateOf("30") }
        // Безлимит — вариант по умолчанию: сервер трактует max_devices = -1 как безлимит
        // (turnplus-server/internal/store.EffectiveMaxDevices), а 0 — как legacy «1 устройство».
        var unlimitedDevices by remember { mutableStateOf(true) }
        var maxDevices by remember { mutableStateOf("") }
        var vkHash by remember { mutableStateOf(server.vkHashes) }
        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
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
                        text = "Лимит устройств",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FilterChip(
                            selected = unlimitedDevices,
                            onClick = { unlimitedDevices = true },
                            label = { Text("Безлимит") },
                        )
                        FilterChip(
                            selected = !unlimitedDevices,
                            onClick = { unlimitedDevices = false },
                            label = { Text("Свой лимит") },
                        )
                    }
                    if (!unlimitedDevices) {
                        OutlinedTextField(
                            value = maxDevices,
                            onValueChange = { maxDevices = it.filter(Char::isDigit) },
                            label = { Text("Устройств (0 — безлимит)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    OutlinedTextField(
                        value = vkHash,
                        onValueChange = { vkHash = it },
                        label = { Text("Ссылка на звонок (необязательно)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showCreateDialog = false
                        // 0 / пусто / «Свой лимит» без числа → безлимит (-1); иначе — положительный лимит без потолка.
                        val devices = if (unlimitedDevices) {
                            -1
                        } else {
                            maxDevices.toIntOrNull()?.takeIf { it > 0 } ?: -1
                        }
                        scope.launch {
                            ServerAdminClient.createPassword(
                                server = server,
                                label = label,
                                vkHash = vkHash,
                                days = days.toIntOrNull()?.coerceIn(1, 3650) ?: 30,
                                maxDevices = devices,
                            ).onSuccess { created ->
                                if (created.configUri.isNotBlank()) {
                                    clipboard.setText(AnnotatedString(created.configUri))
                                }
                                snackbar.showSnackbar("Доступ создан, ссылка скопирована")
                                refresh()
                            }.onFailure {
                                snackbar.showSnackbar(it.message ?: "Не удалось создать доступ")
                            }
                        }
                    },
                ) { Text("Создать") }
            },
            dismissButton = {
                TextButton(onClick = { showCreateDialog = false }) { Text("Отмена") }
            },
        )
    }
}

@Composable
internal fun DeployCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = title.uppercase(),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            content()
        }
    }
}

private fun resolveDisplayName(context: Context, uri: Uri): String {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0) return c.getString(idx) ?: "file"
        }
    }
    return uri.lastPathSegment ?: "file"
}

/** Короткое название пресета установки для сводок в редакторе. */
private fun deployModeTitle(mode: DeployMode): String = when (mode) {
    DeployMode.COMBO -> "комбо"
    DeployMode.TURNPLUS -> "только TURNPLUS"
    DeployMode.REALITY -> "только Reality"
}

private fun formatBytes(bytes: Long): String {
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> String.format(Locale.US, "%.2f ГБ", gb)
        mb >= 1.0 -> String.format(Locale.US, "%.1f МБ", mb)
        else -> "${kb.toLong()} КБ"
    }
}

private fun formatUptime(sec: Long): String {
    val d = sec / 86400
    val h = (sec % 86400) / 3600
    val m = (sec % 3600) / 60
    return buildString {
        if (d > 0) append("${d}д ")
        if (h > 0 || d > 0) append("${h}ч ")
        append("${m}м")
    }
}
