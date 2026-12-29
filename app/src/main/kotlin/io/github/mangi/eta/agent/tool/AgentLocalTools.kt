package io.github.mangi.eta.agent.tool

import android.content.Context
import android.graphics.Rect
import io.github.mangi.eta.agent.expert.Expert
import io.github.mangi.eta.agent.expert.ExpertCategory
import io.github.mangi.eta.agent.expert.ExpertStore
import io.github.mangi.eta.agent.display.MainScreenFallbackDecision
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.model.Settings
import android.content.Intent
import android.view.Display
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import io.github.mangi.eta.agent.display.dashboard.ApprovalVerdictPolicy
import io.github.mangi.eta.core.EtaTrace
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.agent.appfunctions.AppFunctionsTool
import io.github.mangi.eta.agent.browser.AgentBrowserSession
import io.github.mangi.eta.agent.device.DeviceControlUnavailableException
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.device.RootShellDeviceController
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.agent.model.AgentHttpClient
import io.github.mangi.eta.agent.device.LocalNetworkPermission
import io.github.mangi.eta.agent.mind.MindToolsExecutor
import io.github.mangi.eta.agent.mcp.McpServerManageToolCatalog
import io.github.mangi.eta.agent.mcp.McpServerManageTools
import io.github.mangi.eta.agent.model.AgentMindToolCatalog
import io.github.mangi.eta.agent.media.ModelImageBudget
import io.github.mangi.eta.agent.web.AgentWebTools
import io.github.mangi.eta.agent.web.WebHttpTransport
import io.github.mangi.eta.agent.model.AgentScreenObservationContract
import io.github.mangi.eta.agent.model.AgentSensitiveToolPolicy
import io.github.mangi.eta.agent.model.AgentTerminalToolCatalog
import io.github.mangi.eta.agent.model.AgentFileToolCatalog
import io.github.mangi.eta.agent.overlay.AgentHapticFeedback
import io.github.mangi.eta.agent.overlay.AgentOverlayClearance
import io.github.mangi.eta.agent.overlay.GestureIndicator
import io.github.mangi.eta.agent.runtime.AgentAppContext
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.GuiControlCoordinator
import io.github.mangi.eta.agent.skill.SkillCompatibilityChecker
import io.github.mangi.eta.agent.skill.SkillAuthoringService
import io.github.mangi.eta.agent.skill.SkillIndexService
import io.github.mangi.eta.agent.skill.SkillInstallErrorCode
import io.github.mangi.eta.agent.skill.SkillInstallResult
import io.github.mangi.eta.agent.skill.SkillLoader
import io.github.mangi.eta.agent.skill.SkillPackageInstaller
import io.github.mangi.eta.agent.skill.SkillParser
import io.github.mangi.eta.agent.skill.SkillResourceReader
import io.github.mangi.eta.agent.skill.SkillResourceReadResult
import io.github.mangi.eta.agent.skill.GitHubSkillRepositoryParser
import io.github.mangi.eta.agent.skill.GitHubSkillInspection
import io.github.mangi.eta.agent.skill.GitHubSkillRepository
import io.github.mangi.eta.agent.skill.GitHubSkillSourceException
import io.github.mangi.eta.agent.skill.PublicGitHubSkillSource
import io.github.mangi.eta.agent.terminal.TerminalExecutionContext
import io.github.mangi.eta.agent.terminal.DetachedTaskSupervisor
import io.github.mangi.eta.agent.terminal.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.terminalEnvironment
import io.github.mangi.eta.agent.terminal.RootShellTerminalController
import io.github.mangi.eta.agent.terminal.SharedFolderMounts
import io.github.mangi.eta.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.core.HookSupport
import io.github.mangi.eta.data.repository.AgentMemoryCorePolicy
import io.github.mangi.eta.data.repository.AgentMemoryException
import io.github.mangi.eta.data.repository.AgentMemoryMutation
import io.github.mangi.eta.data.repository.AgentMemoryRepository
import io.github.mangi.eta.data.repository.AgentMemoryWriteResult
import io.github.mangi.eta.data.repository.LinuxEnvironmentSettingsRepository
import io.github.mangi.eta.data.repository.WebToolsSettingsRepository
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

