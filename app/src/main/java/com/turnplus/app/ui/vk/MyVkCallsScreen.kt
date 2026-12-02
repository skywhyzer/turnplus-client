@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.turnplus.app.ui.vk

import android.app.Activity
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Refresh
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.turnplus.app.ui.theme.TurnplusColors
import com.turnplus.app.vk.VkAuthActivity
import com.turnplus.app.vk.VkAuthExpiredException
import com.turnplus.app.vk.VkCallPoolLogic
import com.turnplus.app.vk.VkCallPoolStore
import com.turnplus.app.vk.VkCallSource
import com.turnplus.app.vk.VkCallStatus
import com.turnplus.app.vk.VkOAuthClient
import com.turnplus.app.vk.VkPoolCall
import com.turnplus.app.vk.VkPoolHealthChecker
import com.turnplus.app.vk.VkPoolState
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun MyVkCallsScreen(
    context: Context,
    onBack: () -> Unit,
    onUseInTurnplus: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val snackbar = remember { SnackbarHostState() }
    val store = remember(context) { VkCallPoolStore(context) }

    val poolState by remember(store) { store.state }
        .collectAsStateWithLifecycle(initialValue = VkPoolState())

    var createCount by rememberSaveable { mutableIntStateOf(VkCallPoolStore.DEFAULT_GENERATE_COUNT) }
    var generating by remember { mutableStateOf(false) }
    var generationProgress by remember { mutableStateOf<String?>(null) }
    var checkingAll by remember { mutableStateOf(false) }
    var showAddManualDialog by remember { mutableStateOf(false) }
    var pendingCreateAfterAuth by remember { mutableStateOf(false) }

    fun runCheck(targetHashes: List<String>? = null) {
        if (checkingAll) return
        checkingAll = true
        scope.launch {
            try {
                VkPoolHealthChecker.checkCalls(context, targetHashes)
                    .onSuccess { results ->
                        val ok = results.values.count { it.status == VkCallStatus.WORKING }
                        snackbar.showSnackbar("Проверка завершена: доступно $ok из ${results.size}")
                    }
                    .onFailure { err ->
                        snackbar.showSnackbar(err.message ?: "Ошибка проверки")
                    }
            } finally {
                checkingAll = false
            }
        }
    }

    fun startGenerating(count: Int) {
        if (generating || checkingAll) return
        generating = true
        generationProgress = "Создаём звонки (0/$count)…"
        scope.launch {
            try {
                val res = VkOAuthClient.createCalls(
                    context = context,
                    store = store,
                    count = count,
                ) { created, total ->
                    generationProgress = "Создаём звонки ($created/$total)…"
                }
                res.onSuccess { hashes ->
                    store.addCalls(
                        hashes = hashes,
                        source = VkCallSource.GENERATED,
                        replaceGenerated = false,
                        autoEnablePool = true,
                    )
                    generationProgress = null
                    generating = false
                    snackbar.showSnackbar("Создано звонков: ${hashes.size}. Проверяем живучесть…")
                    runCheck(hashes)
                }.onFailure { err ->
                    generationProgress = null
                    generating = false
                    if (err is VkAuthExpiredException) {
                        store.disconnectAccount()
                    }
                    snackbar.showSnackbar(err.message ?: "Не удалось создать звонки")
                }
            } catch (e: Exception) {
                generationProgress = null
                generating = false
                snackbar.showSnackbar(e.message ?: "Ошибка генерации")
            }
        }
    }

    val authLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            scope.launch {
                snackbar.showSnackbar("Аккаунт подключён")
                if (pendingCreateAfterAuth) {
                    pendingCreateAfterAuth = false
                    startGenerating(createCount)
                }
            }
        } else {
            pendingCreateAfterAuth = false
            val errMsg = result.data?.getStringExtra(VkAuthActivity.EXTRA_ERROR)
            if (!errMsg.isNullOrBlank()) {
                scope.launch { snackbar.showSnackbar(errMsg) }
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text("Мои звонки") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Назад")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ─── Концепция + Аккаунт VK ───
            item(key = "vk_account") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "Создайте собственные звонки и используйте их в TURNPLUS.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = "Аккаунт",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(
                                                if (poolState.account.connected) TurnplusColors.terminalGreen
                                                else TurnplusColors.idle,
                                            ),
                                    )
                                    Text(
                                        text = if (poolState.account.connected) {
                                            "Подключён · ${poolState.account.displayName.ifBlank { "Аккаунт" }}"
                                        } else {
                                            "Не подключён"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (poolState.account.connected) {
                                            TurnplusColors.terminalGreen
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (poolState.account.connected) {
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            VkOAuthClient.clearWebViewCookies()
                                            store.disconnectAccount()
                                            snackbar.showSnackbar("Аккаунт отключён")
                                        }
                                    },
                                    enabled = !generating,
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                ) {
                                    Icon(Icons.AutoMirrored.Outlined.Logout, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Выйти", style = MaterialTheme.typography.labelMedium)
                                }
                            } else {
                                Button(
                                    onClick = {
                                        pendingCreateAfterAuth = false
                                        authLauncher.launch(VkAuthActivity.createIntent(context))
                                    },
                                    enabled = !generating,
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                ) {
                                    Text("Подключить аккаунт", style = MaterialTheme.typography.labelLarge)
                                }
                            }
                        }
                        Text(
                            text = "Авторизация через официальный сервис. Приложение не запрашивает пароль в собственную форму.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // ─── Создание пула ───
            item(key = "create_pool") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "Создание пула",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf(3, 5, 10).forEach { count ->
                                FilterChip(
                                    selected = createCount == count,
                                    onClick = { createCount = count },
                                    enabled = !generating,
                                    label = { Text("$count звонков") },
                                )
                            }
                        }
                        Button(
                            onClick = {
                                if (poolState.account.connected) {
                                    startGenerating(createCount)
                                } else {
                                    pendingCreateAfterAuth = true
                                    authLauncher.launch(VkAuthActivity.createIntent(context))
                                }
                            },
                            enabled = !generating && !checkingAll,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            if (generating) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(generationProgress ?: "Создаём…")
                            } else {
                                Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Создать $createCount звонков")
                            }
                        }

                        OutlinedButton(
                            onClick = { showAddManualDialog = true },
                            enabled = !generating,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Icon(Icons.Outlined.Link, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Добавить ссылку вручную")
                        }
                    }
                }
            }

            // ─── Сводка пула + Использовать в TURNPLUS ───
            item(key = "pool_summary") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Ваш пул",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                val avail = poolState.availableCount
                                val total = poolState.totalCount
                                Text(
                                    text = if (total == 0) {
                                        "Пока нет сохранённых звонков"
                                    } else {
                                        "Доступно звонков: $avail из $total"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = when {
                                        total == 0 -> MaterialTheme.colorScheme.onSurfaceVariant
                                        avail > 0 -> TurnplusColors.terminalGreen
                                        else -> TurnplusColors.terminalRed
                                    },
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                            if (poolState.calls.isNotEmpty()) {
                                OutlinedButton(
                                    onClick = { runCheck(null) },
                                    enabled = !checkingAll && !generating,
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    if (checkingAll) {
                                        CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp)
                                        Spacer(Modifier.width(6.dp))
                                        Text("Проверяем…", style = MaterialTheme.typography.labelMedium)
                                    } else {
                                        Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Проверить все", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                        }

                        if (poolState.calls.isNotEmpty()) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Использовать в TURNPLUS",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = "Выбирает рабочий звонок, закрепляет за сессией и переключается при отказе",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = poolState.usePoolInTurnplus,
                                    onCheckedChange = { enabled ->
                                        scope.launch {
                                            store.setUsePoolInTurnplus(enabled)
                                            if (enabled) {
                                                snackbar.showSnackbar("Пул подключён к TURNPLUS")
                                            }
                                        }
                                    },
                                )
                            }
                            if (onUseInTurnplus != null) {
                                Button(
                                    onClick = {
                                        scope.launch {
                                            store.setUsePoolInTurnplus(true)
                                            onUseInTurnplus()
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = TurnplusColors.terminalGreen,
                                        contentColor = Color.Black,
                                    ),
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Icon(Icons.Outlined.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Использовать в TURNPLUS", fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }

                        Text(
                            text = "Проверка в пуле тестирует приглашение, вход в конференцию и TURN-соединение. Полный тест туннеля до VPS — на Главной и в Диагностике.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // ─── Карточки звонков пула ───
            items(poolState.calls, key = { it.id }) { call ->
                VkCallRowCard(
                    call = call,
                    isPinned = poolState.activeSessionHash == call.hash,
                    checkingAny = checkingAll || generating,
                    onRecheck = { runCheck(listOf(call.hash)) },
                    onCopy = {
                        clipboard.setText(AnnotatedString(call.joinUrl))
                        scope.launch { snackbar.showSnackbar("Ссылка скопирована") }
                    },
                    onDelete = {
                        scope.launch { store.removeCall(call.id) }
                    },
                )
            }
        }
    }

    if (showAddManualDialog) {
        var manualInput by remember { mutableStateOf("") }
        var manualError by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showAddManualDialog = false },
            title = { Text("Добавить звонок") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = manualInput,
                        onValueChange = {
                            manualInput = it
                            manualError = null
                        },
                        label = { Text("Ссылка или хеш звонка") },
                        placeholder = { Text("https://vk.com/call/join/... или https://ok.ru/joincall/...") },
                        isError = manualError != null,
                        supportingText = manualError?.let { msg -> { Text(msg) } },
                        singleLine = false,
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val hashes = VkCallPoolLogic.parseInviteHashes(manualInput)
                        if (hashes.isEmpty()) {
                            manualError = "Укажите корректную ссылку vk.com/call/join/... или ok.ru/joincall/..."
                            return@TextButton
                        }
                        showAddManualDialog = false
                        scope.launch {
                            store.addCalls(
                                hashes = hashes,
                                source = VkCallSource.MANUAL,
                                replaceGenerated = false,
                                autoEnablePool = true,
                            )
                            runCheck(hashes)
                        }
                    },
                ) { Text("Добавить и проверить") }
            },
            dismissButton = {
                TextButton(onClick = { showAddManualDialog = false }) { Text("Отмена") }
            },
        )
    }
}

