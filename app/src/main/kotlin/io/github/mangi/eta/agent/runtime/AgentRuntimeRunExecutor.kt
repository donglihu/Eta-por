package io.github.mangi.eta.agent.runtime

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityKeeper
import io.github.mangi.eta.agent.browser.AgentBrowserSession
import io.github.mangi.eta.agent.browser.BrowserSessionRegistry
import io.github.mangi.eta.agent.mind.MindPulseSandboxRegistry
import io.github.mangi.eta.agent.mind.ProactiveActionGate
import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.agent.model.AgentMindToolCatalog
import io.github.mangi.eta.agent.model.AgentConversationToolCatalog
import io.github.mangi.eta.agent.tool.ConversationHistoryTool
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.agent.model.AgentModelExecutionException
import io.github.mangi.eta.agent.model.AgentResourceGate
import io.github.mangi.eta.agent.display.VirtualScreenSession
import io.github.mangi.eta.agent.model.AgentModelFailure
import io.github.mangi.eta.agent.model.AgentHttpClient
import io.github.mangi.eta.agent.imagegen.ImageGenToolCatalog
import io.github.mangi.eta.agent.imagegen.ImageGenToolExecutor
import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.memory.AgentMemoryContextBuilder
import io.github.mangi.eta.agent.memory.ConversationMemoryPins
import io.github.mangi.eta.agent.roleplay.CharacterMemoryTools
import io.github.mangi.eta.agent.roleplay.RoleplayRunContext
import io.github.mangi.eta.agent.subagent.AgentSubagentToolCatalog
import io.github.mangi.eta.agent.subagent.SubagentExecutor
import io.github.mangi.eta.data.model.enabledModel
import io.github.mangi.eta.data.model.enabledModelByApiId
import io.github.mangi.eta.agent.mcp.McpRunSnapshot
import io.github.mangi.eta.agent.mcp.McpToolExecutor
import io.github.mangi.eta.agent.mcp.RoutingToolExecutor
import io.github.mangi.eta.agent.overlay.AgentOverlayVisibilityPolicy
import io.github.mangi.eta.agent.skill.SkillCompatibilityChecker
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.agent.skill.SkillAuthoringService
import io.github.mangi.eta.agent.skill.PublicGitHubSkillSource
import io.github.mangi.eta.agent.tool.AgentLocalTools
import io.github.mangi.eta.agent.tool.AgentToolRequirements
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.AgentToolGuard
import io.github.mangi.eta.agent.tool.PendingSkillConflictCapabilityParser
import io.github.mangi.eta.agent.tool.ToolExecutionDecision
import io.github.mangi.eta.agent.tool.ToolReviewArbiter
import io.github.mangi.eta.agent.voice.EtaAssistantOverlayService
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.repository.AgentMemoryRepository
import io.github.mangi.eta.data.repository.ImageGenSettingsRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Root 探测等待上限；超时按「权限未确认」继续，避免整次运行无限挂起。 */
private const val ROOT_PROBE_WAIT_TIMEOUT_MS = 8_000L

/** 超长工具结果的落盘目录（相对 cacheDir）与单个 run 目录的文件数上限。 */
private const val TOOL_OUTPUT_DIR = "agent-tool-output"
private const val TOOL_OUTPUT_MAX_FILES = 64

/**
 * 单次 Runtime run 的阻塞执行器。
 *
 * 它只拥有模型、工具和终态提交，不持有 Service、Messenger、Compose 或 WindowManager 状态。
 * 所有外部副作用都通过窄回调交回宿主。
 */