internal class AgentLocalTools(
    private val context: Context,
    private val logger: AgentLogger,
    private val browserRunId: String = "",
    /** 浏览器引擎 2.0：会话由 BrowserSessionRegistry 按 key 持有，这里可显式注入或按需取用。 */
    browserSession: AgentBrowserSession? = null,
    browserSessionProvider: (() -> AgentBrowserSession)? = null,
    private val browserToolsEnabled: () -> Boolean = {
        Prefs.isEnabled(Prefs.Keys.AGENT_BROWSER_TOOLS)
    },
    private val terminalToolsEnabled: () -> Boolean = {
        Prefs.isEnabled(Prefs.Keys.AGENT_TERMINAL_TOOLS)
    },
    private val deviceDirectToolsEnabled: () -> Boolean = {
        Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS)
    },
    private val deviceSensitiveReadToolsEnabled: () -> Boolean = {
        Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS)
    },
    private val deviceSensitiveActionToolsEnabled: () -> Boolean = {
        Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS)
    },
    private val supportsImageInput: () -> Boolean = { true },
    /** 工具能力页关掉的工具名；默认直接读本地配置，测试可注入固定集合。 */
    private val disabledTools: () -> Set<String> = { Prefs.disabledTools() },
    private val memoryToolsEnabled: () -> Boolean = {
        runBlocking { AgentMemoryRepository.isEnabled() }
    },
    private val memoryWritable: Boolean = true,
    private val screenshotExcludedPackages: () -> Set<String> = { emptySet() },
    private val screenObservationProvider: (
        (AgentScreenObservationContract.Options) -> RootShellDeviceController.Observation
    )? = null,
    private val beforeToolExecution: (String) -> ToolExecutionDecision = {
        ToolExecutionDecision.Allow
    },
    private val skillIndexService: SkillIndexService? = null,
    private val skillLoader: SkillLoader? = null,
    private val skillResourceReader: SkillResourceReader? = null,
    private val githubSkillSource: PublicGitHubSkillSource? = null,
    private val skillPackageInstaller: SkillPackageInstaller? = null,
    runAvailableSkillIds: Set<String> = emptySet(),
    pendingSkillConflict: PendingSkillConflictCapability? = null,
    private val rootAvailable: () -> Boolean = { RootAccess.isGranted },
    /** LSPosed 模块在线判定（与上游同名参数同义）：默认看 Eta 服务实例是否存活，全限定引用不加 import。 */
    private val lsposedAvailable: () -> Boolean = { io.github.mangi.eta.EtaApp.serviceInstance != null },
    private val skillAuthoringService: SkillAuthoringService? = null,
    private val virtualScreenSettings: () -> Settings = { runBlocking { SettingsDataStore.settings() } },
    private val toolReviewModeProvider: () -> ToolReviewMode = {
        // 读进程内缓存，不再 runBlocking 读 DataStore：工具执行链同步调用，每个工具多一次
        // 落盘读会累积成可感知卡顿（一轮 5–10 个工具）。缓存由 settingsFlow 每次发射时刷新。
        ToolReviewMode.fromKey(SettingsDataStore.cachedToolReviewMode())
    },
    private val toolReviewArbiter: ((String, JSONObject) -> Boolean?)? = null,
    private val fallbackApproval: ((String, String) -> MainScreenFallbackDecision)? = null,
    private val onMainScreenFallback: () -> Unit = {},
    private val onVirtualTaskCancelled: () -> Unit = {},
    private val isRunCancelled: () -> Boolean = { false },
    /* 上游 36b1c77f：read_image 按渠道预算编码（Anthropic 3.5 MB / 其它 8 MB），默认取 STANDARD。 */
    private val imageBudgetProvider: () -> ModelImageBudget = { ModelImageBudget.DEFAULT },
    /** 共享手机操作权（Eta MCP 服务的外部会话才会传入；Eta 自身运行保持原暂停/继续语义，传 null）。 */
    private val guiControl: GuiControlCoordinator.RunControl? = null,
) : AgentModelClient.ToolExecutor, AutoCloseable {

    private val closed = AtomicBoolean(false)
    private val browserSessionRef = lazy {
        browserSessionProvider?.invoke() ?: browserSession ?: AgentBrowserSession()
    }
    /** 最近一次由工具层启动的目标画布；由 [currentActiveDisplayId] 消费，驱动手势光效与镜头路由。 */
    @Volatile
    private var activeDisplayId: Int = Display.DEFAULT_DISPLAY

    /** 本轮手势应当落在哪块屏：非虚拟屏一律回主屏；虚拟屏已关闭则使旧观察失效并提示重开。
     *  逻辑与上游 currentActiveDisplayId 一致，仅错误类型沿用本地私有异常。 */
    private fun currentActiveDisplayId(): Int {
        val id = activeDisplayId
        if (!CanvasRoutingPolicy.isVirtualDisplay(id)) return Display.DEFAULT_DISPLAY
        val vd = VirtualDisplayController.snapshots.value
        return if (vd.active && vd.displayId == id) {
            id
        } else {
            publishedObservation.set(PublishedObservation())
            throw ActiveDisplayUnavailableException()
        }
    }

    /** 取消或关闭即抛，供虚拟屏建屏与启动的中途中断点使用（与上游 checkCancellation 同义）。 */
    private fun checkCancellation() {
        if (closed.get() || isRunCancelled()) throw io.github.mangi.eta.agent.runtime.AgentRunCancelledException()
    }

    /** 需要后台画布但当前未授权 Root 时，补一次显式探测并最多等 [ROOT_PROBE_WAIT_MS]。
     *  判定口径仍是实时的 rootAvailable()（不缓存授权结论），是上游 awaitOrRetryIfPreviouslyGranted 的等价最小实现。 */
    private fun retryRootProbeForCanvas() {
        runBlocking {
            kotlinx.coroutines.withTimeoutOrNull(ROOT_PROBE_WAIT_MS) { RootAccess.request(context).join() }
        }
    }
    private val deviceController = RootShellDeviceController(
        logger = logger,
        screenshotExcludedPackages = screenshotExcludedPackages,
        rootAvailable = rootAvailable,
        supportsImageInput = supportsImageInput,
    )
    private val rootCommandExecutor = BoundedRootCommandExecutor(logger, rootAvailable = rootAvailable)
    private val appFunctionsTool = AppFunctionsTool(
        context = context,
        root = rootCommandExecutor,
        rootAvailable = rootAvailable,
    )
    private val runtimeInspector = ArtseekRuntimeInspector(context, rootCommandExecutor)
    private val structuredDeviceTools = AgentStructuredDeviceTools(
        context = context,
        logger = logger,
        root = rootCommandExecutor,
        rootAvailable = rootAvailable,
    )
    private val mindTools = MindToolsExecutor(
        context = context,
        memoryToolsEnabled = memoryToolsEnabled,
        writable = memoryWritable,
    )
    private val imageTools = AgentImageTools(context, rootCommandExecutor, rootAvailable, imageBudgetProvider)
    private val webTools = AgentWebTools(
        transport = WebHttpTransport(AgentHttpClient.client),
        localNetworkAccess = { LocalNetworkPermission.accessState(context).name.lowercase(Locale.ROOT) },
        runtimeConfig = { runBlocking { WebToolsSettingsRepository.resolveRuntimeConfig(context) } },
    )
    val terminalExecutionContext = LinuxEnvironmentSettingsRepository.current(context).terminalEnvironment.let { environment ->
        TerminalExecutionContext(
            linuxEnvironment = environment,
            linuxRootfsPath = LinuxEnvironmentPaths.rootfsDir(context, checkNotNull(environment.linuxDistribution)).absolutePath,
            // 路径换算要按当前共享文件夹配置解析，否则 /workspace/mounts/<name> 与源目录无法互相对应。
            sharedMounts = SharedFolderMounts.current(),
        )
    }
    private val terminalController = RootShellTerminalController(
        logger = logger,
        rootAvailable = rootAvailable,
        executionContext = terminalExecutionContext,
        backgroundJobs = io.github.mangi.eta.agent.terminal.TerminalRuntime.backgroundJobs(context),
        detachedSupervisor = DetachedTaskSupervisor(
            logger = logger,
            recordsFile = DetachedTaskSupervisor.defaultRecordsFile(context),
            linuxRootfsPath = terminalExecutionContext.linuxRootfsPath,
            linuxSharedMountsProvider = { SharedFolderMounts.current() },
            rootAvailable = rootAvailable,
        ),
        linuxSharedMountsProvider = { SharedFolderMounts.current() },
    )

    private val publishedObservation = AtomicReference(PublishedObservation())
    private val runAvailableSkillIds = runAvailableSkillIds
        .mapTo(mutableSetOf(), SkillParser::normalizeSkillLookup)
    private val mutatedSkillIds = ConcurrentHashMap.newKeySet<String>()
    private val skillTreeMutationUncertain = AtomicBoolean(false)
    private val pendingSkillConflict = AtomicReference(pendingSkillConflict)
    private val inspectedGitHubSnapshots =
        ConcurrentHashMap<String, GitHubInspectionSnapshot>()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        publishedObservation.set(PublishedObservation())
        if (browserSessionRef.isInitialized()) browserSessionRef.value.interruptAgentAction(browserRunId)
        webTools.close()
        terminalController.interruptAll()
        appFunctionsTool.close()
        rootCommandExecutor.close()
        githubSkillSource?.close()
        inspectedGitHubSnapshots.clear()
        guiControl?.close()
    }

    /** 灵屏已下线：不再按会话路由改写工具能力；保留签名供运行期与装置校验复用。 */
    fun capabilitiesForRun(capabilities: AgentToolCapabilities): AgentToolCapabilities = capabilities

    /** 灵屏会话保留语义已移除；保留签名兼容既有调用点。 */
    fun retainVirtualScreenOnSuccess() = Unit

    /** 专家唯一标识：与 miniAI 的 `experts/<name>.md` 命名规则一致。 */
    private val EXPERT_NAME_PATTERN = Regex("^[a-z0-9][a-z0-9-]{0,63}$")

    /** 专家提示词上限；类体内不允许 `const val`，这里用普通常量兜住。 */
    private val maxExpertPromptChars = 8_000

    /** 会真的落到屏幕上的点击类工具：主屏分支必须过审批闸门。 */
    private val primaryGuardedTools = setOf(
        "tap", "tap_area", "tap_smart", "tap_element", "long_press", "long_press_element",
    )

    /** 只读文件工具：目标命中凭据路径时走确认（见 [credentialReadDraft]）。 */
    private val credentialReadTools = setOf(
        "read_file", "stat_file", "list_directory", "glob_files", "grep_files", "read_image",
    )

    /**
     * GUI 类工具在共享操作权内排队执行；非 GUI 工具不触碰操作权，保持并发的原有节奏。
     * 只有 MCP 外部会话会传 [guiControl]，Eta 自身运行的行为与本文件其它改动前一致。
     */
    override fun execute(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        // 归还手机操作权是纯记账动作（不碰设备、不碰文件）：在审批闸门之前短路，
        // 否则审查档位为「严格」时会给它挂一张无人可裁决的审批卡，把空闲回收线程一起挂住。
        if (toolCall.name == "release_gui") {
            publishedObservation.set(PublishedObservation())
            guiControl?.release()
            return textResult(JSONObject().put("ok", true).put("tool", "release_gui").toString())
        }
        val control = guiControl
        return if (control != null && AgentToolRequirements.requiresGuiControl(toolCall.name)) {
            control.withAction { executeInternal(toolCall) }
        } else {
            executeInternal(toolCall)
        }
    }

    private fun executeInternal(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        // 计时起点必须在 runCatching 之外：下面的 .let 是它的兄弟作用域，
        // 定义在 lambda 里就到不了那里（之前就是这么挂的）。
        val execStartedAt = SystemClock.elapsedRealtime()
        return runCatching {
            if (closed.get()) return@runCatching textResult(errorResult("DISPLAY_CANCELLED", "任务已结束，本次工具未执行"))
            // 审批已放行（用户批准）：本次调用 flow-through 到工具分发，后续闸门不再二次拦截，
            // 否则同一工具会被连挂两次卡（Ask 卡 + 主屏闸门卡），用户批准了还继续等（2026-11-25 修复）。
            var approvalGranted = false
            // 逐工具开关：目录侧已经不声明被关掉的工具，但历史消息、专家白名单或模型凭记忆硬调
            // 都可能绕过目录，执行侧必须同样拒绝，否则「关了」只是看不见、跑得动。
            if (!AgentToolAvailability.isToolEnabled(toolCall.name, disabledTools())) {
                // 拒绝码与文案只在 AgentToolGuard 里定义一份：执行链其它入口（子智能体、MCP、
                // 复盘、目录）判的都是同一个 code，界面与提示词不会读到两套说法。
                return@runCatching AgentToolGuard.failure()
            }
            val args = JSONObject(toolCall.argumentsJson.ifBlank { "{}" })
            // 工具调用审查五档：只读 / 严格 / 标准 / 智能 / 自动。
            // 唯一策略入口是 AgentToolReviewPolicy.decide()，这里不再手写 when 分支——
            // 之前两边各写一份，策略对象形同虚设（零调用点），口径迟早漂移。
            val reviewMode = toolReviewModeProvider()
            val reviewStartedAt = SystemClock.elapsedRealtime()
            // 只读文件工具读凭据路径先确认（H2 读侧补齐：terminal/write/edit 已由
            // ConfirmRiskDetector 覆盖，read_file 等原先在标准档也直接放行）。
            // 不能只塞进下面的 riskDetector：只读前缀工具在严格/智能/只读档被策略层
            // 直接 Delegate，riskDetector 根本不会被调用，智能档还会把路径发给决策模型。
            // AUTO 是用户显式免问（与 write_file 凭据写同口径）不拦；其余四档一律 Ask。
            // 正常工作区文件不命中判定，不弹卡。
            val credentialDraft = if (reviewMode == ToolReviewMode.AUTO) {
                null
            } else {
                credentialReadDraft(toolCall.name, args)
            }
            val reviewOutcome = if (credentialDraft != null) {
                ToolReviewOutcome.Ask(credentialDraft)
            } else AgentToolReviewPolicy.decide(
                mode = reviewMode,
                toolName = toolCall.name,
                args = args,
                riskDetector = {
                    io.github.mangi.eta.agent.display.dashboard.AgentConfirmGuard
                        .inspectTool(context, toolCall.name, args, browserRunId)
                },
                // manage_mcp_servers 的参数含令牌/请求头：智能审查的决策模型只看脱敏副本，
                // 否则等于把凭据抄进一次额外的模型请求。
                arbiter = toolReviewArbiter?.let { arbiter ->
                    { name: String, toolArgs: JSONObject ->
                        arbiter(
                            name,
                            if (name == McpServerManageToolCatalog.MANAGE_TOOL_NAME) {
                                McpServerManageToolCatalog.redactArgs(toolArgs)
                            } else {
                                toolArgs
                            },
                        )
                    }
                },
            )
            // 智能档在这里可能同步等一次决策模型（最长 10s），必须单独可见。
            EtaTrace.log(
                "perf.review.decide",
                "name=${toolCall.name} mode=${reviewMode.key} " +
                    "ms=${SystemClock.elapsedRealtime() - reviewStartedAt} " +
                    "outcome=${reviewOutcome::class.simpleName}",
            )
            when (reviewOutcome) {
                is ToolReviewOutcome.Reject ->
                    return@runCatching textResult(errorResult(reviewOutcome.code, reviewOutcome.message))
                is ToolReviewOutcome.Ask -> {
                    // 需要用户确认：把策略层判出的草稿挂成审批卡，卡留在会话里等用户裁决。
                    val registered = io.github.mangi.eta.agent.display.dashboard.AgentConfirmGuard
                        .registerDraft(
                            context = context,
                            draft = reviewOutcome.draft,
                            target = reviewTarget(toolCall.name, args),
                            action = toolCall.name,
                            runId = browserRunId,
                            toolName = toolCall.name,
                            // 审批卡会落盘：manage_mcp_servers 只存脱敏副本，令牌永不进卡。
                            toolArgs = if (toolCall.name == McpServerManageToolCatalog.MANAGE_TOOL_NAME) {
                                McpServerManageToolCatalog.redactArgs(args).toString()
                            } else {
                                args.toString()
                            },
                        )
                    if (registered != null) {
                        // 同一 run 阻塞等用户裁决：reverse 的 Condition.await 语义。
                        // - 批准：原工具本身还没执行，这里直接放行执行（不再让模型重发，避免重复发起）；
                        // - 拒绝 / 手动接管：以失败语义收尾，模型不会继续重试同一操作。
                        val outcome = io.github.mangi.eta.agent.display.dashboard.AgentConfirmGuard
                            .awaitVerdict(registered.token, isCancelled = isRunCancelled)
                        val reply = outcome?.reply
                        // 裁决 → 处置的映射只在 ApprovalVerdictPolicy 里定义一份：
                        // 早先这里手写一套 if，另一个闸门又手写一套，口径一旦漂移就是 fail-open
                        // （用户点「跳过」却执行了被拦工具，2026-11-26 审核 P0-2）。
                        // REJECTED 分支结束在 return 里，结构上就不可能落到 approvalGranted = true。
                        when (ApprovalVerdictPolicy.dispositionOf(outcome)) {
                            ApprovalVerdictPolicy.Disposition.REJECTED ->
                                // 拒绝 / 手动接管：失败语义，明确告知不执行、不要重试。
                                return@runCatching textResult(
                                    io.github.mangi.eta.agent.display.dashboard.AgentConfirmGuard
                                        .verdictResult(reply.orEmpty(), registered, rejected = true),
                                )

                            ApprovalVerdictPolicy.Disposition.NO_VERDICT ->
                                // 没有有效裁决（超时 / 取消 / 回灌为空）：以 NEED_CONFIRM 收尾。
                                // 超时是否应改成 fail-closed 是另一条策略（H7），本次不动。
                                return@runCatching textResult(
                                    io.github.mangi.eta.agent.display.dashboard.AgentConfirmGuard.blockedResult(registered),
                                )

                            ApprovalVerdictPolicy.Disposition.EXECUTE ->
                                // 批准：grant 窗口已写入（choose → grantFor），本次调用放行执行。
                                // 不 return 裁决文本，继续向下走到真正的工具分发——原工具执行一次，
                                // 结果直接回灌给模型；模型不需要（也不应）再次发起同一调用。
                                // 后续主屏闸门的 inspect 会命中 grant 窗口而不再挂卡。
                                approvalGranted = true
                        }
                    }
                }
                ToolReviewOutcome.Delegate -> Unit
            }
            // 主屏 GUI 点击原先完全不过审批：inspectTool 只认 terminal/write_file。
            // 灵屏下线后所有点击都落在主屏或上游后台虚拟屏，这里保留同口径闸门。
            if (reviewMode != ToolReviewMode.AUTO && !approvalGranted && toolCall.name in primaryGuardedTools) {
                val guard = io.github.mangi.eta.agent.display.dashboard.AgentConfirmGuard
                val target = when (toolCall.name) {
                    "tap_area" -> guard.labelAt(
                        (args.optInt("x1", 0) + args.optInt("x2", 0)) / 2,
                        (args.optInt("y1", 0) + args.optInt("y2", 0)) / 2,
                    )
                    "tap_element", "long_press_element", "tap_smart" ->
                        args.optString("text").ifBlank { args.optString("desc") }
                    else -> guard.labelAt(args.optInt("x", 0), args.optInt("y", 0))
                }
                guard.inspect(context, target, toolCall.name, browserRunId)?.let { draft ->
                    // 同一 run 阻塞等用户裁决：
                    // - 批准：grant 已写入，放行继续向下执行 GUI 原动作（不 return 裁决文本）；
                    // - 拒绝 / 手动接管：以失败语义收尾，模型不再重试同一动作；
                    // - 无有效裁决（超时 / 取消）：以 NEED_CONFIRM 收尾。
                    val outcome = guard.awaitVerdict(draft.token, isCancelled = isRunCancelled)
                    val reply = outcome?.reply
                    // 与上面的审查档闸门共用同一张裁决表：REJECTED 必须在此收尾，
                    // 不能因为"没走到 approvalGranted"就默认落到下面的 flow-through。
                    when (ApprovalVerdictPolicy.dispositionOf(outcome)) {
                        ApprovalVerdictPolicy.Disposition.REJECTED ->
                            return@runCatching textResult(guard.verdictResult(reply.orEmpty(), draft, rejected = true))

                        ApprovalVerdictPolicy.Disposition.NO_VERDICT ->
                            return@runCatching textResult(guard.blockedResult(draft))

                        ApprovalVerdictPolicy.Disposition.EXECUTE ->
                            // 批准：flow-through 继续执行原工具。
                            Unit
                    }
                }
            }
            if (AgentToolRequirements.find(toolCall.name) != null &&
                AgentToolRequirements.rootDenied(toolCall.name, args, rootAvailable())
            ) {
                return@runCatching textResult(errorResult("ROOT_REQUIRED", "此操作需要 Root 授权，本次未执行"))
            }
            deviceToolPermissionError(toolCall.name)?.let { return@runCatching it }
            memoryToolPermissionError(toolCall.name)?.let { return@runCatching it }
            when (val decision = beforeToolExecution(toolCall.name)) {
                ToolExecutionDecision.Allow -> Unit
                is ToolExecutionDecision.Reject -> {
                    if (decision.code.startsWith("ACCESSIBILITY_")) publishedObservation.set(PublishedObservation())
                    return@runCatching textResult(
                        errorResult(
                            code = decision.code,
                            message = decision.message,
                        ),
                    )
                }
            }
            when (toolCall.name) {
                "ask_user" -> textResult(askUser(args))
                "get_current_context" -> textResult(DeviceContextTool.current(context))
                "search_apps" -> textResult(searchApps(args))
                "launch_app" -> textResult(launchApp(args))
                "present_to_user" -> textResult(presentToUser(args))
                "open_uri" -> textResult(openUri(args))
                AppFunctionsTool.TOOL_NAME -> {
                    val action = args.optString("action").trim().lowercase(Locale.ROOT)
                    when {
                        action == "list" && !deviceDirectToolsEnabled() ->
                            textResult(errorResult("DEVICE_DIRECT_TOOLS_DISABLED", "请先启用设备直达工具"))
                        action == "execute" && !deviceSensitiveActionToolsEnabled() ->
                            textResult(errorResult("DEVICE_SENSITIVE_ACTION_TOOLS_DISABLED", "请先允许敏感设备操作"))
                        !deviceDirectToolsEnabled() && !deviceSensitiveActionToolsEnabled() ->
                            textResult(errorResult("DEVICE_DIRECT_TOOLS_DISABLED", "请先启用设备工具权限"))
                        else -> textResult(appFunctionsTool.executeTool(args))
                    }
                }
                "browser_use" -> browserUse(args, toolCall.id)
                "web_search", "fetch_url" -> {
                    if (!browserToolsEnabled()) textResult(errorResult("BROWSER_TOOLS_DISABLED", "请先启用网页搜索、读取与浏览器工具"))
                    else textResult(webTools.execute(toolCall.name, args))
                }
                "observe_screen" -> observeScreen(args)
                "runtime_inspect" -> textResult(runtimeInspector.execute(args))
                "tap" -> afterAction(tap(args))
                "tap_area" -> afterAction(tapArea(args))
                "tap_smart" -> textResult(
                    errorResult(
                        "VIRTUAL_ONLY",
                        "tap_smart 已停用；请先 observe_screen，再用 tap_element 或 tap_area",
                    )
                )
                "tap_element" -> afterAction(tapElement(args))
                "long_press" -> afterAction(longPress(args))
                "long_press_element" -> afterAction(longPressElement(args))
                "swipe" -> afterAction(swipe(args))
                "scroll" -> afterAction(scroll(args))
                "scroll_element" -> afterAction(scrollElement(args))
                "type_text" -> afterAction(typeText(args))
                // 旧会话或旧入口仍可能请求这些工具名；保留执行路径，但不再出现在模型目录里。
                "input_text" -> afterAction(inputText(args))
                "replace_text" -> afterAction(replaceText(args))
                "clear_text" -> afterAction(clearText(args))
                "set_clipboard" -> textResult(setClipboard(args))
                "get_clipboard" -> textResult(getClipboard())
                "paste_text" -> afterAction(pasteText(args))
                "press_key" -> afterAction(deviceController.pressKey(args.optString("button"), currentActiveDisplayId()))
                "wait" -> textResult(deviceController.waitMs(args.optInt("duration_ms", 1_000)))
                "wait_for_text" -> textResult(waitForText(args))
                "wait_for_package" -> textResult(waitForPackage(args))
                "open_system_panel" -> textResult(deviceController.openSystemPanel(args.optString("panel")))
                in DEVICE_TOOL_NAMES ->
                    structuredDeviceTools.execute(toolCall.name, args)
                        ?: textResult(errorResult("UNKNOWN_TOOL", "未知设备工具"))
                "read_image" -> fileVisionTool { imageTools.readImage(args) }
                in AgentTerminalToolCatalog.names -> textResult(terminalTool {
                    if (toolCall.name == "terminal" && args.optString("action").equals("check_root", ignoreCase = true)) checkRoot()
                    else terminalController.executeTool(toolCall.name, args)
                })
                in AgentFileToolCatalog.names -> terminalToolResult { terminalController.fileToolResult(toolCall.name, args) }
                "memory_get" -> textResult(memoryGet(args))
                "memory_write" -> textResult(memoryWrite(args))
                in AgentMindToolCatalog.names -> textResult(mindTools.execute(toolCall.name, args))
                io.github.mangi.eta.agent.model.AgentExpertToolCatalog.TOOL_NAME -> textResult(expertManage(args))
                McpServerManageToolCatalog.LIST_TOOL_NAME -> textResult(mcpServerManageTools().list(args))
                McpServerManageToolCatalog.MANAGE_TOOL_NAME -> textResult(
                    mcpServerManageTools().manage(args, approvalGranted, reviewMode),
                )
                "skills_list" -> textResult(skillsList(args))
                "skills_manage" -> textResult(skillsManage(args))
                "skills_read" -> textResult(skillsRead(args))
                "skills_read_resource" -> textResult(skillsReadResource(args))
                "skills_list_curated" -> textResult(skillsListCurated())
                "skills_inspect_github" -> textResult(skillsInspectGitHub(args))
                "skills_install_from_github" -> textResult(skillsInstallFromGitHub(args))
                else -> textResult(
                    errorResult(
                        code = "UNKNOWN_TOOL",
                        message = "未知工具：${toolCall.name}"
                    )
                )
            }
            // 取消 / OOM 不是工具失败：先 rethrow，不能吞成 TOOL_ERROR 继续跑（见 rethrowCancellationAndOom）。
        }.rethrowCancellationAndOom().getOrElse { throwable ->
            val code = when (throwable) {
                is InvalidToolArgumentException, is org.json.JSONException -> "INVALID_ARGUMENT"
                is DeviceControlUnavailableException -> "ACCESSIBILITY_UNAVAILABLE"
                is ActiveDisplayUnavailableException -> "DISPLAY_UNAVAILABLE"
                else -> "TOOL_ERROR"
            }
            // 异常原文不直达模型：只有自有策划文案的异常（参数纠正、无障碍/虚拟屏固定提示）
            // 才透传 message；其余只给策划文案 + 稳定类型，原文截断进日志。
            val curated = throwable is InvalidToolArgumentException ||
                throwable is DeviceControlUnavailableException ||
                throwable is ActiveDisplayUnavailableException
            val message = when {
                curated -> throwable.message ?: "工具调用失败，请核对参数与当前状态后重试"
                throwable is org.json.JSONException ->
                    "工具参数格式无效（${throwable.safeLogType()}），请修正参数后重新调用，不要原样重发"
                else ->
                    "工具执行失败（${throwable.safeLogType()}），详情已省略；本次结果未知，" +
                        "请先用只读工具核对状态再决定是否重试"
            }
            if (!curated) {
                EtaTrace.log(
                    "tool.error",
                    "name=${toolCall.name} code=$code type=${throwable.safeLogType()} " +
                        "msg=${throwable.message?.take(200).orEmpty()}",
                )
            }
            textResult(errorResult(code = code, message = message))
        }.let { result ->
            // 工具自身耗时（不含上面的审查与闸门等待），以及返回给模型的体量。
            EtaTrace.log(
                "perf.tool.exec",
                "name=${toolCall.name} ms=${SystemClock.elapsedRealtime() - execStartedAt} " +
                    "chars=${result.content.length} sensitive=${result.sensitive}",
            )
            if (result.sensitive || !AgentSensitiveToolPolicy.isSensitive(toolCall.name)) {
                result
            } else {
                result.copy(sensitive = true)
            }
        }
    }

    private fun deviceToolPermissionError(
        toolName: String,
    ): AgentModelClient.ToolResult? {
        val error = when {
            toolName in DEVICE_DIRECT_TOOL_NAMES && !deviceDirectToolsEnabled() ->
                "DEVICE_DIRECT_TOOLS_DISABLED" to "请先启用设备直达工具"
            toolName in DEVICE_SENSITIVE_READ_TOOL_NAMES && !deviceSensitiveReadToolsEnabled() ->
                "DEVICE_SENSITIVE_READ_TOOLS_DISABLED" to "请先允许读取敏感设备信息"
            toolName in DEVICE_SENSITIVE_ACTION_TOOL_NAMES && !deviceSensitiveActionToolsEnabled() ->
                "DEVICE_SENSITIVE_ACTION_TOOLS_DISABLED" to "请先允许敏感设备操作"
            else -> null
        } ?: return null
        return AgentModelClient.ToolResult(
            content = errorResult(error.first, error.second),
            sensitive = toolName in DEVICE_SENSITIVE_READ_TOOL_NAMES ||
                toolName in DEVICE_SENSITIVE_ACTION_TOOL_NAMES,
        )
    }

    private fun terminalTool(block: () -> String): String {
        if (!terminalToolsEnabled()) {
            return errorResult("TERMINAL_TOOLS_DISABLED", "请先启用终端/文件工具")
        }
        return block()
    }

    private fun terminalToolResult(block: () -> AgentModelClient.ToolResult): AgentModelClient.ToolResult {
        if (!terminalToolsEnabled()) {
            return textResult(errorResult("TERMINAL_TOOLS_DISABLED", "请先启用终端/文件工具"))
        }
        return block()
    }

    private fun fileVisionTool(block: () -> AgentModelClient.ToolResult): AgentModelClient.ToolResult {
        if (!terminalToolsEnabled()) {
            return textResult(errorResult("TERMINAL_TOOLS_DISABLED", "请先启用终端/文件工具"))
        }
        return block()
    }

    private fun memoryToolPermissionError(toolName: String): AgentModelClient.ToolResult? {
        if ((toolName == "memory_write" || toolName in AgentMindToolCatalog.writeNames) && !memoryWritable) {
            return AgentModelClient.ToolResult(
                content = errorResult("REAL_MEMORY_READ_ONLY", "角色会话的现实记忆只读；剧情请使用角色记忆工具"),
                sensitive = true,
            )
        }
        if (toolName !in MEMORY_TOOL_NAMES || memoryToolsEnabled()) return null
        return AgentModelClient.ToolResult(
            content = errorResult("MEMORY_DISABLED", "记忆已在设置中关闭"),
            sensitive = true,
        )
    }

    /**
     * 记忆读取分流：`scope=notes` 走非核心笔记文件，默认读 MEMORY.md。
     * 两条通道分开，避免「查笔记」把整个核心记忆也拉进上下文。
     */
    private fun memoryGet(args: JSONObject): String =
        if (args.optString("scope").equals("notes", ignoreCase = true)) {
            try {
                val result = AgentMemoryRepository.readNotes(
                    query = args.optString("query").takeIf(String::isNotBlank),
                    startLine = args.optInt("start_line", 1),
                    maxChars = args.optInt("max_chars", 12_000),
                )
                JSONObject()
                    .put("ok", true)
                    .put("scope", "notes")
                    .put("file", io.github.mangi.eta.data.repository.AgentMemoryStore.NOTES_FILE_NAME)
                    .put("revision", result.snapshot.revision)
                    .put("bytes", result.snapshot.byteSize)
                    .put("line_count", result.snapshot.lineCount)
                    .put("start_line", result.startLine ?: JSONObject.NULL)
                    .put("end_line", result.endLine ?: JSONObject.NULL)
                    .put("matched_lines", result.matchedLines)
                    .put("has_more", result.hasMore)
                    .put("content", result.content)
                    .toString()
            } catch (failure: AgentMemoryException) {
                errorResult(failure.code, failure.message ?: "笔记读取失败")
            }
        } else {
            memoryGetCore(args)
        }

    private fun memoryGetCore(args: JSONObject): String = try {
        val result = AgentMemoryRepository.read(
            query = args.optString("query").takeIf(String::isNotBlank),
            startLine = args.optInt("start_line", 1),
            maxChars = args.optInt("max_chars", 12_000),
        )
        JSONObject()
            .put("ok", true)
            .put("revision", result.snapshot.revision)
            .put("bytes", result.snapshot.byteSize)
            .put("line_count", result.snapshot.lineCount)
            .put("start_line", result.startLine ?: JSONObject.NULL)
            .put("end_line", result.endLine ?: JSONObject.NULL)
            .put("matched_lines", result.matchedLines)
            .put("has_more", result.hasMore)
            .put("content", result.content)
            .toString()
    } catch (failure: AgentMemoryException) {
        errorResult(failure.code, failure.message ?: "记忆读取失败")
    }

    /**
     * 记忆写入分流：`scope=notes` 追加到 NOTES.md（不进注入预算），默认写 MEMORY.md 并受核心预算闸门约束。
     */
    private fun memoryWrite(args: JSONObject): String =
        if (args.optString("scope").equals("notes", ignoreCase = true)) {
            try {
                val snapshot = AgentMemoryRepository.appendNote(args.requiredText("content"))
                JSONObject()
                    .put("ok", true)
                    .put("scope", "notes")
                    .put("file", io.github.mangi.eta.data.repository.AgentMemoryStore.NOTES_FILE_NAME)
                    .put("bytes", snapshot.byteSize)
                    .put("line_count", snapshot.lineCount)
                    .toString()
            } catch (failure: AgentMemoryException) {
                errorResult(failure.code, failure.message ?: "笔记写入失败")
            }
        } else {
            memoryWriteDefault(args)
        }

    /**
     * 缺省 scope 的写入：先判内容归属，再决定落哪个文件。
     *
     * 显式传了 scope（哪怕 core）就按调用方意图走，只受预算闸门约束；
     * 没传 scope 且是追加，才用确定性判据兜底——这条路径才是「无脑写入 memory」的入口。
     */
    private fun memoryWriteDefault(args: JSONObject): String {
        if (args.optString("scope").isNotBlank()) return memoryWriteCore(args)
        if (args.optString("mode") != "append") return memoryWriteCore(args)
        val content = args.optString("content")
        val reason = AgentMemoryCorePolicy.nonCoreReason(content) ?: return memoryWriteCore(args)
        return try {
            val snapshot = AgentMemoryRepository.appendNote(content)
            JSONObject()
                .put("ok", true)
                .put("scope", "notes")
                .put("routed_from", "core")
                .put("route_reason", reason)
                .put("file", io.github.mangi.eta.data.repository.AgentMemoryStore.NOTES_FILE_NAME)
                .put("bytes", snapshot.byteSize)
                .put("line_count", snapshot.lineCount)
                .put(
                    "hint",
                    "缺省 scope 的追加内容被判为非核心（$reason），已改写入 NOTES.md，不占核心注入预算；" +
                        "确属长期约束／稳定偏好时显式传 scope=core。",
                )
                .toString()
        } catch (failure: AgentMemoryException) {
            errorResult(failure.code, failure.message ?: "笔记写入失败")
        }
    }

    private fun memoryWriteCore(args: JSONObject): String = try {
        val revision = args.optString("revision")
        if (revision.length != 64) {
            throw AgentMemoryException(
                "MEMORY_REVISION_REQUIRED",
                "写入 MEMORY.md 需要 64 位 revision（取自最近一次 memory_write/memory_get 或会话快照）；" +
                    "写项目进展等非核心内容请改用 scope=notes，不需要 revision。",
            )
        }
        val mode = args.optString("mode")
        if (mode.isBlank()) {
            throw AgentMemoryException(
                "MEMORY_MODE_REQUIRED",
                "写入需要 mode：append / replace_range / clear",
            )
        }
        val mutation = when (mode) {
            "replace_range" -> AgentMemoryMutation.ReplaceRange(
                revision = revision,
                startLine = args.getInt("start_line"),
                endLine = args.getInt("end_line"),
                content = args.requiredText("content"),
            )
            "append" -> AgentMemoryMutation.Append(
                revision = revision,
                content = args.requiredText("content"),
            )
            "clear" -> AgentMemoryMutation.Clear(revision)
            else -> error("不支持的记忆写入模式")
        }
        when (val result = AgentMemoryRepository.mutate(mutation)) {
            is AgentMemoryWriteResult.Success -> JSONObject()
                .put("ok", true)
                .put("revision", result.snapshot.revision)
                .put("bytes", result.snapshot.byteSize)
                .put("line_count", result.snapshot.lineCount)

                .toString()
            is AgentMemoryWriteResult.Conflict -> JSONObject()
                .put("ok", false)
                .put("code", "MEMORY_CONFLICT")
                .put("message", "记忆已发生变化，请先调用 memory_get 获取最新内容")
                .put("revision", result.snapshot.revision)
                .put("bytes", result.snapshot.byteSize)
                .put("line_count", result.snapshot.lineCount)
                .toString()
        }
    } catch (failure: AgentMemoryException) {
        errorResult(failure.code, failure.message ?: "记忆写入失败")
    }

    private fun browserUse(args: JSONObject, toolCallId: String): AgentModelClient.ToolResult {
        if (!browserToolsEnabled()) {
            return textResult(errorResult("BROWSER_TOOLS_DISABLED", "请先启用网页浏览工具"))
        }
        val result = browserSessionRef.value.execute(
            context = context,
            args = args,
            runId = browserRunId,
            toolCallId = toolCallId,
            checkCancellation = { if (closed.get()) throw io.github.mangi.eta.agent.runtime.AgentRunCancelledException() },
        )
        return AgentModelClient.ToolResult(
            content = result.content,
            images = result.images.map { image ->
                AgentModelClient.ModelImage(
                    reference = image.dataUrl,
                    mimeType = image.mimeType,
                    bytes = image.bytes,
                    width = image.width,
                    height = image.height,
                    source = "agent_browser",
                    preserveOriginal = true,
                )
            },
        )
    }

    private fun observeScreen(args: JSONObject): AgentModelClient.ToolResult {
        publishedObservation.set(PublishedObservation())
        val startedAt = SystemClock.elapsedRealtime()
        val options = AgentScreenObservationContract.resolve(args)
        val observation = screenObservationProvider?.invoke(options)
            ?: deviceController.observe(
                includeScreenshot = options.includeScreenshot,
                includeUiTree = options.includeUiTree,
                maxNodes = options.maxNodes,
                displayId = currentActiveDisplayId(),
                // 视觉模型遇到空节点树时自动补截图（上游 43df51960 口径）。
                allowAutoScreenshotFallback = true,
            )
        publishedObservation.set(
            PublishedObservation(
                elements = observation.elementObservation,
                coordinateSpace = observation.coordinateSpace,
            ),
        )
        // 把这次的控件文本与坐标交给审批判定器：主屏坐标点击靠它反查「点到了什么」。
        // 早先只有灵屏那条路喂 Spot 缓存，主屏 labelAt 恒空 → 点支付按钮判不出来。
        observation.elementObservation?.let { elements ->
            val labels = elements.nodes.map { it.text.ifBlank { it.desc }.trim() }
            val guard = io.github.mangi.eta.agent.display.dashboard.AgentConfirmGuard
            guard.remember(
                elements.nodes.mapIndexed { i, node ->
                    io.github.mangi.eta.agent.display.dashboard.AgentConfirmGuard.Spot(
                        labels[i], node.centerX, node.centerY,
                    )
                }.filter { it.label.isNotEmpty() },
                labels.filter { it.isNotEmpty() },
            )
        }
        logger.debug {
            "Agent local tool action=observe_screen outcome=completed " +
                "observation=${observation.elementObservation?.id} " +
                "nodes=${observation.elementObservation?.nodes?.size ?: 0} " +
                "image=${observation.image?.bytes ?: 0} elapsed_ms=${SystemClock.elapsedRealtime() - startedAt} " +
                "coordinate=${observation.coordinateSpace?.summary()}"
        }
        return AgentModelClient.ToolResult(
            content = observation.content,
            images = listOfNotNull(observation.image)
        )
    }

    /**
     * 成功的 GUI 动作附带一次轻量观察：只读 UI 树、不截图，节点数减半。
     * 模型据此确认动作生效并直接用新的 observation_id 继续操作，不必再单独 observe_screen；
     * 失败或结果未知的动作不附带，保持"先重新观察"的既有约束。
     */
    private fun afterAction(raw: String): AgentModelClient.ToolResult {
        val result = runCatching { JSONObject(raw) }.rethrowCancellationAndOom().getOrNull()
        if (result == null || !result.optBoolean("ok")) return textResult(raw)
        val before = publishedObservation.get().elements
        val after = runCatching {
            screenObservationProvider?.invoke(AFTER_ACTION_OPTIONS)
                ?: deviceController.observe(
                    includeScreenshot = false,
                    includeUiTree = true,
                    maxNodes = AFTER_ACTION_OPTIONS.maxNodes,
                    displayId = currentActiveDisplayId(),
                )
        }.rethrowCancellationAndOom().getOrElse { throwable ->
            logger.debug { "Agent local tool after-action observation failed: type=${throwable.javaClass.simpleName}" }
            return textResult(raw)
        }
        val elements = after.elementObservation ?: return textResult(raw)
        // 新快照取代动作前的快照：旧 index 在界面变化后本就不可靠，继续保留只会让模型误用。
        publishedObservation.set(publishedObservation.get().copy(elements = elements))
        result.put("after", AgentAfterActionSummary.build(before, elements))
        return textResult(result.toString())
    }

    private fun tap(args: JSONObject): String {
        val displayId = currentActiveDisplayId()
        val point = convertPoint(
            x = args.getInt("x"),
            y = args.getInt("y"),
            coordinateSpace = args.optString("coordinate_space")
        )
        return clearOverlay(displayId, point) {
            // 虚拟屏里的动作不震动物理设备（上游行为）：反馈交给虚拟屏自身的光效。
            if (!CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
                AgentHapticFeedback.perform(context, AgentHapticFeedback.Type.TAP)
            }
            showTap(point.x, point.y, displayId)
            deviceController.tap(point.x, point.y, displayId)
        }
    }

    private fun tapArea(args: JSONObject): String {
        val displayId = currentActiveDisplayId()
        val x1 = args.getInt("x1")
        val y1 = args.getInt("y1")
        val x2 = args.getInt("x2")
        val y2 = args.getInt("y2")
        val coordinateSpace = args.optString("coordinate_space")
        val first = convertPoint(x1, y1, coordinateSpace)
        val second = convertPoint(x2, y2, coordinateSpace)
        val point = ScreenPoint(
            x = ((first.x.toLong() + second.x.toLong()) / 2L).toInt(),
            y = ((first.y.toLong() + second.y.toLong()) / 2L).toInt(),
        )
        return clearOverlay(displayId, point) {
            // 虚拟屏里的动作不震动物理设备（上游行为）：反馈交给虚拟屏自身的光效。
            if (!CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
                AgentHapticFeedback.perform(context, AgentHapticFeedback.Type.TAP)
            }
            showTap(point.x, point.y, displayId)
            deviceController.tap(point.x, point.y, displayId)
        }
    }

    private fun tapElement(args: JSONObject): String {
        val displayId = currentActiveDisplayId()
        val index = args.optInt("index", -1)
        val observation = requireElementObservation(args) ?: return observationError(args)
        val node = observation.nodes.firstOrNull { it.index == index }
        if (node == null) {
            return errorResult("INVALID_NODE_INDEX", "观察快照中不存在节点 index=$index")
        }
        return clearOverlay(displayId, ScreenPoint(node.centerX, node.centerY)) {
            deviceController.tapElement(
                observation = observation,
                index = index,
                onDispatch = { bounds ->
                    // 虚拟屏里的动作不震动物理设备（上游行为）：反馈交给虚拟屏自身的光效。
                    if (!CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
                        AgentHapticFeedback.perform(context, AgentHapticFeedback.Type.TAP)
                    }
                    showTap(bounds.centerX(), bounds.centerY(), displayId)
                },
            )
        }
    }

    private fun longPressElement(args: JSONObject): String {
        val displayId = currentActiveDisplayId()
        val index = args.optInt("index", -1)
        val observation = requireElementObservation(args) ?: return observationError(args)
        val node = observation.nodes.firstOrNull { it.index == index }
        val durationMs = args.optInt("duration_ms", 800)
        if (node == null) {
            return errorResult("INVALID_NODE_INDEX", "观察快照中不存在节点 index=$index")
        }
        return clearOverlay(displayId, ScreenPoint(node.centerX, node.centerY)) {
            deviceController.longPressElement(
                observation = observation,
                index = index,
                durationMs = durationMs,
                onDispatch = { bounds, visualHoldMs ->
                    // 虚拟屏里的动作不震动物理设备（上游行为）：反馈交给虚拟屏自身的光效。
                    if (!CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
                        AgentHapticFeedback.perform(context, AgentHapticFeedback.Type.LONG_PRESS)
                    }
                    showLongPress(bounds.centerX(), bounds.centerY(), visualHoldMs, displayId)
                },
            )
        }
    }

    private fun longPress(args: JSONObject): String {
        val displayId = currentActiveDisplayId()
        val point = convertPoint(
            x = args.getInt("x"),
            y = args.getInt("y"),
            coordinateSpace = args.optString("coordinate_space")
        )
        val durationMs = args.optInt("duration_ms", 800).coerceIn(300, 3_000)
        return clearOverlay(displayId, point) {
            // 虚拟屏里的动作不震动物理设备（上游行为）：反馈交给虚拟屏自身的光效。
            if (!CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
                AgentHapticFeedback.perform(context, AgentHapticFeedback.Type.LONG_PRESS)
            }
            showLongPress(point.x, point.y, durationMs, displayId)
            deviceController.longPress(point.x, point.y, durationMs, displayId)
        }
    }

    private fun swipe(args: JSONObject): String {
        val displayId = currentActiveDisplayId()
        val start = convertPoint(
            x = args.getInt("x1"),
            y = args.getInt("y1"),
            coordinateSpace = args.optString("coordinate_space")
        )
        val end = convertPoint(
            x = args.getInt("x2"),
            y = args.getInt("y2"),
            coordinateSpace = args.optString("coordinate_space")
        )
        val durationMs = args.optInt("duration_ms", 500).coerceIn(100, 2_000)
        return clearOverlay(displayId, start, end) {
            // 虚拟屏里的动作不震动物理设备（上游行为）：反馈交给虚拟屏自身的光效。
            if (!CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
                AgentHapticFeedback.perform(context, AgentHapticFeedback.Type.SWIPE)
            }
            showSwipe(start.x, start.y, end.x, end.y, durationMs, displayId)
            deviceController.swipe(
                start.x,
                start.y,
                end.x,
                end.y,
                durationMs,
                displayId
            )
        }
    }

    private fun scroll(args: JSONObject): String {
        val displayId = currentActiveDisplayId()
        return deviceController.scroll(
            direction = args.optString("direction"),
            amount = args.optString("amount"),
            displayId = displayId,
            onScrollDispatch = { hint ->
                if (!CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
                    AgentHapticFeedback.perform(context, AgentHapticFeedback.Type.SWIPE)
                }
                showScroll(
                    x1 = hint.startX,
                    y1 = hint.startY,
                    x2 = hint.endX,
                    y2 = hint.endY,
                    durationMs = hint.durationMs,
                    isNodeAction = hint.isNodeAction,
                    displayId = displayId,
                )
            },
        )
    }

    private fun scrollElement(args: JSONObject): String {
        val displayId = currentActiveDisplayId()
        val observation = requireElementObservation(args) ?: return observationError(args)
        val index = args.optInt("index", -1)
        val direction = args.optString("direction")
        val amount = args.optString("amount")
        val node = observation.nodes.firstOrNull { it.index == index }
        val execute: () -> String = {
            deviceController.scrollElement(
                observation = observation,
                index = index,
                direction = direction,
                amount = amount,
                onScrollDispatch = { hint ->
                    if (!CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
                        AgentHapticFeedback.perform(context, AgentHapticFeedback.Type.SWIPE)
                    }
                    showScroll(
                        x1 = hint.startX,
                        y1 = hint.startY,
                        x2 = hint.endX,
                        y2 = hint.endY,
                        durationMs = hint.durationMs,
                        isNodeAction = hint.isNodeAction,
                        displayId = displayId,
                    )
                },
            )
        }
        if (node == null) return execute()
        val dir = direction.trim().lowercase(Locale.ROOT)
        val sweepStart = if (dir == "left" || dir == "right") {
            ScreenPoint(node.bounds.left, node.centerY)
        } else {
            ScreenPoint(node.centerX, node.bounds.top)
        }
        val sweepEnd = if (dir == "left" || dir == "right") {
            ScreenPoint(node.bounds.right, node.centerY)
        } else {
            ScreenPoint(node.centerX, node.bounds.bottom)
        }
        return clearOverlay(displayId, sweepStart, sweepEnd, gesture = execute)
    }

    /**
     * 统一的文本输入：replace（默认）整体替换为 text，text 为空即清空；append 在光标处插入。
     * 指定 index 时先确认节点来自最近一次观察；不指定时作用于当前输入焦点。
     * submit=true 在写入成功后按输入法回车，用于搜索、发送等提交动作。
     */
    private fun typeText(args: JSONObject): String {
        val text = args.requiredText("text")
        val mode = args.optString("mode", "replace").trim().lowercase(Locale.ROOT).ifBlank { "replace" }
        val written = when (mode) {
            "replace" -> replaceText(args)
            "append" -> {
                if (text.isEmpty()) return errorResult("INVALID_ARGUMENT", "append 模式的 text 不能为空")
                if (args.optNullableInt("index") != null) {
                    return errorResult("INVALID_ARGUMENT", "append 只作用于当前输入焦点；要写入指定输入框请用 mode=replace")
                }
                // 长文本走选区插入加粘贴回退，比逐字键入更稳定。
                if (text.length > TYPE_TEXT_INCREMENTAL_CHARS) pasteText(args) else deviceController.inputText(text, currentActiveDisplayId())
            }
            else -> return errorResult("INVALID_ARGUMENT", "mode 只能是 replace 或 append")
        }
        val json = runCatching { JSONObject(written) }.rethrowCancellationAndOom().getOrNull() ?: return written
        json.put("tool", "type_text").put("mode", mode)
        if (!json.optBoolean("ok") || !args.optBoolean("submit")) return json.toString()
        val submitted = runCatching { JSONObject(deviceController.pressKey("ENTER", currentActiveDisplayId())) }
            .rethrowCancellationAndOom().getOrNull()
        json.put("submitted", submitted?.optBoolean("ok") == true)
        if (submitted?.optBoolean("ok") != true) {
            // 文本已写入但提交失败：整体仍算成功，避免模型重复输入；由 submitted=false 提示单独补按回车或点按钮。
            json.put("submit_error", submitted?.optString("code").orEmpty().ifBlank { "SUBMIT_FAILED" })
        }
        return json.toString()
    }

    private fun inputText(args: JSONObject): String {
        val text = args.requiredText("text")
        if (text.length > 1_000) {
            return errorResult("TEXT_TOO_LONG", "input_text 最多支持 1000 个字符")
        }
        return when (args.optString("mode", "append").lowercase(Locale.ROOT)) {
            "replace" -> replaceText(args)
            "paste" -> pasteText(args)
            else -> deviceController.inputText(text, currentActiveDisplayId())
        }
    }

    private fun replaceText(args: JSONObject): String {
        val index = args.optNullableInt("index")
        val observation = if (index != null) {
            requireElementObservation(args) ?: return observationError(args)
        } else {
            null
        }
        return deviceController.replaceText(
            text = args.requiredText("text"),
            index = index,
            observation = observation,
            displayId = currentActiveDisplayId(),
        )
    }

    private fun clearText(args: JSONObject): String {
        val index = args.optNullableInt("index")
        val observation = if (index != null) {
            requireElementObservation(args) ?: return observationError(args)
        } else {
            null
        }
        return deviceController.clearText(
            index = index,
            observation = observation,
            displayId = currentActiveDisplayId(),
        )
    }

    private fun setClipboard(args: JSONObject): String =
        deviceController.clipboardSet(requireContext(), args.requiredText("text"))

    private fun getClipboard(): String =
        deviceController.clipboardGet(requireContext())

    private fun pasteText(args: JSONObject): String =
        deviceController.pasteText(args.requiredText("text"), currentActiveDisplayId())

    private fun waitForText(args: JSONObject): String =
        deviceController.waitForText(
            text = args.requiredText("text"),
            timeoutMs = args.optInt("timeout_ms", 10_000),
            includeDesc = args.optBoolean("include_desc", true),
            matchMode = args.optString("match", "contains"),
            // 显式 displayId 优先（可指向后台虚拟屏）；缺省跟随当前上下文画布，与旧行为一致。
            displayId = if (args.has("display_id")) args.getInt("display_id") else currentActiveDisplayId()
        )

    private fun waitForPackage(args: JSONObject): String =
        deviceController.waitForPackage(
            packageName = args.optString("package_name"),
            timeoutMs = args.optInt("timeout_ms", 10_000),
            // 显式 displayId 优先（可指向后台虚拟屏）；缺省跟随当前上下文画布，与 wait_for_text 一致。
            displayId = if (args.has("display_id")) args.getInt("display_id") else currentActiveDisplayId(),
        )

    /**
     * 坐标系必须显式声明。旧版按"上一次观察是否带截图"隐式切换默认值，模型无从得知，
     * 经常把截图像素当成屏幕像素；缺省时直接报参数错误，让模型在下一步改正。
     */
    private fun convertPoint(x: Int, y: Int, coordinateSpace: String): ScreenPoint {
        val space = publishedObservation.get().coordinateSpace
        val requestedSpace = coordinateSpace.trim().lowercase(Locale.ROOT)
        if (requestedSpace.isBlank()) {
            throw InvalidToolArgumentException(
                "缺少 coordinate_space：看截图定位用 normalized（0–999），坐标来自 ui_nodes 用 screen",
            )
        }
        if (requestedSpace == "normalized") {
            if (x !in 0..NORMALIZED_MAX || y !in 0..NORMALIZED_MAX) {
                throw InvalidToolArgumentException("normalized 坐标必须在 0–$NORMALIZED_MAX 之间：($x,$y)")
            }
            val (width, height) = space?.let { it.screenWidth to it.screenHeight }
                ?: deviceController.screenDimensions(currentActiveDisplayId())
            return ScreenPoint(
                x = (x.toLong() * (width - 1) / NORMALIZED_MAX).toInt(),
                y = (y.toLong() * (height - 1) / NORMALIZED_MAX).toInt(),
            )
        }
        if (requestedSpace == "screen") {
            val (width, height) = space?.let { it.screenWidth to it.screenHeight }
                ?: deviceController.screenDimensions(currentActiveDisplayId())
            if (x !in 0 until width || y !in 0 until height) {
                throw InvalidToolArgumentException(
                    "屏幕坐标超出范围：($x,$y) not in ${width}x$height",
                )
            }
            return ScreenPoint(x, y)
        }
        if (requestedSpace != "screenshot") {
            throw InvalidToolArgumentException("coordinate_space 只能是 normalized、screen 或 screenshot")
        }
        if (space == null) {
            throw InvalidToolArgumentException(
                "最近一次观察没有附图，没有 screenshot 坐标系；看截图定位请用 normalized，或先带截图重新观察",
            )
        }
        val point = runCatching { space.fromScreenshot(x, y) }
            .rethrowCancellationAndOom()
            .getOrElse { throwable ->
                // 内层异常原文不进策划文案，只给固定纠正提示。
                throw InvalidToolArgumentException(
                    "截图坐标超出范围，请重新观察后再定位",
                )
            }
        return ScreenPoint(point.x, point.y)
    }

    /**
     * 主动提问：把模型的选项翻成统一卡片，交给 [io.github.mangi.eta.agent.display.dashboard.AgentConfirmGuard]，
     * 由它负责暂停 run、落盘、以及用户选完后的回灌。
     */
    private fun askUser(args: JSONObject): String {
        val question = args.optString("question").trim()
        val body = args.optString("body").trim()
        val array = args.optJSONArray("options") ?: JSONArray()
        val options = (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val label = item.optString("label").trim().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            io.github.mangi.eta.agent.display.dashboard.PromptOption(
                id = "opt_" + (index + 1),
                label = label.take(40),
                description = item.optString("description").trim().take(120),
            )
        }
        return io.github.mangi.eta.agent.display.dashboard.AgentConfirmGuard.ask(
            context = context,
            question = question,
            body = body,
            options = options,
            allowMultiple = args.optBoolean("allow_multiple", false),
            runId = browserRunId,
            // run 取消时立即退出等待，避免工具线程空挂 30 分钟（审查补丁）。
            isCancelled = isRunCancelled,
        )
    }

    private fun searchApps(args: JSONObject): String {
        val query = args.optString("query").trim()
        if (query.isBlank()) {
            return errorResult("INVALID_ARGUMENT", "query 不能为空")
        }
        val includeSystem = args.optBoolean("include_system", false)
        val limit = args.optInt("limit", 10).coerceIn(1, 20)
        val apps = findAppsByName(query, includeSystem).take(limit)
        return JSONObject()
            .put("ok", true)
            .put("tool", "search_apps")
            .put("query", query)
            .put("apps", apps.toJsonArray())
            .toString()
    }

    private fun launchApp(args: JSONObject): String {
        val packageName = args.optString("package_name").trim().ifBlank { null }
        val appName = args.optString("app_name").trim().ifBlank { null }

        val app = if (packageName != null) {
            // An exact package does not require enumerating all installed apps.
            AppInfo(packageName = packageName, appName = appName ?: packageName)
        } else {
            if (appName == null) {
                return errorResult("INVALID_ARGUMENT", "package_name 和 app_name 至少提供一个")
            }
            val matches = findAppsByName(appName, includeSystem = false)
            val exactMatches = matches.filter { it.appName.equals(appName, ignoreCase = true) }
            when {
                exactMatches.size == 1 -> exactMatches.single()
                matches.size == 1 -> matches.single()
                matches.isEmpty() -> return errorResult(
                    code = "APP_NOT_FOUND",
                    message = "未找到应用：$appName"
                )
                else -> return JSONObject()
                    .put("ok", false)
                    .put("code", "AMBIGUOUS_APP")
                    .put("message", "匹配到多个应用，请指定 package_name")
                    .put("candidates", matches.take(10).toJsonArray())
                    .toString()
            }
        }

        val context = requireContext()
        val launchIntent = context.packageManager.getLaunchIntentForPackage(app.packageName)
        if (launchIntent == null) {
            return errorResult(
                code = "APP_NOT_LAUNCHABLE",
                message = "应用不可启动或未安装：${app.packageName}"
            )
        }
        // 灵屏已下线：launch_app 只剩「上游后台虚拟屏」与「物理主屏」两条路。
        // 用户显式 display=main 走主屏；否则按上游契约决定是否在后台画布启动。
        var mainCanvasReason = CanvasRoutingPolicy.CanvasTarget.MAIN_DISPLAY.wireName
        // 画布不可见就不许路由：无悬浮窗权限时 StageCard 建不出来（胶囊画廊视窗直接
        // removeWindow），屏建了用户看不见、坐标工具又打主屏，等于静默黑洞。这里直接判掉，不建屏、不起 Root 桥。
        val canvasVisible = android.provider.Settings.canDrawOverlays(context)
        if (!canvasVisible) mainCanvasReason = "canvas_not_visible"
        if (canvasVisible) {
            val requestedDisplay = CanvasRoutingPolicy.RequestedDisplay.parse(args.optString("display", "auto"))
                ?: return errorResult("INVALID_ARGUMENT", "display 仅支持 auto、virtual 或 main")
            val virtualDisplayEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED)
            if (
                virtualDisplayEnabled &&
                requestedDisplay != CanvasRoutingPolicy.RequestedDisplay.MAIN &&
                !rootAvailable()
            ) {
                // 本地没有上游的 awaitOrRetryIfPreviouslyGranted：补一次显式探测并最多等 2s，
                // 随后仍以实时 rootAvailable() 判定，不缓存授权结论。
                retryRootProbeForCanvas()
            }
            val launchPlan = CanvasRoutingPolicy.decideLaunchPlan(
                virtualDisplayEnabled = virtualDisplayEnabled,
                backendAvailable = VirtualDisplayController.isBackendAvailable(rootAvailable(), lsposedAvailable()),
                requested = requestedDisplay,
                targetPackage = app.packageName,
                foregroundPackageOnMainDisplay =
                    io.github.mangi.eta.agent.accessibility.AgentAccessibilityService.current()
                        ?.currentPackageName(Display.DEFAULT_DISPLAY),
                ownPackage = context.packageName,
            )
            if (launchPlan.target == CanvasRoutingPolicy.CanvasTarget.VIRTUAL_DISPLAY) {
                // 建屏之后 launchAppOnVirtualDisplay 还会再调一次 checkCancellation：那时会话已 active，
                // 取消会从 execute() 末尾 rethrow 出去（不再吞成 TOOL_ERROR），若不在这里先 release，
                // 虚拟屏与 StageCard 就常驻到进程结束。这里先 release 再 rethrow，保证取消不留 active 会话。
                val virtualDisplayId = try {
                    VirtualDisplayController.launchAppOnVirtualDisplay(
                        context = context,
                        packageName = app.packageName,
                        appName = app.appName,
                        launchIntent = launchIntent,
                        rootAvailable = rootAvailable,
                        checkCancellation = ::checkCancellation,
                    )
                } catch (cancelled: io.github.mangi.eta.agent.runtime.AgentRunCancelledException) {
                    VirtualDisplayController.release(context)
                    throw cancelled
                }
                if (virtualDisplayId != null && CanvasRoutingPolicy.isVirtualDisplay(virtualDisplayId)) {
                    activeDisplayId = virtualDisplayId
                    logger.info(
                        "Agent local tool action=launch_app outcome=started canvas=virtual " +
                            "reason=" + launchPlan.reason + " display=" + virtualDisplayId,
                    )
                    val verification = try {
                        awaitLaunchConfirmation(app.packageName, virtualDisplayId)
                    } catch (cancelled: io.github.mangi.eta.agent.runtime.AgentRunCancelledException) {
                        // 确认轮询窗口内被取消：先归还已建的画布再抛，避免 active 会话无人回收。
                        VirtualDisplayController.release(context)
                        throw cancelled
                    }
                    return JSONObject()
                        .put("ok", true)
                        .put("tool", "launch_app")
                        .put("app_name", app.appName)
                        .put("package_name", app.packageName)
                        .put("canvas", CanvasRoutingPolicy.CanvasTarget.VIRTUAL_DISPLAY.wireName)
                        .put("canvas_reason", launchPlan.reason)
                        .put("display_id", virtualDisplayId)
                        .put("launch_status", verification.first)
                        .apply {
                            if (!verification.second) {
                                put("note", "启动请求已提交，但尚未确认目标窗口；请先观察当前画布，不要直接重放启动或点击")
                            }
                        }
                        .toString()
                }
                // 计划走后台画布但没建成：回退主屏，并把原因如实带回，别让模型以为它在虚拟屏上。
                mainCanvasReason = "virtual_create_failed"
            } else {
                mainCanvasReason = launchPlan.reason
            }
        }
        // 默认路径：真机直接打开（优先级 5，行为与改动前一致，仅多出 canvas 三字段）。
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        activeDisplayId = Display.DEFAULT_DISPLAY
        context.startActivity(launchIntent)
        val verification = awaitLaunchConfirmation(app.packageName, Display.DEFAULT_DISPLAY)
        logger.info("Agent local tool action=launch_app outcome=started launch_status=${verification.first}")
        return JSONObject()
            .put("ok", true)
            .put("tool", "launch_app")
            .put("target", "main_screen")
            .put("app_name", app.appName)
            .put("package_name", app.packageName)
            .put("canvas", CanvasRoutingPolicy.CanvasTarget.MAIN_DISPLAY.wireName)
            .put("canvas_reason", mainCanvasReason)
            .put("display_id", Display.DEFAULT_DISPLAY)
            .put("launch_status", verification.first)
            .apply {
                if (!verification.second) {
                    put("note", "启动请求已提交，但尚未确认目标窗口；请先观察当前画布，不要直接重放启动或点击")
                }
            }
            .toString()
    }

    /**
     * 轻量启动确认（上游 AppLaunchVerification.awaitWindow 的本地等价）：
     * 轮询无障碍前台包名直到匹配目标应用或超时；无障碍不可用时直接返回 pending。
     */
    private fun awaitLaunchConfirmation(packageName: String, displayId: Int): Pair<String, Boolean> {
        val service = io.github.mangi.eta.agent.accessibility.AgentAccessibilityService.current()
            ?: return "pending" to false
        val deadline = SystemClock.elapsedRealtime() + LAUNCH_CONFIRM_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            if (isRunCancelled()) throw io.github.mangi.eta.agent.runtime.AgentRunCancelledException()
            if (service.currentPackageName(displayId) == packageName) return "confirmed" to true
            Thread.sleep(200)
        }
        return "pending" to false
    }

    /**
     * present_to_user：**只回报「画面已就绪、可呈现」，不再自动把虚拟屏应用搬到物理主屏**。
     *
     * 早前这里直接调 handoffToMainDisplay：模型在任务收尾时按工具描述「到达结果页就呈现」
     * 调用它，用户看到的就是「任务一结束，屏幕被强制切到那个应用的全屏画面」。
     * 是否把后台画布搬到眼前必须由用户决定（点胶囊里的「全屏」或结果卡的「打开应用」），
     * 因此这里只把状态交回去，真正的迁移仍由那两个显式入口触发。
     */
    private fun presentToUser(args: JSONObject): String {
        val reason = args.optString("reason").trim()
        val vdSnapshot = io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayController.snapshots.value
        val wasVirtual = vdSnapshot.active ||
            io.github.mangi.eta.agent.virtualdisplay.CanvasRoutingPolicy.isVirtualDisplay(activeDisplayId)
        // 画布还在后台虚拟屏：保持不动，交由用户点击全屏按钮时才迁移。
        val presented = !wasVirtual
        logger.info(
            "Agent local tool action=present_to_user presented=$presented manual_only=true " +
                "from=${vdSnapshot.packageName.ifBlank { "main" }}",
        )
        return JSONObject()
            .put("ok", true)
            .put("tool", "present_to_user")
            .put("canvas", io.github.mangi.eta.agent.virtualdisplay.CanvasRoutingPolicy.CanvasTarget.MAIN_DISPLAY.wireName)
            .put("display_id", Display.DEFAULT_DISPLAY)
            .put("presented", presented)
            .put("manual_only", true)
            .put("note", "画面已就绪，等待用户自行点开；不要重复调用本工具")
            .apply {
                if (vdSnapshot.appName.isNotBlank()) put("app_name", vdSnapshot.appName)
                if (vdSnapshot.packageName.isNotBlank()) put("package_name", vdSnapshot.packageName)
                if (reason.isNotBlank()) put("reason", reason)
            }
            .toString()
    }

    private fun openUri(args: JSONObject): String {
        val uriText = args.optString("uri").trim()
        if (uriText.isBlank()) {
            return errorResult("INVALID_ARGUMENT", "uri 不能为空")
        }
        val uri = Uri.parse(uriText)
        if (uri.scheme.isNullOrBlank()) {
            return errorResult("INVALID_ARGUMENT", "uri 缺少 scheme")
        }
        val context = requireContext()
        val intent = Intent(Intent.ACTION_VIEW, uri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // 与 launch_app 同一道门：画布不可见时不路由（不建屏、不起 Root 桥），原因串写进 canvas_reason。
        val canvasVisible = android.provider.Settings.canDrawOverlays(context)
        var uriCanvasReason = CanvasRoutingPolicy.CanvasTarget.MAIN_DISPLAY.wireName
        if (!canvasVisible) uriCanvasReason = "canvas_not_visible"
        if (canvasVisible) {
            // 优先级 4：open_uri 固定 AUTO，是否后台画布由 decideLaunchPlan 定（主屏专属包/同名前台仍回主屏）。
            val virtualDisplayEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED)
            if (virtualDisplayEnabled && !rootAvailable()) {
                // 同上：显式探测一次，最多等 2s，不改变既有的 rootAvailable() 判定口径。
                retryRootProbeForCanvas()
            }
            val uriPlan = CanvasRoutingPolicy.decideLaunchPlan(
                virtualDisplayEnabled = virtualDisplayEnabled,
                backendAvailable = VirtualDisplayController.isBackendAvailable(rootAvailable(), lsposedAvailable()),
                requested = CanvasRoutingPolicy.RequestedDisplay.AUTO,
                targetPackage = context.packageManager
                    .resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName,
                foregroundPackageOnMainDisplay =
                    io.github.mangi.eta.agent.accessibility.AgentAccessibilityService.current()
                        ?.currentPackageName(Display.DEFAULT_DISPLAY),
                ownPackage = context.packageName,
            )
            if (uriPlan.target == CanvasRoutingPolicy.CanvasTarget.VIRTUAL_DISPLAY) {
                // 同 launch_app：取消时先释放已建的画布再抛，避免 active 会话无人回收。
                val virtualDisplayId = try {
                    VirtualDisplayController.openUriOnVirtualDisplay(
                        context = context,
                        intent = intent,
                        targetLabel = uri.host ?: uri.scheme.orEmpty(),
                        rootAvailable = rootAvailable,
                        checkCancellation = ::checkCancellation,
                    )
                } catch (cancelled: io.github.mangi.eta.agent.runtime.AgentRunCancelledException) {
                    VirtualDisplayController.release(context)
                    throw cancelled
                }
                if (virtualDisplayId != null && CanvasRoutingPolicy.isVirtualDisplay(virtualDisplayId)) {
                    activeDisplayId = virtualDisplayId
                    logger.info(
                        "Agent local tool action=open_uri outcome=started canvas=virtual " +
                            "reason=" + uriPlan.reason + " display=" + virtualDisplayId,
                    )
                    return JSONObject()
                        .put("ok", true)
                        .put("tool", "open_uri")
                        .put("scheme", uri.scheme?.lowercase(Locale.ROOT))
                        .put("canvas", CanvasRoutingPolicy.CanvasTarget.VIRTUAL_DISPLAY.wireName)
                        .put("canvas_reason", uriPlan.reason)
                        .put("display_id", virtualDisplayId)
                        .also { result ->
                            if (uri.scheme.equals("https", true)) {
                                result.put("display_uri", uriText)
                            }
                        }
                        .toString()
                }
                // 计划走后台画布但没建成：回退主屏并如实标注，与 launch_app 口径一致。
                uriCanvasReason = "virtual_create_failed"
            } else {
                uriCanvasReason = uriPlan.reason
            }
        }
        if (!HookSupport.resolvesActivity(context, intent)) {
            return errorResult("NO_ACTIVITY", "没有应用可以处理该 URI")
        }
        // 回到主屏就把画布指针一起复位，否则后续 tap 还带旧虚拟屏 id（打空或抛 ActiveDisplayUnavailableException）。
        activeDisplayId = Display.DEFAULT_DISPLAY
        context.startActivity(intent)
        logger.info("Agent local tool action=open_uri outcome=started")
        return JSONObject()
            .put("ok", true)
            .put("tool", "open_uri")
            .put("scheme", uri.scheme?.lowercase(Locale.ROOT))
            .put("canvas", CanvasRoutingPolicy.CanvasTarget.MAIN_DISPLAY.wireName)
            .put("canvas_reason", uriCanvasReason)
            .put("display_id", Display.DEFAULT_DISPLAY)
            .also { result ->
                if (uri.scheme.equals("https", true)) {
                    result.put("display_uri", uriText)
                }
            }
            .toString()
    }

    private fun checkRoot(): String {
        val probe = RootAccess.request(requireContext())
        kotlinx.coroutines.runBlocking {
            while (probe.isActive && !closed.get()) kotlinx.coroutines.delay(100)
        }
        if (closed.get()) return errorResult("CANCELLED", "已取消等待 Root 检测")
        val state = RootAccess.state.value
        return JSONObject().put("ok", true).put("tool", "terminal").put("action", "check_root")
            .put("root_available", state.isGranted).put("status", state.status.name.lowercase(Locale.ROOT))
            .put("checking", state.isChecking).put("su_present", state.suPresent)
            .put("uid", if (state.isGranted) 0 else JSONObject.NULL)
            .put("message", if (state.isGranted) "已确认 Root 授权；后续新命令默认使用 Root" else
                "尚未确认 Root 授权；请根据 status 检查授权或检测结果，默认 user 不表示终端不支持 Root")
            .toString()
    }

    private fun findAppsByName(query: String, includeSystem: Boolean): List<AppInfo> {
        val normalizedQuery = query.normalized()
        return installedLauncherApps()
            .asSequence()
            .filter { includeSystem || !it.isSystemApp }
            .mapNotNull { app ->
                val score = app.matchScore(query, normalizedQuery)
                if (score == Int.MAX_VALUE) null else score to app
            }
            .sortedWith(compareBy<Pair<Int, AppInfo>> { it.first }.thenBy { it.second.appName })
            .map { it.second }
            .toList()
    }

    private fun AppInfo.matchScore(rawQuery: String, normalizedQuery: String): Int {
        val normalizedName = appName.normalized()
        val normalizedPackage = packageName.normalized()
        return when {
            packageName.equals(rawQuery, ignoreCase = true) -> 0
            appName.equals(rawQuery, ignoreCase = true) -> 1
            normalizedName == normalizedQuery -> 2
            normalizedPackage.contains(normalizedQuery) -> 3
            normalizedName.contains(normalizedQuery) -> 4
            else -> Int.MAX_VALUE
        }
    }

    private fun installedLauncherApps(): List<AppInfo> {
        val context = requireContext()
        val packageManager = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolveInfos = packageManager.queryIntentActivities(
            intent,
            PackageManager.ResolveInfoFlags.of(0L)
        )
        val apps = linkedMapOf<String, AppInfo>()
        resolveInfos.forEach { resolveInfo ->
            val activityInfo = resolveInfo.activityInfo ?: return@forEach
            val applicationInfo = activityInfo.applicationInfo ?: return@forEach
            val packageName = applicationInfo.packageName ?: return@forEach
            val appName = resolveInfo.loadLabel(packageManager).toString().trim()
                .takeIf { it.isNotBlank() }
                ?: packageName
            apps.putIfAbsent(
                packageName,
                AppInfo(
                    packageName = packageName,
                    appName = appName,
                    isSystemApp = applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0
                )
            )
        }
        return apps.values.toList()
    }

    private fun requireContext(): Context =
        AgentAppContext.resolve()
            ?: error("无法获取 Android 进程 Context")

    private fun List<AppInfo>.toJsonArray(): JSONArray =
        JSONArray().also { array ->
            forEach { app ->
                array.put(
                    JSONObject()
                        .put("app_name", app.appName)
                        .put("package_name", app.packageName)
                        .put("is_system_app", app.isSystemApp)
                )
            }
        }

    private fun String.normalized(): String =
        trim().lowercase(Locale.ROOT)

    private fun String.isOkJson(): Boolean =
        runCatching { JSONObject(this).optBoolean("ok", false) }.rethrowCancellationAndOom().getOrDefault(false)

    private fun JSONObject.optNullableInt(name: String): Int? =
        if (has(name) && !isNull(name)) optInt(name) else null

    /**
     * 节点动作取快照。
     *
     * 严格模式（id 必须与最新一致）在 WebView 壳这类持续刷新的页面上不可用：
     * 观察与动作之间页面会刷新出新的 observation_id，动作就永远被判 STALE，
     * 实际表现是「看到按钮却点不动」。这里改成宽容模式：
     * id 对不上但已有最新快照时，直接用最新快照的同一 index 执行，
     * 并在返回里标注用了哪一版，避免静默误点。
     */
    private fun requireElementObservation(
        args: JSONObject,
    ): RootShellDeviceController.ElementObservation? {
        val current = publishedObservation.get().elements ?: return null
        val requestedId = args.optString("observation_id").trim()
        val status = ObservationReferencePolicy.validate(current.id, requestedId)
        return when (status) {
            ObservationReferencePolicy.Status.MATCH -> current
            ObservationReferencePolicy.Status.STALE -> current
            else -> current.takeIf { requestedId.isNotEmpty() }
        }
    }

    private fun observationError(args: JSONObject): String {
        val current = publishedObservation.get().elements
        val requestedId = args.optString("observation_id").trim()
        return when (ObservationReferencePolicy.validate(current?.id, requestedId)) {
            ObservationReferencePolicy.Status.NO_OBSERVATION ->
                errorResult("NO_OBSERVATION", "请先调用 observe_screen 获取 UI 节点")
            ObservationReferencePolicy.Status.ID_REQUIRED -> errorResult(
                "OBSERVATION_ID_REQUIRED",
                "节点动作必须携带同一次 observe_screen 返回的 observation_id",
            )
            ObservationReferencePolicy.Status.STALE -> errorResult(
                "OBSERVATION_ERROR",
                "观察快照异常，请重新观察屏幕",
            )
            ObservationReferencePolicy.Status.MATCH -> errorResult(
                "OBSERVATION_ERROR",
                "观察快照状态异常，请重新观察屏幕",
            )
        }
    }

    // ==================== Expert tools ====================

    /** MCP 服务器管理执行器：无状态，每次调用现建（确认卡要带本次 runId 与取消标志）。 */
    private fun mcpServerManageTools(): McpServerManageTools = McpServerManageTools(
        context = context,
        runId = browserRunId,
        writable = memoryWritable,
        isCancelled = { closed.get() || isRunCancelled() },
    )


    /**
     * 专家管理：会话里一句话就能建专家，不再把用户打发去设置页手动填表。
     *
     * 写入的是 [io.github.mangi.eta.agent.expert.ExpertStore]（Prefs，JSON 数组），
     * 与专家中心界面共用同一份数据，所以建完立刻能在召唤列表看到。
     */
    private fun expertManage(args: JSONObject): String {
        if (!memoryWritable) return errorResult("EXPERT_READ_ONLY", "角色会话不能改写专家定义")
        val action = args.optString("action").trim().lowercase()
        return when (action) {
            "list" -> expertListResult()
            "create", "update" -> expertUpsertResult(args, updating = action == "update")
            "delete" -> expertDeleteResult(args)
            "summon" -> expertSummonResult(args)
            "dismiss" -> {
                ExpertStore.dismiss()
                JSONObject().put("ok", true)
                    .put("message", "已取消召唤专家；从下一轮起恢复普通身份（当前 run 余下轮次仍按召唤时冻结的专家执行）。")
                    .toString()
            }
            else -> errorResult(
                "EXPERT_ACTION_INVALID",
                "action 只支持 list / create / update / delete / summon / dismiss",
            )
        }
    }

    private fun expertListResult(): String {
        val experts = ExpertStore.loadExperts()
        val items = JSONArray()
        experts.forEach { expert ->
            items.put(
                JSONObject()
                    .put("name", expert.name)
                    .put("displayName", expert.title)
                    .put("description", expert.description)
                    .put("category", expert.category.key)
                    .put("enabled", expert.enabled)
                    .put("pinned", expert.pinned)
                    .put("model", expert.modelSummary())
                    .put("tools", expert.toolSummary())
                    .put("skills", JSONArray(expert.skills))
            )
        }
        val active = ExpertStore.active()
        return JSONObject()
            .put("ok", true)
            .put("count", experts.size)
            .put("items", items)
            .put("activeExpert", active?.name ?: JSONObject.NULL)
            .toString()
    }

    private fun expertUpsertResult(args: JSONObject, updating: Boolean): String {
        val name = args.optString("name").trim()
        if (name.isEmpty()) return errorResult("EXPERT_NAME_REQUIRED", "缺少 name：专家唯一标识（建议英文小写短横线）")
        if (!EXPERT_NAME_PATTERN.matches(name)) {
            return errorResult("EXPERT_NAME_INVALID", "name 只允许小写字母、数字与短横线，例如 code-reviewer")
        }
        val existing = ExpertStore.find(name)
        if (updating && existing == null) {
            return errorResult("EXPERT_NOT_FOUND", "没有名为 $name 的专家；改主意要新建请用 action=create")
        }
        // 未提供的字段沿用旧值：只改提示词时不能把分类/技能/置顶全清空。
        val base = existing ?: Expert(name = name)
        val prompt = if (args.has("prompt")) args.optString("prompt") else base.prompt
        if (prompt.isBlank() && !args.has("prompt")) {
            return errorResult("EXPERT_PROMPT_REQUIRED", "缺少 prompt：专家提示词正文是效果的关键，不能为空")
        }
        val expert = Expert(
            name = name,
            displayName = args.optString("display_name").trim().ifBlank { base.displayName },
            description = args.optString("description").trim().ifBlank { base.description },
            category = if (args.has("category")) {
                ExpertCategory.fromLabel(args.optString("category"))
            } else {
                base.category
            },
            skills = args.stringListOrNull("skills") ?: base.skills,
            prompt = prompt.trim().take(maxExpertPromptChars),
            enabled = args.optBoolean("enabled", base.enabled),
            pinned = args.optBoolean("pinned", base.pinned),
            source = base.source,
            providerId = args.optString("provider_id").trim().ifBlank { base.providerId },
            modelId = args.optString("model_id").trim().ifBlank { base.modelId },
            tools = args.stringListOrNull("tools") ?: base.tools,
            disallowedTools = args.stringListOrNull("disallowed_tools") ?: base.disallowedTools,
            inject = args.stringListOrNull("inject") ?: base.inject,
        )
        val written = ExpertStore.upsert(expert).any { it.name == name }
        if (!written) return errorResult("EXPERT_SAVE_FAILED", "专家定义写入失败，请稍后重试")
        return JSONObject()
            .put("ok", true)
            .put("name", name)
            .put("displayName", expert.title)
            .put("category", expert.category.key)
            .put("model", expert.modelSummary())
            .put("tools", expert.toolSummary())
            .put(
                "summary",
                "已${if (existing != null) "更新" else "创建"}专家「${expert.title}」" +
                    "（${expert.category.key}，${expert.modelSummary()}）。" +
                    "需要的话用 action=summon 让当前会话以这个身份作答。",
            )
            .toString()
    }

    private fun expertDeleteResult(args: JSONObject): String {
        val name = args.optString("name").trim()
        if (name.isEmpty()) return errorResult("EXPERT_NAME_REQUIRED", "缺少 name：要删除的专家标识")
        if (ExpertStore.find(name) == null) return errorResult("EXPERT_NOT_FOUND", "没有名为 $name 的专家")
        ExpertStore.delete(name)
        return JSONObject().put("ok", true)
            .put("message", "已删除专家 $name。")
            .toString()
    }

    private fun expertSummonResult(args: JSONObject): String {
        val name = args.optString("name").trim()
        if (name.isEmpty()) return errorResult("EXPERT_NAME_REQUIRED", "缺少 name：要召唤的专家标识")
        val expert = ExpertStore.find(name)
            ?: return errorResult("EXPERT_NOT_FOUND", "没有名为 $name 的专家")
        if (!expert.enabled) return errorResult("EXPERT_DISABLED", "专家「${expert.title}」已停用，请先启用")
        ExpertStore.summon(name)
        return JSONObject().put("ok", true)
            .put("name", name)
            .put("message", "已召唤专家「${expert.title}」；从下一轮起本会话以该身份作答。")
            .toString()
    }

    private fun JSONObject.stringListOrNull(key: String): List<String>? {
        val array = optJSONArray(key) ?: return null
        return (0 until array.length()).mapNotNull { index ->
            array.optString(index).takeIf { it.isNotBlank() }
        }
    }

    // ==================== Skills tools ====================

    private fun skillsManage(args: JSONObject): String {
        if (!memoryWritable) return errorResult("SKILL_READ_ONLY", "角色会话不能改写公共技能")
        if (skillTreeMutationUncertain.get()) return nextTurnRequired("Skill 树")
        val service = skillAuthoringService ?: return errorResult("SKILLS_UNAVAILABLE", "技能编写服务未初始化")
        val result = service.manage(args) { closed.get() }
        if (result.optBoolean("ok")) mutatedSkillIds += SkillParser.normalizeSkillLookup(result.getString("skillId"))
        if (result.optBoolean("recoveryRequired")) skillTreeMutationUncertain.set(true)
        return result.toString()
    }

    private fun skillsList(args: JSONObject): String {
        if (skillTreeMutationUncertain.get()) return nextTurnRequired("Skill 树")
        val indexService = skillIndexService
            ?: return errorResult("SKILLS_UNAVAILABLE", "技能服务未初始化")
        val query = args.optString("query").trim().lowercase()
        val limit = args.optInt("limit", 50).coerceIn(1, 200)
        val entries = indexService.listInstalledSkills()
            .filter { entry -> SkillCompatibilityChecker.evaluate(entry).available }
            .filter { entry -> isVisibleInCurrentRun(entry.id) }
            .filter { entry ->
                if (query.isBlank()) true
                else listOf(entry.id, entry.name, entry.description, entry.skillFilePath, entry.rootPath)
                    .any { it.lowercase().contains(query) }
            }
            .take(limit)
        val items = JSONArray()
        entries.forEach { entry ->
            val capabilities = JSONArray()
            if (entry.hasScripts) capabilities.put("scripts")
            if (entry.hasReferences) capabilities.put("references")
            if (entry.hasAssets) capabilities.put("assets")
            if (entry.hasEvals) capabilities.put("evals")
            items.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("name", entry.name)
                    .put("description", entry.description)
                    .put("enabled", entry.enabled)
                    .put("source", entry.source)
                    .put("rootPath", entry.rootPath)
                    .put("skillFilePath", entry.skillFilePath)
                    .put("capabilities", capabilities)
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("query", query)
            .put("count", entries.size)
            .put("items", items)
            .toString()
    }

    private fun skillsRead(args: JSONObject): String {
        if (skillTreeMutationUncertain.get()) return nextTurnRequired("Skill 树")
        val indexService = skillIndexService
            ?: return errorResult("SKILLS_UNAVAILABLE", "技能服务未初始化")
        val loader = skillLoader
            ?: return errorResult("SKILLS_UNAVAILABLE", "技能加载器未初始化")
        val skillId = args.optString("skillId").trim()
        if (skillId.isBlank()) return errorResult("MISSING_PARAM", "缺少 skillId")
        val maxChars = args.optInt("maxChars", 16_000).coerceIn(512, 64_000)
        val entry = indexService.findInstalledSkill(skillId)
            ?: return errorResult("NOT_FOUND", "未找到 skill：$skillId")
        if (!isVisibleInCurrentRun(entry.id)) return nextTurnRequired(entry.id)
        val compat = SkillCompatibilityChecker.evaluate(entry)
        if (!compat.available) return errorResult("INCOMPATIBLE", compat.reason ?: "当前环境不可用")
        val resolved = loader.load(entry, "agent 主动读取 skill")
            ?: return errorResult("READ_FAILED", "读取 SKILL.md 失败：${entry.skillFilePath}")
        val body = if (resolved.bodyMarkdown.length <= maxChars) {
            resolved.bodyMarkdown
        } else {
            resolved.bodyMarkdown.take(maxChars) + "\n..."
        }
        val references = JSONArray()
        resolved.loadedReferences.forEach { references.put(it) }
        val frontmatter = JSONObject()
        resolved.frontmatter.forEach { (k, v) -> frontmatter.put(k, v) }
        return JSONObject()
            .put("ok", true)
            .put("id", entry.id)
            .put("name", entry.name)
            .put("description", entry.description)
            .put("rootPath", entry.rootPath)
            .put("skillFilePath", entry.skillFilePath)
            .put("scriptsDir", resolved.scriptsDir ?: JSONObject.NULL)
            .put("assetsDir", resolved.assetsDir ?: JSONObject.NULL)
            .put("references", references)
            .put("frontmatter", frontmatter)
            .put("bodyMarkdown", body)
            .put("revision", resolved.revision)
            .toString()
    }

    private fun skillsReadResource(args: JSONObject): String {
        if (skillTreeMutationUncertain.get()) return nextTurnRequired("Skill 树")
        val indexService = skillIndexService
            ?: return errorResult("SKILLS_UNAVAILABLE", "技能服务未初始化")
        val reader = skillResourceReader
            ?: return errorResult("SKILLS_UNAVAILABLE", "Skill 资源读取器未初始化")
        val skillId = args.optString("skillId").trim()
        if (skillId.isBlank()) return errorResult("MISSING_PARAM", "缺少必填字段 skillId")
        val relativePath = args.optString("relativePath").trim()
        if (relativePath.isBlank()) return errorResult("MISSING_PARAM", "缺少必填字段 relativePath")
        val maxChars = args.optInt("maxChars", 16_000).coerceIn(512, 64_000)
        val entry = indexService.findInstalledSkill(skillId)
            ?: return errorResult("NOT_FOUND", "未找到已启用 Skill：$skillId")
        if (!isVisibleInCurrentRun(entry.id)) return nextTurnRequired(entry.id)
        val compatibility = SkillCompatibilityChecker.evaluate(entry)
        if (!compatibility.available) {
            return errorResult(
                "INCOMPATIBLE",
                compatibility.reason ?: "当前环境不可用",
            )
        }
        return when (val result = reader.readText(entry, relativePath)) {
            is SkillResourceReadResult.Success -> {
                val truncated = result.text.length > maxChars
                val visibleText = if (truncated) {
                    result.text.take(maxChars).let { prefix ->
                        if (prefix.lastOrNull()?.isHighSurrogate() == true) {
                            prefix.dropLast(1)
                        } else {
                            prefix
                        }
                    }
                } else {
                    result.text
                }
                JSONObject()
                    .put("ok", true)
                    .put("skillId", entry.id)
                    .put("relativePath", result.relativePath)
                    .put("text", visibleText)
                    .put("truncated", truncated)
                    .put("totalChars", result.text.length)
                    .toString()
            }
            is SkillResourceReadResult.Failure -> errorResult(
                code = result.error.code.name,
                message = result.error.message,
            )
        }
    }

    private fun skillsListCurated(): String {
        val source = githubSkillSource
            ?: return errorResult("SKILL_INSTALLER_UNAVAILABLE", "GitHub Skill 服务未初始化")
        return skillSourceResult {
            val inspection = source.listCurated()
            rememberInspection(
                repository = GitHubSkillRepositoryParser.parse(inspection.repository),
                inspection = inspection,
                rememberDefault = true,
            )
            inspectionResult(inspection)
        }
    }

    private fun skillsInspectGitHub(args: JSONObject): String {
        val source = githubSkillSource
            ?: return errorResult("SKILL_INSTALLER_UNAVAILABLE", "GitHub Skill 服务未初始化")
        return skillSourceResult {
            val repository = GitHubSkillRepositoryParser.resolve(
                repository = args.getString("repository"),
                explicitRef = args.optString("ref").takeIf { args.has("ref") },
                explicitPath = args.optString("path").takeIf { args.has("path") },
            )
            val inspection = source.inspect(repository)
            rememberInspection(
                repository = repository,
                inspection = inspection,
                rememberDefault = repository.ref == null,
            )
            inspectionResult(inspection)
        }
    }

    private fun skillsInstallFromGitHub(args: JSONObject): String {
        val replaceExisting = args.optBoolean("replaceExisting", false)
        val repoInput = args.optString("repository").trim()
        if (repoInput.isBlank()) return errorResult("MISSING_PARAM", "缺少必填字段 repository")
        val pathsArray = args.optJSONArray("paths")
        if (pathsArray == null || pathsArray.length() == 0) {
            return errorResult("MISSING_PARAM", "paths 必须为非空数组")
        }
        return skillSourceResult {
            val requestedRepository = GitHubSkillRepositoryParser.resolve(
                repository = repoInput,
                explicitRef = args.optString("ref").takeIf { args.has("ref") },
                explicitPath = null,
            )
            val selectedPaths = (0 until pathsArray.length()).map { index ->
                GitHubSkillRepositoryParser.normalizeRelativePath(pathsArray.getString(index))
            }
            if (replaceExisting && selectedPaths.size != 1) {
                return@skillSourceResult errorResult(
                    "SKILL_REPLACE_SCOPE_TOO_BROAD",
                    "一次只能替换一个 Skill 路径；请逐个重试",
                )
            }
            val expectedReplacementId = args.optString("expectedReplacementId").trim()
            val repository = if (replaceExisting) {
                validateReplacementReplay(
                    requestedRepository = requestedRepository,
                    selectedPaths = selectedPaths,
                    expectedReplacementId = expectedReplacementId,
                )?.let { return@skillSourceResult it }
                requestedRepository.copy(ref = pendingSkillConflict.get()!!.commitSha)
            } else {
                val snapshot = inspectedGitHubSnapshots[
                    inspectionKey(requestedRepository.slug, requestedRepository.ref)
                ] ?: return@skillSourceResult errorResult(
                    "SKILL_INSPECTION_REQUIRED",
                    "安装前必须在本轮先检查同一仓库与 ref 的 Skill 候选",
                )
                val invalidSelection = selectedPaths.firstOrNull {
                    it !in snapshot.candidatesByPath
                }
                if (invalidSelection != null) {
                    return@skillSourceResult errorResult(
                        "INVALID_SKILL_SELECTION",
                        "所选路径不在本轮检查返回的候选中：$invalidSelection",
                    )
                }
                val snapshotPrefix = snapshot.prefix
                if (
                    snapshotPrefix != null &&
                    selectedPaths.any {
                        it != snapshotPrefix && !it.startsWith("$snapshotPrefix/")
                    }
                ) {
                    return@skillSourceResult errorResult(
                        "INVALID_SKILL_SELECTION",
                        "所选路径不在本轮检查的目录范围内",
                    )
                }
                requestedRepository.copy(ref = snapshot.commitSha)
            }
            val prefix = requestedRepository.path?.takeUnless { it == "." }
            if (
                prefix != null &&
                selectedPaths.any { it != prefix && !it.startsWith("$prefix/") }
            ) {
                return@skillSourceResult errorResult(
                    "INVALID_SKILL_SELECTION",
                    "所选路径不在 GitHub URL 指定目录内",
                )
            }
            val source = githubSkillSource
                ?: return@skillSourceResult errorResult(
                    "SKILL_INSTALLER_UNAVAILABLE",
                    "GitHub Skill 服务未初始化",
                )
            val installer = skillPackageInstaller
                ?: return@skillSourceResult errorResult(
                    "SKILL_INSTALLER_UNAVAILABLE",
                    "Skill 安装器未初始化",
                )
            source.downloadArchive(repository).use { archive ->
                if (closed.get()) {
                    return@skillSourceResult errorResult(
                        "SKILL_INSTALL_CANCELLED",
                        "Skill 安装已取消，未提交文件",
                    )
                }
                val result = installer.installRepositoryZip(
                    openStream = { archive.file.inputStream() },
                    selectedPaths = selectedPaths,
                    replaceUserSkills = replaceExisting,
                    expectedReplacementIds = if (replaceExisting) {
                        setOf(expectedReplacementId)
                    } else {
                        emptySet()
                    },
                    isCancelled = closed::get,
                )
                installResult(
                    result = result,
                    repository = archive.repository,
                    ref = archive.ref,
                    commitSha = archive.commitSha,
                    selectedPaths = selectedPaths,
                )
            }
        }
    }

    private fun inspectionResult(
        inspection: io.github.mangi.eta.agent.skill.GitHubSkillInspection,
    ): String {
        val installedIds = skillIndexService
            ?.listSkillsForManagement()
            .orEmpty()
            .filter { it.installed }
            .mapTo(mutableSetOf()) { SkillParser.normalizeSkillLookup(it.id) }
        val items = JSONArray()
        inspection.candidates.forEach { candidate ->
            items.put(
                JSONObject()
                    .put("name", candidate.name)
                    .put("path", candidate.path)
                    .put(
                        "installed",
                        SkillParser.normalizeSkillLookup(candidate.name) in installedIds,
                    ),
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("repository", inspection.repository)
            .put("ref", inspection.ref)
            .put("commitSha", inspection.commitSha)
            .put("prefix", inspection.prefix ?: JSONObject.NULL)
            .put("count", inspection.candidates.size)
            .put("items", items)
            .toString()
    }

    private fun rememberInspection(
        repository: GitHubSkillRepository,
        inspection: GitHubSkillInspection,
        rememberDefault: Boolean,
    ) {
        val snapshot = GitHubInspectionSnapshot(
            commitSha = inspection.commitSha,
            prefix = inspection.prefix,
            candidatesByPath = inspection.candidates.associate { it.path to it.name },
        )
        inspectedGitHubSnapshots[inspectionKey(repository.slug, repository.ref)] = snapshot
        inspectedGitHubSnapshots[inspectionKey(repository.slug, inspection.ref)] = snapshot
        inspectedGitHubSnapshots[inspectionKey(repository.slug, inspection.commitSha)] = snapshot
        if (rememberDefault) {
            inspectedGitHubSnapshots[inspectionKey(repository.slug, null)] = snapshot
        }
    }

    private fun inspectionKey(repository: String, ref: String?): String =
        "${repository.lowercase(Locale.ROOT)}@${ref.orEmpty()}"

    private fun validateReplacementReplay(
        requestedRepository: GitHubSkillRepository,
        selectedPaths: List<String>,
        expectedReplacementId: String,
    ): String? {
        val pending = pendingSkillConflict.get() ?: return errorResult(
            "SKILL_REPLACE_CAPABILITY_REQUIRED",
            "没有可供精确重放的 Skill 冲突",
        )
        if (
            !requestedRepository.slug.equals(pending.repository, ignoreCase = true) ||
            requestedRepository.ref != pending.commitSha ||
            selectedPaths.singleOrNull() != pending.selectedPath ||
            expectedReplacementId != pending.expectedReplacementId
        ) {
            return errorResult(
                "SKILL_REPLACE_CAPABILITY_MISMATCH",
                "覆盖参数必须精确重放冲突结果中的仓库、commitSha、路径与 Skill ID",
            )
        }
        return null
    }

    private fun isVisibleInCurrentRun(skillId: String): Boolean {
        val normalized = SkillParser.normalizeSkillLookup(skillId)
        return normalized in runAvailableSkillIds && normalized !in mutatedSkillIds
    }

    private fun nextTurnRequired(skillId: String): String = errorResult(
        "NEXT_TURN_REQUIRED",
        "Skill $skillId 在本轮已安装或变更，将从下一轮对话开始可用",
    )

    private fun installResult(
        result: SkillInstallResult,
        repository: String,
        ref: String,
        commitSha: String,
        selectedPaths: List<String>,
    ): String = when (result) {
        is SkillInstallResult.Success -> {
            pendingSkillConflict.set(null)
            val installed = JSONArray()
            result.installed.forEach { skill ->
                mutatedSkillIds += SkillParser.normalizeSkillLookup(skill.id)
                installed.put(
                    JSONObject()
                        .put("id", skill.id)
                        .put("name", skill.name),
                )
            }
            JSONObject()
                .put("ok", true)
                .put("repository", repository)
                .put("ref", ref)
                .put("commitSha", commitSha)
                .put("selectedPaths", JSONArray(selectedPaths))
                .put("installed", installed)
                .put("available", "next_turn")
                .put("scriptsExecuted", false)
                .put("message", "Skill 已安装并启用，将从下一轮对话开始可用；安装过程未执行脚本")
                .toString()
        }
        is SkillInstallResult.Conflict -> {
            val conflicts = JSONArray()
            result.conflicts.forEach { conflict ->
                conflicts.put(
                    JSONObject()
                        .put("id", conflict.id)
                        .put("name", conflict.name)
                        .put("replaceAllowed", conflict.replaceAllowed),
                )
            }
            pendingSkillConflict.set(
                result.conflicts.singleOrNull()
                    ?.takeIf { it.replaceAllowed && selectedPaths.size == 1 }
                    ?.let { conflict ->
                        PendingSkillConflictCapability(
                            repository = repository,
                            commitSha = commitSha,
                            selectedPath = selectedPaths.single(),
                            expectedReplacementId = conflict.id,
                            expectedReplacementName = conflict.name,
                        )
                    },
            )
            JSONObject()
                .put("ok", false)
                .put("code", "SKILL_CONFLICT")
                .put("message", "Skill 已存在；可替换的单个用户 Skill 可按返回参数直接重试，内置 Skill 不可覆盖")
                .put("repository", repository)
                .put("ref", ref)
                .put("commitSha", commitSha)
                .put("selectedPaths", JSONArray(selectedPaths))
                .put("conflicts", conflicts)
                .toString()
        }
        is SkillInstallResult.Failure -> {
            if (result.error.code == SkillInstallErrorCode.COMMIT_FAILED) {
                skillTreeMutationUncertain.set(true)
            }
            errorResult(
                code = result.error.code.name,
                message = result.error.message,
            )
        }
    }

    private inline fun skillSourceResult(block: () -> String): String = try {
        block()
    } catch (failure: GitHubSkillSourceException) {
        errorResult(failure.code, failure.message ?: "GitHub Skill 请求失败")
    }

    /**
     * 只读文件工具的目标是否命中凭据路径；命中给出确认草稿，否则 null。
     *
     * 判定口径与 ConfirmRiskDetector 的凭据规则保持一致（其 isCredentialReference
     * 为 private、无公开入口，这里同口径复刻，改规则时两处同步）：
     * 其它应用私有目录、LSPosed/root 数据、shared_prefs、SSH/GnuPG/Git/AWS 凭据、
     * 本应用主库 eta.db、Keystore 目录、/proc 下 environ，以及任意目录下的凭据
     * 文件名（id_rsa 等私钥、*.pem、*.key、*.keystore、*.jks、*.p12）都算；
     * 本应用终端工作区豁免（工作区里的凭据文件名仍拦），正常工作区读写不弹卡。
     * 纯字符串判定：编码/拼接混淆看不出来，与终端侧同一局限。
     */
    private fun credentialReadDraft(
        toolName: String,
        args: JSONObject,
    ): io.github.mangi.eta.agent.display.dashboard.ConfirmDraft? {
        if (toolName !in credentialReadTools) return null
        val path = args.optString("path").trim()
        // cwd 只在相对/缺省 path 时决定落点；绝对 path 时 cwd 不参与，不拿它误拦。
        val cwd = args.optString("cwd").trim()
            .takeIf { path.isEmpty() || !path.startsWith("/") }
            .orEmpty()
        // glob 的 pattern / grep 的 glob 本身可指向凭据文件（如 **/id_rsa、**/*.pem）；
        // grep 的 query 是搜索文本不是路径，不判（在工作区搜 ".ssh/" 字样是正常事）。
        val candidates = listOf(
            path,
            cwd,
            args.optString("pattern").trim(),
            args.optString("glob").trim(),
        ).filter { it.isNotEmpty() }
        val hit = candidates.firstOrNull { isCredentialPathReference(it) } ?: return null
        return io.github.mangi.eta.agent.display.dashboard.ConfirmDraft(
            risk = io.github.mangi.eta.agent.display.dashboard.ConfirmRisk.PRIVACY,
            title = "确认访问凭据路径",
            fields = listOf(
                io.github.mangi.eta.agent.display.dashboard.ConfirmField("工具", toolName),
                io.github.mangi.eta.agent.display.dashboard.ConfirmField("路径", hit.take(80)),
            ),
        )
    }

    /** 与 ConfirmRiskDetector.isCredentialReference 同口径（另做 // 与 /./ 折叠，防简单绕过）。 */
    private fun isCredentialPathReference(raw: String): Boolean {
        var normalized = raw.trim().trim('"', '\'').lowercase()
            .removePrefix("file://")
            .replace('\\', '/')
        while ("//" in normalized) normalized = normalized.replace("//", "/")
        while ("/./" in normalized) normalized = normalized.replace("/./", "/")
        if (normalized.isEmpty()) return false
        // 凭据文件名任意目录都算；glob 尾随通配（id_rsa*）先剥掉再比。
        val fileName = normalized.substringAfterLast('/').substringBefore('?')
            .trimEnd('*', '?')
        if (fileName == "id_rsa" || fileName == "id_ed25519" || fileName == "id_ecdsa" ||
            fileName == ".git-credentials" || fileName == ".netrc" ||
            fileName.endsWith(".keystore") || fileName.endsWith(".jks") ||
            fileName.endsWith(".p12") || fileName.endsWith(".pem") || fileName.endsWith(".key")
        ) {
            return true
        }
        // 本应用终端工作区是日常地界，豁免（凭据文件名已在上面先拦）。
        if (normalized.contains("/files/terminal-user/workspace/") ||
            normalized.contains("/files/terminal/workspace/")
        ) {
            return false
        }
        if (normalized.contains("/proc/") && normalized.contains("environ")) return true
        if (normalized == ".ssh" || normalized == ".gnupg" ||
            normalized.endsWith("/.ssh") || normalized.endsWith("/.gnupg")
        ) {
            return true
        }
        if (normalized in setOf("/data/data", "/data/user", "/data/adb", "/data/misc/keystore")) {
            return true
        }
        return listOf(
            "/data/data/", "/data/user/", "/data/adb/", "/data/misc/keystore",
            "/shared_prefs/", ".ssh/", ".gnupg/", ".git-credentials", ".netrc",
            ".aws/credentials", "gh/hosts.yml", "eta.db",
        ).any { normalized.contains(it) }
    }

    /** 审批卡上显示的「这次要动什么」：命令类显示命令，其余显示路径。 */
    private fun reviewTarget(toolName: String, args: JSONObject): String = when (toolName) {
        // 免批签名要用完整命令/路径：截断会让「前 N 字符相同」的不同操作共用一次批准。
        "terminal", "terminal_job", "terminal_daemon" -> args.optString("command")
        // 免批签名含动作+目标+地址（不含令牌）：记住的批准只覆盖同一台同一地址。
        McpServerManageToolCatalog.MANAGE_TOOL_NAME ->
            args.optString("action") + "|" +
                args.optString("server_id").ifBlank { args.optString("name") } + "|" +
                io.github.mangi.eta.agent.mcp.McpEndpointPolicy.redactForDisplay(args.optString("url"))
        // 只读凭据确认的免批签名带工具名+落点全貌：记住「读这个路径」不连带放行
        // write_file 写同一路径（同标题同路径会共用 subject），glob/grep 换模式也重新问。
        in credentialReadTools -> listOf(
            toolName,
            args.optString("path"),
            args.optString("cwd"),
            args.optString("pattern"),
            args.optString("glob"),
        ).joinToString("|")
        else -> args.optString("path")
    }

    private fun errorResult(code: String, message: String): String =
        JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message)
            .toString()

    private fun textResult(content: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(content)

    private data class ScreenPoint(val x: Int, val y: Int)

    private class InvalidToolArgumentException(message: String) : IllegalArgumentException(message)

    /** 虚拟屏已关闭：旧观察快照随之作废，避免模型拿过期坐标继续操作。 */
    private class ActiveDisplayUnavailableException : IllegalStateException(
        "当前虚拟屏已关闭，旧观察已失效；请重新启动目标应用后再观察和操作",
    )

    private data class PublishedObservation(
        val elements: RootShellDeviceController.ElementObservation? = null,
        val coordinateSpace: RootShellDeviceController.CoordinateSpace? = null,
    )

    private data class GitHubInspectionSnapshot(
        val commitSha: String,
        val prefix: String?,
        val candidatesByPath: Map<String, String>,
    )

    /** 手势经过状态胶囊时让它暂时穿透并淡出；滑动按起止点包围盒判断。
     *  虚拟屏内操作不触碰物理屏胶囊，直接放行（与上游 clearOverlay 同义）。 */
    private fun <T> clearOverlay(displayId: Int, vararg points: ScreenPoint, gesture: () -> T): T {
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            return gesture()
        }
        val area = Rect(
            points.minOf { it.x },
            points.minOf { it.y },
            points.maxOf { it.x } + 1,
            points.maxOf { it.y } + 1,
        )
        return AgentOverlayClearance.around(area, gesture)
    }

    /** 虚拟屏内的点击光效由虚拟屏自身渲染，物理屏仍走原 GestureIndicator。 */
    private fun showTap(x: Int, y: Int, displayId: Int = Display.DEFAULT_DISPLAY) {
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            VirtualDisplayController.emitTapEffect(x, y, longPress = false)
        } else {
            GestureIndicator.showTap(context, x, y)
        }
    }

    private fun showLongPress(
        x: Int,
        y: Int,
        durationMs: Int,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ) {
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            VirtualDisplayController.emitTapEffect(x, y, longPress = true, durationMs = durationMs)
        } else {
            GestureIndicator.showLongPress(context, x, y, durationMs)
        }
    }

    private fun showSwipe(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Int,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ) {
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            VirtualDisplayController.emitSwipeEffect(x1, y1, x2, y2, durationMs, isScrollAction = false)
        } else {
            GestureIndicator.showSwipe(context, x1, y1, x2, y2, durationMs)
        }
    }

    private fun showScroll(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Int,
        isNodeAction: Boolean,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ) {
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            VirtualDisplayController.emitSwipeEffect(x1, y1, x2, y2, durationMs, isScrollAction = isNodeAction)
        } else {
            GestureIndicator.showScroll(context, x1, y1, x2, y2, durationMs, isNodeAction)
        }
    }

    private data class AppInfo(
        val packageName: String,
        val appName: String,
        val isSystemApp: Boolean = false
    )

    private companion object {
        /** 画布路径补 Root 探测的等待上限：超时即按当前 rootAvailable() 继续，不拖住工具链。 */
        const val ROOT_PROBE_WAIT_MS = 2_000L

        /** 启动确认轮询窗口：超时返回 pending，让模型先观察再操作。 */
        const val LAUNCH_CONFIRM_TIMEOUT_MS = 3_000L

        /** 唯一事实源在 [Expert.MAX_PROMPT_CHARS]，这里只做别名，避免两处口径漂移。 */
        const val MAX_EXPERT_PROMPT_CHARS = Expert.MAX_PROMPT_CHARS

        val DEVICE_DIRECT_TOOL_NAMES = io.github.mangi.eta.agent.model.AgentPhoneToolCatalog.direct + setOf(
            "set_alarm",
            "set_timer",
            "device_status",
            "inspect_app",
            "network_info",
            "top_memory_apps",
            "top_storage_apps",
            "media_control",
            "set_volume",
        )
        val DEVICE_SENSITIVE_READ_TOOL_NAMES = io.github.mangi.eta.agent.context.PersonalSearchTools.names + io.github.mangi.eta.agent.model.AgentPhoneToolCatalog.reads + setOf(
            "search_notes", "search_system_memories",
            "get_setting",
            "wifi_credentials",
            "recent_notifications",
            "search_notification_history",
            "recent_app_activity",
            "app_usage_summary",
            "get_current_location",
            "get_device_environment",
            "list_alarms",
            "list_active_timers",
            "search_clipboard_history",
            "get_health_summary",
            "read_sms_code",
            "get_logcat",
            "search_media",
            "search_audio",
            "search_recordings",
            "search_files",
            "search_calendar_events",
            "search_contacts",
            "search_call_history",
            "search_messages",
            "search_downloads",
            "search_coloros_notes",
            "search_coloros_recordings",
            "search_recording_summaries",
            "search_coloros_memories",
            "search_saved_places",
            "search_personal_orders",
            "search_qq_chat_images",
            "search_wechat_chat_images",
        )
        val DEVICE_SENSITIVE_ACTION_TOOL_NAMES = io.github.mangi.eta.agent.model.AgentPhoneToolCatalog.writes + setOf(
            "set_setting",
            "set_device_state",
            "app_state_control",
        )
        val DEVICE_TOOL_NAMES =
            DEVICE_DIRECT_TOOL_NAMES + DEVICE_SENSITIVE_READ_TOOL_NAMES +
                DEVICE_SENSITIVE_ACTION_TOOL_NAMES
        val MEMORY_TOOL_NAMES = setOf("memory_get", "memory_write") + AgentMindToolCatalog.names
    }
}

