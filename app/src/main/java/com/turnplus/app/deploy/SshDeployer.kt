// TURNPLUS Client — app: SSH/SFTP деплой движка turnplus-server на VPS и импорт в клиент.
package com.turnplus.app.deploy

import android.content.Context
import android.net.Uri
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.turnplus.app.logging.AppLogger
import com.turnplus.app.servers.GeoIpResolver
import com.turnplus.app.servers.ServerRegistry
import com.turnplus.app.settings.AppSettings
import com.turnplus.app.subscription.normalizeVkHashes
import com.turnplus.core.model.AppMode
import com.turnplus.core.model.WdttServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.security.SecureRandom
import java.util.Properties
import java.util.concurrent.TimeUnit

data class DeployState(
    val isRunning: Boolean = false,
    val activeServerId: String = "",
    val progress: Float = 0f,
    val step: String = "",
    val lastSuccess: String? = null,
    val lastError: String? = null,
)

/**
 * Разобранный маркер установщика `turnplus-deploy.sh` (одна строка вывода).
 * Старые маркеры (PROGRESS/ADMIN_PIN/DIAG_KEY/VERSION/ERROR/DEPLOY_OK) сохранены как есть,
 * новые (AGENT_PORT, AGENT_PIN, MODE, REALITY_...) добавлены для серверов 0.3.0+.
 */
sealed interface DeployMarker {
    data class Progress(val frac: Float, val label: String) : DeployMarker
    data class AdminPin(val pin: String) : DeployMarker
    data class DiagKey(val dk: String) : DeployMarker
    data class Version(val version: String) : DeployMarker
    data class AgentPort(val port: Int) : DeployMarker
    data class AgentPin(val pin: String) : DeployMarker
    data class Mode(val mode: String) : DeployMarker
    data class RealitySni(val sni: String) : DeployMarker
    data class RealityPubKey(val pbk: String) : DeployMarker
    data class RealityShortId(val sid: String) : DeployMarker
    data class ScriptError(val msg: String) : DeployMarker
    object DeployOk : DeployMarker
    object UninstallOk : DeployMarker
}

/**
 * Разбирает одну строку вывода установщика в [DeployMarker].
 * Чистая функция (без побочных эффектов) — пригодна для юнит-тестов.
 * Возвращает `null` для всех прочих строк (обычный лог скрипта).
 */
fun parseDeployMarkerLine(line: String): DeployMarker? {
    val raw = line.trim()
    if (raw.isEmpty()) return null
    return when {
        raw == "TURNPLUS_DEPLOY_OK" -> DeployMarker.DeployOk
        raw == "TURNPLUS_UNINSTALL_OK" -> DeployMarker.UninstallOk
        raw.startsWith("TURNPLUS_PROGRESS|") -> {
            val parts = raw.split('|', limit = 3)
            DeployMarker.Progress(
                frac = parts.getOrNull(1)?.toFloatOrNull() ?: 0.5f,
                label = parts.getOrNull(2).orEmpty(),
            )
        }

        raw.startsWith("TURNPLUS_ADMIN_PIN|") ->
            DeployMarker.AdminPin(raw.removePrefix("TURNPLUS_ADMIN_PIN|").trim())

        raw.startsWith("TURNPLUS_DIAG_KEY|") ->
            DeployMarker.DiagKey(raw.removePrefix("TURNPLUS_DIAG_KEY|").trim())

        raw.startsWith("TURNPLUS_VERSION|") ->
            DeployMarker.Version(raw.removePrefix("TURNPLUS_VERSION|").trim())

        raw.startsWith("TURNPLUS_ERROR|") ->
            DeployMarker.ScriptError(raw.removePrefix("TURNPLUS_ERROR|").trim())

        raw.startsWith("TURNPLUS_AGENT_PORT|") ->
            raw.removePrefix("TURNPLUS_AGENT_PORT|").trim().toIntOrNull()?.let { DeployMarker.AgentPort(it) }

        raw.startsWith("TURNPLUS_AGENT_PIN|") ->
            DeployMarker.AgentPin(raw.removePrefix("TURNPLUS_AGENT_PIN|").trim())

        raw.startsWith("TURNPLUS_MODE|") ->
            DeployMarker.Mode(raw.removePrefix("TURNPLUS_MODE|").trim().lowercase())

        raw.startsWith("TURNPLUS_REALITY_SNI|") ->
            DeployMarker.RealitySni(raw.removePrefix("TURNPLUS_REALITY_SNI|").trim())

        raw.startsWith("TURNPLUS_REALITY_PUBKEY|") ->
            DeployMarker.RealityPubKey(raw.removePrefix("TURNPLUS_REALITY_PUBKEY|").trim())

        raw.startsWith("TURNPLUS_REALITY_SHORTID|") ->
            DeployMarker.RealityShortId(raw.removePrefix("TURNPLUS_REALITY_SHORTID|").trim())

        else -> null
    }
}

