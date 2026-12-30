package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.prompt.AgentToolPolicyStore
import io.github.mangi.eta.agent.prompt.PromptCustomizationStore
import io.github.mangi.eta.agent.prompt.PromptJailbreakStore
import io.github.mangi.eta.agent.expert.ExpertStore
import io.github.mangi.eta.agent.runtime.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.roleplay.RoleplayRunContext
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.AgentToolRequirements
import io.github.mangi.eta.agent.tool.GoalModePolicy
import io.github.mangi.eta.agent.tool.GoalRunContext
import io.github.mangi.eta.agent.tool.PlanApprovalOutcome
import io.github.mangi.eta.agent.tool.PlanListNormalizer
import io.github.mangi.eta.agent.tool.PlanModePolicy
import io.github.mangi.eta.core.StableLogType
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.model.AnthropicProviderSetting
import io.github.mangi.eta.data.model.CustomBody
import io.github.mangi.eta.data.model.CustomHeader
import io.github.mangi.eta.data.model.OpenAiEndpointMode
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ProviderTypes
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.provider.BuiltinProviders
import io.github.mangi.eta.data.provider.GeminiModelCapabilities
import io.github.mangi.eta.data.provider.ProviderSourceRegistry
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import io.github.mangi.eta.agent.terminal.TerminalExecutionContext
import org.json.JSONArray
import org.json.JSONObject

