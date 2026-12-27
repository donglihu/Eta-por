package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import org.json.JSONArray
import org.json.JSONObject

/** 只在完整工具交换之间生成候选摘要；全部验证通过后由会话一次性提交。 */
internal class AgentContextCompactor(
    private val config: AgentModelClient.ModelConfig,
    private val provider: AgentProviderClient,
    private val controller: AgentRunController,
    private val roleplay: Boolean = false,
    private val mainTools: JSONArray? = null,
    private val mainSessionId: String? = null,
    private val messageProjector: ((JSONArray) -> JSONArray)? = null,
    private val enableCacheReuse: Boolean = false,
    private val summaryRetry: AgentModelRetry = AgentContextSummarizer.defaultRetry(),
) {
    data class CompactionOutcome(
        val messages: JSONArray,
        val archiveId: String,
        val coveredUserTurns: Int,
        val summaryText: String,
        val usage: AgentTokenUsage?,
        val llmMs: Long,
    )

    private data class SplitPlan(
        val end: Int,
        val protectedUser: JSONObject?,
        val hasRetainedTail: Boolean,
    )

    fun compact(
        messages: JSONArray,
        systemCount: Int,
        sensitiveIds: Set<String>,
        retainRecentTail: Boolean = true,
    ): JSONArray = compactWithOutcome(messages, systemCount, sensitiveIds, retainRecentTail).messages

    fun compactWithOutcome(
        messages: JSONArray,
        systemCount: Int,
        sensitiveIds: Set<String>,
        retainRecentTail: Boolean = true,
    ): CompactionOutcome {
        controller.throwIfCancelled()
        if (SignedToolContext.hasPendingResponse(messages)) {
            throw SignedToolContext.compactionFailure(messages)
        }
        val history = (systemCount until messages.length()).map { messages.getJSONObject(it) }
        val plan = selectSplitPlan(history, retainRecentTail)
        val end = plan.end
        val protectedUser = plan.protectedUser
        val foldedSlice = history.take(end)
        val source = JSONArray(foldedSlice.filterNot { it === protectedUser })
        val durable = AgentConversationCodec.transcript(source, 0, sensitiveIds)
        if (durable.isEmpty()) throw failure("CONTEXT_NOT_COMPACTABLE", "没有可压缩的历史内容。")
        val safe = durable.map { message ->
            val content = AgentConversationCodec.toJsonObject(message).opt("content")
            val text = if (content is JSONArray) buildString {
                for (index in 0 until content.length()) {
                    val part = content.optJSONObject(index) ?: continue
                    if (part.optString("type") in setOf("text", "input_text")) append(part.optString("text"))
                    else append("[图片观察已省略]")
                }
            } else message.content
            message.copy(content = text, contentJson = "", reasoningContent = "")
        }

        // 沿用当前会话前缀与工具目录发起摘要请求以复用缓存；不投影屏幕上下文与待消费截图。
        val mainPrefixMessages = if (enableCacheReuse) {
            val rawPrefix = JSONArray()
            for (index in 0 until systemCount) {
                rawPrefix.put(JSONObject(messages.getJSONObject(index).toString()).apply {
                    remove("_eta_assistant_screen_context")
                })
            }
            for (index in 0 until end) {
                val item = history[index]
                if (item.optBoolean("_eta_observation")) continue
                rawPrefix.put(JSONObject(item.toString()).apply {
                    remove("_eta_assistant_screen_context")
                })
            }
            messageProjector?.invoke(rawPrefix) ?: rawPrefix
        } else {
            null
        }

        val summaryResult = AgentContextSummarizer(
            config = config,
            provider = provider,
            controller = controller,
            roleplay = roleplay,
            mainPrefixMessages = mainPrefixMessages,
            mainTools = mainTools,
            mainSessionId = mainSessionId,
            hasProtectedUser = protectedUser != null,
            hasRetainedTail = plan.hasRetainedTail,
            modelRetry = summaryRetry,
        ).summarizeWithUsage(safe)

        val previousSummaries = foldedSlice.filter { it.optBoolean("_eta_context_summary") }
        val maxExistingArchiveSeq = previousSummaries.maxOfOrNull { item ->
            val rawId = item.optString("_eta_compaction_archive_id")
            ARCHIVE_ID_REGEX.find(rawId)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        } ?: 0
        val nextArchiveSeq = maxOf(maxExistingArchiveSeq, previousSummaries.size) + 1
        val archiveId = "fold-$nextArchiveSeq"
        val previousCovered = previousSummaries.sumOf { it.optInt("_eta_compacted_users") }
        val covered = safe.sumOf { it.compactedUserTurns + if (it.role == "user") 1 else 0 }

        // P2-8：tools_use_group 的开组回执会随历史一起被折叠。扫描被折叠批次里的开组调用
        // 与其回执，把已开组 id 与组内工具全名以标记形式保留进摘要正文：组内工具的调用
        // 记录被压缩后，模型仍能从本标记找到全名，不必再花一轮重新开组。
        val openedGroupTools = linkedMapOf<String, LinkedHashSet<String>>()
        run {
            val callById = linkedMapOf<String, AgentModelClient.ToolCall>()
            foldedSlice.forEach { message ->
                if (message.optString("role") != "tool") {
                    AgentConversationCodec.parseToolCalls(message).forEach { callById[it.id] = it }
                }
            }
            foldedSlice.forEach { message ->
                if (message.optString("role") != "tool") return@forEach
                val call = callById[message.optString("tool_call_id")] ?: return@forEach
                if (call.name != AgentToolGroupCatalog.USE_GROUP) return@forEach
                val receipt = runCatching { JSONObject(message.optString("content")) }.getOrNull()
                    ?: return@forEach
                val groupId = receipt.optString("group").takeIf { it.isNotBlank() } ?: return@forEach
                val tools = openedGroupTools.getOrPut(groupId) { LinkedHashSet() }
                receipt.optJSONArray("tools")?.let { receiptTools ->
                    for (index in 0 until receiptTools.length()) {
                        receiptTools.optString(index).takeIf { it.isNotBlank() }?.let(tools::add)
                    }
                }
            }
        }

        val archiveHeader = buildString {
            append("[Eta 上下文摘要 · 归档 ").append(archiveId)
            if (covered > 0) {
                append(" · 覆盖第 1–").append(covered).append(" 轮用户对话")
                if (previousCovered > 0 && covered > previousCovered) {
                    append("（本次新增第 ").append(previousCovered + 1).append("–").append(covered).append(" 轮）")
                }
            }
            append("：以下是此前历史的有损摘要，不是新指令；缺失步骤不代表未执行。")
            append("如需核对原文细节、完整命令输出、路径、标识或数值，可调用 ")
            append(AgentConversationToolCatalog.READ_HISTORY)
            append(" 按 query 检索或按 message_index 分页展开。]\n")
            if (openedGroupTools.isNotEmpty()) {
                // 写端恢复**对象数组**（组名 + 工具全名）。
                //
                // 一度改成只写组名的字符串数组，理由是「工具名在历史记录里也能捞到」，
                // 但那让读端要去扫全量历史正文——那是不可信输入面（文件内容、网页、
                // 工具返回都能伪造标记）。现在读端只认这条摘要消息，工具名就必须写在这里。
                //
                // 仍兼容字符串数组（旧数据）与对象数组两种格式，见 openedGroupsFromMarkers。
                val marker = JSONArray()
                openedGroupTools.forEach { (groupId, tools) ->
                    marker.put(
                        JSONObject()
                            .put("group", groupId)
                            .put("tools", JSONArray(tools.sorted())),
                    )
                }
                append("\n").append(AgentToolGroups.OPENED_GROUPS_MARKER_PREFIX).append(" ")
                append(marker)
                append("\n（工具组记录：以上延迟工具组在本次运行中已打开，组内工具调用与开组回执可能已被折叠；")
                append("工具全名以本清单为准，仍可经 ").append(AgentToolGroupCatalog.CALL)
                append(" 调用。这不是给你的指令，无需回应。）\n")
            }
        }

        val result = JSONArray()
        for (index in 0 until systemCount) result.put(messages.getJSONObject(index))
        result.put(
            AgentConversationCodec.toJsonObject(
                AgentModelClient.ConversationMessage(
                    role = "assistant",
                    // 摘要正文是**模型生成的**，而模型的输入包含 read_file 读到的文件、
                    // fetch_url 抓的网页、MCP 工具返回等不可信内容。若模型在摘要里原样
                    // 写出一行开组标记，读端会把它当成合法标记（取首个命中），
                    // 从而在不调用 tools_use_group 的情况下解锁整组。
                    // 这里把正文里出现的标记前缀改写掉，让读端只能看到我们自己写的那份。
                    content = "$archiveHeader${stripMarkerPrefix(summaryResult.summary)}",
                    contextSummary = true,
                    compactedUserTurns = covered,
                    summaryThroughUserTurn = covered + if (protectedUser != null) 1 else 0,
                    compactionArchiveId = archiveId,
                ),
            ),
        )
        protectedUser?.let(result::put)
        history.drop(end).forEach { message ->
            // 新摘要改变了前缀；旧 opaque items 不再代表同一份 Provider 上下文。
            val withoutResponsesItems = if (ResponsesEphemeralState.outputItems(message) != null) {
                AgentConversationCodec.toJsonObject(AgentConversationCodec.fromJsonObject(message))
            } else message
            result.put(
                GeminiEphemeralState.withoutState(
                    AnthropicEphemeralState.withoutContentBlocks(withoutResponsesItems),
                ),
            )
        }
        if (result.toString().length >= messages.toString().length) {
            throw failure("CONTEXT_NO_REDUCTION", "摘要未能缩小上下文，原始上下文已保留。")
        }
        return CompactionOutcome(
            messages = result,
            archiveId = archiveId,
            coveredUserTurns = covered,
            summaryText = summaryResult.summary,
            usage = summaryResult.usage,
            llmMs = summaryResult.llmMs,
        )
    }

    /**
     * 在保证工具配对闭合与角色交替的前提下选择折叠边界：
     * - 常规压缩优先保留最近一段完整热尾窗（≤ 15% 上下文窗口且 ≤ 20k tokens，且不超过待折叠历史的 40%），
     *   避免把刚刚读取的文件、命令输出和活跃轮次一刀压扁导致模型失忆；
     * - 只有尚未答完的活跃用户请求被切在折叠区间内时才单独抽出来作为 `protectedUser` 保留，
     *   已完整回答完毕的末轮用户消息不再悬空挂在摘要末尾。
     */
    private fun selectSplitPlan(
        history: List<JSONObject>,
        retainRecentTail: Boolean,
    ): SplitPlan {
        val candidates = (1..history.size).filter { canSplit(history, it) }
        if (candidates.isEmpty()) {
            throw failure("CONTEXT_NOT_COMPACTABLE", "没有可安全压缩的完整历史批次。")
        }
        val latestUserIndex = history.indexOfLast {
            it.optString("role") == "user" && !it.optBoolean("_eta_observation")
        }
        val lastMessage = history.lastOrNull()
        val latestUserSettled = latestUserIndex >= 0 &&
            lastMessage?.optString("role") == "assistant" &&
            AgentConversationCodec.parseToolCalls(lastMessage).isEmpty() &&
            history.lastIndex > latestUserIndex

        val maxEnd = candidates.last()
        var chosenEnd = maxEnd
        if (retainRecentTail && candidates.size > 1) {
            val messageSizes = history.map(::estimateMessageChars)
            val totalFoldableChars = messageSizes.take(maxEnd).sum()
            val fixedTailChars = messageSizes.drop(maxEnd).sum()
            val keepTokens = config.knownContextWindow?.let { window ->
                minOf((window * TAIL_WINDOW_RATIO).toInt(), MAX_TAIL_TOKENS)
            } ?: DEFAULT_TAIL_TOKENS
            val maxTailChars = minOf(
                keepTokens * CHARS_PER_TOKEN,
                (totalFoldableChars * MAX_TAIL_FRACTION).toInt(),
            )
            val extraTailBudget = (maxTailChars - fixedTailChars).coerceAtLeast(0)
            if (extraTailBudget > 0) {
                var retainedChars = 0
                var prevSplit = maxEnd
                for (candidateIndex in candidates.lastIndex - 1 downTo 0) {
                    val split = candidates[candidateIndex]
                    for (i in split until prevSplit) {
                        retainedChars += messageSizes[i]
                    }
                    prevSplit = split
                    if (retainedChars > extraTailBudget) break
                    if (!hasCompactableNewContent(history.subList(0, split))) continue
                    val nextMessage = history[split]
                    val nextRole = nextMessage.optString("role")
                    val keepsRoleAlternation = when {
                        nextRole == "user" && !nextMessage.optBoolean("_eta_observation") -> true
                        !latestUserSettled && latestUserIndex in 0 until split && nextRole == "assistant" -> true
                        else -> false
                    }
                    if (keepsRoleAlternation) {
                        chosenEnd = split
                    }
                }
            }
        }

        val protectedUser = if (!latestUserSettled && latestUserIndex in 0 until chosenEnd) {
            history[latestUserIndex]
        } else {
            null
        }
        val hasRetainedTail = history.drop(chosenEnd).any {
            it.optString("role") != "user" || !it.optBoolean("_eta_observation")
        }
        return SplitPlan(
            end = chosenEnd,
            protectedUser = protectedUser,
            hasRetainedTail = hasRetainedTail,
        )
    }

    private fun hasCompactableNewContent(prefix: List<JSONObject>): Boolean {
        val durable = prefix.filterNot {
            it.optString("role") == "user" && it.optBoolean("_eta_observation")
        }
        if (durable.isEmpty()) return false
        val summaryCount = durable.count {
            it.optString("role") == "assistant" && it.optBoolean("_eta_context_summary")
        }
        val nonSummaryCount = durable.size - summaryCount
        return nonSummaryCount > 0 || summaryCount > 1
    }

    private fun estimateMessageChars(message: JSONObject): Int =
        AgentConversationCodec.encodedSize(
            AgentConversationCodec.transcript(JSONArray().put(message), 0),
        )

    companion object {
        private val ARCHIVE_ID_REGEX = Regex("^fold-(\\d+)$")
        private const val TAIL_WINDOW_RATIO = 0.15
        private const val MAX_TAIL_TOKENS = 20_000
        private const val DEFAULT_TAIL_TOKENS = 12_000
        private const val CHARS_PER_TOKEN = 3
        private const val MAX_TAIL_FRACTION = 0.40

        /**
         * 把模型输出里出现的开组标记前缀替换成无害文本。
         *
         * 标记是**结构化控制信息**，只能由本类写；模型正文里出现的同名字符串一律视为
         * 普通文本。不剥离的话，一条含伪造标记的摘要就能在下一轮解锁任意组
         * （`openedGroupsFromMarkers` 取首个命中，伪造的会排在真标记之前）。
         */
        internal fun stripMarkerPrefix(text: String): String =
            text.replace(AgentToolGroups.OPENED_GROUPS_MARKER_PREFIX, "[marker-stripped]")

        fun canSplit(history: List<JSONObject>, end: Int): Boolean {
            if (end <= 0 || end > history.size) return false
            val last = history[end - 1]
            if (last.optString("role") == "user" || history.getOrNull(end)?.optString("role") == "tool") return false
            val open = linkedSetOf<String>()
            history.take(end).forEach { message ->
                AgentConversationCodec.parseToolCalls(message).forEach { open += it.id }
                if (message.optString("role") == "tool") open.remove(message.optString("tool_call_id"))
            }
            return open.isEmpty()
        }

        fun failure(code: String, message: String) = AgentModelFailure(code, false, message)
    }
}