/**
 * Управляет деплоем, проверкой статуса и удалением `turnplus-server` на VPS по SSH/SFTP,
 * а также добавлением развёрнутого сервера в реестр клиента (`ServerRegistry`).
 */
object SshDeployer {

    private const val SOURCE = "Deploy"
    private const val DEPLOY_ASSET_SCRIPT = "turnplus-deploy.sh"
    private const val SSH_TIMEOUT_MS = 20_000
    private const val EXEC_TIMEOUT_MS = 15 * 60 * 1000L

    private val _state = MutableStateFlow(DeployState())
    val state: StateFlow<DeployState> = _state.asStateFlow()

    @Volatile
    private var activeSession: Session? = null

    @Volatile
    private var cancelled = false

    private val downloadHttp by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun cancelCurrent() {
        cancelled = true
        runCatching { activeSession?.disconnect() }
        activeSession = null
        _state.value = _state.value.copy(
            isRunning = false,
            step = "Отменено пользователем",
            lastError = "Операция отменена",
        )
    }

    fun hasBundledBinary(context: Context, arch: String): Boolean =
        runCatching {
            context.assets.open("turnplus-server-linux-$arch").use { true }
        }.getOrDefault(false)

    fun hasAnyBundledBinary(context: Context): Boolean =
        hasBundledBinary(context, "amd64") || hasBundledBinary(context, "arm64")

