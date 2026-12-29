package io.github.mangi.eta.agent.magpie

import android.content.Context
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.terminal.DaemonLogsResult
import io.github.mangi.eta.agent.terminal.DaemonStartResult
import io.github.mangi.eta.agent.terminal.DetachedTask
import io.github.mangi.eta.agent.terminal.DetachedTaskSupervisor
import io.github.mangi.eta.agent.terminal.LinuxDistribution
import io.github.mangi.eta.agent.terminal.LinuxExecutionBackend
import io.github.mangi.eta.agent.terminal.TerminalEnvironment
import io.github.mangi.eta.agent.terminal.TerminalRuntime
import io.github.mangi.eta.agent.terminal.AlpineEnvironmentPaths
import io.github.mangi.eta.agent.terminal.InstallerShellRunner
import io.github.mangi.eta.agent.terminal.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.shellQuote
import io.github.mangi.eta.agent.terminal.terminalEnvironment
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.eta.data.model.OpenAiEndpointMode
import io.github.mangi.eta.data.model.ProviderSourceTypes
import io.github.mangi.eta.data.model.withEnabled
import io.github.mangi.eta.data.repository.LinuxEnvironmentSettingsRepository
import io.github.mangi.eta.data.repository.ModelRepository
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.data.repository.RemoteModelFetcher
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

internal enum class MagpieRunState {
    STOPPED,
    STARTING,
    RUNNING_MANAGED,
    RUNNING_EXTERNAL,
}

internal data class MagpieHostSnapshot(
    val distribution: LinuxDistribution = LinuxDistribution.ALPINE,
    val backend: LinuxExecutionBackend = LinuxExecutionBackend.PROOT,
    val environmentReady: Boolean = false,
    val requiresRoot: Boolean = false,
    val installed: Boolean = false,
    val installedVersion: String? = null,
    val runState: MagpieRunState = MagpieRunState.STOPPED,
    val managedTaskId: String? = null,
    val runningDistribution: LinuxDistribution? = null,
    val runningBackend: LinuxExecutionBackend? = null,
    val gatewayReachable: Boolean = false,
    val providerLinked: Boolean = false,
    val providerEnabled: Boolean = false,
    val providerModelCount: Int = 0,
)

internal sealed interface MagpieActionResult {
    data object Success : MagpieActionResult
    data class Failed(val code: String, val message: String? = null) : MagpieActionResult
}

/** 「随 Eta 启动」的启动决策；纯函数裁决见 [MagpieGatewayHost.decideAutoStart]。 */
internal enum class MagpieAutoStartDecision {
    START,
    SKIP_DISABLED,
    SKIP_NOT_INSTALLED,
    SKIP_ALREADY_RUNNING,
}

internal data class MagpieProviderSyncResult(
    val providerId: String,
    val syncedModels: Int,
    val syncAttempted: Boolean,
    val syncError: Boolean = false,
)

/**
 * 本机 Magpie 网关宿主管家：统一维护运行态、守护进程启停、Web 管理页随机密钥与 Eta Provider 接入。
 */
internal object MagpieGatewayHost {
    const val LOCAL_PROVIDER_ID = "local-magpie"
    const val LOCAL_PROVIDER_NAME = "Magpie"
    const val GATEWAY_BASE_URL = "http://${MagpieInstaller.GATEWAY_HOST}:${MagpieInstaller.GATEWAY_PORT}/v1"
    const val GATEWAY_MODELS_URL = "$GATEWAY_BASE_URL/models"
    const val WEB_UI_BASE_URL = "http://${MagpieInstaller.GATEWAY_HOST}:${MagpieInstaller.WEB_PORT}"
    const val DAEMON_DESCRIPTION = "magpie_gateway"

    private const val LOCAL_API_KEY = "magpie"
    private const val WEB_KEY_BYTES = 24
    private const val STARTUP_PROBE_ATTEMPTS = 40
    private const val STARTUP_PROBE_INTERVAL_MS = 250L

