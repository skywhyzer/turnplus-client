// TURNPLUS Client — app: реальная пошаговая диагностика подключения (WDTT и sing-box).
package com.turnplus.app.diagnostics

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.PowerManager
import com.turnplus.app.logging.AppLogger
import com.turnplus.app.servers.ServerRegistry
import com.turnplus.app.settings.AppSettings
import com.turnplus.app.tunnel.ConnectionManager
import com.turnplus.core.engine.EngineState
import com.turnplus.core.engine.LatencyResult
import com.turnplus.core.engine.TestOutcome
import com.turnplus.core.engine.WdttConnectionMode
import com.turnplus.core.model.AppMode
import com.turnplus.core.model.ProxyProtocol
import com.turnplus.core.model.ServerEntry
import com.turnplus.core.net.NetworkDns
import com.turnplus.engine.wdtt.WdttDiagSessionState
import com.turnplus.engine.wdtt.WdttParamsCodec
import com.turnplus.engine.wdtt.network.GoDnsProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/** Статус отдельного шага диагностики. */
enum class DiagnosticCheckStatus {
    PENDING,
    RUNNING,
    PASS,
    WARN,
    FAIL,
    SKIPPED,
    UNAVAILABLE,
}

/** Результат одной проверки в диагностике. */
data class DiagnosticStepResult(
    val id: String,
    val title: String,
    val status: DiagnosticCheckStatus,
    val summary: String,
    val detail: String = "",
    val latencyMs: Long? = null,
)

/** Снимок последнего прогона диагностики подключения. */
data class DiagnosticSnapshot(
    val engineMode: AppMode,
    val engineDisplayName: String,
    val running: Boolean,
    val startedAtMs: Long,
    val finishedAtMs: Long? = null,
    val serverName: String,
    val serverSummary: String,
    val networkSummary: String,
    val dnsServers: List<String>,
    val vpnPermissionGranted: Boolean,
    val batteryOptimizationIgnored: Boolean?,
    val engineStateSummary: String,
    val steps: List<DiagnosticStepResult>,
    val verdictTitle: String = "",
    val verdictDetail: String = "",
    val verdictSeverity: DiagnosticCheckStatus = DiagnosticCheckStatus.PENDING,
    val recommendations: List<String> = emptyList(),
)

/**
 * Запускает реальную диагностику текущего подключения/выбранного сервера:
 * - системная сеть, DNS, VPN-разрешение, оптимизация батареи;
 * - для WDTT: `GoDnsProbe` + глубокая диагностика `libwdtt.so -diag` / `-diag-trigger`
 *   (TURN relay VK, ответ сервера, пароль, MTU 1100B, другие порты, STUN, alt-relay);
 * - для sing-box: `Libbox.checkConfig`, DNS-резолв хоста, TCP-проба (для VLESS)
 *   и реальная сквозная прокси-проба `UniversalEngine.testServer`.
 */
object ConnectionDiagnosticsRunner {

    private const val SOURCE = "Диагностика"
    private const val TCP_PROBE_TIMEOUT_MS = 4000

    private val _latestSnapshot = MutableStateFlow<DiagnosticSnapshot?>(null)
    val latestSnapshot: StateFlow<DiagnosticSnapshot?> = _latestSnapshot.asStateFlow()

    suspend fun runSelectedDiagnostics(
        context: Context,
        onProgress: (DiagnosticSnapshot) -> Unit = {},
    ): DiagnosticSnapshot = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val settings = AppSettings(appContext)
        val registry = ServerRegistry(appContext)
        val mode = settings.appMode().first()
        val engineName = if (mode == AppMode.WDTT) "WDTT" else "sing-box"
        val startedAt = System.currentTimeMillis()

        ConnectionManager.attachEngineLogs(appContext, mode)

        val selectedId = if (mode == AppMode.WDTT) {
            settings.selectedWdttServerId().first()
        } else {
            settings.selectedProxyServerId().first()
        }
        val entry = if (selectedId.isNotBlank()) registry.byId(selectedId) else null

        val netInfo = inspectNetwork(appContext)
        val vpnGranted = VpnService.prepare(appContext) == null
        val batteryIgnored = isIgnoringBatteryOptimizations(appContext)
        val engineStateSummary = formatEngineState(ConnectionManager.uiState.value.engineState)