    /** Возвращает последнюю версию релиза turnplus-server на GitHub (без префикса 'v'), либо null при ошибке сети. */
    suspend fun fetchLatestReleaseVersion(): String? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("https://api.github.com/repos/skywhyzer/turnplus-server/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .get()
                .build()
            downloadHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val body = resp.body?.string().orEmpty()
                val m = Regex(""""tag_name"\s*:\s*"([^"]+)"""").find(body)
                m?.groupValues?.getOrNull(1)?.trim()?.removePrefix("v")?.removePrefix("V")?.takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    private fun isUrlReachable(url: String): Boolean = runCatching {
        val req = Request.Builder().url(url).head().build()
        downloadHttp.newCall(req).execute().use { it.isSuccessful }
    }.getOrDefault(false)

    private fun update(progress: Float, step: String) {
        _state.value = _state.value.copy(progress = progress.coerceIn(0f, 1f), step = step)
        if (step.isNotBlank()) AppLogger.info(SOURCE, step)
    }

    private fun generateTokenHex(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun generateOwnerPassword(): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
        val rnd = SecureRandom()
        return "tp_" + (1..14).map { chars[rnd.nextInt(chars.length)] }.joinToString("")
    }

    private fun shellQuote(v: String): String = "'" + v.replace("'", "'\"'\"'") + "'"

    private fun buildRootCommand(server: ManagedVpsServer, rawCmd: String): String {
        val login = server.sshLogin.trim().ifBlank { "root" }
        if (login == "root") return rawCmd
        val pass = server.sshPassword
        return if (pass.isNotEmpty() && !server.sshUseKey) {
            "printf '%s\\n' ${shellQuote(pass)} | sudo -S -p '' bash -c ${shellQuote(rawCmd)}"
        } else {
            "sudo -n bash -c ${shellQuote(rawCmd)}"
        }
    }

    private fun openSession(server: ManagedVpsServer): Session {
        val host = server.host.trim()
        require(host.isNotEmpty()) { "Укажите IP или домен VPS" }
        val login = server.sshLogin.trim().ifBlank { "root" }
        val jsch = JSch()

        if (server.sshUseKey) {
            val priv = server.sshPrivateKey.trim()
            require(priv.isNotEmpty()) { "Не выбран SSH-ключ" }
            val passBytes = server.sshKeyPassphrase.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)
            jsch.addIdentity("turnplus-vps", priv.toByteArray(Charsets.UTF_8), null, passBytes)
        }

        val session = jsch.getSession(login, host, server.sshPort.coerceIn(1, 65535))
        if (!server.sshUseKey) {
            require(server.sshPassword.isNotEmpty()) { "Введите SSH-пароль" }
            session.setPassword(server.sshPassword)
        }
        val cfg = Properties().apply {
            put("StrictHostKeyChecking", "no")
            put("PreferredAuthentications", if (server.sshUseKey) "publickey,keyboard-interactive,password" else "password,keyboard-interactive")
        }
        session.setConfig(cfg)
        session.connect(SSH_TIMEOUT_MS)
        return session
    }

    private fun execSsh(
        session: Session,
        command: String,
        timeoutMs: Long = EXEC_TIMEOUT_MS,
        onLine: ((String) -> Unit)? = null,
    ): Pair<Int, String> {
        val ch = session.openChannel("exec") as ChannelExec
        ch.setCommand(command)
        ch.inputStream = null
        val errBuf = StringBuilder()
        val outBuf = StringBuilder()
        val stdout = ch.inputStream
        val stderr = ch.errStream
        ch.connect(SSH_TIMEOUT_MS)

        val errThread = Thread {
            runCatching {
                BufferedReader(InputStreamReader(stderr, Charsets.UTF_8)).use { r ->
                    r.forEachLine { line ->
                        errBuf.appendLine(line)
                        onLine?.invoke(line)
                    }
                }
            }
        }.apply { start() }

        BufferedReader(InputStreamReader(stdout, Charsets.UTF_8)).use { r ->
            r.forEachLine { line ->
                outBuf.appendLine(line)
                onLine?.invoke(line)
            }
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        while (!ch.isClosed && System.currentTimeMillis() < deadline && !cancelled) {
            Thread.sleep(100)
        }
        errThread.join(1000)
        val exitCode = ch.exitStatus
        ch.disconnect()
        if (errBuf.isNotEmpty()) {
            outBuf.appendLine(errBuf.toString())
        }
        return exitCode to outBuf.toString()
    }

    private fun sftpUploadBytes(session: Session, bytes: ByteArray, remotePath: String) {
        val sftp = session.openChannel("sftp") as ChannelSftp
        sftp.connect(SSH_TIMEOUT_MS)
        try {
            ByteArrayInputStream(bytes).use { inp ->
                sftp.put(inp, remotePath, ChannelSftp.OVERWRITE)
            }
        } finally {
            sftp.disconnect()
        }
    }

    private fun sftpUploadFile(session: Session, file: File, remotePath: String) {
        val sftp = session.openChannel("sftp") as ChannelSftp
        sftp.connect(SSH_TIMEOUT_MS)
        try {
            FileInputStream(file).use { inp ->
                sftp.put(inp, remotePath, ChannelSftp.OVERWRITE)
            }
        } finally {
            sftp.disconnect()
        }
    }

    /** Копирует встроенный в APK бинарник во временный файл и заливает его на VPS. */
    private fun uploadBundledBinary(context: Context, arch: String, session: Session, tempBinary: File) {
        context.assets.open("turnplus-server-linux-$arch").use { inp ->
            FileOutputStream(tempBinary).use { out -> inp.copyTo(out) }
        }
        sftpUploadFile(session, tempBinary, "/tmp/turnplus-server")
    }

    /** Скачивает бинарник по URL в локальный файл (нужно для проверки совместимости). */
    private fun downloadBinary(url: String, target: File) {
        val req = Request.Builder().url(url).get().build()
        downloadHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Ошибка загрузки бинарника: HTTP ${resp.code}")
            val body = resp.body ?: error("Пустой ответ при загрузке бинарника")
            FileOutputStream(target).use { out -> body.byteStream().copyTo(out) }
        }
    }

    /**
     * Установщик ставит юнит turnplus-agent во всех режимах, поэтому бинарник без
     * агентского контракта (v0.4.0+) заведомо не запустится. Проверяем до заливки,
     * чтобы не получить на VPS «Service turnplus-agent failed to start».
     */
    private fun requireAgentCapableBinary(file: File, url: String) {
        if (BinaryProbe.supportsAgentMode(file)) return
        error(
            "Бинарник из $url не поддерживает агентский режим turnplus-agent " +
                "(нужен v${ManagedVpsServer.BUNDLED_SERVER_VERSION}+). " +
                "Выберите встроенный бинарник или обновите релиз.",
        )
    }

    private fun isDefaultBinaryUrl(url: String, arch: String): Boolean =
        url.trim() == ManagedVpsServer.DEFAULT_BINARY_URL.replace("{arch}", arch)

    /**
     * Полный цикл установки/обновления `turnplus-server` на VPS.
     * Возвращает обновлённый [ManagedVpsServer] с сохранённым `adminCertPin`, `diagKey`,
     * `adminApiToken`, сгенерированным (если был пустым) `ownerPassword` и `agentToken`,
     * а также данными агента/Reality из маркеров установщика 0.3.0+
     * (`agentPort`, `agentCertPin`, `deployMode`, `realitySni`, `realityPublicKey`, `realityShortId`).
     * Старые серверы новых маркеров не печатают — их поля остаются прежними (агент недоступен).
     */
    suspend fun deployServer(
        context: Context,
        inputServer: ManagedVpsServer,
        localBinaryUri: Uri? = null,
        alsoAddToClient: Boolean = true,
    ): Result<ManagedVpsServer> = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val store = ManagedServersStore(appContext)
        cancelled = false
        _state.value = DeployState(
            isRunning = true,
            activeServerId = inputServer.id,
            progress = 0.02f,
            step = "Подготовка...",
        )

        var session: Session? = null
        val tempBinary = File(appContext.cacheDir, "turnplus-server-upload.bin")
        // C2: снапшот распознанных маркеров установщика (пины/agentPort/версия/Reality) и признак
        // того, что полный результат уже записан в стор, — нужны в catch для частичного сохранения.
        var recognized: ManagedVpsServer? = null
        var fullSaveDone = false
        try {
            val ownerPass = inputServer.ownerPassword.ifBlank { generateOwnerPassword() }
            val adminToken = inputServer.adminApiToken.ifBlank { generateTokenHex() }
            val agentToken = inputServer.agentToken.ifBlank { generateTokenHex() }
            var server = store.upsert(
                inputServer.copy(
                    ownerPassword = ownerPass,
                    adminApiToken = adminToken,
                    agentToken = agentToken,
                ),
            )

            update(0.06f, "SSH-подключение к ${server.host}:${server.sshPort}...")
            session = openSession(server)
            activeSession = session

            update(0.10f, "Определение архитектуры VPS...")
            val (archCode, archOut) = execSsh(session, "uname -m", timeoutMs = 15_000L)
            if (archCode != 0) error("Не удалось определить архитектуру VPS: $archOut")
            val archRaw = archOut.trim().lineSequence().firstOrNull().orEmpty().trim()
            val arch = when (archRaw) {
                "x86_64", "amd64" -> "amd64"
                "aarch64", "arm64" -> "arm64"
                else -> error("Неподдерживаемая архитектура VPS: $archRaw (нужен amd64 или arm64)")
            }
            AppLogger.info(SOURCE, "Архитектура VPS: $arch ($archRaw)")

            update(0.14f, "Подготовка установщика и секретов...")
            val scriptBytes = appContext.assets.open(DEPLOY_ASSET_SCRIPT).use { it.readBytes() }
            sftpUploadBytes(session, scriptBytes, "/tmp/turnplus-deploy.sh")
            sftpUploadBytes(session, adminToken.toByteArray(Charsets.UTF_8), "/tmp/turnplus-admin.token")
            sftpUploadBytes(session, ownerPass.toByteArray(Charsets.UTF_8), "/tmp/turnplus-main.password")
            sftpUploadBytes(session, agentToken.toByteArray(Charsets.UTF_8), "/tmp/turnplus-agent.token")

            var usedBundled = false
            var remoteBinaryUrl = ""
            val bundledAvailable = hasBundledBinary(appContext, arch)
            when (server.binarySource) {
                BinarySourceMode.LOCAL_FILE -> {
                    val uri = localBinaryUri ?: error("Выберите файл бинарника turnplus-server на устройстве")
                    update(0.18f, "Загрузка бинарника с телефона на VPS...")
                    appContext.contentResolver.openInputStream(uri)?.use { inp ->
                        FileOutputStream(tempBinary).use { out -> inp.copyTo(out) }
                    } ?: error("Не удалось прочитать выбранный файл")
                    if (tempBinary.length() < 100_000L) {
                        error("Выбранный файл слишком мал (${tempBinary.length()} Б) для бинарника сервера")
                    }
                    sftpUploadFile(session, tempBinary, "/tmp/turnplus-server")
                }

                BinarySourceMode.BUNDLED_ASSET -> {
                    if (bundledAvailable) {
                        update(0.18f, "Загрузка встроенного бинарника (v${ManagedVpsServer.BUNDLED_SERVER_VERSION}) на VPS...")
                        uploadBundledBinary(appContext, arch, session, tempBinary)
                        usedBundled = true
                    } else {
                        val resolvedUrl = server.binaryUrl.trim()
                            .ifBlank { ManagedVpsServer.DEFAULT_BINARY_URL }
                            .replace("{arch}", arch)
                        if (server.uploadViaPhone) {
                            update(0.18f, "Скачивание бинарника ($arch) на телефон...")
                            downloadBinary(resolvedUrl, tempBinary)
                            requireAgentCapableBinary(tempBinary, resolvedUrl)
                            update(0.28f, "Отправка бинарника на VPS по SFTP...")
                            sftpUploadFile(session, tempBinary, "/tmp/turnplus-server")
                        } else {
                            remoteBinaryUrl = resolvedUrl
                        }
                    }
                }

                BinarySourceMode.RELEASE_URL -> {
                    val rawUrl = server.binaryUrl.trim().ifBlank { ManagedVpsServer.DEFAULT_BINARY_URL }
                    val resolvedUrl = rawUrl.replace("{arch}", arch)
                    // GitHub latest может оказаться старее встроенного: агент появился
                    // в 0.4.0, а такой бинарник не умеет --agent и уводит
                    // turnplus-agent в auto-restart, который установщик видит как
                    // «status=activating». Встроенный бинарник всегда совместим.
                    val latestVersion = if (bundledAvailable && isDefaultBinaryUrl(resolvedUrl, arch)) {
                        runCatching { fetchLatestReleaseVersion() }.getOrNull()
                    } else {
                        null
                    }
                    if (bundledAvailable && latestVersion != null &&
                        BinaryProbe.isOlderThan(latestVersion, ManagedVpsServer.BUNDLED_SERVER_VERSION)
                    ) {
                        AppLogger.warn(
                            SOURCE,
                            "GitHub latest v$latestVersion не поддерживает агентский режим — использую встроенный v${ManagedVpsServer.BUNDLED_SERVER_VERSION}",
                        )
                        update(
                            0.18f,
                            "GitHub latest v$latestVersion несовместим: беру встроенный v${ManagedVpsServer.BUNDLED_SERVER_VERSION}",
                        )
                        uploadBundledBinary(appContext, arch, session, tempBinary)
                        usedBundled = true
                    } else if (server.uploadViaPhone) {
                        update(0.18f, "Скачивание бинарника ($arch) на телефон...")
                        downloadBinary(resolvedUrl, tempBinary)
                        requireAgentCapableBinary(tempBinary, resolvedUrl)
                        update(0.28f, "Отправка бинарника на VPS по SFTP...")
                        sftpUploadFile(session, tempBinary, "/tmp/turnplus-server")
                    } else {
                        // VPS скачивает сам — совместимость проверит установщик
                        // (`binary_supports_agent`) и упадёт с точной причиной.
                        remoteBinaryUrl = resolvedUrl
                    }
                }
            }
            tempBinary.delete()

            val dtlsPort = if (server.manualPorts) server.dtlsPort.coerceIn(1, 65535) else 56000
            val wgPort = if (server.manualPorts) server.wgPort.coerceIn(1, 65535) else 56001
            val directPort = if (server.manualPorts) server.directPort.coerceIn(1, 65535) else 56002
            val rawPort = if (server.manualPorts) server.rawPort.coerceIn(1, 65535) else 56003
            val adminPort = if (server.manualPorts) server.adminPort.coerceIn(1, 65535) else 56002
            val dnsServers = listOf(server.dns1.trim(), server.dns2.trim())
                .filter { it.isNotEmpty() }
                .ifEmpty { listOf("1.1.1.1", "1.0.0.1") }
                .joinToString(",")
            val firstVkHash = normalizeVkHashes(server.vkHashes).split(',').firstOrNull().orEmpty()

            val envParts = buildList {
                add("TURNPLUS_MODE=${server.deployMode.id}")
                add("TURNPLUS_DTLS_PORT=$dtlsPort")
                add("TURNPLUS_WG_PORT=$wgPort")
                add("TURNPLUS_DIRECT_PORT=$directPort")
                add("TURNPLUS_RAW_PORT=$rawPort")
                add("TURNPLUS_ADMIN_PORT=$adminPort")
                add("TURNPLUS_SSH_PORT=${server.sshPort}")
                add("TURNPLUS_DNS_SERVERS=${shellQuote(dnsServers)}")
                add("TURNPLUS_PUBLIC_HOST=${shellQuote(server.host.trim())}")
                if (server.name.isNotBlank()) add("TURNPLUS_SERVER_NAME=${shellQuote(server.name.trim())}")
                if (firstVkHash.isNotEmpty()) add("TURNPLUS_VK_HASH=${shellQuote(firstVkHash)}")
                if (remoteBinaryUrl.isNotEmpty()) add("TURNPLUS_BINARY_URL=${shellQuote(remoteBinaryUrl)}")
            }.joinToString(" ")

            update(0.32f, "Запуск установки на VPS...")
            var adminPin = ""
            var diagKey = ""
            var deployedVersion = ""
            var deployOk = false
            var scriptError = ""
            var agentPortMarker = 0
            var agentPortSeen = false
            var agentPinMarker = ""
            var deployModeMarker = ""
            var realitySniMarker = ""
            var realityPbkMarker = ""
            var realitySidMarker = ""

            val cmd = buildRootCommand(
                server,
                "chmod 600 /tmp/turnplus-admin.token /tmp/turnplus-main.password /tmp/turnplus-agent.token && chmod +x /tmp/turnplus-deploy.sh && env $envParts bash /tmp/turnplus-deploy.sh install",
            )
            val (exitCode, fullOut) = execSsh(session, cmd) { line ->
                when (val marker = parseDeployMarkerLine(line)) {
                    is DeployMarker.Progress -> {
                        // Масштабируем 0..1 скрипта в 0.32..0.98 общего прогресса
                        val mapped = 0.32f + marker.frac * 0.66f
                        _state.value = _state.value.copy(progress = mapped, step = marker.label)
                        if (marker.label.isNotBlank()) AppLogger.info(SOURCE, marker.label)
                    }

                    is DeployMarker.AdminPin -> adminPin = marker.pin
                    is DeployMarker.DiagKey -> diagKey = marker.dk
                    is DeployMarker.Version -> deployedVersion = marker.version
                    is DeployMarker.AgentPort -> {
                        agentPortMarker = marker.port
                        agentPortSeen = true
                    }
                    is DeployMarker.AgentPin -> agentPinMarker = marker.pin
                    is DeployMarker.Mode -> deployModeMarker = marker.mode
                    is DeployMarker.RealitySni -> realitySniMarker = marker.sni
                    is DeployMarker.RealityPubKey -> realityPbkMarker = marker.pbk
                    is DeployMarker.RealityShortId -> realitySidMarker = marker.sid

                    is DeployMarker.ScriptError -> {
                        scriptError = marker.msg
                        AppLogger.error(SOURCE, marker.msg)
                    }

                    DeployMarker.DeployOk -> deployOk = true
                    DeployMarker.UninstallOk -> Unit

                    null -> if (line.isNotBlank() && !line.contains("token") && !line.contains("password")) {
                        AppLogger.debug(SOURCE, line)
                    }
                }
            }

            // C2: маркеры установщика уже распознаны — фиксируем снапшот ДО проверок и пост-шагов,
            // чтобы при исключении сохранить распознанное на телефоне (сервер на VPS уже жив).
            val finalVersion = deployedVersion.ifBlank {
                if (usedBundled) ManagedVpsServer.BUNDLED_SERVER_VERSION else server.serverVersion
            }
            val deployed = server.copy(
                dtlsPort = dtlsPort,
                wgPort = wgPort,
                directPort = directPort,
                rawPort = rawPort,
                adminPort = adminPort,
                adminCertPin = adminPin.ifBlank { server.adminCertPin },
                diagKey = diagKey.ifBlank { server.diagKey },
                binarySource = when {
                    usedBundled -> BinarySourceMode.BUNDLED_ASSET
                    server.binarySource == BinarySourceMode.BUNDLED_ASSET -> BinarySourceMode.RELEASE_URL
                    else -> server.binarySource
                },
                serverVersion = finalVersion,
                agentPort = if (agentPortSeen) agentPortMarker else server.agentPort,
                agentToken = agentToken,
                agentCertPin = agentPinMarker.ifBlank { server.agentCertPin },
                deployMode = if (deployModeMarker.isBlank()) {
                    server.deployMode
                } else {
                    DeployMode.entries.firstOrNull { it.id == deployModeMarker } ?: server.deployMode
                },
                realitySni = realitySniMarker.ifBlank { server.realitySni },
                realityPublicKey = realityPbkMarker.ifBlank { server.realityPublicKey },
                realityShortId = realitySidMarker.ifBlank { server.realityShortId },
            )
            recognized = deployed

            if (cancelled) error("Операция отменена")
            if (!deployOk || exitCode != 0) {
                val reason = scriptError.ifBlank {
                    fullOut.lineSequence().lastOrNull { it.isNotBlank() } ?: "Код выхода $exitCode"
                }
                error("Деплой не завершился: $reason")
            }

            val resolvedCountry = deployed.countryCode.ifBlank { GeoIpResolver.resolveCountryCode(server.host) }
            var updated = deployed.copy(
                countryCode = resolvedCountry,
                lastDeployedAt = System.currentTimeMillis(),
                lastDeployStatus = "Активен",
            )
            // C3: сначала фиксируем результат деплоя в сторе (пины/agentPort/версия/Reality-параметры),
            // затем зеркалим сервер в реестр клиента — иначе исключение в синке теряло запись целиком.
            updated = store.upsert(updated)
            fullSaveDone = true

            if (alsoAddToClient) {
                // В REALITY syncToClientRegistry — no-op (WDTT-движка на VPS нет), шаг прогресса
                // не должен обещать «добавление в клиент», которого не будет.
                update(
                    0.99f,
                    if (updated.deployMode.hasWdttEngine) "Добавление сервера в клиент..."
                    else "Публикация VLESS-доступа...",
                )
                val clientId = syncToClientRegistry(appContext, updated)
                if (clientId.isNotBlank() && clientId != updated.clientServerId) {
                    updated = store.upsert(updated.copy(clientServerId = clientId))
                }
            }
            _state.value = DeployState(
                isRunning = false,
                activeServerId = updated.id,
                progress = 1f,
                step = "Готово",
                lastSuccess = "Сервер ${updated.effectiveName} установлен и запущен",
            )
            AppLogger.info(SOURCE, "Деплой ${updated.effectiveName} завершён успешно")
            Result.success(updated)
        } catch (e: Exception) {
            val msg = e.message ?: "Ошибка SSH-деплоя"
            // C2: деплой упал уже после того, как маркеры установщика распознаны (сервер на VPS
            // установлен/перезапущен) — сохраняем пины/agentPort/версию/Reality-параметры, чтобы
            // запись на телефоне не осталась пустой. Сохранение не должно маскировать исходную
            // ошибку: оно в runCatching, а сама ошибка пробрасывается как раньше.
            if (!fullSaveDone) {
                recognized?.let { partial ->
                    runCatching {
                        store.upsert(partial.copy(lastDeployStatus = "Ошибка деплоя: ${msg.take(160)}"))
                    }.onFailure {
                        AppLogger.error(SOURCE, "Не удалось сохранить частичные данные деплоя: ${it.message}")
                    }
                }
            }
            AppLogger.error(SOURCE, "Ошибка деплоя: $msg")
            _state.value = DeployState(
                isRunning = false,
                activeServerId = inputServer.id,
                progress = 0f,
                step = "",
                lastError = msg,
            )
            Result.failure(e)
        } finally {
            tempBinary.delete()
            runCatching { session?.disconnect() }
            activeSession = null
        }
    }