    private val lifecycleMutex = Mutex()
    private val secureRandom = SecureRandom()
    private val _snapshot = MutableStateFlow(MagpieHostSnapshot())
    val snapshot: StateFlow<MagpieHostSnapshot> = _snapshot.asStateFlow()

    private val probeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(1, TimeUnit.SECONDS)
            .readTimeout(1500, TimeUnit.MILLISECONDS)
            .callTimeout(2, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun isLocalMagpieEndpoint(url: HttpUrl): Boolean =
        url.host.lowercase() in setOf("127.0.0.1", "localhost", "::1") &&
            url.port == MagpieInstaller.GATEWAY_PORT

    suspend fun refresh(context: Context): MagpieHostSnapshot = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val distribution = LinuxEnvironmentSettingsRepository.current(app)
        val backend = LinuxEnvironmentSettingsRepository.backend(app, distribution)
        val rootGranted = RootAccess.isGranted
        val requiresRoot = backend == LinuxExecutionBackend.CHROOT && !rootGranted
        val rootfs = LinuxEnvironmentPaths.rootfsDir(app, distribution)
        val envReady = !requiresRoot && AlpineEnvironmentPaths.commonToolsReady(rootfs.absolutePath)
        val installStatus = if (envReady) MagpieInstaller.readInstallStatus(rootfs) else MagpieInstallStatus(false)

        val supervisor = supervisor(app)
        val managed = supervisor.list().firstOrNull { status ->
            status.running && isMagpieTask(status.task)
        }?.task
        val reachable = probeGatewayReachable()
        val runState = when {
            managed != null -> MagpieRunState.RUNNING_MANAGED
            reachable -> MagpieRunState.RUNNING_EXTERNAL
            else -> MagpieRunState.STOPPED
        }
        val runningDistribution = managed?.environment?.let(::distributionOf)
        val provider = runCatching { ProviderRepository.providerById(LOCAL_PROVIDER_ID) }.getOrNull()

        MagpieHostSnapshot(
            distribution = distribution,
            backend = backend,
            environmentReady = envReady,
            requiresRoot = requiresRoot,
            installed = installStatus.installed,
            installedVersion = installStatus.version,
            runState = runState,
            managedTaskId = managed?.id,
            runningDistribution = runningDistribution,
            runningBackend = managed?.backend,
            gatewayReachable = reachable,
            providerLinked = provider != null,
            providerEnabled = provider?.isEnabled == true,
            providerModelCount = provider?.models?.size ?: 0,
        ).also { _snapshot.value = it }
    }