private val AFTER_ACTION_OPTIONS = AgentScreenObservationContract.Options(
    includeScreenshot = false,
    includeUiTree = true,
    maxNodes = 30,
)

/** append 超过该长度改走粘贴路径；逐字键入的增量重建对长文本既慢又容易被输入法打断。 */
private const val TYPE_TEXT_INCREMENTAL_CHARS = 200

/** 归一化坐标上界：0–999，与主流 GUI 模型的输出习惯一致。 */
private const val NORMALIZED_MAX = 999

/**
 * 工具执行链路上的 `runCatching` 必须先过这一道再 `getOrElse` / `getOrNull` / `getOrDefault`。
 *
 * `runCatching` 捕获的是 [Throwable]：取消（协程 [CancellationException] 与本仓 run 取消的
 * [AgentRunCancelledException]）和 [OutOfMemoryError] 都会被它吞掉，再被兜底分支伪装成
 * 普通工具失败（TOOL_ERROR / submitted=false / 观察失败回退）——run 明明已取消却继续往下跑，
 * OOM 后还试图拼 JSON 回执只会雪上加霜。这三类不是工具失败，必须原样 rethrow，
 * 交给上层（AgentLoop 的取消处理 / 进程级 OOM 处理）；其余异常保持原有兜底语义不变。
 */
internal fun <T> Result<T>.rethrowCancellationAndOom(): Result<T> {
    exceptionOrNull()?.let { throwable ->
        if (throwable is CancellationException ||
            throwable is AgentRunCancelledException ||
            throwable is OutOfMemoryError
        ) {
            throw throwable
        }
    }
    return this
}