        val steps = mutableListOf<DiagnosticStepResult>()

        fun emitSnapshot(
            running: Boolean = true,
            verdictTitle: String = "",
            verdictDetail: String = "",
            verdictSeverity: DiagnosticCheckStatus = DiagnosticCheckStatus.PENDING,
            recommendations: List<String> = emptyList(),
            finishedAtMs: Long? = null,
        ): DiagnosticSnapshot {
            val snap = DiagnosticSnapshot(
                engineMode = mode,
                engineDisplayName = engineName,
                running = running,
                startedAtMs = startedAt,
                finishedAtMs = finishedAtMs,
                serverName = entry?.displayName?.ifBlank { entry.id } ?: "Сервер не выбран",
                serverSummary = describeServer(entry),
                networkSummary = netInfo.summary,
                dnsServers = netInfo.dnsServers,
                vpnPermissionGranted = vpnGranted,
                batteryOptimizationIgnored = batteryIgnored,
                engineStateSummary = engineStateSummary,
                steps = steps.toList(),
                verdictTitle = verdictTitle,
                verdictDetail = verdictDetail,
                verdictSeverity = verdictSeverity,
                recommendations = recommendations,
            )
            _latestSnapshot.value = snap
            onProgress(snap)
            return snap
        }

        fun upsertStep(step: DiagnosticStepResult) {
            val idx = steps.indexOfFirst { it.id == step.id }
            if (idx >= 0) steps[idx] = step else steps.add(step)
            emitSnapshot()
        }

        AppLogger.info(SOURCE, "Запуск диагностики ($engineName): сервер=${entry?.displayName ?: "не выбран"}")

        // 1. Системная сеть
        upsertStep(
            DiagnosticStepResult(
                id = "network",
                title = "Физическая сеть",
                status = if (netInfo.hasInternet) DiagnosticCheckStatus.PASS else DiagnosticCheckStatus.FAIL,
                summary = netInfo.summary,
                detail = if (netInfo.dnsServers.isNotEmpty()) {
                    "Системные DNS: ${netInfo.dnsServers.joinToString(", ")}"
                } else {
                    "Системные DNS не определены"
                },
            ),
        )

        // 2. VPN-разрешение и фон
        val wdttConnMode = settings.wdttOverrideParams().connectionMode
        val vpnStepStatus = when {
            mode == AppMode.WDTT && wdttConnMode == WdttConnectionMode.SOCKS -> DiagnosticCheckStatus.SKIPPED
            vpnGranted -> DiagnosticCheckStatus.PASS
            else -> DiagnosticCheckStatus.WARN
        }
        val vpnStepSummary = when (vpnStepStatus) {
            DiagnosticCheckStatus.SKIPPED -> "Не требуется для локального SOCKS5"
            DiagnosticCheckStatus.PASS -> "Разрешение VpnService выдано"
            else -> "Разрешение VpnService не выдано — запросится при подключении"
        }
        upsertStep(
            DiagnosticStepResult(
                id = "vpn_perm",
                title = "Разрешение VPN",
                status = vpnStepStatus,
                summary = vpnStepSummary,
            ),
        )

        upsertStep(
            DiagnosticStepResult(
                id = "battery",
                title = "Фоновая работа",
                status = when (batteryIgnored) {
                    true -> DiagnosticCheckStatus.PASS
                    false -> DiagnosticCheckStatus.WARN
                    null -> DiagnosticCheckStatus.UNAVAILABLE
                },
                summary = when (batteryIgnored) {
                    true -> "Исключение из оптимизации батареи активно"
                    false -> "Оптимизация батареи включена — система может останавливать туннель в фоне"
                    null -> "Статус оптимизации батареи недоступен"
                },
            ),
        )

        if (!netInfo.hasInternet) {
            return@withContext emitSnapshot(
                running = false,
                finishedAtMs = System.currentTimeMillis(),
                verdictTitle = "Нет активного подключения к интернету",
                verdictDetail = "На устройстве не обнаружена активная физическая сеть (Wi-Fi / мобильная сеть).",
                verdictSeverity = DiagnosticCheckStatus.FAIL,
                recommendations = listOf("Включите Wi-Fi или мобильную передачу данных и повторите проверку."),
            )
        }