    suspend fun start(context: Context): MagpieActionResult = lifecycleMutex.withLock {
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val current = refresh(app)
            if (current.runState == MagpieRunState.RUNNING_MANAGED ||
                current.runState == MagpieRunState.RUNNING_EXTERNAL
            ) {
                return@withContext MagpieActionResult.Success
            }
            if (current.requiresRoot) {
                return@withContext MagpieActionResult.Failed("ROOT_REQUIRED")
            }
            if (!current.environmentReady) {
                return@withContext MagpieActionResult.Failed("ENVIRONMENT_NOT_READY")
            }
            if (!current.installed) {
                return@withContext MagpieActionResult.Failed("NOT_INSTALLED")
            }
            val identity = if (current.backend == LinuxExecutionBackend.PROOT) "user" else "root"
            if (ensureWebKey(app, current.backend) == null) {
                return@withContext MagpieActionResult.Failed("WEB_KEY_FAILED")
            }

            _snapshot.value = current.copy(runState = MagpieRunState.STARTING)
            val result = supervisor(app).start(
                command = MagpieInstaller.SERVE_WRAPPER_PATH,
                cwd = TerminalRuntime.LINUX_WORKSPACE_PATH,
                identity = identity,
                environment = current.distribution.terminalEnvironment,
                description = DAEMON_DESCRIPTION,
            )
            val task = when (result) {
                is DaemonStartResult.Started -> result.task
                is DaemonStartResult.Failed -> {
                    AndroidAgentLogger.warn("Magpie host action=start outcome=failed code=${result.code}")
                    refresh(app)
                    return@withContext MagpieActionResult.Failed(result.code, result.message)
                }
            }

            // 等待网关端口就绪或提前退出，避免 UI 立即打开 Web 页出现连接拒绝。
            repeat(STARTUP_PROBE_ATTEMPTS) {
                if (probeGatewayReachable()) {
                    AndroidAgentLogger.info(
                        "Magpie host action=start outcome=ready distribution=${current.distribution.wireName} backend=${current.backend.wireName}",
                    )
                    refresh(app)
                    return@withContext MagpieActionResult.Success
                }
                val stillAlive = supervisor(app).list().any { it.task.id == task.id && it.running }
                if (!stillAlive) {
                    AndroidAgentLogger.warn("Magpie host action=start outcome=exited_early")
                    refresh(app)
                    return@withContext MagpieActionResult.Failed("EXITED_EARLY")
                }
                delay(STARTUP_PROBE_INTERVAL_MS)
            }
            refresh(app)
            MagpieActionResult.Success
        }
    }

    /**
     * 「随 Eta 启动」决策：开关关、未安装、已运行（含正在启动）都不启动；
     * 只有开关开 + 已安装 + 已停止才启动。环境未就绪时 [refresh] 的 installed
     * 为 false，归入未安装跳过，真正的环境错误由手动启动路径报给用户。
     */
    internal fun decideAutoStart(
        enabled: Boolean,
        installed: Boolean,
        runState: MagpieRunState,
    ): MagpieAutoStartDecision = when {
        !enabled -> MagpieAutoStartDecision.SKIP_DISABLED
        runState != MagpieRunState.STOPPED -> MagpieAutoStartDecision.SKIP_ALREADY_RUNNING
        !installed -> MagpieAutoStartDecision.SKIP_NOT_INSTALLED
        else -> MagpieAutoStartDecision.START
    }

    /**
     * Eta 主进程启动时的自动启动入口（由 EtaApp 在后台协程调用，不阻塞启动）。
     *
     * 复用 [start] 的既有路径：它自带 lifecycleMutex 串行化与已运行幂等，
     * 与用户手动启动并发也不会重复拉起。任何失败只记日志、不弹窗、不抛出
     * （协程取消除外），进程启动绝不能被网关拖垮。
     */
    suspend fun autoStartIfEnabled(context: Context) {
        val app = context.applicationContext
        try {
            if (!Prefs.magpieAutoStartWithEta()) {
                AndroidAgentLogger.info("Magpie host action=auto_start outcome=skipped reason=disabled")
                return
            }
            var current = refresh(app)
            if (current.requiresRoot) {
                // Root 探测是异步的：进程刚起时 isGranted 可能还没落定，直接判
                // requiresRoot 会让 chroot 后端每次都错过随启动。等本轮探测结束
                // 再刷新一次；探测失败则维持原快照，按未安装跳过并记日志。
                runCatching { RootAccess.refresh(app).join() }
                current = refresh(app)
            }
            when (val decision = decideAutoStart(
                enabled = true,
                installed = current.installed,
                runState = current.runState,
            )) {
                MagpieAutoStartDecision.START -> when (val result = start(app)) {
                    MagpieActionResult.Success ->
                        AndroidAgentLogger.info("Magpie host action=auto_start outcome=started")
                    is MagpieActionResult.Failed ->
                        AndroidAgentLogger.warn(
                            "Magpie host action=auto_start outcome=failed code=${result.code}",
                        )
                }
                else -> AndroidAgentLogger.info(
                    "Magpie host action=auto_start outcome=skipped reason=${decision.name.lowercase()}",
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (throwable: Throwable) {
            AndroidAgentLogger.warn(
                "Magpie host action=auto_start outcome=failed errorType=${throwable.safeLogType()}",
            )
        }
    }

    suspend fun stop(context: Context): MagpieActionResult = lifecycleMutex.withLock {
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val supervisor = supervisor(app)
            val tasks = supervisor.list().filter { isMagpieTask(it.task) }
            var allStopped = true
            tasks.forEach { entry ->
                if (!supervisor.stop(entry.task.id)) {
                    allStopped = false
                }
            }
            refresh(app)
            if (allStopped) {
                AndroidAgentLogger.info("Magpie host action=stop outcome=stopped count=${tasks.size}")
                MagpieActionResult.Success
            } else {
                MagpieActionResult.Failed("STOP_FAILED")
            }
        }
    }

    suspend fun readLogs(context: Context): DaemonLogsResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val supervisor = supervisor(app)
        val task = supervisor.list()
            .filter { isMagpieTask(it.task) }
            .maxByOrNull { it.task.startedAt }
            ?.task
            ?: return@withContext DaemonLogsResult(ok = false, code = "NO_LOGS", message = "")
        supervisor.readLogs(task.id)
    }

    /** 读取本机 Web 管理页访问地址（含内存态随机 key，不写日志或持久化记录）。 */
    suspend fun webAccessUrl(context: Context): String? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val current = _snapshot.value
        val backend = current.runningBackend ?: current.backend
        val key = ensureWebKey(app, backend) ?: return@withContext null
        "$WEB_UI_BASE_URL/?k=$key"
    }

    /** 轮换本机 Web 管理页访问密钥；若服务正在运行则自动重启使新密钥立即生效。 */
    suspend fun rotateWebKey(context: Context): MagpieActionResult {
        val app = context.applicationContext
        val wasManagedRunning = _snapshot.value.runState == MagpieRunState.RUNNING_MANAGED
        val backend = _snapshot.value.runningBackend ?: _snapshot.value.backend
        val rotated = withContext(Dispatchers.IO) {
            writeWebKey(app, backend, generateWebKey())
        }
        if (!rotated) return MagpieActionResult.Failed("WEB_KEY_FAILED")
        if (wasManagedRunning) {
            stop(app)
            return start(app)
        }
        refresh(app)
        return MagpieActionResult.Success
    }

    /**
     * 一键在 Eta 中接入或启用本机 Magpie 模型提供商，并在网关可达时自动同步模型目录。
     * 不污染 BuiltinProviders，用户已有协议、模型覆盖和自定义参数会被完整保留。
     */
    suspend fun ensureLocalProviderAndSync(context: Context): MagpieProviderSyncResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val existing = ProviderRepository.providerById(LOCAL_PROVIDER_ID)
        val provider = if (existing == null) {
            val created = OpenAiCompatibleProviderSetting(
                id = LOCAL_PROVIDER_ID,
                name = LOCAL_PROVIDER_NAME,
                baseUrl = GATEWAY_BASE_URL,
                sourceType = ProviderSourceTypes.MAGPIE,
                apiKey = LOCAL_API_KEY,
                isEnabled = true,
                isBuiltIn = false,
                endpointMode = OpenAiEndpointMode.RESPONSES,
            )
            ProviderRepository.addProvider(created)
        } else if (!existing.isEnabled) {
            ProviderRepository.updateProvider(existing.withEnabled(true))
            ProviderRepository.providerById(LOCAL_PROVIDER_ID) ?: existing
        } else {
            existing
        }

        val reachable = probeGatewayReachable()
        var syncedCount = provider.models.size
        var syncError = false
        if (reachable) {
            val catalogResult = RemoteModelFetcher.fetchCatalog(provider)
            if (catalogResult.isSuccess) {
                val catalog = catalogResult.getOrThrow()
                val adopted = catalog.models.mapTo(mutableSetOf()) { it.modelId }
                ModelRepository.syncRemoteCatalog(catalog, adoptedModelIds = adopted)
                syncedCount = ProviderRepository.providerById(LOCAL_PROVIDER_ID)?.models?.size ?: catalog.models.size
            } else {
                syncError = true
            }
        }
        RuntimeConfigRepository.syncToRemotePreferences(EtaApp.serviceInstance)
        refresh(app)
        MagpieProviderSyncResult(
            providerId = provider.id,
            syncedModels = syncedCount,
            syncAttempted = reachable,
            syncError = syncError,
        )
    }

    internal fun isMagpieTask(task: DetachedTask): Boolean =
        task.description == DAEMON_DESCRIPTION || task.command.contains(MagpieInstaller.SERVE_WRAPPER_PATH)

    private fun probeGatewayReachable(): Boolean = try {
        val request = Request.Builder()
            .url(GATEWAY_MODELS_URL)
            .header("Authorization", "Bearer $LOCAL_API_KEY")
            .get()
            .build()
        probeClient.newCall(request).execute().use { response ->
            response.isSuccessful
        }
    } catch (_: Throwable) {
        false
    }

    private suspend fun ensureWebKey(context: Context, backend: LinuxExecutionBackend): String? {
        readWebKey(context, backend)?.let { return it }
        val fresh = generateWebKey()
        return if (writeWebKey(context, backend, fresh)) fresh else null
    }

    private suspend fun readWebKey(context: Context, backend: LinuxExecutionBackend): String? {
        if (backend == LinuxExecutionBackend.PROOT) {
            val file = File(TerminalRuntime.userWorkspacePath, ".magpie/.web-key")
            if (!file.isFile) return null
            return runCatching { file.readText().trim().takeIf(::isValidWebKey) }.getOrNull()
        }
        if (!RootAccess.isGranted) return null
        val path = "${TerminalRuntime.ROOT_WORKSPACE_PATH}/.magpie/.web-key"
        val result = InstallerShellRunner.run(
            command = "head -c 128 ${shellQuote(path)} 2>/dev/null",
            timeoutSeconds = 5,
            environment = TerminalEnvironment.ANDROID,
        )
        if (result.exitCode != 0) return null
        return result.output.trim().takeIf(::isValidWebKey)
    }

    private suspend fun writeWebKey(context: Context, backend: LinuxExecutionBackend, key: String): Boolean {
        if (backend == LinuxExecutionBackend.PROOT) {
            return runCatching {
                val dir = File(TerminalRuntime.userWorkspacePath, ".magpie").apply { mkdirs() }
                val file = File(dir, ".web-key")
                file.writeText("$key\n")
                file.setReadable(false, false)
                file.setWritable(false, false)
                file.setReadable(true, true)
                file.setWritable(true, true)
                true
            }.getOrElse { throwable ->
                AndroidAgentLogger.warn(
                    "Magpie host action=write_web_key backend=proot outcome=failed errorType=${throwable.safeLogType()}",
                )
                false
            }
        }
        if (!RootAccess.isGranted) return false
        val dir = "${TerminalRuntime.ROOT_WORKSPACE_PATH}/.magpie"
        val path = "$dir/.web-key"
        val command = """
            mkdir -p ${shellQuote(dir)} || exit 1
            umask 077
            printf '%s\n' ${shellQuote(key)} > ${shellQuote("$path.tmp")} || exit 2
            chmod 0600 ${shellQuote("$path.tmp")} || exit 3
            mv ${shellQuote("$path.tmp")} ${shellQuote(path)} || exit 4
        """.trimIndent()
        return InstallerShellRunner.run(
            command = command,
            timeoutSeconds = 10,
            environment = TerminalEnvironment.ANDROID,
        ).exitCode == 0
    }

    private fun generateWebKey(): String {
        val bytes = ByteArray(WEB_KEY_BYTES)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun isValidWebKey(value: String): Boolean =
        value.length in 32..128 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    private fun distributionOf(environment: TerminalEnvironment): LinuxDistribution? = when (environment) {
        TerminalEnvironment.ALPINE -> LinuxDistribution.ALPINE
        TerminalEnvironment.DEBIAN -> LinuxDistribution.DEBIAN
        TerminalEnvironment.ANDROID -> null
    }

    private fun supervisor(context: Context): DetachedTaskSupervisor = DetachedTaskSupervisor(
        logger = AndroidAgentLogger,
        recordsFile = DetachedTaskSupervisor.defaultRecordsFile(context),
        linuxRootfsPathProvider = { env ->
            distributionOf(env)?.let { LinuxEnvironmentPaths.rootfsDir(context, it).absolutePath }
        },
    )
}
