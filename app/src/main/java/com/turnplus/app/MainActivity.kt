// TURNPLUS Client — точка входа UI.
// ComponentActivity + Compose: компактный NavigationBar с 3 вкладками
// (Главная, Подписки, Логи), вложенные экраны Диагностика/Настройки с BackHandler
// и VpnService-флоу разрешения через ActivityResult API.
package com.turnplus.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Article
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import com.turnplus.app.settings.AppSettings
import com.turnplus.app.tunnel.ConnectionManager
import com.turnplus.app.tunnel.TunnelService
import com.turnplus.app.ui.deploy.DeployScreen
import com.turnplus.app.ui.diagnostics.DiagnosticsScreen
import com.turnplus.app.ui.home.HomeScreen
import com.turnplus.app.ui.logs.LogsScreen
import com.turnplus.app.ui.onboarding.OnboardingScreen
import com.turnplus.app.ui.settings.SettingsScreen
import com.turnplus.app.ui.subscriptions.SubscriptionsScreen
import com.turnplus.app.ui.theme.TurnplusTheme
import com.turnplus.app.ui.vk.MyVkCallsScreen
import com.turnplus.core.engine.EngineState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Единственная Activity приложения (манифест: `.MainActivity`).
 * ComponentActivity — edge-to-edge с тёмными системными барами.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            TurnplusTheme {
                AppScaffold(activity = this)
            }
        }
    }
}

/** 3 лаконичные вкладки нижней навигации (без переноса слов). */
private enum class MainTab(val label: String, val icon: ImageVector) {
    HOME("Главная", Icons.Outlined.VpnKey),
    SUBSCRIPTIONS("Подписки", Icons.Outlined.Link),
    LOGS("Логи", Icons.AutoMirrored.Outlined.Article),
}

/** Вложенные экраны, открываемые с Главной или из Подписок. */
private enum class OverlayScreen {
    DIAGNOSTICS,
    SETTINGS,
    DEPLOY,
    VK_CALLS,
}