@Composable
private fun VkCallRowCard(
    call: VkPoolCall,
    isPinned: Boolean,
    checkingAny: Boolean,
    onRecheck: () -> Unit,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
) {
    val (statusLabel, statusColor) = when (call.status) {
        VkCallStatus.WORKING -> "Работает" to TurnplusColors.terminalGreen
        VkCallStatus.CHECKING -> "Проверяется" to TurnplusColors.terminalBlue
        VkCallStatus.UNREACHABLE -> "Не отвечает" to TurnplusColors.terminalRed
        VkCallStatus.CAPTCHA -> "Капча" to TurnplusColors.terminalBlue
        VkCallStatus.RATE_LIMITED -> "Лимит" to TurnplusColors.terminalRed
        VkCallStatus.UNKNOWN -> "Не проверен" to TurnplusColors.idle
    }

    val borderColor = when {
        isPinned -> TurnplusColors.terminalGreen.copy(alpha = 0.7f)
        call.status == VkCallStatus.UNREACHABLE -> TurnplusColors.terminalRed.copy(alpha = 0.35f)
        else -> MaterialTheme.colorScheme.outlineVariant
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = call.label,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                if (call.status == VkCallStatus.CHECKING) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = statusColor,
                    )
                    Spacer(Modifier.width(6.dp))
                } else {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(statusColor),
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = buildString {
                        append(statusLabel)
                        if (call.status == VkCallStatus.WORKING && call.connectLatencyMs != null) {
                            append(" · ${call.connectLatencyMs} мс")
                        }
                    },
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = statusColor,
                )
            }

            Text(
                text = call.joinUrl,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            val meta = buildList {
                if (isPinned) add("Закреплён за сессией")
                if (call.excludedUntilCheck) add("Исключён до повторной проверки")
                call.lastCheckedAtMs?.let { ts -> add("Проверен: ${formatCheckTime(ts)}") }
                if (call.apiLatencyMs != null && call.turnLatencyMs != null && call.status == VkCallStatus.WORKING) {
                    add("API ${call.apiLatencyMs} мс · TURN ${call.turnLatencyMs} мс")
                }
            }
            if (meta.isNotEmpty()) {
                Text(
                    text = meta.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isPinned) TurnplusColors.terminalGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (!call.lastError.isNullOrBlank() && call.status != VkCallStatus.WORKING) {
                Text(
                    text = call.lastError,
                    style = MaterialTheme.typography.labelSmall,
                    color = TurnplusColors.terminalRed,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onRecheck, enabled = !checkingAny) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "Проверить", modifier = Modifier.size(18.dp))
                }
                IconButton(onClick = onCopy) {
                    Icon(Icons.Outlined.ContentCopy, contentDescription = "Копировать ссылку", modifier = Modifier.size(18.dp))
                }
                IconButton(onClick = onDelete, enabled = !checkingAny) {
                    Icon(
                        Icons.Outlined.DeleteOutline,
                        contentDescription = "Удалить",
                        tint = TurnplusColors.terminalRed,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

private fun formatCheckTime(timestampMs: Long): String {
    val diffSec = ((System.currentTimeMillis() - timestampMs) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60 -> "только что"
        diffSec < 3600 -> "${diffSec / 60} мин назад"
        else -> SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(timestampMs))
    }
}