internal object AgentModelClient {
    /** 单条计划步骤的字符上限：面板一行显示，超长没有意义，还会把上下文撑起来。 */
    private const val MAX_PLAN_STEP_CHARS = 300
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }
    private val traceFormatter = AgentTraceFormatter()

    fun loadConfig(): ModelConfig {
        val runtimeJson = Prefs.getString(Prefs.Keys.AGENT_RUNTIME_CONFIG_JSON)
        if (runtimeJson.isNotBlank()) {
            runCatching {
                json.decodeFromString<ModelConfig>(runtimeJson)
            }.getOrNull()?.let { runtime ->
                // 思考是否可用不再由 AGENT_THINKING_ENABLED 硬门控：对话内可随时改档，开关只决定默认档位。
                val effort = runtime.effectiveReasoningEffort
                return runtime.copy(
                    terminalTools = Prefs.isEnabled(Prefs.Keys.AGENT_TERMINAL_TOOLS),
                    browserTools = Prefs.isEnabled(Prefs.Keys.AGENT_BROWSER_TOOLS),
                    deviceDirectTools = Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS),
                    deviceSensitiveReadTools =
                        Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS),
                    deviceSensitiveActionTools =
                        Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS),
                    thinkingEnabled = effort.enablesReasoning,
                    reasoningEffort = effort,
                    autoCompactionEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED),
                    autoCompactionTriggerPercent = Prefs.autoCompactionTriggerPercent(),
                    subagentTools = Prefs.isEnabled(Prefs.Keys.AGENT_SUBAGENT_ENABLED),
                )
            }
        }
        return ModelConfig(
            providerId = "builtin-openai",
            providerName = "OpenAI",
            providerType = ProviderTypes.OPENAI_COMPATIBLE,
            providerSourceType = ProviderSourceRegistry.resolve(
                providerId = "builtin-openai",
                baseUrl = "https://api.openai.com/v1",
                providerType = ProviderTypes.OPENAI_COMPATIBLE,
            ),
            baseUrl = "https://api.openai.com/v1",
            apiKey = "",
            model = "gpt-5.5",
            modelDisplayName = "GPT-5.5",
            systemPrompt = BuiltinProviders.DEFAULT_SYSTEM_PROMPT,
            autoCompactionEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED),
            autoCompactionTriggerPercent = Prefs.autoCompactionTriggerPercent(),
            subagentTools = Prefs.isEnabled(Prefs.Keys.AGENT_SUBAGENT_ENABLED),
            terminalTools = Prefs.isEnabled(Prefs.Keys.AGENT_TERMINAL_TOOLS),
            browserTools = Prefs.isEnabled(Prefs.Keys.AGENT_BROWSER_TOOLS),
            deviceDirectTools = Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS),
            deviceSensitiveReadTools =
                Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS),
            deviceSensitiveActionTools =
                Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS),
            thinkingEnabled = Prefs.defaultReasoningEffort().enablesReasoning,
            reasoningEffort = Prefs.defaultReasoningEffort(),
        )
    }

    fun complete(
        config: ModelConfig,
        prompt: String,
        toolExecutor: ToolExecutor,
        images: List<ModelImage> = emptyList(),
        history: List<ConversationMessage> = emptyList(),
        provider: AgentProviderClient = ProviderClientFactory.getClient(config),
        runController: AgentRunController = AgentRunController(),
        skillContext: SkillContext = SkillContext.EMPTY,
        memoryContext: AgentMemoryContext = AgentMemoryContext.DISABLED,
        additionalTools: JSONArray = JSONArray(),
        executionContext: TerminalExecutionContext? = null,
        capabilitiesProvider: () -> AgentToolCapabilities = { AgentToolCapabilities(rootAvailable = false) },
        sessionId: String = java.util.UUID.randomUUID().toString(),
        /** 并发闸门的会话键：默认沿用 sessionId；跨对话入口传对话 id，让同对话的工具串行。 */
        conversationKey: String = sessionId,
        compactOnly: Boolean = false,
        operationId: String = sessionId,
        initialUserMessageId: String = "user-$operationId",
        initialSupplementIndex: Int = 0,
        roleplayContext: RoleplayRunContext? = null,
        rewriteReply: Boolean = false,
        assistantScreenContext: String = "",
        /** 外部入口追加的系统段（无人值守定时任务的运行契约与任务记事本）；默认空。 */
        extraSystemContext: String = "",
        toolFilter: ((JSONArray) -> JSONArray)? = null,
        onContextSnapshot: (AgentContextSnapshot) -> Unit = {},
        onTranscript: (List<ConversationMessage>) -> Unit = {},
        restrictedToolNames: Set<String>? = null,
        /** 超长工具结果的落盘钩子；返回全文绝对路径，null 表示不落盘。 */
        toolResultSpill: ((toolName: String, toolCallId: String, content: String) -> String?)? = null,
        /** `update_plan` 是否可用：只有主会话的计划面板算数，子代理与复盘不得覆盖它。 */
        planToolsEnabled: Boolean = true,
        /**
         * `update_goal` 是否可用：与 [planToolsEnabled] 同理，只有主会话的目标面板算数。
         *
         * 目标模式与计划模式是两个开关位：这里独立，避免「子代理关了计划工具」连带
         * 把主会话的目标工具也关掉（或反过来）。
         */
        goalToolsEnabled: Boolean = true,
        /**
         * 是否允许按组延迟加载工具。
         *
         * **默认 false（API 层保守）**：只有「主 run」这一个调用点显式打开
         * （[io.github.mangi.eta.agent.runtime.AgentRuntimeRunExecutor]，再受
         * `Prefs.toolGroupLoadingMode()` 与 provider 灰度控制），其余入口一律不分。
         * 理由有两条，都是踩过或必然踩的：
         *
         * 1. 子代理与体验复盘的目录还要按 `profile.filterTools` / `restrictedToolNames` 二次裁剪，
         *    而 hold 发生在裁剪之前——把 `file` / `terminal` 摘进延迟组后，
         *    「screen 允许、其余禁用」这类白名单会作用在一个只剩两个入口的目录上，
         *    表现为子代理突然什么都不能干；它们本身工具少，也没有学习成本可省。
         * 2. 这个开关改变的是「模型看到多少个工具」这一全局契约，调用点必须自己声明意图，
         *    不能让所有 `complete(...)` 的默认行为一起变——那会让单测与预览页对着一个
         *    它们并不理解的目录做断言。
         */
        toolGroupLoading: Boolean = false,
        /**
         * MCP 单 run 工具上限的截断说明，由 Runtime 从 run 冻结快照取。
         *
         * 快照超限时这部分工具**根本没进目录**，模型无从得知；静默丢弃会让它以为
         * 「这个 server 就这么多工具」，从而反复重试或断言能力不存在。这里把它并进组索引，
         * 一次性讲清「哪个 server、少了几个」，比每轮在工具结果里补一句更省前缀。
         */
        mcpTruncationNotice: String? = null,
        /**
         * MCP 动态组的一行摘要（组 id → server 展示名 + 前 6 个工具名），由 Runtime 从
         * run 冻结快照传 [io.github.mangi.eta.agent.mcp.McpRunSnapshot.serverGroupSummaries]。
         * null 时退回占位文案：多 server 场景模型没有 server 名与工具名可对照，选不对组（P0-5）。
         */
        mcpGroupSummaries: Map<String, String>? = null,
        mcpOriginalToolNames: Map<String, String> = emptyMap(),
        mcpOmittedToolNames: Map<String, String> = emptyMap(),
        /**
         * MCP 工具的按需暴露投影（run 冻结快照）。
         *
         * null = 全量下发（改动前行为，也是回滚路径）；非 null 且档位开启时，
         * MCP schema 不再每轮全量进请求，只有已打开的 `mcp:<server>` 组才下发。
         */
        mcpProjection: McpToolProjection? = null,
        /**
         * 开跑时已成立的目标快照（目标模式主 run 由 Runtime 传入）：原文+criteria+当前步骤
         * 每 run 注入系统段，压缩不丢。null 表示本 run 无目标可注入。
         */
        goalContext: GoalRunContext? = null,
        /**
         * 「批准后执行」确认通道：非 null 时计划清单提交后暂停发确认卡等用户选择，
         * 批准前副作用工具被计划闸门挡住。null（默认）＝交清单即执行的历史行为；
         * 是否启用由调用方按设置决定，这里只执行契约。
         */
        planApprovalRequester: ((stepsJson: String) -> PlanApprovalOutcome)? = null,
        onEvent: (AgentEvent) -> Unit = {}
    ): ModelResponse.Text {
        config.validate()
        // 自定义提示词与工具白名单是正式配置：每次 run 开始读一次，避免轮内改动让前缀反复失效。
        val customization = PromptCustomizationStore.load()
        val jailbreak = PromptJailbreakStore.load()
        val activeExpert = ExpertStore.active()
        val toolPolicy = AgentToolPolicyStore.load()
        val initialCapabilities = capabilitiesProvider()
        // 按需加载的档位与 run 级状态：目录 hold、校验器与 loop 解包都读同一份，
        // 不允许三处各判一遍（否则会出现「目录摘了但不会解包」这种半开状态）。
        val groupLoadingEnabled = toolGroupLoading &&
            AgentToolGroupLoadingPolicy.enabled(config.providerType)
        // 逐工具开关与其它正式配置同一纪律：每次 run 读一次，轮内改动不参与前缀计算。
        // 两档同口径：目录侧（AgentToolDirectory.build）与执行侧（AgentToolGuard）读同一份，
        // 不再保留 OFF 档「请求体逐字节不变」承诺——该承诺随组转正语义已失效。
        val disabledToolsForRun = Prefs.disabledTools()
        // 搜索命中后的放行粒度：true 只放行命中的工具，false 整组解锁（默认，expressive 语义）。
        // 与档位取与：`search` 档是它的语义前提，档位为 off 时整条按需加载都不生效，
        // 这里若仍读成 true，就会在「全量声明」模式下把搜索回执写成窄放行口径。
        val toolSearchNarrowToHits = groupLoadingEnabled && Prefs.toolSearchNarrowToHits()
        // MCP 动态组：run 开始时从 additionalTools（唯一来源）反推每 server 的成员。
        // 组 id 与 McpRunSnapshot.modelToolName 的 serverPart 对齐：mcp_<serverPart8>_<tool>_<hash>。
        // 只把真正的远端 MCP 工具当「远端」：宿主附加工具（subagent/conversation_history/
        // character_memory_*）虽也走 additionalTools，但它们不是远端调用，恢复参数预检。
        // 延迟暴露时 additionalTools 里**没有** MCP 项（run 起点不下发 schema），
        // 远端工具名必须从投影补全：否则 isOpenedMcpTool 一律 false，
        // 白名单模式会把所有 MCP 调用挡成 TOOL_NOT_ALLOWED_BY_POLICY。
        val remoteToolNames = (
            (0 until additionalTools.length()).mapNotNull { index ->
                additionalTools.optJSONObject(index)?.optJSONObject("function")?.optString("name")
                    ?.takeIf { it.isNotBlank() }
            } + mcpProjection?.serverGroups()?.values?.flatten().orEmpty()
            ).filter { it.startsWith("mcp_") }.toSet()
        // 有投影时以投影为准：它按快照的 serverId 派生组 id，与 McpRunSnapshot.groupId() 同源；
        // 从工具名反推 serverPart 只在没有投影（OFF 档 / 预览页）时使用。
        val mcpServerGroups: Map<String, List<String>> = mcpProjection?.serverGroups()
            ?.mapValues { (_, names) -> names.toList() }
            ?: remoteToolNames.filter { it.startsWith("mcp_") }
                .groupBy { modelName ->
                    val serverPart = modelName.removePrefix("mcp_").substringBefore('_')
                    "${AgentToolGroups.MCP_GROUP_PREFIX}$serverPart"
                }
        // 视图按 run 冻结：并发 run 互不覆盖，也不会把上一个 run 的 server 列表带给下一个 run。
        val groupView = if (groupLoadingEnabled) {
            AgentToolGroupView.of(
                serverGroups = mcpServerGroups.mapValues { (_, names) -> names.toSet() },
                // P0-5：摘要来自 run 冻结快照（server 展示名 + 前 6 个工具名）；
                // Runtime 未传时才退回无信息量的占位文案。
                summaries = mcpGroupSummaries ?: mcpServerGroups.mapValues { (_, names) ->
                    "MCP 服务器动态组（${names.size} 个工具）：开组后的下一轮按回执里的全名直接调用"
                },
                truncationNotice = mcpTruncationNotice,
                originalMcpNames = mcpOriginalToolNames,
                omittedMcpNames = mcpOmittedToolNames,
            )
        } else {
            AgentToolGroupView.static()
        }
        val groupSession = if (groupLoadingEnabled) AgentToolGroupSession(groupView) else null
        // 组摘要快照：搜索语料把它当作可匹配文本，让「按服务器/组搜索」也能命中。
        val groupSummaries: Map<String, String> = if (groupLoadingEnabled) {
            mcpGroupSummaries ?: mcpServerGroups.mapValues { (_, names) ->
                "MCP 服务器动态组（${names.size} 个工具）"
            }
        } else {
            emptyMap()
        }
        // 首轮预开组（P2-6，移植 expressive 的 predictFromText）：会话首个 run（无历史）按
        // 用户文本预开强信号组，省一次 run 中途的开组轮。只并入静态延迟组；MCP 动态组与
        // 任务的相关性没法从文本可靠预判，仍由模型显式打开。
        if (groupSession != null && history.isEmpty()) {
            AgentToolGroups.predictFromText(prompt) { id -> groupView.group(id)?.resident == false }
                .forEach { id -> groupSession.open(id) }
        }
        // 跨 run 恢复开组状态（C7，默认关）：上一轮已开的组在压缩后仍应保持打开，
        // 否则模型每次续聊都要重新开一遍组，白付一轮。
        // 门控必须保留 `history.isNotEmpty()`：无历史说明是会话首轮，没有可恢复的标记，
        // 若不加这一层，首轮会反复读空历史并做无意义的重放开组。
        if (groupSession != null && history.isNotEmpty() && Prefs.toolGroupRestoreFromHistory()) {
            // **只从 assistant 的压缩摘要消息里取标记**，绝不扫全量历史正文。
            //
            // 早前把每条 message 的 content 与 toolCallsJson 全喂给解析器，等于让任何
            // 进入历史的外部文本都能伪造标记：read_file 读到的文件、fetch_url 抓的网页、
            // MCP 工具返回、甚至用户消息里写一行
            //   [Eta opened tool groups v1] ["terminal"]
            // 下一轮就会被当成「上轮已开组」而自动整组解锁，还能把窄放行升格为整组。
            //
            // 合法的标记只由 AgentContextCompactor 写进它生成的那条 assistant 摘要消息，
            // 该消息带 contextSummary 标记，来源可判定；正文里的同名文本一律不采信。
            val summaryContents = AgentToolGroups.trustedMarkerContents(history)
            // 没有可信摘要就等于没有标记：不读、不恢复，保持 run 起点干净。
            if (summaryContents.isNotEmpty()) {
            val (restoredGroups, markerTools) = AgentToolGroups.openedGroupsFromMarkers(summaryContents)
            // 工具全名只从摘要标记里取（写端双写组名与工具名）。
            // 不再从历史工具调用记录里捞：那是另一条不可信输入面，且会把
            // 「曾经调用过但没开组」的工具也算成已放行。
            val restoredTools = markerTools
            // 先按组恢复（纯组名标记走这条），再按工具恢复（工具名标记走这条）。
            restoredGroups.forEach { groupId ->
                if (groupView.group(groupId)?.resident == false) groupSession.open(groupId)
            }
            // **必须双写**：openTools 同时写 opened 与 openedSubsets，
            // 只写 opened 会让目录侧的 per-tool 判定看到「组已开但子集为空」，
            // 于是整组被当成未放行（半开状态）。
            restoredTools
                .groupBy { toolName -> groupView.groupOf(toolName) }
                .forEach { (groupId, names) ->
                    if (groupId == null) return@forEach
                    if (groupView.group(groupId)?.resident != false) return@forEach
                    groupSession.openTools(groupId, names)
                }
            }
        }
        // MCP 工具的白名单放行：所属动态组已打开即放行。digest 全名不可能出现在用户勾选的
        // 白名单清单里（那里列的是本地工具名），不放行就永远「该工具不在本次工具白名单中」。
        // 准入仍由两道闸控制：MCP 服务器已连接（additionalTools 来源）+ 模型显式开组。
        fun isOpenedMcpTool(name: String): Boolean {
            if (!name.startsWith("mcp_") || name !in remoteToolNames) return false
            // OFF 档目录本就全量声明 MCP，白名单模式按 same 语义放行；
            // 准入仍由 additionalTools 来源保证，不因档位切断已声明工具。
            if (groupSession == null) return true
            val serverPart = name.removePrefix("mcp_").substringBefore('_')
            val groupId = "${AgentToolGroups.MCP_GROUP_PREFIX}$serverPart"
            // 按「该工具是否真被放行」判定，而不是「组是否在 opened 里」：
            // 窄放行时组在 opened 里但只放行了部分工具，用组判定会让未点名的工具过白名单。
            return groupSession.isToolOpen(groupId, name)
        }
        // 组索引正文只算一次：system 首轮构造与能力变化时的重建都用同一份字节，
        // 否则「同一 run 内两次 buildSystemMessages」会因为 MCP 组顺序不同而改写前缀。
        val groupIndex = if (groupLoadingEnabled) groupView.indexMessage() else null
        val deferredSchemas = LinkedHashMap<String, JSONObject>()
        // tools_search 语料（P1-2）：每轮目录重建时清空重填。本地候选取自裁剪后的目录
        // （逐工具开关/专家白名单已把关），MCP 候选单独从 mcpNativeTools 取（GROUP 档下
        // MCP schema 整体不进目录）；搜索只是「找到该开哪组」，解锁仍走 tools_use_group
        // 同一套 run 内开组状态（AgentToolGroupSession）。
        val toolSearchCorpus = ArrayList<AgentToolSearch.Candidate>()
        // MCP 转正回灌必须先过滤再压缩：只留 function.name 以 mcp_ 开头的项并跑 compactMcp，
        // 开组转正（appendOpenedMcpTools）走这份，避免全量 schema 绕过压缩直灌目录。
        // 有投影时以投影为唯一来源（它按 run 冻结快照生成 schema），没有投影才回落到
        // 从 additionalTools 里筛 mcp_ 项——两条路的产物都是「过滤后的远端 MCP schema」，
        // 区别只在来源，避免开组回灌时 schema 与快照不一致。
        val mcpNativeTools = (
            if (mcpProjection != null) {
                JSONArray().also { mcpProjection.appendTools(it, null) }
            } else {
                JSONArray(additionalTools.toString()).also { arr ->
                    for (index in arr.length() - 1 downTo 0) {
                        val name = arr.optJSONObject(index)?.optJSONObject("function")
                            ?.optString("name").orEmpty()
                        if (!name.startsWith("mcp_")) arr.remove(index)
                    }
                }
            }
            ).also { AgentToolSchemaCompactor.compactMcp(it) }
        // GROUP 档下 MCP schema 整体不进目录：第三方 schema 体积不可控（单个 server 可达 190KB），
        // 开 `mcp:<serverId>` 组只解锁 tool_call 转发，tools 数组字节不变。
        // OFF 档保持全量（旧行为）；预览页同走本函数，两档口径天然一致。
        // MCP 是否延迟暴露：未设置时跟随档位裁决（groupLoadingEnabled），显式设置优先。
        val mcpDeferred = groupLoadingEnabled && (Prefs.mcpToolExposureDeferred() ?: true)
        val compactedAdditionalTools = if (additionalTools.length() == 0) {
            additionalTools
        } else if (groupLoadingEnabled && mcpDeferred) {
            JSONArray().also { filtered ->
                (0 until additionalTools.length()).forEach { index ->
                    val tool = additionalTools.optJSONObject(index) ?: return@forEach
                    val name = tool.optJSONObject("function")?.optString("name").orEmpty()
                    if (!name.startsWith("mcp_")) filtered.put(tool)
                }
            }
        } else {
            JSONArray(additionalTools.toString()).also { AgentToolSchemaCompactor.compactMcp(it) }
        }
        fun toolsFor(capabilities: AgentToolCapabilities): JSONArray {
            // 工具档读一次：build 与 CHAT 判断共用，避免两处各取造成口径漂移。
            val localProfile = LocalToolProfileStore.current(config.providerId, config.model)
            val built = AgentToolDirectory.build(
                terminalTools = config.terminalTools,
                browserTools = config.browserTools,
                deviceDirectTools = config.deviceDirectTools,
                deviceSensitiveReadTools = config.deviceSensitiveReadTools,
                deviceSensitiveActionTools = config.deviceSensitiveActionTools,
                skillGitHubDiscovery = true,
                skillGitHubInstall = true,
                memoryTools = memoryContext.enabled,
                memoryWritable = roleplayContext == null,
                capabilities = capabilities,
                localWebSearch = !config.usesHostedWebSearch,
                localProfile = localProfile,
                policy = toolPolicy,
                additionalTools = compactedAdditionalTools,
                restrictedToolNames = restrictedToolNames,
                disabledTools = disabledToolsForRun,
                rewriteReply = rewriteReply,
            )
            // 子代理用 toolFilter 在父工具目录上裁剪；主运行不传，走原样。
            // 不做 plan 阶段的目录过滤：原生只读边界已下放到审批闸门 + 提示词，
            // 目录少一个工具并不等于拦住写入，反而让 Runtime 与界面的模型见过的工具不一致。
            val filtered = toolFilter?.invoke(built) ?: built
            // 专家工具集：白名单为空表示继承全量，黑名单优先；声明与执行用同一个函数，
            // 避免「目录里没了但真调用还能跑」的两套口径。
            val selected = activeExpert?.let { expert -> expertFilterTools(expert, filtered) } ?: filtered
            // 纯聊天档零工具语义：不给 tools_use_group/tool_call 入口，
            // MCP 转正与延迟组也不参与，目录直接按 CHAT 档结果返回。
            if (localProfile == LocalToolProfile.CHAT) return selected
            if (!groupLoadingEnabled) return selected
            toolSearchCorpus.clear()
            for (index in 0 until selected.length()) {
                val schema = selected.optJSONObject(index) ?: continue
                val function = schema.optJSONObject("function") ?: continue
                val name = function.optString("name")
                val group = groupView.groupOf(name)
                if (group == null || group == AgentToolGroups.BASIC) continue
                toolSearchCorpus += AgentToolSearch.Candidate(
                    name = name,
                    description = function.optString("description").takeIf { it.isNotBlank() },
                    searchHint = groupSummaries[group],
                    mcp = name.startsWith("mcp_"),
                    groupId = group,
                    parameters = function.optJSONObject("parameters") ?: JSONObject(),
                )
            }
            // GROUP 档下 MCP 工具不在 selected 里（compactedAdditionalTools 已剔除）：
            // 语料单独从 mcpNativeTools 取，逐工具开关与专家白名单与目录同口径。
            for (index in 0 until mcpNativeTools.length()) {
                val schema = mcpNativeTools.optJSONObject(index) ?: continue
                val function = schema.optJSONObject("function") ?: continue
                val name = function.optString("name")
                if (!io.github.mangi.eta.agent.tool.AgentToolAvailability.isToolEnabled(name, disabledToolsForRun)) continue
                if (activeExpert?.toolAllowed(name) == false) continue
                val group = groupView.groupOf(name) ?: continue
                if (group == AgentToolGroups.BASIC) continue
                // 描述优先取投影：它与下发的 description 同源（含「MCP 服务器「X」提供的工具」前缀），
                // 否则模型按服务器名搜索时命中率与目录不一致。
                val projectedDescription = mcpProjection?.toolDescriptions()?.get(name)
                toolSearchCorpus += AgentToolSearch.Candidate(
                    name = name,
                    description = projectedDescription
                        ?: function.optString("description").takeIf { it.isNotBlank() },
                    // 组摘要参与匹配：模型常按「服务器/组」搜索（如按服务器展示名），
                    // 只给 null 时这类查询必然 0 分，最后报 NO_MATCHING_TOOLS。
                    searchHint = groupSummaries[group],
                    mcp = true,
                    groupId = group,
                    parameters = function.optJSONObject("parameters") ?: JSONObject(),
                )
            }
            // 按组 hold 放在**所有裁剪之后**：只摘「这次真能调到」的工具，
            // 否则 tool_call 转发过来会在参数校验阶段报「不在目录里」，
            // 与真实原因（被关掉/不可用/被专家裁掉）对不上。
            // MCP 动态组转正：开过的组把真实 schema 并回目录，模型按全名直调；
            // toolsForRound 每轮重跑，开组后的下一轮即生效。
            // 目录裁剪用「整组解锁」口径：窄放行过的组不算整组打开，否则只点名的工具会
            // 被当成整组放行，C1 的收益直接归零。回执与统计仍用 openedGroups()（按组计）。
            val openedGroups = groupSession?.fullyOpenedGroups().orEmpty()
            // 第二参传 mcpNativeTools：回灌的是过滤+压缩后的远端 MCP schema，不是全量 additionalTools。
            // 逐工具放行名：窄放行档下命中的工具即便所属组只开了子集也要转正；
            // 整组解锁档下 openedToolNames() 为空，与旧行为逐字节一致。
            val openedToolsForRun = groupSession?.openedToolNames().orEmpty()
            val withNativeMcp = AgentToolDirectory.appendOpenedMcpTools(
                selected, mcpNativeTools, openedGroups, disabledToolsForRun, activeExpert,
                openedToolsForRun,
            )
            deferredSchemas.clear()
            // view 只在 MCP 真的延迟暴露时才传：否则视图会认出 mcp:* 组，
            // 把本该全量下发的 MCP 工具摘进 heldSchemas，
            // 而 mcpDeferred=false 时又没有开组入口，MCP 工具就此彻底消失
            // （agent_mcp_exposure_deferred=false 这个回滚开关会失效）。
            return AgentToolDirectory.holdDeferredGroups(
                withNativeMcp, deferredSchemas, disabledToolsForRun, openedGroups,
                openedToolsForRun,
                if (mcpDeferred) groupView else null,
            )
        }
        // 目录先算一次：技能索引要按「本 run 真正下发的工具名」判定，
        // 所以 messages 必须等目录算完再建（系统提示是前缀开头，不能建两次）。
        // 目标闸门：目标模式下本轮还没有「目标 + 验收条件」时，除 update_goal 外一律拒绝。
        // 对齐 Nexo 的建目标流程——GOAL 模式下先 status，没有目标就归纳用户意图 create，
        // 且 completion_criteria 必须非空；只靠提示词会出现「选了目标模式但面板一直空」。
        // 目标原文段只渲染一次：首轮组装、系统段计数、能力变化重建三处必须用同一份字节，
        // 否则 systemCount 对不上、压缩/裁剪的保护边界会错位。
        val goalContextText = if (initialCapabilities.goalMode && !rewriteReply && !compactOnly) {
            goalContext?.render().orEmpty()
        } else {
            ""
        }
        val goalGateActive = initialCapabilities.goalMode && goalToolsEnabled && !rewriteReply && !compactOnly
        val goalGate = io.github.mangi.eta.agent.tool.GoalGate(
            active = goalGateActive,
            established = initialCapabilities.goalEstablished,
        )
        // 目录侧判据：目标没建立时只下发工作流工具（见 initialTools 处的注释）。
        fun goalBootstrapActive(): Boolean = goalGateActive && !goalGate.isReleased
        // 对齐 Nexo 的 workflow 工具层：GOAL 模式还没建目标时，目录里**只暴露 update_goal**。
        // 之前只是「拒绝其它工具」，模型仍然看得见满屏工具，会先去 tools_use_group 捞别的，
        // 把建目标这件事一直往后拖（2026-12-14 用户截图：先 tools_use_group → terminal 被拒 → tools_search）。
        // 目录级只留工作流工具，模型除了写目标无路可走。
        fun goalBootstrapTools(): JSONArray = JSONArray().also { AgentGoalToolCatalog.appendTo(it) }
        fun applyGoalBootstrap(tools: JSONArray): JSONArray =
            if (goalBootstrapActive()) goalBootstrapTools() else tools
        val initialTools = applyGoalBootstrap(toolsFor(initialCapabilities))
        val initialToolNames = toolNames(initialTools)
        val messages = AgentPromptBuilder.buildInitialMessages(
            config,
            prompt,
            images,
            history,
            skillContext,
            memoryContext,
            rootAvailable = initialCapabilities.rootAvailable,
            roleplayContext = roleplayContext,
            executionContext = executionContext,
            virtualScreenEnabled = initialCapabilities.virtualScreenEnabled,
            virtualScreenFallbackEnabled = initialCapabilities.virtualScreenFallbackEnabled,
            customization = customization,
            planMode = initialCapabilities.planMode,
            goalMode = initialCapabilities.goalMode,
            jailbreak = jailbreak,
            expert = activeExpert,
            toolGroupLoading = groupLoadingEnabled,
            groupIndex = groupIndex,
            availableToolNames = initialToolNames,
            extraSystemContext = extraSystemContext,
            goalContext = goalContextText,
        )
        if (rewriteReply) {
            messages.put(messages.length() - 1, AgentConversationCodec.userTextMessage(
                "请只改写下面这条角色回复，保持已有事实与实际工具结果，以当前角色设定改善表达。" +
                    "这不是重新执行任务；不得调用任何工具、重读设备、更新记忆或编造缺失证据。只输出替代正文。\n" +
                    "<reply_to_rewrite>\n$prompt\n</reply_to_rewrite>",
            ))
        } else if (!compactOnly) {
            messages.getJSONObject(messages.length() - 1).put("_eta_message_id", initialUserMessageId)
            AssistantScreenContextProjection.attach(messages.getJSONObject(messages.length() - 1), assistantScreenContext)
        }
        if (!compactOnly && config.providerType == ProviderTypes.GEMINI) {
            GeminiEphemeralState.markRunStart(messages.getJSONObject(messages.length() - 1))
        }
        if (compactOnly) messages.remove(messages.length() - 1)
        val transcript = JSONArray()
        // 旧 history 中的无效消息可能在组装时被跳过，系统边界不能由 history 条数倒推。
        val systemCount = AgentPromptBuilder.buildSystemMessages(
            config, skillContext, memoryContext, initialCapabilities.rootAvailable, roleplayContext, executionContext, initialCapabilities.virtualScreenEnabled, initialCapabilities.virtualScreenFallbackEnabled, customization, initialCapabilities.planMode, initialCapabilities.goalMode, jailbreak, activeExpert, groupLoadingEnabled, groupIndex, initialToolNames, extraSystemContext, goalContextText,
        ).length()
        val tools = initialTools
        // 只在请求侧丢最老轮次：数据库与界面一条不删；系统提示、记忆与当前输入永不裁。
        val trimOutcome = if (rewriteReply || compactOnly) AgentHistoryTrimmer.Outcome() else
            AgentHistoryTrimmer.trimInPlace(
                messages = messages,
                systemCount = systemCount,
                contextWindow = config.knownContextWindow,
                reservedTokens = AgentHistoryTrimmer.estimateTokens(tools.toString()),
            )
        if (trimOutcome.omittedMessages > 0) {
            onEvent(AgentEvent.HistoryTrimmed(trimOutcome.omittedMessages, trimOutcome.omittedUserRounds))
        }
        onEvent(
            AgentEvent.RunStarted(
                initialImages = images.size,
                initialImageBytes = images.sumOf { it.bytes },
                toolCount = tools.length(),
                terminalTools = config.terminalTools
            )
        )
        // 工具目录与系统提示都是请求前缀，按轮重算会让一次瞬时状态抖动废掉整段缓存。
        // Root 授权真正变化时整体重建；其余能力只增不减：短暂不可用的工具仍保留，执行时自行报告错误码。
        var promptRootAvailable = initialCapabilities.rootAvailable
        var publishedTools = tools
        var promptVirtualScreenEnabled = initialCapabilities.virtualScreenEnabled
        var promptVirtualScreenFallbackEnabled = initialCapabilities.virtualScreenFallbackEnabled
        // 执行侧白名单判定与本轮目录共用同一份能力快照：toolsForRound 取快照时
        // 同步刷新，执行时不再单独调 capabilitiesProvider()（每轮一次快照的
        // 不变量有单测锁定，多取一次还会让目录与执行判定看到不同开关状态）。
        var roundRuntimeInspectorEnabled = initialCapabilities.runtimeInspectorEnabled
        fun toolsForRound(): JSONArray {
            val capabilities = capabilitiesProvider()
            roundRuntimeInspectorEnabled = capabilities.runtimeInspectorEnabled
            // 目标刚被收下：目录要从「只有 update_goal」恢复成完整目录，否则这一轮
            // 模型拿到目标后仍然只有工作流工具可用，等于把任务卡死在建目标这一步。
            if (!goalBootstrapActive() && toolNames(publishedTools) == setOf(GoalModePolicy.GOAL_TOOL_NAME)) {
                publishedTools = toolsFor(capabilities)
                return publishedTools
            }
            if (capabilities.rootAvailable != promptRootAvailable ||
                capabilities.virtualScreenEnabled != promptVirtualScreenEnabled ||
                capabilities.virtualScreenFallbackEnabled != promptVirtualScreenFallbackEnabled) {
                val nextTools = toolsFor(capabilities)
                // 重建时技能索引判据要跟「这一轮下发的目录」走：Root 授权变化可能让
                // skills_read 一起进出目录，拿首轮的名字集合会把索引和目录重新拆开。
                val systemMessages = AgentPromptBuilder.buildSystemMessages(
                    config, skillContext, memoryContext, capabilities.rootAvailable, roleplayContext, executionContext, capabilities.virtualScreenEnabled, capabilities.virtualScreenFallbackEnabled, customization, capabilities.planMode, capabilities.goalMode, jailbreak, activeExpert, groupLoadingEnabled, groupIndex, toolNames(nextTools), extraSystemContext, goalContextText,
                )
                for (index in 0 until systemMessages.length()) {
                    messages.put(index, systemMessages.getJSONObject(index))
                }
                promptRootAvailable = capabilities.rootAvailable
                promptVirtualScreenEnabled = capabilities.virtualScreenEnabled
                promptVirtualScreenFallbackEnabled = capabilities.virtualScreenFallbackEnabled
                publishedTools = nextTools
                return applyGoalBootstrap(publishedTools)
            }
            val published = toolNames(publishedTools)
            val added = toolsFor(capabilities).let { fresh ->
                (0 until fresh.length()).map(fresh::getJSONObject).filter { toolName(it) !in published }
            }
            if (added.isNotEmpty()) {
                publishedTools = JSONArray(publishedTools.toString()).also { merged -> added.forEach(merged::put) }
            }
            return applyGoalBootstrap(publishedTools)
        }
        // 计划闸门：Plan 模式下，本轮提交计划清单之前不许动副作用工具。
        // 只在「plan 模式 + 主会话 + 正常对话」时生效；重写回复、压缩、子代理都不参与。
        // 它不裁剪工具目录——工具照常声明，只是把「先计划」从口头约定变成确定性行为。
        val planGateActive = initialCapabilities.planMode && planToolsEnabled && !rewriteReply && !compactOnly
        val planGate = io.github.mangi.eta.agent.tool.PlanGate(
            active = planGateActive,
            approvalRequired = planGateActive && planApprovalRequester != null,
        )
        // 运行中用户补发指令＝新的一轮：重新武装闸门。
        // 以前闸门一个 run 只武装一次，第二轮起的插话都会绕过「先计划」直接动手，
        // 表现就是「开着 Plan 模式，多轮对话后不生效」。
        //
        // 2026-11-20 用户反馈「任务待办列表没有显示」：这里原来还会下发
        // AgentEvent.PlanUpdated("") 把面板清空——执行阶段每插一句话，
        // 用户正在看的执行清单就被抹掉，模型不重新交清单就一直空着。
        // 闸门重新武装是安全语义（副作用工具仍要等新清单），保留；
        // 清 UI 是纯装饰，删掉：面板上的旧清单等新一轮 update_plan 自然替换，
        // 新 run 的清空仍由 launchConversationRun 的 planSteps = emptyList() 负责。
        fun armPlanForNewUserTurn() {
            planGate.armForNewUserTurn()
        }
        val loop = AgentLoop(
            transcript = transcript,
            systemCount = systemCount,
            operationId = operationId,
            onContextSnapshot = if (rewriteReply) ({ _ -> }) else onContextSnapshot,
            onTranscript = onTranscript,
            sessionId = sessionId,
            conversationKey = conversationKey,
            config = config,
            messages = messages,
            tools = tools,
            provider = provider,
            toolExecutor = ToolExecutor { call ->
                if (call.name == PlanModePolicy.PLAN_TOOL_NAME) {
                    // 两道门：① 子代理/复盘不得覆盖主会话面板；② 本 run 压根没开计划模式。
                    // ② 是 2026-11-22 补的：工具目录已经不再声明 update_plan，但模型可能凭历史
                    // 记忆或 MCP 同名工具硬调，这里必须同样拒绝，否则非计划会话仍会冒出计划面板。
                    if (!planToolsEnabled) {
                        ToolResult(
                            AgentToolErrorEnvelope.json(
                                "PLAN_TOOL_DISABLED", "计划清单只由主会话维护，本次调用未生效。",
                            ),
                        )
                    } else if (!initialCapabilities.planMode) {
                        ToolResult(
                            AgentToolErrorEnvelope.json(
                                "PLAN_MODE_OFF",
                                if (initialCapabilities.goalMode) {
                                    "本次运行是目标模式，${PlanModePolicy.PLAN_TOOL_NAME} 未执行；" +
                                        "改用 ${GoalModePolicy.GOAL_TOOL_NAME} 提交目标、验收条件与步骤，" +
                                        "不要再调 ${PlanModePolicy.PLAN_TOOL_NAME}。"
                                } else if (goalToolsEnabled) {
                                    "本次运行未启用计划模式，${PlanModePolicy.PLAN_TOOL_NAME} 未执行；" +
                                        "直接按用户要求推进任务，不要输出计划清单；" +
                                        "如确需长程目标清单，可用目录里声明的 ${GoalModePolicy.GOAL_TOOL_NAME}。"
                                } else {
                                    "本次运行未启用计划模式，${PlanModePolicy.PLAN_TOOL_NAME} 未执行；" +
                                        "直接按用户要求推进任务，不要输出计划清单，也不要用文字代替清单。"
                                },
                            ),
                        )
                    } else {
                        val published = publishPlan(call, onEvent)
                        // 只有真的收下计划才算提交；参数不合法要让模型继续被挡，先修好清单。
                        val publishedJson = runCatching { JSONObject(published.content) }.getOrNull()
                        val accepted = publishedJson?.optBoolean("ok") == true
                        if (!accepted || publishedJson == null) {
                            published
                        } else {
                            planGate.onPlanAccepted()
                            val requester = planApprovalRequester
                            if (requester == null || !planGate.awaitingApproval) {
                                // 未开批准模式（或本轮已批准后的状态回写）：交清单即执行。
                                ToolResult(
                                    publishedJson.put("approved", true).toString(),
                                    published.images,
                                    published.sensitive,
                                    published.command,
                                )
                            } else {
                                val stepsJson = publishedJson.optJSONArray("steps")?.toString().orEmpty()
                                if (!planGate.needsApproval(stepsJson)) {
                                    // 同一份清单已问过且未获批准：不重复刷卡，明确告诉模型在等什么。
                                    ToolResult(
                                        publishedJson
                                            .put("approved", false)
                                            .put(
                                                "message",
                                                "计划已提交但尚未获用户批准（同一份清单已发过确认卡）。" +
                                                    "不要执行副作用动作，不要原样重交；等用户确认，或修改清单后重新提交。",
                                            )
                                            .toString(),
                                        published.images,
                                        published.sensitive,
                                        published.command,
                                    )
                                } else {
                                    planGate.markApprovalRequested(stepsJson)
                                    // 阻塞等用户在确认卡上选择（现有 ask 通道）；等待期间
                                    // 副作用工具仍被闸门挡住，只读工具不受影响。
                                    when (val outcome = requester(stepsJson)) {
                                        PlanApprovalOutcome.Approved -> {
                                            planGate.onPlanApproved()
                                            ToolResult(
                                                publishedJson
                                                    .put("approved", true)
                                                    .put("message", "用户已确认执行。按计划清单逐项推进并回写状态。")
                                                    .toString(),
                                                published.images,
                                                published.sensitive,
                                                published.command,
                                            )
                                        }
                                        is PlanApprovalOutcome.Revise -> ToolResult(
                                            publishedJson
                                                .put("approved", false)
                                                .put(
                                                    "message",
                                                    "用户要求修改计划，尚未批准执行。反馈：" + outcome.feedback +
                                                        "。按反馈修改清单后用 update_plan 重新提交，批准前不要执行副作用动作。",
                                                )
                                                .toString(),
                                            published.images,
                                            published.sensitive,
                                            published.command,
                                        )
                                        is PlanApprovalOutcome.Unavailable -> ToolResult(
                                            publishedJson
                                                .put("approved", false)
                                                .put(
                                                    "message",
                                                    "计划尚未获用户批准（" + outcome.reason + "）。" +
                                                        "不要执行副作用动作，不要重复提交同一份清单刷卡；" +
                                                        "可继续只读查询，或停下说明在等用户确认。",
                                                )
                                                .toString(),
                                            published.images,
                                            published.sensitive,
                                            published.command,
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else if (call.name == GoalModePolicy.GOAL_TOOL_NAME) {
                    // 与 update_plan 同两道门，但各自独立判定：目标模式不参与计划闸门，
                    // 所以这里不能借用 planGate 的 accepted 语义，只做「谁有权写这块面板」的校验。
                    if (!goalToolsEnabled) {
                        ToolResult(
                            AgentToolErrorEnvelope.json(
                                GoalModePolicy.CODE_GOAL_TOOL_DISABLED,
                                GoalModePolicy.goalToolDisabledMessage(),
                            ),
                        )
                    } else if (initialCapabilities.planMode && !initialCapabilities.goalMode) {
                        // 目录侧本就不声明 update_goal（计划/目标互斥），这里是硬调的兜底：
                        // 与 update_plan 的 PLAN_MODE_OFF 对称，指路回计划工具。
                        ToolResult(
                            AgentToolErrorEnvelope.json(
                                GoalModePolicy.CODE_GOAL_MODE_OFF,
                                "本次运行是计划模式，${GoalModePolicy.GOAL_TOOL_NAME} 未执行；" +
                                    "改用 ${PlanModePolicy.PLAN_TOOL_NAME} 提交完整计划清单并回写状态，" +
                                    "不要再调 ${GoalModePolicy.GOAL_TOOL_NAME}。",
                            ),
                        )
                    } else {
                        // 普通模式下模型也可能自己建目标（对齐 Nexo 的 goal_manage(create)）：
                        // 这里放行，并在事件里标 escalate，由界面把会话切到目标模式。
                        val published = publishGoal(call, onEvent, escalateToGoal = !initialCapabilities.goalMode)
                        // 只有真收下（goal 与 criteria 都合法）才放闸；参数不合法要继续挡，
                        // 否则模型会拿一个半成品目标换到全量工具权限。
                        val accepted = runCatching { JSONObject(published.content) }
                            .getOrNull()?.optBoolean("ok") == true
                        if (accepted) goalGate.onGoalAccepted()
                        published
                    }
                } else if (!goalGate.allowsTool(call.name)) {
                    // 目标模式首步：先把终点钉住，别先动手（与计划闸门同一个思路）。
                    ToolResult(
                        AgentToolErrorEnvelope.json(
                            GoalModePolicy.CODE_GOAL_REQUIRED_FIRST,
                            GoalModePolicy.goalRequiredFirstMessage(call.name),
                        ),
                    )
                } else if (!planGate.allowsTool(call.name)) {
                    // Plan 模式首步：先给清单，别先动手；清单已交但未批准时换批准文案，
                    // 否则模型会以为清单没交成、反复重交刷确认卡。
                    ToolResult(
                        if (planGate.awaitingApproval) {
                            AgentToolErrorEnvelope.json(
                                PlanModePolicy.CODE_PLAN_AWAITING_APPROVAL,
                                PlanModePolicy.planAwaitingApprovalMessage(call.name),
                            )
                        } else {
                            AgentToolErrorEnvelope.json(
                                PlanModePolicy.CODE_PLAN_REQUIRED_FIRST,
                                PlanModePolicy.planRequiredFirstMessage(call.name),
                            )
                        },
                    )
                } else if (activeExpert != null && activeExpert.restrictsTools &&
                    call.name == AgentExpertToolCatalog.TOOL_NAME &&
                    runCatching { JSONObject(call.argumentsJson).optString("action") }.getOrDefault("") != "list"
                ) {
                    // 受限专家防自我提权：除 action=list 外一律拒绝创建/修改/召唤/删除专家，
                    // 改专家定义是用户权限，模型不得借 expert_manage 绕开自身工具边界。
                    ToolResult(AgentToolErrorEnvelope.json(
                        "TOOL_NOT_ALLOWED_BY_EXPERT",
                        "受限专家不得创建、修改、召唤或删除专家（防自我提权）；如需调整请用户手动操作",
                    ))
                } else if (activeExpert != null && !activeExpert.toolAllowed(call.name)) {
                    ToolResult(AgentToolErrorEnvelope.json(
                        "TOOL_NOT_ALLOWED_BY_EXPERT",
                        "该工具不在当前专家的工具集内，未执行；要放宽请改专家定义或取消召唤",
                    ))
                } else if (!toolPolicy.allows(
                        call.name,
                        roundRuntimeInspectorEnabled,
                    ) && !isOpenedMcpTool(call.name)) {
                    ToolResult(AgentToolErrorEnvelope.json(
                        "TOOL_NOT_ALLOWED_BY_POLICY", "该工具不在本次工具白名单中，未执行",
                    ))
                } else if (restrictedToolNames != null && call.name !in restrictedToolNames) {
                    ToolResult(AgentToolErrorEnvelope.json("REVIEW_TOOL_DENIED", "此工具不属于自动复盘能力"))
                } else {
                    val unavailable = AgentToolRequirements.find(call.name)
                        ?.let { capabilitiesProvider().unavailableCode(call.name) }
                    if (unavailable == null) {
                        toolExecutor.execute(call)
                    } else {
                        ToolResult(
                            AgentToolErrorEnvelope.json(
                                unavailable, "该工具当前不可用（$unavailable），本次未执行",
                            ),
                        )
                    }
                }
            },
            runController = runController,
            traceFormatter = traceFormatter,
            onEvent = onEvent,
            purpose = if (rewriteReply) ProviderRequestPurpose.REPLY_REWRITE else ProviderRequestPurpose.CHAT,
            roleplayContext = roleplayContext,
            initialSupplementIndex = initialSupplementIndex,
            onUserTurnAppended = ::armPlanForNewUserTurn,
            spillToolResult = toolResultSpill,
            remoteToolNames = remoteToolNames,
            expertAllowed = activeExpert?.let { expert -> { name: String -> expert.toolAllowed(name) } },
            groupSession = groupSession,
            deferredSchemas = deferredSchemas,
            toolSearchCorpus = toolSearchCorpus,
            disabledToolNames = disabledToolsForRun,
            // 窄放行开关与其它正式配置同一纪律：每次 run 读一次，轮内改动不参与本轮裁决。
            toolSearchNarrowToHits = toolSearchNarrowToHits,
            toolsForRound = ::toolsForRound,
        )
        val result = try {
            if (compactOnly) loop.compactOnly() else loop.run()
        } catch (throwable: Throwable) {
            throw AgentModelExecutionException(
                cause = throwable,
                contextSnapshot = if (rewriteReply) null else loop.contextSnapshot(),
                reasoningContent = loop.reasoningSnapshot(),
                transcript = AgentToolBatchRecovery.completeInterrupted(AgentConversationCodec.transcript(
                    transcript,
                    0,
                    loop.sensitiveToolCallIdsSnapshot(),
                )),
            )
        }
        return ModelResponse.Text(
            content = result.content,
            contextSnapshot = if (rewriteReply) null else loop.contextSnapshot(),
            reasoningContent = result.reasoningContent,
            transcript = AgentConversationCodec.transcript(
                transcript,
                0,
                result.sensitiveToolCallIds,
            ),
        )
    }

    private fun toolName(tool: JSONObject): String? = tool.optJSONObject("function")?.optString("name")

    /**
     * 专家工具集过滤。
     *
     * 白名单非空（且不只是 `*`）时只保留白名单；黑名单永远优先。
     * 与执行侧的 [io.github.mangi.eta.agent.expert.Expert.toolAllowed] 共用同一语义。
     */
    private fun expertFilterTools(
        expert: io.github.mangi.eta.agent.expert.Expert,
        tools: JSONArray,
    ): JSONArray {
        if (!expert.restrictsTools && expert.disallowedTools.isEmpty()) return tools
        return JSONArray().also { kept ->
            for (index in 0 until tools.length()) {
                val schema = tools.optJSONObject(index) ?: continue
                val name = schema.optJSONObject("function")?.optString("name").orEmpty()
                if (expert.toolAllowed(name)) kept.put(schema)
            }
        }
    }

    /**
     * `update_plan` 的执行体：只做校验、归一与广播，不落库。
     *
     * 落库由界面进程统一负责（[AgentEvent.PlanUpdated] → 会话状态 → 会话行），
     * Runtime 不碰 Room，避免两个进程抢同一份数据库。
     */
    private fun publishPlan(call: ToolCall, onEvent: (AgentEvent) -> Unit): ToolResult {
        val root = runCatching { JSONObject(call.argumentsJson) }.getOrNull()
        if (root == null) {
            return ToolResult(
                AgentToolErrorEnvelope.json("PLAN_ARGS_INVALID", "计划参数不是合法 JSON，计划未更新"),
            )
        }
        val steps = root.optJSONArray("steps")
            ?: root.optJSONObject("plan")?.optJSONArray("steps")
            ?: root.optJSONArray("plan")
        if (steps == null) {
            return ToolResult(
                AgentToolErrorEnvelope.json("PLAN_STEPS_MISSING", "缺少 steps 数组，计划未更新"),
            )
        }
        // 去重 + 40 步封顶 + 状态归一（五态）；截断/合并量必须回告，不能静默丢步。
        val result = PlanListNormalizer.normalize(
            array = steps,
            maxItems = PlanModePolicy.MAX_PLAN_STEPS,
            maxTextChars = MAX_PLAN_STEP_CHARS,
            textKeys = listOf("text", "step"),
        )
        val normalized = result.items
        if (normalized.length() == 0) {
            return ToolResult(
                AgentToolErrorEnvelope.json("PLAN_STEPS_EMPTY", "计划步骤为空，计划未更新"),
            )
        }
        val payload = normalized.toString()
        onEvent(AgentEvent.PlanUpdated(payload))
        return ToolResult(
            JSONObject().put("ok", true).put("count", normalized.length())
                .put("submitted_count", result.submitted)
                .put("truncated_count", result.truncated)
                .put("duplicate_count", result.duplicatesDropped)
                .put("steps", normalized)
                .put(
                    "message",
                    "计划已更新并显示在会话框上方；按计划清单继续推进。" +
                        (result.notice?.let { "注意：$it。" } ?: ""),
                )
                .toString(),
        )
    }

    /**
     * `update_goal` 的执行体：与 [publishPlan] 同构，只校验、归一与广播，不落库。
     *
     * 与计划的差别只有两处，都是目标模式自己的语义：
     * 1. `goal` 是必填的一句话终点，缺了就整条拒绝——没有目标的「目标清单」等于普通待办；
     * 2. `steps` 可以缺席（只改目标不改步骤），缺席时下发空清单由界面按「尚未拆步」展示。
     */
    private fun publishGoal(
        call: ToolCall,
        onEvent: (AgentEvent) -> Unit,
        /** 本 run 原本不是目标模式：事件落地后由界面升级会话模式。 */
        escalateToGoal: Boolean = false,
    ): ToolResult {
        val root = runCatching { JSONObject(call.argumentsJson) }.getOrNull()
        if (root == null) {
            return ToolResult(
                AgentToolErrorEnvelope.json("GOAL_ARGS_INVALID", "目标参数不是合法 JSON，目标未更新"),
            )
        }
        val goal = root.optString("goal")
            .ifBlank { root.optString("text") }
            .trim()
            .take(GoalModePolicy.MAX_GOAL_TEXT_CHARS)
        if (goal.isEmpty()) {
            return ToolResult(
                AgentToolErrorEnvelope.json(
                    "GOAL_TEXT_MISSING",
                    "缺少 goal（一句话写清最终交付结果与验收标准），目标未更新",
                ),
            )
        }
        val steps = root.optJSONArray("steps") ?: root.optJSONObject("goal")?.optJSONArray("steps")
        // 与计划清单同一归一口径：去重、封顶、状态归一，丢弃量回告模型。
        val stepsResult = PlanListNormalizer.normalize(
            array = steps,
            maxItems = GoalModePolicy.MAX_GOAL_STEPS,
            maxTextChars = MAX_PLAN_STEP_CHARS,
            textKeys = listOf("text", "step"),
        )
        val normalized = stepsResult.items
        val payload = normalized.toString()
        // 验收条件与步骤同构：文本 + 可选状态。用户手填时状态留空＝尚未验收，
        // 模型回写时必须原样带回已完成的条目标记，否则一次更新会把验收进度清零。
        // 对齐 Nexo：每次建/改目标都必须连验收条件一起提交（没有判据的目标不允许存在），
        // 所以这里不再有「没带就保留旧值」的分支——少了 criteria 直接在上面判空里拒绝。
        val criteriaArray = root.optJSONArray("criteria")
        val criteriaResult = PlanListNormalizer.normalize(
            array = criteriaArray,
            maxItems = GoalModePolicy.MAX_GOAL_CRITERIA,
            maxTextChars = GoalModePolicy.MAX_GOAL_CRITERION_CHARS,
            textKeys = listOf("text", "criterion"),
        )
        val criteria = criteriaResult.items
        // 对齐 Nexo 的 goal_manage(create)：建/更新目标必须同时给出验收条件，
        // 否则「完成」没有可核对的判据，模型很容易把「做了一部分」当成做完。
        if (criteria.length() == 0) {
            return ToolResult(
                AgentToolErrorEnvelope.json(
                    GoalModePolicy.CODE_GOAL_CRITERIA_REQUIRED,
                    GoalModePolicy.goalCriteriaRequiredMessage(),
                ),
            )
        }
        onEvent(
            AgentEvent.GoalUpdated(
                goal = goal,
                stepsJson = payload,
                criteriaJson = criteria.toString(),
                escalateToGoal = escalateToGoal,
            ),
        )
        val notices = listOfNotNull(
            stepsResult.notice?.let { "步骤：$it" },
            criteriaResult.notice?.let { "验收条件：$it" },
        )
        return ToolResult(
            JSONObject().put("ok", true).put("goal", goal).put("count", normalized.length())
                .put("steps", normalized)
                .put("criteria", criteria)
                .put("truncated_count", stepsResult.truncated + criteriaResult.truncated)
                .put("duplicate_count", stepsResult.duplicatesDropped + criteriaResult.duplicatesDropped)
                .put(
                    "message",
                    "目标已更新并显示在会话框上方；按目标与验收条件继续推进。" +
                        if (notices.isEmpty()) "" else "注意：" + notices.joinToString("；") + "。",
                )
                .toString(),
        )
    }

    private fun toolNames(tools: JSONArray): Set<String> =
        (0 until tools.length()).mapNotNullTo(mutableSetOf()) { toolName(tools.getJSONObject(it)) }

    private fun ModelConfig.validate() {
        require(baseUrl.isNotBlank()) { "请先配置 API 地址" }
        when {
            ProviderAuthModes.isBorrowedVendor(authMode) -> Unit
            authMode == ProviderAuthModes.API_KEY -> require(
                apiKey.isNotBlank(),
            ) { "请先配置 API Key（本地地址可留空）" }
            ProviderAuthModes.isOAuth(authMode) -> {
                require(providerId.isNotBlank()) { "账号登录缺少服务商标识，请重新选择服务商" }
                require(apiKey.isEmpty()) { "账号登录配置不能包含 API Key" }
            }
            else -> error("不支持的服务商认证方式")
        }
        require(model.isNotBlank()) { "请先配置模型名" }
        require(
            reasoningCapabilities?.mandatory != true ||
                effectiveReasoningEffort != ReasoningEffort.OFF
        ) { "当前模型强制启用思考，不能选择 Off 或禁用思考权限" }
        if (extraBodyJson.isNotBlank()) {
            runCatching { JSONObject(extraBodyJson) }
                .getOrElse { throwable ->
                    error("额外请求体 JSON 无效：${throwable.message ?: throwable.javaClass.simpleName}")
                }
        }
    }

    fun buildUserHistoryMessage(
        text: String,
        images: List<ModelImage>,
    ): ConversationMessage =
        AgentConversationCodec.durableMessage(AgentConversationCodec.userMessage(text, images))

    internal fun summarizeOpenUriArguments(argumentsJson: String): String =
        traceFormatter.summarizeOpenUriArguments(argumentsJson)

    internal fun summarizeBrowserToolArguments(argumentsJson: String): String =
        traceFormatter.summarizeBrowserArguments(argumentsJson)

    internal fun summarizeToolResult(toolName: String, result: ToolResult): String =
        traceFormatter.summarizeResult(toolName, result)

    @Serializable
    data class ModelConfig(
        val providerId: String = "",
        val providerName: String = "",
        val providerType: String = ProviderTypes.OPENAI_COMPATIBLE,
        val providerSourceType: String = "",
        val baseUrl: String,
        val apiKey: String,
        val model: String,
        val modelDisplayName: String = "",
        val contextWindow: Int? = null,
        /** 本轮最大输出 token 上限（用户覆写优先，回落目录值）；null 表示不主动下发。 */
        val maxOutputTokens: Int? = null,
        /** 当前模型是否能接收图片输入；空 UI 树时据此决定是否自动附图兜底。 */
        val supportsImageInput: Boolean = true,
        val systemPrompt: String,
        val anthropicVersion: String = AnthropicProviderSetting.DEFAULT_ANTHROPIC_VERSION,
        val openAiEndpointMode: String = OpenAiEndpointMode.CHAT_COMPLETIONS,
        val hostedWebSearchEnabled: Boolean = false,
        val supportsSearchSuggestions: Boolean = false,
        val terminalTools: Boolean = false,
        val browserTools: Boolean = true,
        val deviceDirectTools: Boolean = true,
        val deviceSensitiveReadTools: Boolean = false,
        val deviceSensitiveActionTools: Boolean = false,
        val thinkingEnabled: Boolean = false,
        val reasoningEffort: ReasoningEffort? = null,
        val reasoningCapabilities: ModelReasoningCapabilities? = null,
        val extraBodyJson: String = "",
        val customHeaders: List<CustomHeader> = emptyList(),
        val customBody: List<CustomBody> = emptyList(),
        val autoCompactionEnabled: Boolean = Prefs.Keys.BOOLEAN_DEFAULTS.getValue(Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED),
        /** 自动压缩触发阈值（窗口占用百分比，0 = 关闭）；手动压缩不受它影响。 */
        val autoCompactionTriggerPercent: Int = Prefs.autoCompactionTriggerPercent(),
        val subagentTools: Boolean = Prefs.Keys.BOOLEAN_DEFAULTS.getValue(Prefs.Keys.AGENT_SUBAGENT_ENABLED),
        val authMode: String = ProviderAuthModes.API_KEY,
    ) {
        val usesHostedWebSearch: Boolean
            get() = hostedWebSearchEnabled && when (providerType) {
                ProviderTypes.OPENAI_COMPATIBLE -> openAiEndpointMode == OpenAiEndpointMode.RESPONSES
                ProviderTypes.GEMINI -> supportsSearchSuggestions && GeminiModelCapabilities.supportsHostedSearch(model)
                else -> false
            }

        val hostedWebSearchToolName: String
            get() = if (providerType == ProviderTypes.GEMINI) "google_search" else "web_search"

        val effectiveReasoningEffort: ReasoningEffort
            get() = reasoningEffort ?: ReasoningEffort.fromLegacy(thinkingEnabled)

        /** 未知窗口不阻断对话：只关闭依赖窗口的自动压缩，手动压缩与服务商溢出错误照常可用。 */
        val knownContextWindow: Int?
            get() = contextWindow?.takeIf { it > 0 }

        val knownMaxOutputTokens: Int?
            get() = maxOutputTokens?.takeIf { it > 0 }

        /**
         * 自动压缩实际触发比例（0.0 = 不自动压缩）。
         *
         * 阈值为唯一事实源：1..95 才换算成比例，0 就是关闭。
         * 不再「0 时按布尔开关兜回 85%」——那会让用户选「关闭」后被老默认值偷偷压一次；
         * 存量配置的迁移在 [Prefs.autoCompactionTriggerPercent] 里一次做完（旧 true→85、旧 false→0）。
         * 布尔开关仍是运行时授权位：它关着就不压，哪怕阈值给了正数。
         */
        val autoCompactionTriggerRatio: Double
            get() = if (autoCompactionEnabled && autoCompactionTriggerPercent in 1..Prefs.Keys.AUTO_COMPACTION_TRIGGER_PERCENT_MAX) {
                autoCompactionTriggerPercent / 100.0
            } else 0.0
    }

    @Serializable
    data class ConversationMessage(
        val role: String,
        val content: String = "",
        val contentJson: String = "",
        val toolCallId: String = "",
        val reasoningContent: String = "",
        val toolCallsJson: String = "",
        val contextSummary: Boolean = false,
        val compactedUserTurns: Int = 0,
        val summaryThroughUserTurn: Int = 0,
        val messageId: String = "",
        val compactionArchiveId: String = "",
    )

    fun interface ToolExecutor {
        fun execute(toolCall: ToolCall): ToolResult
    }

    data class ToolCall(
        val id: String,
        val name: String,
        val argumentsJson: String,
        val round: Int = 1,
        // 解码前封装参数的类型，用于失败诊断，不随历史消息或工具参数发送。
        val forwardedInputKind: String? = null,
    )

    data class ToolResult(
        val content: String,
        val images: List<ModelImage> = emptyList(),
        /**
         * 敏感结果仍会供当前 Agent loop 使用，但工具参数与原始结果不会进入持久会话。
         * 最终 assistant 自己组织的答复不受此标记影响。
         */
        val sensitive: Boolean = false,
        val command: String? = null,
    )

    /** 图片引用：入口侧可为本地 URI/路径，进入模型协议前必须解析为远程 URL 或 data URL。 */
    data class ModelImage(
        val reference: String,
        val mimeType: String,
        val bytes: Int,
        val width: Int? = null,
        val height: Int? = null,
        val source: String = "unknown",
        /** 截图已具有可上传编码，跨进程物化时保留字节，不走附件转码。 */
        val preserveOriginal: Boolean = false,
    )

    sealed interface ModelResponse {
        data class Text(
            val content: String,
            val reasoningContent: String = "",
            val transcript: List<ConversationMessage> = emptyList(),
            val contextSnapshot: AgentContextSnapshot? = null,
        ) : ModelResponse
    }

}

internal class AgentModelExecutionException(
    cause: Throwable,
    val reasoningContent: String,
    val transcript: List<AgentModelClient.ConversationMessage>,
    val contextSnapshot: AgentContextSnapshot? = null,
) : RuntimeException(cause.message ?: cause.safeLogType(), cause), StableLogType {

    /** R8 会重命名类名，日志类型走固定 token，避免线上出现 `type=sp`。 */
    override val stableLogType: String get() = "AgentModelExecutionException"
}