@Composable
fun AppScaffold(activity: ComponentActivity) {
    val context: Context = activity
    val scope = rememberCoroutineScope()
    val appSettings = remember(context) { AppSettings(context) }
    val onboardingDone by remember(appSettings) { appSettings.onboardingDone() }
        .collectAsState(initial = null)

    var pendingConnect by rememberSaveable { mutableStateOf(false) }
    var pendingOpenLogs by rememberSaveable { mutableStateOf(false) }
    var autoConnectDone by rememberSaveable { mutableStateOf(false) }
    var selectedTab by rememberSaveable { mutableStateOf(MainTab.HOME) }
    var activeOverlay by rememberSaveable { mutableStateOf<OverlayScreen?>(null) }
    var returnOverlay by rememberSaveable { mutableStateOf<OverlayScreen?>(null) }

    fun openVkCallsFrom(caller: OverlayScreen?) {
        returnOverlay = caller
        activeOverlay = OverlayScreen.VK_CALLS
    }

    fun closeCurrentOverlay() {
        if (activeOverlay == OverlayScreen.VK_CALLS && returnOverlay != null) {
            activeOverlay = returnOverlay
            returnOverlay = null
        } else {
            activeOverlay = null
        }
    }

    BackHandler(enabled = activeOverlay != null) {
        closeCurrentOverlay()
    }

    suspend fun connectAndStartService(openLogsIfEnabled: Boolean) {
        if (openLogsIfEnabled && AppSettings(context).openLogsOnConnect().first()) {
            selectedTab = MainTab.LOGS
        }
        val connectResult = ConnectionManager.connect(context, activity)
        val state = ConnectionManager.uiState.value.engineState
        if (connectResult.isSuccess &&
            (state is EngineState.Connected || state is EngineState.Connecting)
        ) {
            TunnelService.start(context)
        }
    }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && pendingConnect) {
            val openLogs = pendingOpenLogs
            scope.launch { connectAndStartService(openLogsIfEnabled = openLogs) }
        }
        pendingConnect = false
        pendingOpenLogs = false
    }

    fun connectWithPermissionFlow(fromUser: Boolean) {
        scope.launch {
            val prepareIntent: Intent? = ConnectionManager.prepareIntent(context)
            if (prepareIntent != null) {
                pendingConnect = true
                pendingOpenLogs = fromUser
                vpnPermissionLauncher.launch(prepareIntent)
            } else {
                connectAndStartService(openLogsIfEnabled = fromUser)
            }
        }
    }

    LaunchedEffect(onboardingDone) {
        if (onboardingDone != true || autoConnectDone) return@LaunchedEffect
        autoConnectDone = true
        val autoConnect = appSettings.autoConnect().first()
        if (!autoConnect) return@LaunchedEffect
        if (ConnectionManager.uiState.value.engineState is EngineState.Connected) return@LaunchedEffect
        delay(1000)
        connectWithPermissionFlow(fromUser = false)
    }

    when (onboardingDone) {
        null -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background),
            )
            return
        }

        false -> {
            OnboardingScreen(
                onFinish = {
                    scope.launch { appSettings.setOnboardingDone(true) }
                },
            )
            return
        }

        true -> Unit
    }

    when (activeOverlay) {
        OverlayScreen.DIAGNOSTICS -> {
            DiagnosticsScreen(
                context = context,
                onBack = { activeOverlay = null },
            )
        }

        OverlayScreen.SETTINGS -> {
            SettingsScreen(
                context = context,
                onBack = { closeCurrentOverlay() },
                onOpenVkCalls = { openVkCallsFrom(OverlayScreen.SETTINGS) },
            )
        }

        OverlayScreen.DEPLOY -> {
            DeployScreen(
                context = context,
                onBack = { closeCurrentOverlay() },
                onOpenVkCalls = { openVkCallsFrom(OverlayScreen.DEPLOY) },
            )
        }

        OverlayScreen.VK_CALLS -> {
            MyVkCallsScreen(
                context = context,
                onBack = { closeCurrentOverlay() },
                onUseInTurnplus = { closeCurrentOverlay() },
            )
        }

        null -> {
            Scaffold(
                bottomBar = {
                    Column {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                            MainTab.entries.forEach { tab ->
                                NavigationBarItem(
                                    selected = selectedTab == tab,
                                    onClick = { selectedTab = tab },
                                    icon = { Icon(tab.icon, contentDescription = tab.label) },
                                    label = {
                                        Text(
                                            text = tab.label,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    },
                                )
                            }
                        }
                    }
                },
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                ) {
                    when (selectedTab) {
                        MainTab.HOME -> HomeScreen(
                            context = context,
                            onVpnPermissionNeeded = { connectWithPermissionFlow(fromUser = true) },
                            onOpenDiagnostics = { activeOverlay = OverlayScreen.DIAGNOSTICS },
                            onOpenSettings = { activeOverlay = OverlayScreen.SETTINGS },
                            onOpenSubscriptions = { selectedTab = MainTab.SUBSCRIPTIONS },
                            onOpenDeploy = { activeOverlay = OverlayScreen.DEPLOY },
                            onOpenVkCalls = { openVkCallsFrom(null) },
                        )

                        MainTab.SUBSCRIPTIONS -> SubscriptionsScreen(
                            context = context,
                            onOpenDiagnostics = { activeOverlay = OverlayScreen.DIAGNOSTICS },
                            onOpenSettings = { activeOverlay = OverlayScreen.SETTINGS },
                            onOpenDeploy = { activeOverlay = OverlayScreen.DEPLOY },
                        )

                        MainTab.LOGS -> LogsScreen(
                            context = context,
                            onOpenDiagnostics = { activeOverlay = OverlayScreen.DIAGNOSTICS },
                        )
                    }
                }
            }
        }
    }
}
