// TURNPLUS Client — точка входа UI.
// ComponentActivity + Compose: каркас с 6 вкладками (NavigationBar),
// VpnService-флоу разрешения через ActivityResult API и автоподключение.
package com.turnplus.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Article
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import com.turnplus.app.settings.AppSettings
import com.turnplus.app.tunnel.ConnectionManager
import com.turnplus.app.tunnel.TunnelService
import com.turnplus.app.ui.diagnostics.DiagnosticsScreen
import com.turnplus.app.ui.home.HomeScreen
import com.turnplus.app.ui.logs.LogsScreen
import com.turnplus.app.ui.servers.ServersScreen
import com.turnplus.app.ui.settings.SettingsScreen
import com.turnplus.app.ui.subscriptions.SubscriptionsScreen
import com.turnplus.app.ui.theme.TurnplusTheme
import com.turnplus.core.engine.EngineState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Единственная Activity приложения (манифест: `.MainActivity`).
 * ComponentActivity — AppCompat не используется; edge-to-edge с тёмными
 * системными барами (тема приложения всегда тёмная, dark-first).
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Тёмный стиль баров: светлые иконки на прозрачном фоне независимо от
        // системной темы (приложение всегда тёмное).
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

/** Вкладки нижней навигации (порядок по ТЗ). */
private enum class MainTab(val label: String, val icon: ImageVector) {
    HOME("Главная", Icons.Outlined.VpnKey),
    SERVERS("Серверы", Icons.Outlined.Dns),
    SUBSCRIPTIONS("Подписки", Icons.Outlined.Link),
    DIAGNOSTICS("Диагностика", Icons.Outlined.Speed),
    SETTINGS("Настройки", Icons.Outlined.Settings),
    LOGS("Логи", Icons.Outlined.Article),
}

/**
 * Каркас приложения: NavigationBar с 6 вкладками и общий VpnService-флоу
 * разрешения. Подключение (кнопка на «Главной» и автоподключение при старте)
 * всегда идёт через [connectWithPermissionFlow]: если разрешение ещё не выдано —
 * системный диалог (prepareIntent), после RESULT_OK — повторный connect.
 */
@Composable
fun AppScaffold(activity: ComponentActivity) {
    val context: Context = activity
    val scope = rememberCoroutineScope()

    // «После выдачи VpnService-разрешения нужно подключиться».
    var pendingConnect by rememberSaveable { mutableStateOf(false) }
    // Автоподключение выполняется один раз за сессию (не на каждый поворот экрана).
    var autoConnectDone by rememberSaveable { mutableStateOf(false) }

    /**
     * Connect + подъём FGS. Сервис поднимаем, только если после connect движок
     * действительно жив (Connected/Connecting): если пользователь успел нажать
     * «Отключить» в гонке кликов (state Stopped), сервис не переподключит его
     * заново. TunnelService.start не перезапускает живой движок — только
     * уведомление, локи и watchdog.
     */
    suspend fun connectAndStartService() {
        val connectResult = ConnectionManager.connect(context, activity)
        val state = ConnectionManager.uiState.value.engineState
        if (connectResult.isSuccess &&
            (state is EngineState.Connected || state is EngineState.Connecting)
        ) {
            TunnelService.start(context)
        }
    }

    // Современный ActivityResult-флоу вместо устаревшего onActivityResult:
    // числовой код запроса (ConnectionManager.REQUEST_VPN) не нужен — ключом
    // владеет сам launcher.
    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && pendingConnect) {
            scope.launch { connectAndStartService() }
        }
        pendingConnect = false
    }

    /**
     * Полный флоу подключения: prepareIntent != null → системный запрос
     * VpnService-разрешения, после выдачи — повторный connect;
     * разрешение уже выдано → connect сразу.
     */
    fun connectWithPermissionFlow() {
        scope.launch {
            val prepareIntent: Intent? = ConnectionManager.prepareIntent(context)
            if (prepareIntent != null) {
                pendingConnect = true
                vpnPermissionLauncher.launch(prepareIntent)
            } else {
                connectAndStartService()
            }
        }
    }

    // Автоподключение при старте: если включено в настройках — попытка
    // подключения через 1 с (с тем же permission-флоу), один раз за сессию.
    LaunchedEffect(Unit) {
        if (autoConnectDone) return@LaunchedEffect
        autoConnectDone = true
        val settings = AppSettings(context)
        val autoConnect = settings.autoConnect().first()
        if (!autoConnect) return@LaunchedEffect
        // Уже подключено (например, после смены конфигурации экрана) — не трогаем.
        val current = ConnectionManager.uiState.value
        if (current.engineState is EngineState.Connected) return@LaunchedEffect
        delay(1000)
        connectWithPermissionFlow()
    }

    var selectedTab by rememberSaveable { mutableStateOf(MainTab.HOME) }

    Scaffold(
        bottomBar = {
            NavigationBar {
                MainTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = selectedTab == tab,
                        onClick = { selectedTab = tab },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) },
                    )
                }
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            // Экраны подписок/настроек/логов создаются агентом dev-app-ui-b
            // (ui/subscriptions|settings|logs), контракт: XxxScreen(context: Context).
            when (selectedTab) {
                MainTab.HOME -> HomeScreen(
                    context = context,
                    onVpnPermissionNeeded = { connectWithPermissionFlow() },
                )
                MainTab.SERVERS -> ServersScreen(context)
                MainTab.SUBSCRIPTIONS -> SubscriptionsScreen(context)
                MainTab.DIAGNOSTICS -> DiagnosticsScreen(context)
                MainTab.SETTINGS -> SettingsScreen(context)
                MainTab.LOGS -> LogsScreen(context)
            }
        }
    }
}