    /** Извлекает версию сервера из вывода [checkVpsStatus] ("... version=turnplus-server 0.2.0 ..."). */
    fun extractVersionFromStatus(statusLine: String): String {
        val m = Regex("""version=turnplus-server\s+([^\s]+)""").find(statusLine)
        return m?.groupValues?.getOrNull(1)?.trim().orEmpty()
    }

    /** Проверяет статус `turnplus-server` на VPS по SSH. */
    suspend fun checkVpsStatus(server: ManagedVpsServer): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val session = openSession(server)
            try {
                val (code, out) = execSsh(
                    session,
                    buildRootCommand(
                        server,
                        "svc=$(systemctl is-active turnplus-server 2>/dev/null || echo inactive); ver=$(/usr/local/bin/turnplus-server -version 2>/dev/null || echo missing); echo \"service=\$svc version=\$ver arch=$(uname -m)\"",
                    ),
                    timeoutMs = 20_000L,
                )
                if (code != 0 && out.isBlank()) error("SSH exit $code")
                out.trim()
            } finally {
                runCatching { session.disconnect() }
            }
        }
    }

    /** Удаляет `turnplus-server` и его правила с VPS по SSH. */
    suspend fun uninstallServer(context: Context, server: ManagedVpsServer): Result<ManagedVpsServer> =
        withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            val store = ManagedServersStore(appContext)
            cancelled = false
            _state.value = DeployState(
                isRunning = true,
                activeServerId = server.id,
                progress = 0.1f,
                step = "Подключение к ${server.host}...",
            )
            var session: Session? = null
            try {
                session = openSession(server)
                activeSession = session
                val scriptBytes = appContext.assets.open(DEPLOY_ASSET_SCRIPT).use { it.readBytes() }
                sftpUploadBytes(session, scriptBytes, "/tmp/turnplus-deploy.sh")
                update(0.4f, "Удаление сервиса и правил с VPS...")
                val (code, out) = execSsh(
                    session,
                    buildRootCommand(server, "chmod +x /tmp/turnplus-deploy.sh && bash /tmp/turnplus-deploy.sh uninstall"),
                    timeoutMs = 60_000L,
                )
                if (code != 0 || !out.contains("TURNPLUS_UNINSTALL_OK")) {
                    error("Не удалось удалить сервис: ${out.takeLast(200)}")
                }
                val updated = store.upsert(server.copy(lastDeployStatus = "Удалён с VPS"))
                _state.value = DeployState(
                    isRunning = false,
                    activeServerId = updated.id,
                    progress = 1f,
                    step = "Удалено",
                    lastSuccess = "Сервер удалён с VPS",
                )
                Result.success(updated)
            } catch (e: Exception) {
                val msg = e.message ?: "Ошибка удаления"
                _state.value = DeployState(isRunning = false, activeServerId = server.id, lastError = msg)
                Result.failure(e)
            } finally {
                runCatching { session?.disconnect() }
                activeSession = null
            }
        }

    /**
     * Добавляет или обновляет развёрнутый VPS как WDTT-сервер в клиенте и делает его активным.
     * В режиме [DeployMode.REALITY] на VPS нет WDTT-движка (только Reality + агент-контроллер):
     * WDTT-сервер не создаётся, режим и активный сервер клиента не переключаются (C4) —
     * возвращается прежний `clientServerId`.
     */
    suspend fun syncToClientRegistry(context: Context, server: ManagedVpsServer): String {
        // C4: в REALITY-режиме WDTT-сервер на :56000 не существует — он был бы мёртвой записью,
        // а принудительный setAppMode(WDTT)/setSelectedWdttServerId ломал бы рабочее подключение.
        if (!server.deployMode.hasWdttEngine) return server.clientServerId
        val appContext = context.applicationContext
        val registry = ServerRegistry(appContext)
        val settings = AppSettings(appContext)
        val dtlsPort = if (server.manualPorts) server.dtlsPort else 56000
        val directPort = if (server.manualPorts) server.directPort else 56002
        val rawPort = if (server.manualPorts) server.rawPort else 56003
        val peer = "${server.host.trim()}:$dtlsPort"
        val hashes = normalizeVkHashes(server.vkHashes)
            .ifBlank { normalizeVkHashes(settings.globalVkHashes().first()) }

        val allExisting = registry.wdttServers().first()
        val existing = server.clientServerId.takeIf { it.isNotBlank() }?.let { id ->
            allExisting.firstOrNull { it.id == id }
        } ?: allExisting.firstOrNull { it.peer.equals(peer, ignoreCase = true) }

        val targetId = existing?.id ?: server.clientServerId
        val resolvedCountry = server.countryCode
            .ifBlank { existing?.countryCode.orEmpty() }
            .ifBlank { GeoIpResolver.resolveCountryCode(server.host) }
        val wdtt = WdttServer(
            id = targetId,
            name = server.effectiveName,
            peer = peer,
            vkHashes = hashes,
            workersPerHash = existing?.workersPerHash ?: 9,
            listenPort = existing?.listenPort ?: 9000,
            password = server.ownerPassword,
            diagKey = server.diagKey.ifBlank { existing?.diagKey.orEmpty() },
            rawPort = rawPort,
            directPort = directPort,
            countryCode = resolvedCountry,
        )
        val finalId = if (existing != null) {
            registry.updateWdttServer(wdtt)
            wdtt.id
        } else {
            registry.addWdttServer(wdtt)
        }
        settings.setSelectedWdttServerId(finalId)
        settings.setAppMode(AppMode.WDTT)
        return finalId
    }
}