        if (entry == null) {
            return@withContext emitSnapshot(
                running = false,
                finishedAtMs = System.currentTimeMillis(),
                verdictTitle = "Сервер для проверки не выбран",
                verdictDetail = "Выберите сервер режима $engineName на главной вкладке или добавьте подписку.",
                verdictSeverity = DiagnosticCheckStatus.WARN,
                recommendations = listOf("Выберите сервер в списке на Главной и запустите диагностику повторно."),
            )
        }

        return@withContext when (entry) {
            is ServerEntry.Wdtt -> runWdttDiagnostics(
                appContext = appContext,
                settings = settings,
                entry = entry,
                systemDns = netInfo.dnsServers,
                upsertStep = ::upsertStep,
                finish = { title, detail, sev, recs ->
                    emitSnapshot(
                        running = false,
                        finishedAtMs = System.currentTimeMillis(),
                        verdictTitle = title,
                        verdictDetail = detail,
                        verdictSeverity = sev,
                        recommendations = recs,
                    )
                },
            )

            is ServerEntry.Universal -> runSingBoxDiagnostics(
                appContext = appContext,
                settings = settings,
                entry = entry,
                upsertStep = ::upsertStep,
                finish = { title, detail, sev, recs ->
                    emitSnapshot(
                        running = false,
                        finishedAtMs = System.currentTimeMillis(),
                        verdictTitle = title,
                        verdictDetail = detail,
                        verdictSeverity = sev,
                        recommendations = recs,
                    )
                },
            )
        }
    }

    private suspend fun runWdttDiagnostics(
        appContext: Context,
        settings: AppSettings,
        entry: ServerEntry.Wdtt,
        systemDns: List<String>,
        upsertStep: (DiagnosticStepResult) -> Unit,
        finish: (String, String, DiagnosticCheckStatus, List<String>) -> DiagnosticSnapshot,
    ): DiagnosticSnapshot {
        val params = ConnectionManager.buildEffectiveWdttParams(appContext, entry.server)

        // DNS precheck до VK
        upsertStep(
            DiagnosticStepResult(
                id = "wdtt_dns",
                title = "DNS для VK (${params.goDns})",
                status = DiagnosticCheckStatus.RUNNING,
                summary = "Проверка резолва login.vk.ru…",
            ),
        )
        val dnsStarted = System.currentTimeMillis()
        val dnsRes = GoDnsProbe.check(params.goDns, networkDns = systemDns)
        val dnsMs = (System.currentTimeMillis() - dnsStarted).coerceAtLeast(1L)
        upsertStep(
            DiagnosticStepResult(
                id = "wdtt_dns",
                title = "DNS для VK (${dnsRes.title})",
                status = if (dnsRes.reachable) DiagnosticCheckStatus.PASS else DiagnosticCheckStatus.FAIL,
                summary = if (dnsRes.reachable) "Доступен (${dnsMs} мс)" else "Не отвечает",
                detail = dnsRes.statusText,
                latencyMs = if (dnsRes.reachable) dnsMs else null,
            ),
        )

        val wdttEngine = ConnectionManager.wdttEngine(appContext)
        val diagState: WdttDiagSessionState = coroutineScope {
            val watcher = launch {
                wdttEngine.diagnosticsState.collect { st ->
                    if (st == null) return@collect
                    st.steps.forEach { goStep ->
                        upsertStep(
                            DiagnosticStepResult(
                                id = "go_${goStep.id}",
                                title = goStep.title.ifBlank { goStep.id },
                                status = mapGoDiagStatus(goStep.state),
                                summary = goStep.text.ifBlank { goStep.state },
                            ),
                        )
                    }
                }
            }
            try {
                wdttEngine.runDeepDiagnostics(params)
            } finally {
                watcher.cancel()
            }
        }

        // Отображаем финальные шаги, если последний эмит пришёл впритык
        diagState.steps.forEach { goStep ->
            upsertStep(
                DiagnosticStepResult(
                    id = "go_${goStep.id}",
                    title = goStep.title.ifBlank { goStep.id },
                    status = mapGoDiagStatus(goStep.state),
                    summary = goStep.text.ifBlank { goStep.state },
                ),
            )
        }

        val verdict = diagState.verdict
        val sev = when (verdict?.sev) {
            "ok" -> DiagnosticCheckStatus.PASS
            "warn" -> DiagnosticCheckStatus.WARN
            "error" -> DiagnosticCheckStatus.FAIL
            else -> DiagnosticCheckStatus.WARN
        }

        val recs = buildList {
            if (!dnsRes.reachable) {
                add("Смените DNS для VK в настройках WDTT (например, Оператор / Яндекс / Cloudflare / DoH).")
            }
            verdict?.actions?.forEach { action ->
                when {
                    action == "switch_tcp" -> add("Переключите транспорт TURN на TCP в настройках WDTT.")
                    action == "switch_udp" -> add("Переключите транспорт TURN на UDP в настройках WDTT.")
                    action == "switch_raw" -> add("Попробуйте транспорт на устройстве Raw TUN.")
                    action == "switch_wg" -> add("Попробуйте стандартный транспорт WireGuard (VPN).")
                    action == "reconnect" -> if (ConnectionManager.uiState.value.engineState is EngineState.Connected) {
                        add("Путь до сервера исправен — соединение активно.")
                    } else {
                        add("Путь до сервера исправен — повторите подключение.")
                    }
                    action.startsWith("use_turn:") ->
                        add("При повторяющихся сбоях укажите рабочий TURN-хост: ${action.substringAfter("use_turn:")}")
                }
            }
        }.distinct()

        val vTitle = verdict?.title ?: "Диагностика WDTT завершена"
        val vDetail = buildString {
            append(verdict?.text ?: "Нет подробного вердикта от движка.")
            val rtt = verdict?.facts?.get("rtt_ms")
            if (!rtt.isNullOrBlank()) append("\nRTT до сервера через VK TURN: $rtt мс")
            val turn = verdict?.facts?.get("turn")
            val tr = verdict?.facts?.get("transport")
            if (!turn.isNullOrBlank()) append("\nTURN relay: $turn (${tr.orEmpty().uppercase()})")
        }
        AppLogger.info(SOURCE, "Итог WDTT-диагностики: $vTitle")
        return finish(vTitle, vDetail, sev, recs)
    }

    private suspend fun runSingBoxDiagnostics(
        appContext: Context,
        settings: AppSettings,
        entry: ServerEntry.Universal,
        upsertStep: (DiagnosticStepResult) -> Unit,
        finish: (String, String, DiagnosticCheckStatus, List<String>) -> DiagnosticSnapshot,
    ): DiagnosticSnapshot {
        val spec = entry.server
        val engine = ConnectionManager.universalEngine(appContext)
        val tun = settings.tunParams()

        // 1. Валидация конфигурации sing-box / Xray
        upsertStep(
            DiagnosticStepResult(
                id = "sb_config",
                title = "Конфигурация sing-box",
                status = DiagnosticCheckStatus.RUNNING,
                summary = "Проверка JSON-конфига ядром libbox (${engine.coreVersion()})…",
            ),
        )
        val cfgRes = engine.validateConfig(spec, tun)
        upsertStep(
            DiagnosticStepResult(
                id = "sb_config",
                title = "Конфигурация sing-box",
                status = if (cfgRes.isSuccess) DiagnosticCheckStatus.PASS else DiagnosticCheckStatus.FAIL,
                summary = cfgRes.getOrElse { it.message ?: "Ошибка конфигурации" },
                detail = "Версия libbox: ${engine.coreVersion()}",
            ),
        )
        if (cfgRes.isFailure) {
            return finish(
                "Ошибка конфигурации сервера",
                cfgRes.exceptionOrNull()?.message ?: "Конфигурация не прошла проверку libbox.checkConfig",
                DiagnosticCheckStatus.FAIL,
                listOf("Проверьте корректность ссылки сервера (${spec.protocolLabel}) или обновите подписку."),
            )
        }

        // 2. Системный DNS резолв адреса сервера
        val host = spec.host.trim()
        val isIp = isIpLiteral(host)
        var resolvedIp = host
        if (isIp) {
            upsertStep(
                DiagnosticStepResult(
                    id = "sb_dns",
                    title = "DNS-резолв сервера",
                    status = DiagnosticCheckStatus.SKIPPED,
                    summary = "Адрес задан как IP ($host) — DNS не требуется",
                ),
            )
        } else {
            upsertStep(
                DiagnosticStepResult(
                    id = "sb_dns",
                    title = "DNS-резолв сервера",
                    status = DiagnosticCheckStatus.RUNNING,
                    summary = "Резолв адреса сервера…",
                ),
            )
            val dnsStart = System.currentTimeMillis()
            val dnsOutcome = runCatching { InetAddress.getAllByName(host) }
            val dnsMs = (System.currentTimeMillis() - dnsStart).coerceAtLeast(1L)
            if (dnsOutcome.isSuccess) {
                val addrs = dnsOutcome.getOrThrow()
                resolvedIp = addrs.firstOrNull()?.hostAddress ?: host
                upsertStep(
                    DiagnosticStepResult(
                        id = "sb_dns",
                        title = "DNS-резолв сервера",
                        status = DiagnosticCheckStatus.PASS,
                        summary = "Разрешён за $dnsMs мс (${addrs.size} адрес(ов))",
                        latencyMs = dnsMs,
                    ),
                )
            } else {
                val err = dnsOutcome.exceptionOrNull()?.message ?: "Хост не найден"
                upsertStep(
                    DiagnosticStepResult(
                        id = "sb_dns",
                        title = "DNS-резолв сервера",
                        status = DiagnosticCheckStatus.FAIL,
                        summary = "Не удалось разрешить домен: $err",
                    ),
                )
                return finish(
                    "DNS не находит адрес сервера",
                    err,
                    DiagnosticCheckStatus.FAIL,
                    listOf("Проверьте интернет-соединение, DNS сети или актуальность домена сервера."),
                )
            }
        }

        // 3. TCP-доступность порта (только для TCP-протоколов; для Hysteria2 явно пропускаем)
        if (spec.protocol == ProxyProtocol.HYSTERIA2) {
            upsertStep(
                DiagnosticStepResult(
                    id = "sb_tcp",
                    title = "TCP-доступность порта ${spec.port}",
                    status = DiagnosticCheckStatus.SKIPPED,
                    summary = "Hysteria2 использует UDP/QUIC — TCP-проверка не применяется",
                ),
            )
        } else {
            upsertStep(
                DiagnosticStepResult(
                    id = "sb_tcp",
                    title = "TCP-доступность порта ${spec.port}",
                    status = DiagnosticCheckStatus.RUNNING,
                    summary = "TCP handshake с портом ${spec.port}…",
                ),
            )
            val tcpStart = System.currentTimeMillis()
            val tcpResult = runCatching {
                Socket().use { sock ->
                    sock.connect(InetSocketAddress(resolvedIp, spec.port), TCP_PROBE_TIMEOUT_MS)
                }
            }
            val tcpMs = (System.currentTimeMillis() - tcpStart).coerceAtLeast(1L)
            upsertStep(
                DiagnosticStepResult(
                    id = "sb_tcp",
                    title = "TCP-доступность порта ${spec.port}",
                    status = if (tcpResult.isSuccess) DiagnosticCheckStatus.PASS else DiagnosticCheckStatus.WARN,
                    summary = if (tcpResult.isSuccess) {
                        "TCP-порт ${spec.port} открыт ($tcpMs мс)"
                    } else {
                        "TCP не ответил: ${tcpResult.exceptionOrNull()?.message ?: "таймаут"}"
                    },
                    latencyMs = if (tcpResult.isSuccess) tcpMs else null,
                ),
            )
        }

        // 4. Реальная сквозная прокси-проба через эфемерный sing-box / Xray
        upsertStep(
            DiagnosticStepResult(
                id = "sb_probe",
                title = "Сквозная проба прокси (${spec.protocolLabel})",
                status = DiagnosticCheckStatus.RUNNING,
                summary = "HTTP-запрос через ядро sing-box…",
            ),
        )
        val probeResults = ConnectionManager.testAllForSingle(appContext, entry)
        val probeStatus = when (probeResults.outcome) {
            TestOutcome.SUCCESS -> DiagnosticCheckStatus.PASS
            TestOutcome.TIMEOUT -> DiagnosticCheckStatus.WARN
            else -> DiagnosticCheckStatus.FAIL
        }
        upsertStep(
            DiagnosticStepResult(
                id = "sb_probe",
                title = "Сквозная проба прокси (${spec.protocolLabel})",
                status = probeStatus,
                summary = probeResults.message.ifBlank { probeResults.outcome.name },
                latencyMs = probeResults.latencyMs,
            ),
        )

        val recs = when (probeResults.outcome) {
            TestOutcome.SUCCESS -> listOf("Сервер готов к работе.")
            TestOutcome.AUTH_ERROR -> listOf("Проверьте UUID / пароль в ссылке сервера или обновите подписку.")
            TestOutcome.TIMEOUT, TestOutcome.UNREACHABLE -> listOf(
                "Сервер не отвечает через текущую сеть — попробуйте переключить Wi-Fi / мобильную сеть или выбрать другой сервер.",
            )
            TestOutcome.TUNNEL_ERROR -> listOf(
                "Ошибка TLS/Reality/транспорта — проверьте SNI, pbk или выберите другой профиль.",
            )
            TestOutcome.CONFIG_ERROR -> listOf("Параметры ссылки некорректны — обновите подписку.")
        }
        val title = when (probeResults.outcome) {
            TestOutcome.SUCCESS -> "Подключение sing-box в порядке (${probeResults.latencyMs ?: "—"} мс)"
            TestOutcome.TIMEOUT -> "Превышен таймаут ответа сервера"
            TestOutcome.UNREACHABLE -> "Сервер недоступен"
            TestOutcome.AUTH_ERROR -> "Ошибка авторизации на сервере"
            TestOutcome.CONFIG_ERROR -> "Ошибка конфигурации профиля"
            TestOutcome.TUNNEL_ERROR -> "Ошибка установки прокси-туннеля"
        }
        AppLogger.info(SOURCE, "Итог sing-box-диагностики: $title")
        return finish(title, probeResults.message, probeStatus, recs)
    }

    private fun mapGoDiagStatus(state: String): DiagnosticCheckStatus = when (state) {
        "ok" -> DiagnosticCheckStatus.PASS
        "fail" -> DiagnosticCheckStatus.FAIL
        "warn" -> DiagnosticCheckStatus.WARN
        "skip" -> DiagnosticCheckStatus.SKIPPED
        "run" -> DiagnosticCheckStatus.RUNNING
        else -> DiagnosticCheckStatus.PENDING
    }

    private data class NetworkInfo(
        val hasInternet: Boolean,
        val summary: String,
        val dnsServers: List<String>,
    )

    private fun inspectNetwork(context: Context): NetworkInfo {
        val cm = context.getSystemService(ConnectivityManager::class.java)
            ?: return NetworkInfo(false, "ConnectivityManager недоступен", emptyList())
        val active = cm.activeNetwork
            ?: return NetworkInfo(false, "Нет активной сети", emptyList())
        val caps = cm.getNetworkCapabilities(active)
        val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val transport = when {
            caps == null -> "Неизвестно"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Мобильная сеть"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN (поверх сети)"
            else -> "Другая сеть"
        }
        val metered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
        val iface = cm.getLinkProperties(active)?.interfaceName.orEmpty()
        val dns = NetworkDns.current(context)
        val summary = buildString {
            append(transport)
            if (iface.isNotBlank()) append(" ($iface)")
            if (metered) append(" · лимитная")
        }
        return NetworkInfo(hasInternet, summary, dns)
    }

    private fun isIgnoringBatteryOptimizations(context: Context): Boolean? = runCatching {
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName)
    }.getOrNull()

    private fun formatEngineState(state: EngineState): String = when (state) {
        EngineState.Idle -> "Ожидание (не запущен)"
        is EngineState.Connecting -> "Подключение: ${state.step}"
        EngineState.Connected -> "Подключено"
        is EngineState.Failed -> "Ошибка: ${state.message}"
        EngineState.Stopped -> "Остановлен"
    }

    private fun describeServer(entry: ServerEntry?): String = when (entry) {
        null -> "не выбран"
        is ServerEntry.Wdtt -> {
            val port = entry.server.peer.substringAfter(':', "56000")
            "WDTT · порт $port"
        }
        is ServerEntry.Universal -> "${entry.server.protocolLabel} · порт ${entry.server.port}"
    }

    private fun isIpLiteral(host: String): Boolean {
        val cleaned = host.removePrefix("[").removeSuffix("]")
        return cleaned.isNotEmpty() && (cleaned.all { it in '0'..'9' || it == '.' } || cleaned.contains(':'))
    }
}
