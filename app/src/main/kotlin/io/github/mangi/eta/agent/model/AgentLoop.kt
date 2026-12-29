package io.github.mangi.eta.agent.model

import android.os.SystemClock

import io.github.mangi.eta.agent.runtime.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.agent.roleplay.RoleplayRunContext
import io.github.mangi.eta.agent.subagent.AgentSubagentToolCatalog
import io.github.mangi.eta.core.EtaTrace
import io.github.mangi.eta.core.safeLogType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * 单次 Agent run 的纯编排循环。
 *
 * 一次 assistant 响应及其完整工具批次构成一个 turn；
 * steering 只在 turn 结束后注入，不能用取消网络或关闭工具资源来模拟。循环不设置本地轮次上限，
 * 由模型自然结束、取消或错误终止。
 */
internal class AgentLoop(
    private val config: AgentModelClient.ModelConfig,
    private val messages: JSONArray,
    private val tools: JSONArray,
    private val provider: AgentProviderClient,
    private val toolExecutor: AgentModelClient.ToolExecutor,
    private val runController: AgentRunController,
    private val traceFormatter: AgentTraceFormatter,
    private val onEvent: (AgentEvent) -> Unit,
    private val toolsForRound: (() -> JSONArray)? = null,
    /** 远端（MCP）工具名：它们的参数 schema 属于第三方服务器，循环只转发不预检。 */
    private val remoteToolNames: Set<String> = emptySet(),
    /**
     * 按需加载的 run 级状态；null 表示本 run 走 `OFF` 档（全量声明，不解包）。
     *
     * 与 [deferredSchemas] 一起由 [AgentModelClient] 装配：前者决定「允许转发哪些真名」，
     * 后者给内层真名提供参数 schema。
     */
    private val groupSession: AgentToolGroupSession? = null,
    /** 被目录摘下的延迟工具参数 schema（工具名 → parameters）。 */
    private val deferredSchemas: Map<String, JSONObject> = emptyMap(),
    /** tools_search 语料：本轮目录裁剪后仍可搜索的延迟工具（见 [AgentToolSearch.Candidate]）。 */
    private val toolSearchCorpus: List<AgentToolSearch.Candidate> = emptyList(),
    /** 工具能力页关掉的工具名：转发时按同一个错误码拒绝，与 OFF 档直调口径一致。 */
    private val disabledToolNames: Set<String> = emptySet(),
    /**
     * `tools_search` 命中后是否只放行命中的工具而非整组。
     *
     * 由 [AgentModelClient] 从 `Prefs.toolSearchNarrowToHits()` 读一次传入（轮内不重读，
     * 与其它正式配置同一纪律）。默认 false = 整组解锁，即 expressive 语义。
     */
    private val toolSearchNarrowToHits: Boolean = false,
    /** 专家白名单裁剪判定：返回 false 的工具视为不在当前专家工具集内；null 表示无专家限制。 */
    private val expertAllowed: ((String) -> Boolean)? = null,
    private val modelRetry: AgentModelRetry = AgentModelRetry(),
    private val sessionId: String = java.util.UUID.randomUUID().toString(),
    /**
     * 并发闸门的会话键：同一对话的工具实例串行、跨对话按资源并行。
     * 默认沿用 [sessionId]（构造点不必逐个改），跨对话场景由上层显式传入。
     */
    private val conversationKey: String = sessionId,
    private val transcript: JSONArray = JSONArray(),
    private val systemCount: Int = 0,
    private val operationId: String = sessionId,
    private val onContextSnapshot: (AgentContextSnapshot) -> Unit = {},
    private val onTranscript: (List<AgentModelClient.ConversationMessage>) -> Unit = {},
    private val purpose: ProviderRequestPurpose = ProviderRequestPurpose.CHAT,
    private val roleplayContext: RoleplayRunContext? = null,
    /**
     * 超长工具结果的落盘钩子：返回全文的绝对路径；返回 null 表示本次未落盘（截断说明里就不给路径）。
     * 钩子自己负责「失败可见」（日志或错误码），循环不吞异常。
     */
    private val spillToolResult: ((toolName: String, toolCallId: String, content: String) -> String?)? = null,
    initialSupplementIndex: Int = 0,
    /** 用户补充指令被注入成新的一轮时回调：Plan 模式据此重新武装闸门并清空上一轮清单。 */
    private val onUserTurnAppended: (() -> Unit)? = null,
) {
    data class Result(
        val content: String,
        val reasoningContent: String,
        val sensitiveToolCallIds: Set<String>,
    )

    private data class ToolOutcome(
        val call: AgentModelClient.ToolCall,
        val result: AgentModelClient.ToolResult,
    )

    private var availableToolNames = emptySet<String>()
    private var toolCallValidator = AgentToolCallValidator(localToolsOnly(tools), deferredSchemas)
    private val accumulatedReasoning = StringBuilder()
    private val thinkingBlockStartMs = mutableMapOf<Pair<Int, Int>, Long>()
    private val sensitiveToolCallIds = linkedSetOf<String>()
    private val toolBatchLock = Any()
    private var pendingToolImageMessage: JSONObject? = null
    private var precedingTools: JSONArray? = null
    private val context = AgentContextSession(
        config, messages, systemCount, operationId, provider, runController,
        { sensitiveToolCallIds }, onEvent, onContextSnapshot, { transcript.length() },
        roleplay = roleplayContext != null,
        mainToolsProvider = { precedingTools ?: tools },
        mainSessionId = sessionId,
        messageProjector = { source -> roleplayContext?.projectMessages(source) ?: source },
        enableCacheReuse = true,
    )
    private var supplementIndex = initialSupplementIndex

    /** 重复失败熔断（轻量版）：同工具同参数同错误码连败 3 次注入换方法提示。 */
    private val failureCircuit = AgentToolFailureCircuit()

    /**
     * 每一轮定稿后的用量（每个 assistant 消息对应一轮请求）。
     *
     * 工具批次是这一轮响应之后才跑的，所以工具耗时只能在批次结束时再补发一次用量，
     * 覆盖到同一轮的消息上；这样「模型用时 / 工具调用用时 / TTFT」是同一轮口径，
     * 不会出现一个按条、一个按整轮累加的对不上。
     */
    private val usageByRound = HashMap<Int, AgentTokenUsage>()

    /** 本次 run 的用量累计：面板按「整轮任务」展示，所以各项都要跨请求累加。 */
    private class RunUsageTotals {
        var input = 0
        var output = 0
        var cached = 0
        var durationMs = 0L
        var firstTokenMs = 0L
        var requests = 0
        var toolMs = 0L
    }

    private val runTotals = RunUsageTotals()

    fun contextSnapshot(): AgentContextSnapshot? = context.snapshot()

    private fun appendMessage(message: JSONObject) {
        messages.put(message)
        transcript.put(message)
    }

    private var publishedTranscriptSize = 0

    private fun publishTranscript() {
        if (publishedTranscriptSize == transcript.length()) return
        onTranscript(AgentConversationCodec.transcript(transcript, 0, sensitiveToolCallIds))
        publishedTranscriptSize = transcript.length()
    }

    fun compactOnly(): Result {
        context.compact(force = true)
        return Result("", "", emptySet())
    }

    fun reasoningSnapshot(): String = accumulatedReasoning.toString().trim()

    fun sensitiveToolCallIdsSnapshot(): Set<String> = sensitiveToolCallIds.toSet()

    fun run(): Result {
        var round = 1

        while (true) {
            runController.throwIfCancelled()
            if (purpose.allowsTools) appendPendingSteeringMessage()

            // 带签名的工具链沿用发出调用时的请求前缀，工具链完成后再刷新目录。
            val roundTools = if (SignedToolContext.hasPendingResponse(messages)) {
                precedingTools ?: tools
            } else if (purpose.allowsTools) {
                toolsForRound?.invoke() ?: tools
            } else {
                JSONArray()
            }
            precedingTools = roundTools
            availableToolNames = (0 until roundTools.length()).mapNotNullTo(mutableSetOf()) { index ->
                roundTools.optJSONObject(index)?.optJSONObject("function")?.optString("name")
            }
            toolCallValidator = AgentToolCallValidator(localToolsOnly(roundTools), deferredSchemas)
            publishTranscript()
            if (purpose.allowsTools) context.compact()
            var roundInputTokens: Int? = null
            val reasoningLengthBeforeRound = accumulatedReasoning.length
            var overflowRecoveredThisRound = false
            val completedRound = try {
                var resolvedRound: AgentModelRetry.Result? = null
                while (resolvedRound == null) {
                    val requestMessages = AssistantScreenContextProjection.project(
                        roleplayContext?.projectMessages(messages) ?: messages,
                    )
                    var hostedToolStartedInAttempt = false
                    var emittedBlockInAttempt = false
                    try {
                        resolvedRound = modelRetry.complete(
                            initialRound = round,
                            initialRequest = ProviderRequest(config, requestMessages, roundTools, sessionId, purpose),
                            provider = provider,
                            controller = runController,
                            onEvent = { event ->
                                if (event is AgentEvent.RoundStarted) roundInputTokens = null
                                val forwarded = if (event is AgentEvent.UsageReceived) {
                                    accumulateRunTotals(event)
                                } else {
                                    event
                                }
                                if (forwarded is AgentEvent.UsageReceived) {
                                    synchronized(usageByRound) { usageByRound[forwarded.round] = forwarded.usage }
                                }
                                onEvent(forwarded)
                            },
                            onProviderEvent = { attemptRound, providerEvent ->
                                if (providerEvent is ProviderEvent.HostedToolStarted) {
                                    hostedToolStartedInAttempt = true
                                }
                                if (providerEvent is ProviderEvent.BlockStart ||
                                    (providerEvent is ProviderEvent.BlockDelta && providerEvent.delta.isNotEmpty())
                                ) {
                                    emittedBlockInAttempt = true
                                }
                                if (!purpose.allowsTools && (providerEvent is ProviderEvent.HostedToolStarted ||
                                        providerEvent is ProviderEvent.SearchSuggestions ||
                                        providerEvent is ProviderEvent.BlockStart && providerEvent.kind == AssistantBlockKind.TOOL_CALL)) {
                                    throw AgentModelFailure("REPLY_REWRITE_TOOL_CALL", false, "改写回复时模型请求了工具，已停止；原回复未改变。")
                                }
                                if (providerEvent is ProviderEvent.Usage) {
                                    roundInputTokens = providerEvent.contextInputTokens ?: roundInputTokens
                                }
                                if (providerEvent is ProviderEvent.BlockStart &&
                                    providerEvent.kind == AssistantBlockKind.THINKING
                                ) {
                                    thinkingBlockStartMs[attemptRound to providerEvent.index] = SystemClock.elapsedRealtime()
                                }
                                if (providerEvent is ProviderEvent.BlockDelta &&
                                    providerEvent.kind == AssistantBlockKind.THINKING
                                ) {
                                    thinkingBlockStartMs.putIfAbsent(attemptRound to providerEvent.index, SystemClock.elapsedRealtime())
                                    accumulatedReasoning.append(providerEvent.delta)
                                }
                                providerEvent.toAgentEvent(attemptRound)?.let(onEvent)
                            },
                            discardAttemptReasoning = { accumulatedReasoning.setLength(reasoningLengthBeforeRound) },
                        ).also { response ->
                            rejectContentFilter(response.response)
                            if (purpose == ProviderRequestPurpose.CHAT) validateChatResponse(response.response)
                        }
                    } catch (failure: AgentModelFailure) {
                        val canRecoverOverflow = failure.code == "CONTEXT_OVERFLOW" &&
                            purpose.allowsTools &&
                            config.autoCompactionEnabled &&
                            !overflowRecoveredThisRound &&
                            !hostedToolStartedInAttempt &&
                            !emittedBlockInAttempt &&
                            !SignedToolContext.hasPendingResponse(messages)
                        if (!canRecoverOverflow) throw failure
                        overflowRecoveredThisRound = true
                        accumulatedReasoning.setLength(reasoningLengthBeforeRound)
                        // 上下文溢出前尚未产生任何可见输出或远端托管工具副作用：允许做一次全力压缩自救，失败时透传原始溢出错误。
                        try {
                            context.compact(force = true, retainRecentTail = false)
                        } catch (_: Exception) {
                            runController.throwIfCancelled()
                            throw failure
                        }
                        round += 1
                    }
                }
                checkNotNull(resolvedRound)
            } finally {
                // 同一回合的重试仍需原始观察；整个回合结束后才移除截图。
                discardPendingToolImageMessage()
            }
            context.observeInputTokens(roundInputTokens)
            round = completedRound.round
            val providerResponse = completedRound.response

            runController.throwIfCancelled()
            val assistantMessage = providerResponse.assistantMessage
            val toolCalls = AgentConversationCodec.parseToolCalls(assistantMessage)
            if (!purpose.allowsTools && toolCalls.isNotEmpty()) {
                throw AgentModelFailure("REPLY_REWRITE_TOOL_CALL", false, "改写回复时模型请求了工具，已停止；原回复未改变。")
            }
            if (purpose == ProviderRequestPurpose.REPLY_REWRITE && providerResponse.stopReason != AssistantStopReason.END_TURN) {
                throw AgentModelFailure("REPLY_REWRITE_INCOMPLETE", false, "模型未返回完整的改写回复；原回复未改变。")
            }
            val assistantReasoning = assistantMessage.optString("reasoning_content")
            if (
                assistantReasoning.isNotBlank() &&
                accumulatedReasoning.length == reasoningLengthBeforeRound
            ) {
                accumulatedReasoning.append(assistantReasoning)
            }

            appendMessage(
                AgentConversationCodec.assistantHistoryMessage(
                    source = assistantMessage,
                    toolCalls = toolCalls,
                ).put("_eta_message_id", "assistant-$operationId-$round")
            )
            onEvent(
                AgentEvent.AssistantReceived(
                    round = round,
                    contentChars = assistantMessage.optString("content").length,
                    reasoningContent = assistantReasoning,
                    toolNames = toolCalls.map { it.name },
                )
            )

            if (toolCalls.isNotEmpty()) {
                val batchStartedAt = SystemClock.elapsedRealtime()
                val outcomes = executeToolBatch(round, toolCalls, providerResponse.stopReason)
                publishToolDuration(round, (SystemClock.elapsedRealtime() - batchStartedAt).coerceAtLeast(0))
                outcomes.forEach { outcome ->
                    val bounded = boundedToolResult(outcome)
                    val circuitHint = failureCircuit.note(
                        outcome.call.name, outcome.call.argumentsJson, outcome.result.content,
                    )
                    appendMessage(
                        AgentConversationCodec.toolResultMessage(
                            outcome.call,
                            if (circuitHint == null) {
                                bounded
                            } else {
                                bounded.copy(content = withRepeatFailureHint(bounded.content, circuitHint))
                            },
                        ),
                    )
                }
                publishTranscript()
                appendToolImages(round, outcomes)
                publishTranscript()
                if (failureCircuit.maxStreak >= AgentToolFailureCircuit.TERMINATE_STREAK) {
                    error(
                        "同一工具调用已连续 ${failureCircuit.maxStreak} 次以相同参数失败且未换方法，" +
                            "判定无进展并停止，避免无限循环。请换一种方法或说明卡点后重新发起。",
                    )
                }
                round += 1
                continue
            }

            publishTranscript()

            // assistant 已自然结束时再检查 steering。这样补充消息不会丢掉刚完成的回答。
            if (purpose.allowsTools && appendPendingSteeringOrSeal()) {
                round += 1
                continue
            }

            val content = assistantMessage.optString("content").trim()
            if (content.isBlank() || content == "null") {
                val finishReason = assistantMessage.optString("finish_reason")
                error("模型接口第 $round 轮返回为空${finishReason.takeIf { it.isNotBlank() }?.let { "：$it" }.orEmpty()}")
            }

            publishTranscript()
            if (purpose.allowsTools) context.compact(final = true)
            onEvent(AgentEvent.RunFinished(round = round, contentChars = content.length))
            return Result(
                content = content,
                reasoningContent = reasoningSnapshot(),
                sensitiveToolCallIds = sensitiveToolCallIds.toSet(),
            )
        }
    }

    /**
     * 拒答或过滤会在流中途截断回复，半截正文、思考块和工具调用都不能进入上下文：
     * 带着被截断的签名块继续请求会被上游判定为改动了 thinking 块，同一会话随后每轮都会 400。
     * 因此不写入 history、不执行工具，直接结束本次运行，由用户改写请求或换模型。
     */
    private fun rejectContentFilter(response: ProviderResponse) {
        if (response.stopReason != AssistantStopReason.CONTENT_FILTER) return
        val explanation = response.assistantMessage.optJSONObject("stop_details")
            ?.let { details -> details.optString("explanation").takeUnless { details.isNull("explanation") } }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        throw AgentModelFailure(
            "MODEL_CONTENT_FILTER",
            false,
            buildString {
                append("模型服务商拦截了本次回复，未完成的内容已丢弃。")
                explanation?.let { append("服务商说明：").append(it) }
                append("请修改或删除触发拦截的请求后重试，或换用其他模型。")
            },
        )
    }

    private fun validateChatResponse(response: ProviderResponse) {
        val message = response.assistantMessage
        if (AgentConversationCodec.parseToolCalls(message).isNotEmpty()) return
        val content = message.optString("content").trim()
        if (content.isNotBlank() && content != "null") return
        throw when (response.stopReason) {
            AssistantStopReason.OUTPUT_LIMIT ->
                AgentModelFailure("MODEL_OUTPUT_LIMIT", false, "模型输出额度已耗尽但未生成正文，请检查输出上限或降低思考强度。")
            else -> AgentModelFailure("MODEL_EMPTY_RESPONSE", false, "模型未返回正文或工具调用，请检查服务商状态。")
        }
    }

    private fun appendPendingSteeringMessage(): Boolean {
        val supplement = runController.pollSteeringMessage() ?: return false
        // 用户补充指令是新一轮：重复失败计数清零，不拿上一轮的连败压新指令。
        failureCircuit.reset()
        appendMessage(steeringMessage(supplement))
        context.userAppended()
        onUserTurnAppended?.invoke()
        return true
    }

    private fun appendPendingSteeringOrSeal(): Boolean {
        val supplement = runController.pollSteeringOrSeal() ?: return false
        failureCircuit.reset()
        appendMessage(steeringMessage(supplement))
        context.userAppended()
        onUserTurnAppended?.invoke()
        return true
    }

    private fun steeringPrompt(supplement: String): String =
        "用户补充指令：$supplement\n\n请基于当前任务上下文继续执行，不要从头重复已经完成或已经验证过的操作。"

    private fun steeringMessage(supplement: String): JSONObject =
        AgentConversationCodec.userTextMessage(steeringPrompt(supplement))
            .put("_eta_message_id", "user-$operationId-supplement-${++supplementIndex}")
            .put("_eta_steering", true)

    /** 过滤掉远端工具后的本地工具清单，用于参数预检；远端工具交给服务器自己判。 */
    private fun localToolsOnly(tools: JSONArray): JSONArray {
        if (remoteToolNames.isEmpty()) return tools
        val local = JSONArray()
        for (index in 0 until tools.length()) {
            val entry = tools.optJSONObject(index) ?: continue
            val name = entry.optJSONObject("function")?.optString("name").orEmpty()
            if (name.isBlank() || name !in remoteToolNames) local.put(entry)
        }
        return local
    }

    private fun executeToolBatch(
        round: Int,
        toolCalls: List<AgentModelClient.ToolCall>,
        stopReason: AssistantStopReason,
    ): List<ToolOutcome> {
        if (stopReason != AssistantStopReason.TOOL_USE) {
            return toolCalls.map { call ->
                when (stopReason) {
                    AssistantStopReason.OUTPUT_LIMIT -> rejectedToolOutcome(
                        round, call, "TRUNCATED_TOOL_CALL",
                        "模型输出达到长度上限，工具参数可能不完整；本次调用未执行，请重新提交完整参数。",
                    )
                    else -> rejectedToolOutcome(
                        round, call, "UNEXPECTED_TOOL_CALL",
                        "模型在 ${stopReason.name} 终止状态下返回了工具调用；本批调用未执行，请重新规划。",
                    )
                }
            }
        }

        val outcomes = mutableListOf<ToolOutcome>()
        var index = 0
        while (index < toolCalls.size) {
            val current = toolCalls[index]
            if (current.name == AgentSubagentToolCatalog.TOOL_NAME && current.name in availableToolNames) {
                val parallelBatch = mutableListOf<AgentModelClient.ToolCall>()
                while (
                    index < toolCalls.size &&
                    toolCalls[index].name == AgentSubagentToolCatalog.TOOL_NAME &&
                    toolCalls[index].name in availableToolNames
                ) {
                    parallelBatch += toolCalls[index].copy(round = round)
                    index += 1
                }
                if (parallelBatch.size == 1) {
                    outcomes += executeTool(round, parallelBatch.single())
                } else {
                    outcomes += executeParallelSubagents(round, parallelBatch)
                }
            } else {
                outcomes += executeTool(round, current.copy(round = round))
                index += 1
            }
        }
        return outcomes
    }

    private fun executeParallelSubagents(
        round: Int,
        calls: List<AgentModelClient.ToolCall>,
    ): List<ToolOutcome> {
        runController.throwIfCancelled()
        calls.forEach { toolCall ->
            synchronized(toolBatchLock) {
                onEvent(
                    AgentEvent.ToolStarted(
                        round = round,
                        toolCallId = toolCall.id,
                        name = toolCall.name,
                        argsPreview = traceFormatter.summarizeArguments(toolCall),
                        command = traceFormatter.displayCommand(toolCall),
                    ),
                )
            }
        }
        val outcomes = runBlocking(Dispatchers.IO) {
            supervisorScope {
                calls.map { toolCall ->
                    async {
                        // 并行路径与单条路径同一校验口径：强转值进执行层，
                        // 校验失败回统一信封，不直达执行器。
                        val validation = toolCallValidator.validateAndCoerce(toolCall)
                        val effectiveCall = validation.call
                        val result = if (validation.error != null) {
                            AgentModelClient.ToolResult(
                                content = AgentToolErrorEnvelope.json(
                                    code = validation.code,
                                    message = validation.error.orEmpty(),
                                    retryable = validation.retryable,
                                    nextStep = validation.nextStep,
                                ),
                            )
                        } else try {
                            val executed = toolExecutor.execute(effectiveCall)
                            if (validation.coercions.isEmpty()) {
                                executed
                            } else {
                                executed.copy(
                                    content = withCoercionNote(executed.content, validation.coercions),
                                )
                            }
                        } catch (throwable: Exception) {
                            if (runController.isCancelled) {
                                AgentModelClient.ToolResult(
                                    content = AgentToolErrorEnvelope.json(
                                        code = "SUBAGENT_CANCELLED",
                                        message = "已停止",
                                    ),
                                )
                            } else {
                                // 异常原文不直达模型：只给类型与下一步（见信封说明）。
                                EtaTrace.log(
                                    "tool.error",
                                    "name=${toolCall.name} err=${throwable.safeLogType()} " +
                                        "msg=${throwable.message?.take(200).orEmpty()}",
                                )
                                AgentModelClient.ToolResult(
                                    content = AgentToolErrorEnvelope.exceptionJson(throwable = throwable),
                                )
                            }
                        }
                        synchronized(toolBatchLock) {
                            if (result.sensitive || AgentSensitiveToolPolicy.isSensitive(effectiveCall.name)) {
                                sensitiveToolCallIds += effectiveCall.id
                            }
                            if (!runController.isCancelled) {
                                emitToolFinished(round, effectiveCall, result)
                            }
                        }
                        ToolOutcome(effectiveCall, result)
                    }
                }.awaitAll()
            }
        }
        runController.throwIfCancelled()
        return outcomes

    }

    private fun executeTool(
        round: Int,
        requestedCall: AgentModelClient.ToolCall,
    ): ToolOutcome {
        runController.throwIfCancelled()
        val entry = AgentToolGroupCatalog.resolveRoundEntry(
            requestedCall.name, availableToolNames, disabledToolNames, expertAllowed, groupSession,
        )
        val toolCall = if (entry.name == requestedCall.name) requestedCall else requestedCall.copy(name = entry.name)
        // 自动开组回路：模型按真名直调未打开组的工具是最常见的失败模式，
        // 以前回 TOOL_GROUP_NOT_OPEN 让它先开组、下一轮再调，白付一整轮模型往返。
        // 组加载只是 schema 预算机制、不是授权边界：目标工具在本轮语料内
        // （目录裁剪后的可调用集合）时直接开组并同轮执行，后续计划/目标闸门、
        // 专家/策略白名单、能力码、审批卡照常按真名把关。
        var autoOpenedGroup: String? = null
        entry.rejection?.let { rejection ->
            val opened = groupSession?.let { session ->
                autoOpenGroupFor(session, toolCall.name, rejection.code)
            }
            if (opened == null) {
                if (requestedCall.name.startsWith("mcp_", ignoreCase = true)) {
                    EtaTrace.log("tool.route", "entry=native_mcp code=${rejection.code}")
                }
                return rejectedToolOutcome(round, toolCall, rejection.code, rejection.message)
            }
            autoOpenedGroup = opened
        }
        val roundCall = if (toolCall.round == round) toolCall else toolCall.copy(round = round)
        // 按需加载：`tool_call` 必须在进入任何闸门之前还原成真实工具调用。
        // 解包放在这里（而不是 AgentLocalTools 里递归）是刻意的：计划模式、专家白名单、
        // 工具白名单、复盘白名单、能力码、资源域键、审批卡与逐工具开关看到的都必须是真名，
        // 否则等于给所有被禁工具开一条叫 tool_call 的通用后门。
        val session = groupSession
        var resolved = session?.let { session ->
            // `tools_use_group` 必须先于解包处理：它自己不是转发，也不该落到 toolExecutor
            // （那里没有这个工具的分支，会回 UNKNOWN_TOOL）。
            if (roundCall.name == AgentToolGroupCatalog.USE_GROUP) {
                return openGroupOutcome(round, roundCall, session)
            }
            if (roundCall.name == AgentToolGroupCatalog.SEARCH) {
                return searchOutcome(round, roundCall, session)
            }
            AgentToolGroupCatalog.resolve(
                roundCall,
                // 转发判定用「整组解锁」口径 + 逐工具放行名：窄放行的组只认点名的工具，
                // 否则 tool_call 能调到未点名的兄弟工具，窄放行就只剩目录层装饰。
                session.fullyOpenedGroups(),
                disabledToolNames,
                session.view,
                session.narrowedGroups(),
                session.openedToolNames(),
            )
        } ?: AgentToolGroupCatalog.EffectiveCall.Direct(roundCall)
        // 转发到未打开组同理：目标明确（Rejected 带 targetTool）时自动开组后
        // 同轮重解包执行，不让模型为开组多跑一轮。被关掉/专家不允许的目标
        // 不开组，并换回与 OFF 档一致的拒绝码（resolve 里组闸排在 disabled 之前）。
        val forwardedRejection = resolved as? AgentToolGroupCatalog.EffectiveCall.Rejected
        if (session != null && forwardedRejection?.targetTool != null) {
            val target = checkNotNull(forwardedRejection.targetTool)
            if (target in disabledToolNames) {
                return rejectedToolOutcome(
                    round, roundCall, "TOOL_DISABLED",
                    "$target 已在工具能力页关闭，本次未执行；需要时先在该页重新打开，下一轮生效",
                )
            }
            if (expertAllowed?.invoke(target) == false) {
                return rejectedToolOutcome(
                    round, roundCall, "TOOL_NOT_ALLOWED_BY_EXPERT",
                    "$target 不在当前专家的工具集内，本轮未执行；要放宽请修改专家定义或取消召唤",
                )
            }
            val opened = autoOpenGroupFor(session, target, forwardedRejection.code)
            if (opened != null) {
                autoOpenedGroup = opened
                resolved = AgentToolGroupCatalog.resolve(
                    roundCall,
                    session.fullyOpenedGroups(),
                    disabledToolNames,
                    session.view,
                    session.narrowedGroups(),
                    session.openedToolNames(),
                )
            }
        }
        var effective = when (resolved) {
            is AgentToolGroupCatalog.EffectiveCall.Direct -> roundCall
            is AgentToolGroupCatalog.EffectiveCall.Rejected -> {
                EtaTrace.log("tool.route", "entry=forward code=${resolved.code} ${AgentToolGroupCatalog.forwardArgumentShape(roundCall)}")
                return rejectedToolOutcome(round, roundCall, resolved.code, resolved.message)
            }
            is AgentToolGroupCatalog.EffectiveCall.Forwarded -> {
                EtaTrace.log(
                    "perf.tool.forwarded",
                    "outer=${resolved.outer.name} inner=${resolved.inner.name} group=${resolved.group}",
                )
                // 内层沿用 outer 的 id：会话里一条 tool_calls 对应一条 tool 结果，
                // 界面与 transcript 都按 id 配对，换成内层自造 id 会让结果无处落地。
                resolved.inner.copy(id = roundCall.id, round = round)
            }
        }
        // 远端（MCP）工具的参数 schema 属于第三方服务器：这里只转发，不拿本地副本做预检。
        var coercions: List<String> = emptyList()
        if (effective.name !in remoteToolNames) {
            val validation = toolCallValidator.validateAndCoerce(effective)
            validation.error?.let { validationError ->
                return rejectedToolOutcome(
                    round = round,
                    toolCall = effective,
                    code = validation.code,
                    message = validationError + autoOpenRetrySuffix(autoOpenedGroup),
                    retryable = validation.retryable,
                    nextStep = validation.nextStep,
                )
            }
            // 强转后的参数真正替换模型原始调用：执行层、资源域键与事件预览
            // 看到的都是强转值；强转清单稍后写进回执注明。
            effective = validation.call
            coercions = validation.coercions
            if (coercions.isNotEmpty()) {
                EtaTrace.log("tool.args_coerced", "name=${effective.name} count=${coercions.size}")
            }
        }

        onEvent(
            AgentEvent.ToolStarted(
                round = round,
                toolCallId = effective.id,
                name = effective.name,
                argsPreview = traceFormatter.summarizeArguments(effective),
                command = traceFormatter.displayCommand(effective),
            )
        )

        // 参数解析不许静默降级：坏 JSON 会让域键退化（FS 变 workspace、SCREEN 变 main），
        // 等于把「串行」悄悄降成「不串行」，所以直接在调用前拒掉，让模型看到 INVALID_TOOL_ARGUMENTS。
        val rawArguments = effective.argumentsJson
        val args = if (rawArguments.isBlank()) {
            JSONObject()
        } else {
            try {
                JSONObject(rawArguments)
            } catch (error: JSONException) {
                // 解析器原文可能带参数片段，不直达模型也不进日志，只记类型。
                EtaTrace.log(
                    "tool.args_invalid",
                    "name=${effective.name} err=${error.safeLogType()}",
                )
                return rejectedToolOutcome(
                    round = round,
                    toolCall = effective,
                    code = "INVALID_TOOL_ARGUMENTS",
                    message = "工具参数不是合法的 JSON object" + autoOpenRetrySuffix(autoOpenedGroup),
                    retryable = true,
                    nextStep = "把 arguments 改成合法的 JSON object 字符串后重新调用；不要原样重发。",
                )
            }
        }

        val result = try {
            // 并发会话共用一块屏幕、一条终端、一套系统设置：按资源域排队，而不是一把全局锁。
            // 关闭开关（AgentResourceGate.enabled = false）时退回旧的全局锁，行为与改动前一致。
            AgentResourceGate.dispatch(
                toolName = effective.name,
                args = args,
                conversationKey = conversationKey,
                action = args.optString("action"),
                isCancelled = { runController.isCancelled },
            ) {
                toolExecutor.execute(effective)
            }
        } catch (busy: AgentResourceGate.GateTimeout) {
            AgentModelClient.ToolResult(
                content = AgentToolErrorEnvelope.json(
                    code = "RESOURCE_BUSY",
                    message = "资源 ${busy.slotKey} 被 ${busy.holder ?: "其它会话"} 占用，本轮未执行；可稍后重试",
                    extra = JSONObject().put("retry_after_ms", 2_000),
                ),
            )
        } catch (reentrant: AgentResourceGate.GateReentrant) {
            AgentModelClient.ToolResult(
                content = AgentToolErrorEnvelope.json(
                    code = "RESOURCE_REENTRANT",
                    message = "域 ${reentrant.slotKey} 内重复申请，已拒绝",
                    retryable = false,
                    nextStep = "不要在同一资源域内嵌套调用；等当前调用结束后再发起，或换其它路径。",
                ),
            )
        } catch (cancelled: AgentResourceGate.GateCancelled) {
            runController.throwIfCancelled()
            throw cancelled
        } catch (throwable: Exception) {
            runController.throwIfCancelled()
            EtaTrace.log(
                "tool.error",
                "name=${effective.name} err=${throwable.safeLogType()} " +
                    "msg=${throwable.message?.take(200).orEmpty()}",
            )
            AgentModelClient.ToolResult(
                content = AgentToolErrorEnvelope.exceptionJson(throwable = throwable),
            )
        }
        val coercedResult = if (coercions.isEmpty()) {
            result
        } else {
            result.copy(content = withCoercionNote(result.content, coercions))
        }
        val openedGroup = autoOpenedGroup
        val notedResult = if (openedGroup == null) {
            coercedResult
        } else {
            coercedResult.copy(content = withAutoOpenNote(coercedResult.content, openedGroup))
        }
        if (notedResult.sensitive || AgentSensitiveToolPolicy.isSensitive(effective.name)) {
            sensitiveToolCallIds += effective.id
        }

        emitToolFinished(round, effective, notedResult)
        return ToolOutcome(effective, notedResult)
    }

    /**
     * `tools_use_group` 的执行体：只改 run 内状态，不碰设备、不碰文件。
     *
     * 放在 loop 而不是 [io.github.mangi.eta.agent.tool.AgentLocalTools] 里，是因为
     * 这个状态的作用域就是一次 run（[groupSession]），执行器实例可能被多个 run 复用；
     * 而且它必须在解包之前处理，否则会落到 toolExecutor 的 `UNKNOWN_TOOL` 分支。
     */
    private fun openGroupOutcome(
        round: Int,
        call: AgentModelClient.ToolCall,
        session: AgentToolGroupSession,
    ): ToolOutcome {
        val validation = toolCallValidator.validateAndCoerce(call)
        validation.error?.let { validationError ->
            return rejectedToolOutcome(
                round, call, validation.code,
                validationError + "；可选组：" +
                    session.view.deferredGroups.joinToString("、") { it.id },
                retryable = validation.retryable, nextStep = validation.nextStep,
            )
        }
        val args = runCatching {
            JSONObject(validation.call.argumentsJson.ifBlank { "{}" })
        }.getOrNull()
        val groupId = args?.optString("group")?.trim().orEmpty()
        if (groupId.isEmpty()) {
            return rejectedToolOutcome(
                round = round,
                toolCall = call,
                code = "INVALID_TOOL_ARGUMENTS",
                message = "缺少 group 参数；可选组：" +
                    session.view.deferredGroups.joinToString("、") { it.id },
            )
        }
        // 先按真实目录口径预判成员：全空时不开组、不占开组配额（组存在且非常驻才判，
        // 未知/常驻组仍交给 session.open 给出原本的拒绝口径）。
        val knownGroup = session.view.group(groupId)
        if (knownGroup != null && !knownGroup.resident) {
            val precheck = knownGroup.toolNames
                .filterNot { it in disabledToolNames }
                .filter { expertAllowed?.invoke(it) ?: true }
            if (precheck.isEmpty()) {
                return completedOutcome(
                    round = round,
                    call = call,
                    result = AgentModelClient.ToolResult(
                        AgentToolGroupCatalog.rejection(
                            "TOOL_GROUP_EMPTY",
                            "组 $groupId 没有可调用的工具：成员已被工具能力页开关/专家白名单裁剪",
                        ),
                    ),
                )
            }
        }
        val rejection = session.open(groupId)
        if (rejection != null) {
            return completedOutcome(round, call, AgentModelClient.ToolResult(rejection))
        }
        // 开组回执成员按同一口径裁剪：被逐工具开关或专家白名单裁掉的成员不进回执，
        // 否则模型会按回执直调并拿到 TOOL_GROUP_NOT_OPEN（组其实已开），形成死循环。
        val members = session.view.members(groupId).orEmpty()
            .filterNot { it in disabledToolNames }
            .filter { expertAllowed?.invoke(it) ?: true }
            .toSet()
        EtaTrace.log("perf.tools.group_open", "group=$groupId tools=${members.size} round=$round")
        // P0-4：回执带上成员参数 schema。语料是本轮目录裁剪后的候选，开组当轮尚未转正的
        // 本地工具与尚未并入目录的 MCP 工具都在里面；语料缺失（极端时序）时 tool_docs 为空，
        // 文案仍指向下一轮转正后的直调路径。
        val schemas = toolSearchCorpus.associate { it.name to it.parameters }
        return completedOutcome(
            round = round,
            call = call,
            result = AgentModelClient.ToolResult(
                AgentToolGroupCatalog.openedReceipt(groupId, members, schemas),
            ),
        )
    }

    /**
     * `tools_search` 的执行体（P1-2）：只做本地匹配与开组，不碰设备、不碰文件。
     *
     * 命中即解锁所属组（与 tools_use_group 同一套 [AgentToolGroupSession] 状态）；
     * 回执按组分节列出命中工具与参数 schema（tool_docs），模型当轮即可经 `tool_call`
     * 调用、下一轮起按全名转正直调。语料来自 [toolSearchCorpus]——目录裁剪后的候选，
     * 被逐工具开关/专家白名单裁掉的工具搜不到，也不会被命中解锁。
     */
    private fun searchOutcome(
        round: Int,
        call: AgentModelClient.ToolCall,
        session: AgentToolGroupSession,
    ): ToolOutcome {
        val validation = toolCallValidator.validateAndCoerce(call)
        validation.error?.let { validationError ->
            return rejectedToolOutcome(
                round, call, validation.code, validationError,
                retryable = validation.retryable, nextStep = validation.nextStep,
            )
        }
        val args = runCatching {
            JSONObject(validation.call.argumentsJson.ifBlank { "{}" })
        }.getOrNull()
        val query = args?.optString("query")?.trim().orEmpty()
        if (query.isEmpty()) {
            return completedOutcome(round, call, AgentModelClient.ToolResult(AgentToolSearchCatalog.invalidQuery()))
        }
        val maxResults = (args?.optInt("max_results", AgentToolSearch.DEFAULT_RESULTS)
            ?: AgentToolSearch.DEFAULT_RESULTS).coerceIn(1, 20)
        val hits = AgentToolSearch.search(query, toolSearchCorpus, maxResults)
        if (hits.isEmpty()) {
            return completedOutcome(
                round = round,
                call = call,
                result = AgentModelClient.ToolResult(
                    AgentToolSearchCatalog.noMatches(
                        query = query,
                        knownGroups = session.view.deferredGroups.map { it.id },
                        openedGroups = session.openedGroups().toList(),
                    ),
                ),
            )
        }
        val unlocked = linkedSetOf<String>()
        val alreadyOpen = linkedSetOf<String>()
        val unavailable = linkedMapOf<String, String>()
        // 窄放行档下真正放行的工具名（回执单列 unlocked_tools，不与组名混在 unlocked_groups 里）。
        val unlockedTools = linkedSetOf<String>()
        hits.map { it.groupId }.distinct().forEach { groupId ->
            val group = session.view.group(groupId)
            if (group == null || group.resident) {
                unavailable[groupId] = "组不存在或为常驻组，无需开组"
                return@forEach
            }
            // 该组命中的工具名：窄放行只放这一批，同组其它工具本轮仍不下发。
            val hitNames = hits.filter { it.groupId == groupId }.map { it.name }
            // 只有「整组已开」才算 alreadyOpen。窄放行的组也在 opened 里，
            // 用 openedGroups() 判定会把第二次搜索命中的新工具直接丢掉——
            // 窄放行的核心价值就是多次搜索逐步放行，那样就只剩第一次有效。
            if (groupId in session.fullyOpenedGroups()) {
                alreadyOpen += groupId
                return@forEach
            }
            val rejection = if (toolSearchNarrowToHits) {
                session.openTools(groupId, hitNames)
            } else {
                session.open(groupId)
            }
            if (rejection == null) {
                unlocked += groupId
                if (toolSearchNarrowToHits) unlockedTools += hitNames
            } else {
                unavailable[groupId] = rejection
            }
        }
        val byName = toolSearchCorpus.associateBy { it.name }
        val docs = hits.mapNotNull { byName[it.name] }.map { it.name to it.parameters }
        val labels = session.view.deferredGroups.associate { it.id to it.summary }
        EtaTrace.log(
            "perf.tools.search",
            "query=${query.take(60)} hits=${hits.size} unlocked=${unlocked.size} " +
                "unlockedTools=${unlockedTools.size} narrow=$toolSearchNarrowToHits round=$round",
        )
        return completedOutcome(
            round = round,
            call = call,
            result = AgentModelClient.ToolResult(
                AgentToolSearchCatalog.result(
                    query, hits, labels, docs, unlocked, alreadyOpen, unavailable, unlockedTools,
                ),
            ),
        )
    }

    /** 正常走完（有 ToolStarted / ToolFinished 事件对）的执行结果收口。 */
    private fun completedOutcome(
        round: Int,
        call: AgentModelClient.ToolCall,
        result: AgentModelClient.ToolResult,
    ): ToolOutcome {
        onEvent(
            AgentEvent.ToolStarted(
                round = round,
                toolCallId = call.id,
                name = call.name,
                argsPreview = traceFormatter.summarizeArguments(call),
                command = traceFormatter.displayCommand(call),
            )
        )
        emitToolFinished(round, call, result)
        return ToolOutcome(call, result)
    }

    private fun rejectedToolOutcome(
        round: Int,
        toolCall: AgentModelClient.ToolCall,
        code: String,
        message: String,
        retryable: Boolean? = null,
        nextStep: String? = null,
    ): ToolOutcome {
        onEvent(
            AgentEvent.ToolStarted(
                round = round,
                toolCallId = toolCall.id,
                name = toolCall.name,
                argsPreview = traceFormatter.summarizeArguments(toolCall),
                command = traceFormatter.displayCommand(toolCall),
            )
        )
        val result = AgentModelClient.ToolResult(
            content = AgentToolErrorEnvelope.json(
                code = code,
                message = message,
                retryable = retryable,
                nextStep = nextStep,
            ),
            sensitive = AgentSensitiveToolPolicy.isSensitive(toolCall.name),
        )
        if (result.sensitive) sensitiveToolCallIds += toolCall.id
        emitToolFinished(round, toolCall, result)
        return ToolOutcome(toolCall, result)
    }

    /**
     * 自动打开目标工具所属组；成功（或本就已放行）返回组 id，否则 null 走原拒绝。
     *
     * 守卫缺一不可：
     * 1. 只认组未开/未放行两类拒绝码，其余失败不靠开组解决；
     * 2. 目标必须是延迟组工具，常驻/未知工具不开组；
     * 3. 逐工具开关与专家白名单先行，被裁掉的工具不许借自动开组复活；
     * 4. 目标必须在本轮搜索语料内——语料是目录裁剪后「这次真能调到」的集合，
     *    能力不可用、被策略/复盘白名单裁掉的工具不在里面，自动开组不扩大可调用面。
     *
     * 窄放行档只放行这一个工具（与 tools_search 同口径），不整组解锁，
     * 目录预算不因自动开组膨胀；整组档开整组，下一轮由 toolsForRound 转正下发，
     * 与模型显式 tools_use_group 的成本完全一致。
     */
    private fun autoOpenGroupFor(
        session: AgentToolGroupSession,
        toolName: String,
        rejectionCode: String,
    ): String? {
        if (rejectionCode != "TOOL_GROUP_NOT_OPEN" &&
            rejectionCode != "TOOL_NOT_OPENED" &&
            rejectionCode != "TOOL_NOT_AVAILABLE"
        ) return null
        val group = session.view.groupOf(toolName) ?: return null
        if (group == AgentToolGroups.BASIC) return null
        if (toolName in disabledToolNames) return null
        if (expertAllowed?.invoke(toolName) == false) return null
        if (toolSearchCorpus.none { it.name == toolName }) return null
        if (session.isToolOpen(group, toolName)) return group
        val rejection = if (toolSearchNarrowToHits) {
            session.openTools(group, listOf(toolName))
        } else {
            session.open(group)
        }
        if (rejection != null) return null
        EtaTrace.log("perf.tools.auto_open", "group=$group tool=$toolName narrow=$toolSearchNarrowToHits")
        return group
    }

    /** 自动开组后参数仍不合法时的尾注：组已开，改好参数立即重试同一调用。 */
    private fun autoOpenRetrySuffix(group: String?): String =
        if (group == null) "" else "（组 $group 已自动打开，修正参数后立即重试同一调用即可，无需再开组。）"

    /**
     * 自动开组回执注记：JSON 结果加字段、非 JSON 附一行。
     * 文案不宣称执行成功——结果本身可能是闸门拒绝，模型按结果判读；
     * 只交代「组已打开、下一轮直调、失败改好后重试同一调用」。
     */
    private fun withAutoOpenNote(content: String, group: String): String {
        val note = "组 $group 已自动打开，本次调用已同轮按直调处理（结果见上）；" +
            "下一轮该组工具将直接下发，无需 tools_use_group/tool_call。" +
            "若上为失败，按失败原因修正后立即重试同一调用。"
        val parsed = runCatching { JSONObject(content) }.getOrNull()
        return if (parsed != null) {
            parsed.put("_eta_auto_opened_group", group)
                .put("_eta_auto_open_note", note)
                .toString()
        } else {
            content + "\n[工具组已自动打开] " + note
        }
    }

    /** 重复失败熔断提示注入：JSON 结果加字段并并入 next_step，非 JSON 附一行。 */
    private fun withRepeatFailureHint(content: String, hint: String): String {
        val parsed = runCatching { JSONObject(content) }.getOrNull()
        return if (parsed != null) {
            val nextStep = parsed.optString("next_step")
            parsed.put("_eta_repeat_failure", hint)
            if (nextStep.isNotBlank()) parsed.put("next_step", "$nextStep $hint")
            parsed.toString()
        } else {
            content + "\n" + hint
        }
    }

    /**
     * 把参数强转清单写进回执：JSON object 结果加 `_eta_coercions` 字段，
     * 非 JSON 文本结果在末尾附一行。模型据此知道实际执行值与它写的不完全一样。
     */
    private fun withCoercionNote(content: String, coercions: List<String>): String {
        val parsed = runCatching { JSONObject(content) }.getOrNull()
        return if (parsed != null) {
            parsed.put("_eta_coercions", JSONArray(coercions)).toString()
        } else {
            content + "\n[参数强转] " + coercions.joinToString("；")
        }
    }

    private fun emitToolFinished(
        round: Int,
        toolCall: AgentModelClient.ToolCall,
        result: AgentModelClient.ToolResult,
    ) {
        onEvent(
            AgentEvent.ToolFinished(
                round = round,
                toolCallId = toolCall.id,
                name = toolCall.name,
                resultSummary = traceFormatter.summarizeResult(toolCall.name, result),
                imageCount = result.images.size,
                imageBytes = result.images.sumOf { it.bytes },
                success = traceFormatter.isSuccessResult(result),
                command = result.command,
            )
        )
    }

    /**
     * 工具结果进入会话前的统一收口。
     *
     * 超长结果先尝试落盘（拿不到路径也照样截断），再按 [AgentToolResultBudget] 保留头尾。
     * 会话里只留截断后的一份文本，避免同一份几万字符在 messages / transcript / checkpoint /
     * 子代理历史里各存一份。
     */
    private fun boundedToolResult(outcome: ToolOutcome): AgentModelClient.ToolResult {
        val original = outcome.result
        if (original.content.length <= AgentToolResultBudget.MAX_CHARS) return original
        val spillPath = spillToolResult
            ?.takeIf { original.content.length >= AgentToolResultBudget.SPILL_MIN_CHARS }
            ?.invoke(outcome.call.name, outcome.call.id, original.content)
        val bounded = AgentToolResultBudget.bounded(outcome.call.name, original.content, spillPath)
        EtaTrace.log(
            "tool.result.truncated",
            "name=${outcome.call.name} original=${original.content.length} " +
                "kept=${bounded.length} spill=${spillPath ?: "none"}",
        )
        return original.copy(content = bounded)
    }

    private fun appendToolImages(
        round: Int,
        outcomes: List<ToolOutcome>,
    ) {
        // 每个已完成结果立即落盘；图片观察仍统一放在完整工具批次之后。
        val imageOutcomes = outcomes.filter { outcome -> outcome.result.images.isNotEmpty() }
        if (imageOutcomes.isEmpty()) {
            return
        }

        // 工具截图是瞬时观察，不是会话资产。下一次思考消费后立即删除。
        discardPendingToolImageMessage()
        val images = imageOutcomes.flatMap { outcome -> outcome.result.images }
        val toolNames = imageOutcomes
            .map { outcome -> outcome.call.name }
            .distinct()
            .joinToString(", ")
        pendingToolImageMessage = AgentConversationCodec.userMessage(
            text = "Latest observation image(s) returned by tool(s): $toolNames.",
            images = images,
        ).put("_eta_observation", true).also(messages::put)

        imageOutcomes.forEach { outcome ->
            onEvent(
                AgentEvent.ToolImagesAttached(
                    round = round,
                    toolName = outcome.call.name,
                    imageCount = outcome.result.images.size,
                    imageBytes = outcome.result.images.sumOf { it.bytes },
                )
            )
        }
    }

    private fun discardPendingToolImageMessage() {
        val pending = pendingToolImageMessage ?: return
        pendingToolImageMessage = null
        for (index in messages.length() - 1 downTo 0) {
            if (messages.optJSONObject(index) === pending) {
                messages.remove(index)
                return
            }
        }
    }

    /**
     * 把一次请求的用量并进本 run 的累计，并把「整轮任务」口径的用量发出去。
     *
     * 面板上的输入 / 输出 / 缓存 / 模型用时 / 首 token 都是**整轮**口径（参考图也是这个量级），
     * 单次响应的数字放进同一个面板就会自相矛盾：模型用时是一次请求的，工具用时却是整轮的。
     */
    private fun accumulateRunTotals(event: AgentEvent.UsageReceived): AgentEvent.UsageReceived {
        val usage = event.usage
        val totals = synchronized(runTotals) {
            usage.inputTokens?.let { runTotals.input += it }
            usage.outputTokens?.let { runTotals.output += it }
            usage.cachedTokens?.let { runTotals.cached += it }
            usage.requestDurationMs?.let { runTotals.durationMs += it }
            usage.firstTokenMs?.let {
                runTotals.firstTokenMs += it
                runTotals.requests += 1
            }
            runTotals
        }
        return event.copy(
            usage = usage.copy(
                inputTokens = totals.input.takeIf { it > 0 },
                outputTokens = totals.output.takeIf { it > 0 },
                cachedTokens = totals.cached.takeIf { it > 0 },
                requestDurationMs = totals.durationMs.takeIf { it > 0 },
                firstTokenMs = totals.firstTokenMs.takeIf { it > 0 },
                requestCount = totals.requests.takeIf { it > 0 },
                toolDurationMs = totals.toolMs.takeIf { it > 0 },
            ),
        )
    }

    /**
     * 工具批次跑完后，把累计工具耗时补回这一轮的用量上。
     *
     * 定稿用量是在响应结束时发的，那时工具还没跑；不补这一次，面板上的「工具调用用时」
     * 要么没有，要么停在上一轮的数值。
     */
    private fun publishToolDuration(round: Int, elapsedMs: Long) {
        val total = synchronized(runTotals) {
            runTotals.toolMs += elapsedMs.coerceAtLeast(0)
            runTotals.toolMs
        }
        val base = synchronized(usageByRound) { usageByRound[round] } ?: return
        val updated = base.copy(toolDurationMs = total)
        synchronized(usageByRound) { usageByRound[round] = updated }
        onEvent(AgentEvent.UsageReceived(round, updated))
    }

    /**
     * 给一次响应的用量补上「上下文构成」估算。
     *
     * 只有拿到服务端用量时才做（否则面板没有实测总量可对照）；
     * 工具目录用 run 开始时发布的那份，避免每轮重建 190KB 的 MCP schema。
     */
    private fun AgentTokenUsage.withContextComposition(): AgentTokenUsage {
        val estimate = AgentContextComposition.estimate(messages, systemCount, tools)
        if (estimate.isEmpty) return this
        return copy(
            systemPromptTokens = estimate.systemPromptTokens,
            toolDefinitionTokens = estimate.toolDefinitionTokens,
            conversationTokens = estimate.conversationTokens,
        )
    }

    private fun ProviderEvent.toAgentEvent(round: Int): AgentEvent? =
        when (this) {
            ProviderEvent.RequestStarted -> AgentEvent.ProviderRequestStarted(round)
            is ProviderEvent.ResponseHeaders -> AgentEvent.ProviderResponseStarted(round, httpCode)
            is ProviderEvent.BlockStart -> AgentEvent.AssistantBlockStart(
                round = round,
                kind = kind.toRuntimeKind(),
                index = index,
                blockId = blockId,
                name = name,
                startedAtEpochMs = if (kind == AssistantBlockKind.THINKING) System.currentTimeMillis() else null,
            )
            is ProviderEvent.BlockDelta -> AgentEvent.AssistantBlockDelta(
                round = round,
                kind = kind.toRuntimeKind(),
                index = index,
                deltaChars = delta.length,
                delta = delta,
            )
            is ProviderEvent.BlockEnd -> AgentEvent.AssistantBlockEnd(
                round = round,
                kind = kind.toRuntimeKind(),
                index = index,
                blockId = blockId,
                name = name,
                contentChars = content.length,
                replacementContent = content.takeIf { replaceContent },
                elapsedMs = if (kind == AssistantBlockKind.THINKING) {
                    thinkingBlockStartMs.remove(round to index)
                        ?.let { startedAt -> (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L) }
                } else {
                    null
                },
            )
            is ProviderEvent.Usage -> AgentEvent.UsageReceived(round = round, usage = usage.withContextComposition())
            is ProviderEvent.HostedToolStarted -> AgentEvent.HostedToolStarted(
                round = round,
                toolCallId = id,
                name = name,
            )
            is ProviderEvent.HostedToolFinished -> AgentEvent.HostedToolFinished(
                round = round,
                toolCallId = id,
                name = name,
                success = success,
            )
            is ProviderEvent.SearchSuggestions -> AgentEvent.SearchSuggestions(round, index, html)
            is ProviderEvent.Completed -> null
        }

    private fun AssistantBlockKind.toRuntimeKind(): AgentEvent.AssistantBlockKind =
        when (this) {
            AssistantBlockKind.TEXT -> AgentEvent.AssistantBlockKind.TEXT
            AssistantBlockKind.THINKING -> AgentEvent.AssistantBlockKind.THINKING
            AssistantBlockKind.TOOL_CALL -> AgentEvent.AssistantBlockKind.TOOL_CALL
        }

}