internal class AgentRuntimeRunExecutor(
    context: Context,
    private val currentPermissions: () -> AgentRuntimePolicy.Permissions,
    private val snapshotRequest: (AgentRuntimeWire.RunRequest) -> AgentRuntimeWire.RunRequest,
    private val onAcceptedEvent: (AgentEvent, EntrySurfaceGuard?) -> Unit,
    private val persistArtifacts: (
        AgentRuntimeWire.RunRequest,
        AgentRuntimeWire.RunResult,
        List<AgentEvent>,
    ) -> Unit,
    private val reviewGeneration: Long? = null,
) {
    data class Outcome(
        val result: AgentRuntimeWire.RunResult,
        val entrySurfaceGuard: EntrySurfaceGuard?,
        val completedRequest: AgentRuntimeWire.RunRequest? = null,
        val response: AgentModelClient.ModelResponse.Text? = null,
        val shouldUpdateHost: Boolean,
    )

    private val appContext = context.applicationContext

    fun execute(
        session: AgentRuntimeSession,
        request: AgentRuntimeWire.RunRequest,
    ): Outcome {
        val runController = session.controller
        // 资源闸门的生产侧接线（放在 runtime 包：它本来就依赖 agent/display，model 包不反向依赖）：
        // ① 屏幕槽按「该会话有没有活跃灵屏」分槽——灵屏是按 owner 多开的，两个会话各自的屏
        //    不该挤在 SCREEN:main 里互相排队；② 每次运行开始刷新总开关，改 Prefs 后下一个 run 生效。
        AgentResourceGate.screenSlotOf = { conversation ->
            if (conversation.isNotBlank() && VirtualScreenSession.isActive(conversation)) {
                "ls:$conversation"
            } else {
                "main"
            }
        }
        AgentResourceGate.refreshEnabledFromPrefs()
        val archivedEvents = mutableListOf<AgentEvent>()
        // 归档事件只对「外部入口 handoff」的 run 有消费者（AgentRunArchiveStore → importExternalRun
        // 逐条回放事件补出正文）；其余 run 的归档在 persistArchivedRun 里立即丢弃。
        // 这些 run 不再收文本增量，流式期同一条正文不必在内存里躺两遍。
        val archiveDeltaEvents = request.handoff
            ?.let { handoff -> AgentExternalArchivePayload.from(handoff.payload) } != null
        var entrySurfaceGuard: EntrySurfaceGuard? = null
        var toolExecutor: AutoCloseable? = null
        var toolsBinding: AgentRunController.ResourceBinding? = null
        var browserRunBinding: AutoCloseable? = null
        var isolatedProactiveBrowser: AgentBrowserSession? = null
        val proactiveBrowserDisposeRequested = java.util.concurrent.atomic.AtomicBoolean(false)
        var pulseGate: ProactiveActionGate? = null
        var response: AgentModelClient.ModelResponse.Text? = null
        var cancelled = false
        var roleplayRun = false
        var checkpointRecorder: AgentRunCheckpointRecorder? = null
        val timing = AgentRunTiming(AndroidAgentLogger)
        AgentPerfTrace.trace(
            "perf.run.begin",
            "runId=${request.runId.take(12)} op=${request.operation} " +
                "history=${request.history.size} prompt=${request.prompt.length} " +
                "images=${request.images.size} plan=${request.planMode} goal=${request.goalMode}",
        )

        /** 准备阶段各节点的单调时钟起点：只看相邻两行的差值就能定位慢在哪一步。 */
        fun stageMark(): Long = AgentPerfTrace.elapsedNow()

        // 失败清理需要在 try 外拿到会话 id。
        var memoryConversationId: String? = null
        val result = try {
            val contextWindow = request.config.knownContextWindow
            var mark = stageMark()
            checkpointRecorder = AgentRunCheckpointRecorder.create(appContext, request)
            timing.stage("checkpoint", mark)
            mark = stageMark()
            entrySurfaceGuard = EntrySurfaceGuard.from(
                handoff = request.handoff,
                logger = AndroidAgentLogger,
                etaVoiceSurfaceDismissal = {
                    EtaAssistantOverlayService.dismissForForegroundOperation(appContext)
                },
            )
            timing.stage("entry_surface", mark)
            mark = stageMark()
            val skillIndexService = SkillRuntime.createIndexService(appContext)
            val skillLoader = SkillRuntime.createLoader(appContext)
            val skillResourceReader = SkillRuntime.createResourceReader(appContext)
            val skillPackageInstaller = SkillRuntime.createPackageInstaller(appContext)
            val githubSkillSource = PublicGitHubSkillSource(
                cacheRoot = appContext.cacheDir,
                baseClient = AgentHttpClient.client,
                sharedCache = PublicGitHubSkillSource.processCache,
            )
            val skillContext = SkillContext(
                installedSkills = skillIndexService.listInstalledSkills()
                    .filter { SkillCompatibilityChecker.evaluate(it).available },
            )
            timing.stage("skills", mark)
            mark = stageMark()
            val memoryEnabled = runBlocking { AgentMemoryRepository.isEnabled() }
            val uiPayload = request.handoff
                ?.takeIf { it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
                ?.let { AgentUiHandoffPayload.from(it.payload) }
            // 定时任务入口：运行上下文塞在外部归档 payload 的 adapterPayload 里，
            // 用它决定工具目录（自作用域工具 vs 管理工具）、GUI 裁剪与无人值守运行契约。
            val scheduledRunContext = request.handoff
                ?.takeIf { it.source == AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE }
                ?.let { AgentExternalArchivePayload.from(it.payload)?.adapterPayload }
                ?.let(io.github.mangi.eta.agent.scheduler.ScheduledTaskRunContext::fromAdapterPayload)
            val isMindPulseRun = request.handoff?.source == AgentRuntimeWire.ETA_MIND_PULSE_HANDOFF_SOURCE
            if (isMindPulseRun) {
                pulseGate = MindPulseSandboxRegistry.get(request.runId)?.gate
                    ?: ProactiveActionGate(initiallyTainted = true)
            }
            val conversationId = uiPayload?.conversationId
                ?.takeIf { it.isNotBlank() }
            memoryConversationId = conversationId
            timing.stage("ui_payload", mark)
            mark = stageMark()
            val roleplayContext = conversationId?.let { id ->
                runBlocking { RoleplayRunContext.resolve(appContext, id, contextWindow, memoryEnabled) }
            }
            roleplayRun = roleplayContext != null
            if (request.operation == AgentRuntimeWire.OP_REWRITE_REPLY) {
                require(roleplayContext != null) { "只有角色会话可以改写角色回复" }
                val target = request.rewriteTargetMessageId?.takeIf { it.isNotBlank() && it.length <= 256 }
                    ?: throw IllegalArgumentException("缺少有效的角色回复目标")
                require(runBlocking {
                    EtaDatabase.get(appContext).conversationDao().hasAssistantMessage(conversationId, target)
                }) { "角色回复目标不存在或不属于当前会话" }
            }
            val characterMemoryTools = roleplayContext?.let { roleplay ->
                CharacterMemoryTools(appContext, roleplay.characterId) {
                    runBlocking { AgentMemoryRepository.isEnabled() }
                }
            }
            val memoryContext = if (memoryEnabled) {
                runCatching {
                    ConversationMemoryPins.contextFor(
                        conversationId = conversationId,
                        snapshot = AgentMemoryRepository.snapshot(),
                        contextWindow = request.config.contextWindow,
                    )
                }.getOrElse { throwable ->
                    AndroidAgentLogger.warnThrottled("agent_memory_context_failed") {
                        "Agent memory context unavailable: type=${throwable.safeLogType()}"
                    }
                    AgentMemoryContextBuilder.empty(request.config.contextWindow)
                }
            } else {
                AgentMemoryContext.DISABLED
            }
            timing.stage("memory_context", mark)
            mark = stageMark()
            if (request.config.terminalTools) {
                // 启动探测由 App 拥有；模型首轮等待其结果，避免把检测中的授权当成普通设备。
                val rootProbeSettled = runBlocking {
                    withTimeoutOrNull(ROOT_PROBE_WAIT_TIMEOUT_MS) {
                        while (io.github.mangi.eta.agent.device.RootAccess.state.value.isChecking) {
                            runController.throwIfCancelled()
                            kotlinx.coroutines.delay(100)
                        }
                        true
                    } ?: false
                }
                if (!rootProbeSettled) {
                    io.github.mangi.eta.core.EtaTrace.log(
                        "prepare.root_probe_timeout",
                        "waited_ms=${ROOT_PROBE_WAIT_TIMEOUT_MS}",
                    )
                    AndroidAgentLogger.warnThrottled("root_probe_wait_timeout") {
                        "Root probe still checking after ${ROOT_PROBE_WAIT_TIMEOUT_MS}ms; continuing with unconfirmed permissions"
                    }
                }
            }
            timing.stage("root_probe", mark)
            mark = stageMark()
            val pendingSkillConflict = PendingSkillConflictCapabilityParser.parse(request.history)
            val mcpSnapshot = if (isMindPulseRun || scheduledRunContext?.capabilities?.mcpTools == false) {
                // 任务显式关掉 MCP：连快照都不加载，省掉一次全量工具枚举。
                McpRunSnapshot.EMPTY
            } else {
                runBlocking {
                    // load() 内部已逐 server 隔离令牌解析失败（失效台 unavailable 上报、
                    // 健康台照常加载）；这里的兜底只剩全局失败（如配置读取失败）。
                    runCatching { McpRunSnapshot.load() }.getOrElse { throwable ->
                        AndroidAgentLogger.warnThrottled("agent_mcp_snapshot_failed") {
                            "MCP tool snapshot unavailable: type=${throwable.safeLogType()}"
                        }
                        McpRunSnapshot.EMPTY
                    }
                }
            }
            if (mcpSnapshot.unavailableServers.isNotEmpty()) {
                AndroidAgentLogger.warnThrottled("agent_mcp_server_unavailable") {
                    "MCP servers unavailable this run: " +
                        mcpSnapshot.unavailableServers.joinToString(",") {
                            "${it.serverName}(${it.reasonCode})"
                        }
                }
            }
            // MCP 按需暴露：未设置时**必须**跟随档位裁决，显式设置优先。
            // 这里不能写成 `?: true`：档位为 off（全量声明）时按 true 处理会把 MCP schema 从
            // additionalTools 里清空，而 OFF 档又没有开组入口（groupSession 为 null），
            // MCP 工具就彻底消失——既没下发、也无法开组找回。
            // 只有主 run（CHAT）走按需加载，子代理/复盘/压缩与其它入口保持一致的全量语义。
            val mcpExposureDeferred = (request.operation == AgentRuntimeWire.OP_CHAT) &&
                io.github.mangi.eta.agent.model.AgentToolGroupLoadingPolicy.enabled(
                    request.config.providerType,
                ) &&
                (io.github.mangi.eta.config.Prefs.mcpToolExposureDeferred() ?: true)
            // 这里始终产出**全量** MCP schema，不做延迟裁剪。
            //
            // 原因：这份 mcpTools 有两个消费者，语义不同。
            // 1) 主 run 的 additionalTools —— 延迟暴露由 AgentModelClient 侧的
            //    mcpProjection/mcpDeferred 决定，那里的目录裁剪才是「按需加载」的落点；
            // 2) 子代理的 profile.filterTools(mcpTools) —— 子代理 toolGroupLoading=false、
            //    没有任何开组入口，若这里给空数组，MCP 工具在子代理里会永久消失。
            // 在主 run 侧提前清空，等于用一个「给子代理用」的全量源去承担「主 run 裁剪」的职责，
            // 两个消费者互相污染。裁剪只在目录层做，源保持全量。
            val mcpTools = JSONArray().also { destination ->
                mcpSnapshot.appendModelTools(destination, null)
            }
            timing.stage("mcp_snapshot", mark)
            mark = stageMark()
            // 工具调用审查「智能」档的 LLM 裁决器：优先用 toolReviewDecisionModelId 指定的决策模型，
            // 未指定回落主对话模型；裁决失败/超时一律放行，不新增阻断面。
            // 决策模型 ID 有两种历史口径：新值存 Model.id（UUID），旧版本存对外 modelId。
            // 这里先归一到 Model.id 再交给 runtimeConfigFor，既修掉老配置永远匹配不上、
            // 静默回落主对话模型的问题，也保留它内部的 ensureBuiltInsMerged 与默认模型兜底语义。
            val reviewArbiter = ToolReviewArbiter(
                config = runBlocking {
                    val decisionModelId =
                        io.github.mangi.eta.data.datastore.SettingsDataStore.settings().toolReviewDecisionModelId
                    if (decisionModelId.isBlank()) {
                        request.config
                    } else {
                        io.github.mangi.eta.data.repository.ProviderRepository.ensureBuiltInsMerged()
                        val providers = io.github.mangi.eta.data.repository.ProviderRepository.allProviders()
                        val canonicalId = providers.enabledModel(decisionModelId)?.model?.id
                            ?: providers.enabledModelByApiId(decisionModelId)?.model?.id
                            ?: decisionModelId
                        RuntimeConfigRepository.runtimeConfigFor(canonicalId) ?: request.config
                    }
                },
            )
            timing.stage("review_arbiter", mark)
            mark = stageMark()
            // 浏览器引擎 2.0 把会话收归 BrowserSessionRegistry；本地沿用旧版「全局单一会话」语义，统一用 MANUAL 键。
            val browserKey = BrowserSessionRegistry.MANUAL_SESSION_KEY
            val browserSession = if (isMindPulseRun) {
                AgentBrowserSession(
                    onIdle = {
                        if (proactiveBrowserDisposeRequested.get()) {
                            Handler(Looper.getMainLooper()).post {
                                runCatching {
                                    if (isolatedProactiveBrowser?.releaseIdlePage(dispose = true) == true) {
                                        io.github.mangi.eta.agent.browser.BrowserWebViewController
                                            .clearIsolatedProfileData(ProactiveActionGate.ISOLATED_BROWSER_PROFILE)
                                    }
                                }
                            }
                        }
                    },
                    isolatedProfileName = ProactiveActionGate.ISOLATED_BROWSER_PROFILE,
                ).also { isolatedProactiveBrowser = it }
            } else {
                browserRunBinding = BrowserSessionRegistry.acquireRun(browserKey, request.runId)
                BrowserSessionRegistry.get(browserKey)
            }
            val executor = AgentLocalTools(
                context = appContext,
                logger = AndroidAgentLogger,
                browserRunId = request.runId,
                browserSession = browserSession,
                isRunCancelled = { runController.isCancelled },
                // 上游 36b1c77f：read_image 等图片摄入按当前渠道预算编码（Anthropic 3.5 MB / 其它 8 MB）。
                imageBudgetProvider = {
                    io.github.mangi.eta.agent.media.ModelImageBudget.forProviderType(request.config.providerType)
                },
                browserToolsEnabled = {
                    request.config.browserTools && currentPermissions().browserTools
                },
                terminalToolsEnabled = {
                    request.config.terminalTools && currentPermissions().terminalTools
                },
                deviceDirectToolsEnabled = {
                    request.config.deviceDirectTools && currentPermissions().deviceDirectTools
                },
                deviceSensitiveReadToolsEnabled = {
                    request.config.deviceSensitiveReadTools &&
                        currentPermissions().deviceSensitiveReadTools
                },
                deviceSensitiveActionToolsEnabled = {
                    request.config.deviceSensitiveActionTools &&
                        currentPermissions().deviceSensitiveActionTools
                },
                supportsImageInput = { request.config.supportsImageInput },
                memoryToolsEnabled = {
                    runBlocking { AgentMemoryRepository.isEnabled() }
                },
                memoryWritable = roleplayContext == null,
                screenshotExcludedPackages = {
                    entrySurfaceGuard?.consumeScreenshotExcludedPackages().orEmpty()
                },
                beforeToolExecution = { toolName ->
                    // 无人值守定时任务没有前台入口：管理类工具与操作物理主屏都要拦。
                    // 但 shell、文件、检索、记忆这类不碰界面的工具与「有没有前台」无关，不能一起禁掉
                    // （曾把 terminal 混在这条里，导致定时任务里连 `bash 脚本` 都发不出去）。
                    val automationRejection = when {
                        scheduledRunContext == null -> null
                        toolName in io.github.mangi.eta.agent.scheduler.ScheduledTaskToolCatalog.manageNames ->
                            ToolExecutionDecision.Reject(
                                "SCHEDULED_TASK_TOOL_UNAVAILABLE",
                                "定时任务执行期间不能创建或修改其他定时任务；本次调用未执行",
                            )
                        !session.mainScreenFallbackApproved.get() &&
                            (AgentToolRequirements.requiresAccessibility(toolName) ||
                                AgentOverlayVisibilityPolicy.isForegroundOperationTool(toolName) ||
                                toolName == "browser_use") ->
                            ToolExecutionDecision.Reject(
                                "SCHEDULED_TASK_FOREGROUND_UNAVAILABLE",
                                "定时任务没有前台入口，操作主屏需要用户批准；请改用灵屏工具，或先从前台发起",
                            )
                        else -> null
                    }
                    if (automationRejection != null) {
                        automationRejection
                    } else {
                        val requiresAccessibility =
                            AgentToolRequirements.requiresAccessibility(toolName)
                        if (
                            !requiresAccessibility &&
                            !AgentOverlayVisibilityPolicy.requiresEntrySurfaceDismissal(toolName)
                        ) {
                            ToolExecutionDecision.Allow
                        } else {
                            val accessibility = if (requiresAccessibility) {
                                AgentAccessibilityKeeper.ensureEnabledForGuiOperation(appContext)
                            } else {
                                null
                            }
                            when {
                                accessibility != null && !accessibility.available ->
                                    ToolExecutionDecision.Reject(
                                        code = accessibility.code,
                                        message = accessibility.message,
                                    )
                                entrySurfaceGuard?.dismissOnce() == false ->
                                    ToolExecutionDecision.Reject(
                                        code = "ENTRY_SURFACE_NOT_READY",
                                        message = "入口窗口关闭未完成；本次工具未执行，请勿在当前任务中重复调用",
                                    )
                                else -> ToolExecutionDecision.Allow
                            }
                        }
                    }
                },
                skillIndexService = skillIndexService,
                skillLoader = skillLoader,
                skillResourceReader = skillResourceReader,
                githubSkillSource = githubSkillSource,
                skillPackageInstaller = skillPackageInstaller,
                runAvailableSkillIds = skillContext.installedSkills.mapTo(mutableSetOf()) { it.id },
                pendingSkillConflict = pendingSkillConflict,
                skillAuthoringService = SkillAuthoringService(skillIndexService, skillPackageInstaller),
                toolReviewArbiter = reviewArbiter::decide,
                onMainScreenFallback = { session.mainScreenFallbackApproved.set(true) },
                onVirtualTaskCancelled = { session.cancel("用户取消灵屏任务") },
            )
            timing.stage("local_tools", mark)
            mark = stageMark()
            val routingExecutor = RoutingToolExecutor(
                local = executor,
                mcp = McpToolExecutor(mcpSnapshot),
            )
            toolExecutor = routingExecutor
            toolsBinding = runController.register(routingExecutor::close)
            timing.preparationFinished(skillContext.installedSkills.size)
            timing.stage("routing_executor", mark)
            mark = stageMark()
            // 手动压缩复用主会话工具目录以保持 Provider 前缀缓存，必须暴露与 OP_CHAT 一致的 conversation_history。
            val historyTool = if (
                !isMindPulseRun &&
                (request.operation == AgentRuntimeWire.OP_CHAT ||
                request.operation == AgentRuntimeWire.OP_COMPACT)
            ) {
                val id = conversationId
                if (id != null) {
                    ConversationHistoryTool {
                        val checkpoint = runBlocking { EtaDatabase.get(appContext).conversationDao().contextCheckpoint(id) }
                        val journal = AgentConversationCodec.decodeTranscript(checkpoint?.journalJson)
                            .ifEmpty { AgentConversationCodec.decodeTranscript(checkpoint?.historyJson) }
                        journal + session.transcript
                    }
                } else {
                    val baseHistory = request.history + listOfNotNull(
                        request.prompt.takeIf { it.isNotBlank() || request.images.isNotEmpty() }?.let { prompt ->
                            AgentModelClient.buildUserHistoryMessage(prompt, request.images)
                                .copy(messageId = "user-${request.runId}")
                        },
                    )
                    ConversationHistoryTool { baseHistory + session.transcript }
                }
            } else null
            val subagentAllowed = {
                !isMindPulseRun && request.config.subagentTools && currentPermissions().subagentTools
            }
            val subagentExecutor = SubagentExecutor(
                // 子代理会话按「对话」隔离；无对话（外部入口）时退回 runId。
                conversationKey = conversationId ?: request.runId,
                parentController = runController,
                configProvider = {
                    val rawSubagentConfig = runBlocking {
                        RuntimeConfigRepository.subagentRuntimeConfig(request.config)
                    }
                    AgentRuntimePolicy.constrain(rawSubagentConfig, currentPermissions())
                },
                capabilitiesProvider = {
                AgentToolCapabilities.capture(appContext).copy(
                    planMode = request.planMode,
                    // 子代理不继承目标模式：目标面板属于主会话，子代理拿 goalMode 会去调
                    // update_goal 抢主会话的终点。它只按派活方的 prompt 推进。
                    goalMode = false,
                )
            },
                configForOverride = { modelId, effort ->
                    val overridden = RuntimeConfigRepository.subagentRuntimeConfig(
                        request.config, overrideModelId = modelId, overrideEffortWire = effort,
                    )
                    AgentRuntimePolicy.constrain(overridden, currentPermissions())
                },
                baseToolExecutor = routingExecutor,
                skillContext = skillContext,
                memoryContext = memoryContext,
                mcpTools = mcpTools,
                executionContext = executor.terminalExecutionContext,
                onProgress = { progressEvent ->
                    acceptEvent(
                        session,
                        progressEvent,
                        archivedEvents,
                        archiveDeltaEvents,
                        entrySurfaceGuard,
                        checkpointRecorder,
                    )
                },
            )
            val scheduledToolExecutor = io.github.mangi.eta.agent.scheduler.ScheduledTaskToolExecutor(
                context = appContext,
                activeRunContext = scheduledRunContext,
            )
            // 定时任务 run 的目录裁剪，两件事：
            // ① 未开 GUI 时摘掉所有会接管屏幕的工具——只在执行层拒绝不够，模型仍会看到 schema 反复尝试；
            // ② 摘掉 scheduled_tasks 管理工具——它由 AgentToolCatalog 在常规对话里统一注入，
            //    无人值守运行不该有它，否则任务能自我繁殖（执行层也拒，但目录侧先摘更省 token）。
            val pulseFilter = pulseGate?.let { gate -> { sourceTools: JSONArray -> gate.filterTools(sourceTools) } }
            val scheduledToolFilter: ((JSONArray) -> JSONArray)? = when {
                pulseFilter != null -> pulseFilter
                scheduledRunContext != null -> {
                    { sourceTools ->
                        JSONArray().also { filtered ->
                            for (index in 0 until sourceTools.length()) {
                                val tool = sourceTools.getJSONObject(index)
                                val name = tool.optJSONObject("function")?.optString("name").orEmpty()
                                val blocked = name in io.github.mangi.eta.agent.scheduler.ScheduledTaskToolCatalog.manageNames ||
                                    (!scheduledRunContext.capabilities.guiTools &&
                                        AgentToolRequirements.requiresGuiControl(name))
                                if (!blocked) filtered.put(tool)
                            }
                        }
                    }
                }
                else -> null
            }
            val imageGenEnabled = !isMindPulseRun && runBlocking {
                runCatching { ImageGenSettingsRepository.settings().enabled }.getOrDefault(false)
            } && request.operation == AgentRuntimeWire.OP_CHAT
            val isVoiceOverlay = request.handoff?.source == AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE
            val imageGenToolExecutor = ImageGenToolExecutor(
                context = appContext,
                conversationId = conversationId,
                sessionKey = conversationId ?: request.effectiveModelSessionId,
                currentTurnUserImages = {
                    if (isVoiceOverlay) emptyList() else request.images.filterNot { it.preserveOriginal }
                },
                runController = runController,
            )
            val runTools = JSONArray(mcpTools.toString()).also { tools ->
                if (subagentAllowed()) {
                    // 把用户勾选的授权模型写进工具描述，否则主 Agent 根本不知道有哪些可选。
                    val subagentCfg = runCatching {
                        runBlocking { io.github.mangi.eta.data.datastore.SettingsDataStore.subagentSettings() }
                    }.getOrNull()
                    val authorized = if (subagentCfg?.allowModelSelection == true) {
                        subagentCfg.effectiveGrants.mapNotNull { grant ->
                            val resolved = runCatching {
                                runBlocking {
                                    io.github.mangi.eta.data.repository.ProviderRepository.ensureBuiltInsMerged()
                                    val all = io.github.mangi.eta.data.repository.ProviderRepository.allProviders()
                                    all.enabledModelByApiId(grant.modelId) ?: all.enabledModel(grant.modelId)
                                }
                            }.getOrNull() ?: return@mapNotNull null
                            val selectable = resolved.model.reasoningCapabilities
                                ?.selectableEfforts?.map { it.wireValue }.orEmpty()
                            val efforts = if (grant.allowedEfforts.isEmpty()) {
                                selectable
                            } else {
                                selectable.filter { it in grant.allowedEfforts }
                            }
                            // 主 Agent 只认得对外 modelId（如 cn:hy3），不能给它内部 UUID。
                            io.github.mangi.eta.agent.subagent.SubagentModelOption(
                                modelId = resolved.model.modelId,
                                efforts = efforts,
                                contextWindow = resolved.model.contextWindowOverride
                                    ?: resolved.model.contextWindow,
                                supportsThinking = resolved.model.reasoning == true,
                            )
                        }
                    } else {
                        emptyList()
                    }
                    AgentSubagentToolCatalog.appendSchemas(tools, authorizedModels = authorized)
                }
                if (historyTool != null) tools.put(AgentConversationToolCatalog.schema())
                if (imageGenEnabled) ImageGenToolCatalog.appendTo(tools)
                if (characterMemoryTools != null && memoryEnabled) CharacterMemoryTools.appendSchemas(tools)
                // 管理工具 scheduled_tasks 由 AgentToolCatalog 在常规对话里统一注入（这里再加会重复声明），
                // 定时任务执行期只补自作用域工具：改记事本、上报结论。
                if (!isMindPulseRun && scheduledRunContext != null) {
                    io.github.mangi.eta.agent.scheduler.ScheduledTaskToolCatalog.appendSelfRunTools(tools)
                }
            }
            val baseRunToolExecutor = AgentModelClient.ToolExecutor { call ->
                // Runtime 包装的三个前置分支（subagent / history / character_memory）不经过 routingExecutor，
                // 分发前统一过一次逐工具开关守卫；拒绝码与文案复用 AgentToolGuard 单一定义。
                AgentToolGuard.rejectionOrNull(call.name)?.let { return@ToolExecutor it }
                if (call.name in ImageGenToolCatalog.names) {
                    if (!imageGenEnabled) {
                        AgentModelClient.ToolResult(
                            JSONObject()
                                .put("ok", false)
                                .put("code", "TOOL_DISABLED")
                                .put("message", "AI 生图已关闭或工具未启用，本次未执行")
                                .toString(),
                        )
                    } else {
                        imageGenToolExecutor.execute(call)
                    }
                } else if (call.name in io.github.mangi.eta.agent.scheduler.ScheduledTaskToolCatalog.manageNames) {
                    scheduledToolExecutor.executeManage(call)
                } else if (call.name in io.github.mangi.eta.agent.scheduler.ScheduledTaskToolCatalog.selfRunNames) {
                    scheduledToolExecutor.executeSelfRun(call)
                } else if (scheduledRunContext != null &&
                    !scheduledRunContext.capabilities.guiTools &&
                    AgentToolRequirements.requiresGuiControl(call.name)
                ) {
                    // 目录里已经摘掉了，这里兜住「模型凭历史记忆硬调」的情况。
                    AgentModelClient.ToolResult(
                        JSONObject()
                            .put("ok", false)
                            .put("code", "GUI_DISABLED_IN_SCHEDULED_TASK")
                            .put("message", "当前定时任务未开启应用界面（GUI）操作权限，本次未执行")
                            .toString(),
                    )
                } else if (call.name in AgentSubagentToolCatalog.names) {
                    if (!subagentAllowed()) {
                        AgentModelClient.ToolResult(
                            JSONObject()
                                .put("ok", false)
                                .put("code", "SUBAGENT_DISABLED")
                                .put("message", "Subagent 权限已关闭")
                                .toString(),
                        )
                    } else if (call.name == AgentSubagentToolCatalog.PROFILE_TOOL_NAME) {
                        subagentExecutor.executeProfileManagement(call)
                    } else {
                        subagentExecutor.execute(call.round, call)
                    }
                } else if (call.name == AgentConversationToolCatalog.READ_HISTORY && historyTool != null) {
                    historyTool.execute(call)
                } else if (call.name in CharacterMemoryTools.NAMES && characterMemoryTools != null) {
                    characterMemoryTools.execute(call)
                } else routingExecutor.execute(call).also { result ->
                    if (call.name == "memory_write" || call.name == AgentMindToolCatalog.UPDATE) {
                        runCatching { JSONObject(result.content) }.getOrNull()
                            ?.takeIf { it.optBoolean("ok") && (call.name == "memory_write" || it.optString("volume") == "memory") }
                            ?.let { ConversationMemoryPins.recordOwnWrite(conversationId, it.optString("revision")) }
                    }
                }
            }
            val activePulseGate = pulseGate
            val runToolExecutor = if (activePulseGate != null) {
                AgentModelClient.ToolExecutor { call ->
                    activePulseGate.executeThroughGate(call, baseRunToolExecutor::execute)
                }
            } else {
                baseRunToolExecutor
            }
            // 专家可以覆盖模型：指定了 provider+model 就用它跑这一轮；
            // 解析失败（模型被删/停用）时退回会话配置，不因为一个过期字段让整轮发不出去。
            val expert = io.github.mangi.eta.agent.expert.ExpertStore.active()
            val runConfig = if (expert != null && !expert.inheritsModel) {
                runBlocking {
                    RuntimeConfigRepository.expertRuntimeConfig(request.config, expert.providerId, expert.modelId)
                }
            } else {
                request.config
            }
            timing.stage("run_tools_and_config", mark)
            AgentPerfTrace.trace(
                "perf.loop.begin",
                "runId=${request.runId.take(12)} prepare_ms=${AgentPerfTrace.since(timing.runStartElapsed)} " +
                    "tools=${runTools.length()} msgs=${request.history.size}",
            )
            val completedResponse = AgentModelClient.complete(
                config = runConfig,
                sessionId = request.effectiveModelSessionId,
                // 并发闸门的会话键与子代理同一个表达式：同对话的工具串行，跨对话按资源并行。
                conversationKey = conversationId ?: request.runId,
                operationId = request.runId,
                initialUserMessageId = uiPayload?.promptMessageId(request.runId) ?: "user-${request.runId}",
                initialSupplementIndex = uiPayload?.lastSupplementIndex ?: 0,
                roleplayContext = roleplayContext,
                rewriteReply = request.operation == AgentRuntimeWire.OP_REWRITE_REPLY,
                compactOnly = request.operation == AgentRuntimeWire.OP_COMPACT,
                // 按需加载只在这里打开：主 run 的目录最全（约 150 个 schema），收益最大；
                // 子代理、体验复盘、手动压缩都不参与（理由见 complete 的 KDoc）。
                toolGroupLoading = request.operation == AgentRuntimeWire.OP_CHAT && !isMindPulseRun,
                // 快照超限时被丢掉的那部分工具没进任何目录：把说明并进组索引讲一次，
                // 否则模型会把「单 run 上限」误当成「该 server 只有这么多工具」。
                mcpTruncationNotice = mcpSnapshot.truncationNotice(),
                // P0-5：组摘要用 run 冻结快照的 server 展示名 + 前 6 个工具名，
                // 多 server 场景模型才能按摘要选对组；null 时模型侧退回占位文案。
                mcpGroupSummaries = mcpSnapshot.serverGroupSummaries(),
                mcpOriginalToolNames = mcpSnapshot.originalToolNames(),
                mcpOmittedToolNames = mcpSnapshot.omittedToolNames,
                mcpProjection = if (mcpExposureDeferred) mcpSnapshot else null,
                // 目标原文每 run 注入系统段：只在目标模式主 run 传，压缩/裁剪不丢。
                goalContext = if (request.goalMode && request.operation == AgentRuntimeWire.OP_CHAT) {
                    io.github.mangi.eta.agent.tool.GoalRunContext.fromJson(
                        goal = request.goalText,
                        criteriaJson = request.goalCriteriaJson,
                        stepsJson = request.goalStepsJson,
                    )
                } else {
                    null
                },
                // 「批准后执行」默认关（设置显式开启才传确认通道）：开启后计划清单
                // 提交即暂停发确认卡（复用 ask_user 的卡与回灌），用户确认才放闸。
                planApprovalRequester = if (
                    request.planMode &&
                    request.operation == AgentRuntimeWire.OP_CHAT &&
                    io.github.mangi.eta.config.Prefs.isEnabled(
                        io.github.mangi.eta.config.Prefs.Keys.AGENT_PLAN_APPROVAL_REQUIRED,
                    )
                ) {
                    { stepsJson: String ->
                        requestPlanApproval(appContext, request.runId, stepsJson) {
                            runController.isCancelled
                        }
                    }
                } else {
                    null
                },
                onContextSnapshot = { snapshot ->
                    // 压缩会把历史里的记忆写入摘要掉，下一轮需要重新注入最新记忆。
                    ConversationMemoryPins.forget(conversationId)
                    val committed = snapshot.copy(operationId = request.runId)
                    // 快照边界与同一时刻的 transcript 必须一起落库：saveTranscript 有 400K 字符节流，
                    // 只写快照会让库里的 transcript 比边界短，恢复时发生边界越界崩溃。
                    AgentRunCheckpointStore.saveTranscript(appContext, request.runId, session.transcript, force = true)
                    AgentRunCheckpointStore.saveContext(appContext, request.runId, committed)
                    session.updateContext(committed)
                },
                onTranscript = { transcript ->
                    AgentRunCheckpointStore.saveTranscript(appContext, request.runId, transcript)
                    session.updateTranscript(transcript)
                },
                capabilitiesProvider = {
                executor.capabilitiesForRun(
                    AgentToolCapabilities.capture(appContext).copy(
                        planMode = request.planMode,
                        goalMode = request.goalMode,
                        goalEstablished = request.goalEstablished,
                    ),
                )
            },
                prompt = request.prompt,
                assistantScreenContext = request.assistantScreenContext,
                // 无人值守定时任务：把运行契约（触发方式、交付方式、记事本）作为额外系统段注入，
                // 同时按任务能力裁剪目录（未开 GUI 时摘掉接管屏幕的工具）。
                extraSystemContext = scheduledRunContext?.buildSystemGuidance().orEmpty(),
                toolFilter = scheduledToolFilter,
                toolExecutor = runToolExecutor,
                images = request.images,
                history = request.history,
                runController = runController,
                skillContext = skillContext,
                memoryContext = memoryContext,
                additionalTools = runTools,
                executionContext = executor.terminalExecutionContext,
                toolResultSpill = { toolName, toolCallId, content ->
                    spillToolResult(appContext, request.runId, toolName, toolCallId, content)
                },
            ) { event ->
                timing.accept(event)
                acceptEvent(
                    session,
                    event,
                    archivedEvents,
                    archiveDeltaEvents,
                    entrySurfaceGuard,
                    checkpointRecorder,
                )
            }
            response = completedResponse
            runController.throwIfCancelled()
            executor.retainVirtualScreenOnSuccess()
            AgentRuntimeWire.RunResult(
                runId = request.runId,
                ok = true,
                content = completedResponse.content,
                reasoningContent = completedResponse.reasoningContent,
                transcript = completedResponse.transcript,
                contextSnapshot = completedResponse.contextSnapshot?.copy(operationId = request.runId),
                operation = request.operation,
                rewriteTargetMessageId = request.rewriteTargetMessageId,
            )
        } catch (throwable: Throwable) {
            // 失败时历史是否完整落盘不确定，放弃固定的记忆快照；记忆未变时重新注入的内容逐字节相同。
            ConversationMemoryPins.forget(memoryConversationId)
            cancelled = runController.isCancelled || throwable is AgentRunCancelledException
            val modelFailure = throwable as? AgentModelExecutionException
            val requestFailure = modelFailure?.cause as? AgentModelFailure
            // 非模型失败的异常原文不进 UI：只给通用文案 + 代码，原文截断进 run.fail 日志。
            // 模型失败的 message 是 provider 边界的策划文案（见 AgentModelFailure），照常展示。
            val message = when {
                cancelled -> "已停止"
                requestFailure != null ->
                    requestFailure.message ?: "模型请求失败，请重试。（代码：${requestFailure.code}）"
                else -> "运行失败，请重试。（代码：RUN_FAILED）"
            }
            if (cancelled) {
                AndroidAgentLogger.info("Agent runtime stopped")
            } else {
                val causeChain = generateSequence(throwable.cause) { cause -> cause.cause }
                    .take(3)
                    .joinToString("<-") { cause -> cause.safeLogType() }
                AndroidAgentLogger.error(
                    "Agent runtime failed: type=${throwable.safeLogType()}, " +
                        "model_code=${requestFailure?.code.orEmpty()}, " +
                        "cause_type=${requestFailure?.cause?.safeLogType().orEmpty()}, " +
                        "cause_chain=$causeChain, run_id=${request.runId}"
                )
                io.github.mangi.eta.core.EtaTrace.log(
                    "run.fail",
                    "runId=${request.runId} type=${throwable.safeLogType()} " +
                        "model_code=${requestFailure?.code.orEmpty()} cause=$causeChain " +
                        "msg=${throwable.message?.take(200).orEmpty()}",
                    io.github.mangi.eta.core.AppLogLevel.ERROR,
                )
                val event = AgentEvent.RunFailed(message)
                runCatching {
                    acceptEvent(
                        session,
                        event,
                        archivedEvents,
                        archiveDeltaEvents,
                        entrySurfaceGuard,
                        checkpointRecorder,
                    )
                }.onFailure { checkpointFailure ->
                    AndroidAgentLogger.error(
                        "Agent runtime failure checkpoint failed: " +
                            "type=${checkpointFailure.safeLogType()}"
                    )
                    session.emit(event)
                }
            }
            AgentRuntimeWire.RunResult(
                runId = request.runId,
                ok = false,
                content = "",
                error = message,
                reasoningContent = modelFailure?.reasoningContent.orEmpty(),
                transcript = modelFailure?.transcript.orEmpty(),
                contextSnapshot = modelFailure?.contextSnapshot?.copy(operationId = request.runId) ?: session.contextSnapshot,
                operation = request.operation,
                rewriteTargetMessageId = request.rewriteTargetMessageId,
            )
        } finally {
            runCatching { toolsBinding?.close() }
            runCatching { browserRunBinding?.close() }
            runCatching { toolExecutor?.close() }
            isolatedProactiveBrowser?.let { sessionToDispose ->
                proactiveBrowserDisposeRequested.set(true)
                runCatching {
                    Handler(Looper.getMainLooper()).post {
                        runCatching {
                            if (sessionToDispose.releaseIdlePage(dispose = true)) {
                                io.github.mangi.eta.agent.browser.BrowserWebViewController
                                    .clearIsolatedProfileData(ProactiveActionGate.ISOLATED_BROWSER_PROFILE)
                            }
                        }
                    }
                }
            }
            // 收尾冲刷：onTranscript 走增量节流，最后一次不足阈值的小尾巴不会落库，
            // 崩溃恢复时就会缺最近这一段。这里用会话里的最终 transcript 强制写一次。
            // 只冲刷、不改变返回值，失败只留痕（收尾阶段不应因持久化问题覆盖真实运行结果）。
            runCatching {
                AgentRunCheckpointStore.saveTranscript(
                    appContext,
                    request.runId,
                    session.transcript,
                    force = true,
                )
            }.onFailure { failure ->
                AndroidAgentLogger.warn(
                    "Agent runtime final transcript flush failed: type=${failure.safeLogType()}, " +
                        "run_id=${request.runId}"
                )
            }
        }

        if (cancelled && session.isTerminal) {
            runCatching {
                persistArtifacts(snapshotRequest(request), result, snapshotArchivedEvents(archivedEvents))
            }.onFailure { throwable ->
                AndroidAgentLogger.error(
                    "Agent runtime cancelled result persistence failed: " +
                        "type=${throwable.safeLogType()}"
                )
            }
            return Outcome(
                result = result,
                entrySurfaceGuard = entrySurfaceGuard,
                shouldUpdateHost = true,
            )
        }

        val completedRequest = runCatching { snapshotRequest(request) }
            .getOrElse { throwable ->
                AndroidAgentLogger.error(
                    "Agent runtime request snapshot failed: type=${throwable.safeLogType()}"
                )
                request
            }
            .let { snapped ->
                val gate = pulseGate
                if (gate != null) enrichPulseArchivePayload(snapped, gate) else snapped
            }
        val committed = session.complete(result) {
            runCatching { checkpointRecorder?.seal() }
                .onFailure { throwable ->
                    AndroidAgentLogger.error(
                        "Agent runtime checkpoint seal failed: type=${throwable.safeLogType()}"
                    )
                }
            runCatching { persistArtifacts(completedRequest, result, snapshotArchivedEvents(archivedEvents)) }
                .onFailure { throwable ->
                    AndroidAgentLogger.error(
                        "Agent runtime artifact persistence failed: type=${throwable.safeLogType()}"
                    )
                }
        }
        val reviewEpoch = reviewGeneration
        if (!committed) {
            // complete() 在会话已被 cancel/替换（state 非 RUNNING）时返回 false：结果不能再发
            // 第二次，也不能把这个 run 投影回运行中；留一条日志供对账。
            AndroidAgentLogger.info(
                "Agent runtime result not published: session already terminal, run_id=${request.runId}"
            )
        }
        if (committed && result.ok && !cancelled && !roleplayRun && reviewEpoch != null) {
            response?.let { completed ->
                runCatching { AgentExperienceReview.submit(appContext, reviewEpoch, completedRequest, completed, archivedEvents.toList()) }
                    .onFailure { error -> AndroidAgentLogger.warn("Experience review submission failed: type=${error.safeLogType()}") }
            }
        }
        return Outcome(
            result = result,
            entrySurfaceGuard = entrySurfaceGuard,
            completedRequest = completedRequest.takeIf { committed },
            response = response.takeIf { committed },
            shouldUpdateHost = committed,
        )
    }

    /**
     * 超长工具结果落到应用缓存目录，返回全文绝对路径。
     *
     * 会话里只留头尾分段，全文留在磁盘：这是 2026-11-22 堆爆那条链路的收口点
     * （同一条 `get_logcat` 几万字符会在 messages、transcript、checkpoint、子代理历史里各存一份）。
     * 写失败不静默：节流记一条 warn，循环侧拿不到路径就只在截断说明里写「全文未落盘」。
     */
    private fun spillToolResult(
        context: Context,
        runId: String,
        toolName: String,
        toolCallId: String,
        content: String,
    ): String? {
        val dir = java.io.File(java.io.File(context.cacheDir, TOOL_OUTPUT_DIR), runId.take(48))
        return try {
            if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
                AndroidAgentLogger.warnThrottled("agent_tool_spill_dir_failed") {
                    "Tool result spill directory unavailable: runId=$runId"
                }
                return null
            }
            pruneToolOutput(dir)
            val safeCallId = toolCallId
                .filter { it.isLetterOrDigit() || it == '-' || it == '_' }
                .take(64)
                .ifBlank { "tool" }
            val file = java.io.File(dir, "$safeCallId.txt")
            file.writeText(content, Charsets.UTF_8)
            AndroidAgentLogger.debug {
                "Tool result spilled: name=$toolName chars=${content.length} path=${file.absolutePath}"
            }
            file.absolutePath
        } catch (failure: java.io.IOException) {
            AndroidAgentLogger.warnThrottled("agent_tool_spill_failed") {
                "Tool result spill failed: name=$toolName type=${failure.safeLogType()}"
            }
            null
        }
    }

    /** 单个 run 目录里的落盘文件按数量兜底，避免长会话把缓存目录堆满。 */
    private fun pruneToolOutput(dir: java.io.File) {
        val files = dir.listFiles() ?: return
        if (files.size < TOOL_OUTPUT_MAX_FILES) return
        files.sortedBy { it.lastModified() }
            .take(files.size - TOOL_OUTPUT_MAX_FILES + 1)
            .forEach { stale -> stale.delete() }
    }

    private fun acceptEvent(
        session: AgentRuntimeSession,
        event: AgentEvent,
        archivedEvents: MutableList<AgentEvent>,
        archiveDeltaEvents: Boolean,
        entrySurfaceGuard: EntrySurfaceGuard?,
        checkpointRecorder: AgentRunCheckpointRecorder?,
    ) {
        checkpointRecorder?.accept(event)
        if (!session.emit(event)) return
        // 多 Subagent 并发会跨线程回调 acceptEvent；只缓存可落盘事件，避免瞬态进度堆积内存。
        if (archivedEvents != null) {
            event.recoveryProjection()?.let { durable ->
                synchronized(archivedEvents) {
                    if (archiveDeltaEvents || durable !is AgentEvent.AssistantBlockDelta) {
                        archivedEvents.add(durable)
                    }
                }
            }
        }
        if (event is AgentEvent.ModelRetryScheduled) {
            AndroidAgentLogger.warn("Agent runtime event: ${event.toLogLine()}")
        } else if (event !is AgentEvent.AssistantBlockDelta) {
            AndroidAgentLogger.debug { "Agent runtime event: ${event.toLogLine()}" }
        }
        runCatching { onAcceptedEvent(event, entrySurfaceGuard) }
            .onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("runtime_event_projection_failed") {
                    "Agent runtime event projection failed: type=${throwable.safeLogType()}"
                }
            }
    }
    private fun enrichPulseArchivePayload(
        request: AgentRuntimeWire.RunRequest,
        gate: ProactiveActionGate,
    ): AgentRuntimeWire.RunRequest {
        val handoff = request.handoff ?: return request
        val payload = AgentExternalArchivePayload.from(handoff.payload) ?: return request
        val briefSlug = gate.writtenBriefSlug ?: payload.briefSlug
        val proposal = gate.pendingProposal?.let { prop ->
            if (prop.evidenceBriefSlug == null && briefSlug != null) {
                prop.copy(evidenceBriefSlug = briefSlug)
            } else {
                prop
            }
        }
        val pendingJson = proposal?.encode() ?: payload.pendingActionJson
        if (briefSlug == payload.briefSlug && pendingJson == payload.pendingActionJson) {
            return request
        }
        val updated = payload.copy(
            briefSlug = briefSlug,
            pendingActionJson = pendingJson,
        )
        return request.copy(
            handoff = handoff.copy(payload = updated.toJson()),
        )
    }

    private fun snapshotArchivedEvents(archivedEvents: MutableList<AgentEvent>?): List<AgentEvent> {
        if (archivedEvents == null) return emptyList()
        return synchronized(archivedEvents) { archivedEvents.toList() }
    }

    /**
     * 计划批准确认卡：复用 ask_user 的确认通道（同一张卡、同一套回灌与超时语义），
     * 不新造 UI 状态机。选项只有「确认执行 / 修改计划」；用户在卡上自由输入的文字
     * 按修改意见回灌。阻塞在工具线程等裁决，run 取消经 isCancelled 中断等待。
     */
    private fun requestPlanApproval(
        context: Context,
        runId: String,
        stepsJson: String,
        isCancelled: () -> Boolean,
    ): io.github.mangi.eta.agent.tool.PlanApprovalOutcome {
        val steps = runCatching { org.json.JSONArray(stepsJson) }.getOrNull()
        val body = buildString {
            if (steps != null) {
                for (index in 0 until steps.length()) {
                    val text = steps.optJSONObject(index)?.optString("text").orEmpty()
                    if (text.isBlank()) continue
                    append(index + 1).append(". ").append(text).append('\n')
                }
            }
        }.trim().take(1200)
        val reply = io.github.mangi.eta.agent.display.dashboard.AgentConfirmGuard.ask(
            context = context,
            question = "计划已提交，确认后执行？",
            body = body.ifBlank { "确认后将按会话框上方计划面板的清单逐项执行。" },
            options = listOf(
                io.github.mangi.eta.agent.display.dashboard.PromptOption(
                    id = "plan_approve",
                    label = "确认执行",
                    description = "按这份清单开始执行",
                ),
                io.github.mangi.eta.agent.display.dashboard.PromptOption(
                    id = "plan_revise",
                    label = "修改计划",
                    description = "先改清单，再重新确认",
                ),
            ),
            runId = runId,
            isCancelled = isCancelled,
        )
        val json = runCatching { org.json.JSONObject(reply) }.getOrNull()
        val message = json?.optString("message").orEmpty()
        return when {
            json?.optBoolean("ok") == true && message.contains("「确认执行」") ->
                io.github.mangi.eta.agent.tool.PlanApprovalOutcome.Approved
            json?.optBoolean("ok") == true && message.contains("「修改计划」") ->
                io.github.mangi.eta.agent.tool.PlanApprovalOutcome.Revise("用户选择先修改计划")
            json?.optBoolean("ok") == true && message.isNotBlank() ->
                // 卡上自由输入：原文就是修改意见。
                io.github.mangi.eta.agent.tool.PlanApprovalOutcome.Revise(message)
            else -> io.github.mangi.eta.agent.tool.PlanApprovalOutcome.Unavailable(
                message.ifBlank { "确认卡未得到答复" },
            )
        }
    }
}
