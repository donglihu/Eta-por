package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * 工具级关键词搜索（移植自 expressive 的 AgentToolSearch，适配当前单模块工作树）：
 * 对未打开延迟组里的工具按名字/描述评分排序，让模型按需加载单个工具，
 * 而不是为了一两个工具打开整组 schema。
 *
 * 与 [AgentToolGroups] 的单一事实源约定一致：候选范围由调用方
 * （[AgentModelClient.toolsFor] 在裁剪后收集）按逐工具开关/专家白名单预先圈定，
 * 这里只做纯文本匹配，不感知任何开关与权限——搜索不等于越权，
 * 解锁仍走 tools_use_group 同一套 run 内开组状态（[AgentToolGroupSession]）。
 *
 * 只返回语料里的名字，不执行目标工具；关键词不按正则解释，
 * `|`、`.*` 之类字符一律按字面处理。
 */
internal object AgentToolSearch {
    const val DEFAULT_RESULTS = 5

    /** 本树 MCP 模型名格式：`mcp_<serverPart>_<tool>_<8 位十六进制摘要>`（见 McpRunSnapshot.modelToolName）。 */
    private val MCP_NAME = Regex("""^mcp_(.+?)_(.+?)_[0-9a-f]{8}$""")
    private val SPLIT_CHARS = arrayOf(" ", "_", ".", "-")

    /** 一个可搜索的延迟工具：名字、描述、参数 schema 与所属延迟组（用于命中后整组解锁）。 */
    data class Candidate(
        val name: String,
        val description: String?,
        /** 组索引摘要之外可参与匹配的补充关键词；null 表示没有。 */
        val searchHint: String?,
        val mcp: Boolean,
        val groupId: String,
        /** 该工具的参数 schema：命中回执（tool_docs）随单直接给出，省一次开组往返。 */
        val parameters: JSONObject,
    )

    data class Hit(
        val name: String,
        val groupId: String,
        val score: Int,
    )

    private class Tokenized(
        val coarse: List<String>,
        val parts: List<String>,
        val full: String,
        val mcp: Boolean,
    )

    private fun tokenize(candidate: Candidate): Tokenized {
        val name = candidate.name
        val mcpMatch = if (candidate.mcp) MCP_NAME.find(name) else null
        return if (mcpMatch != null) {
            val (server, tool) = mcpMatch.destructured
            val coarse = listOf(server.lowercase(), tool.lowercase())
            val parts = coarse.flatMap { it.split(*SPLIT_CHARS).filter(String::isNotEmpty) }
            Tokenized(coarse, parts, parts.joinToString(" "), mcp = true)
        } else {
            // camelCase 拆词 + snake/kebab 分隔符拆词，保证「发送文本」能命中 sendText。
            val parts = name
                .replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
                .replace('_', ' ')
                .replace('-', ' ')
                .lowercase()
                .split(' ')
                .filter(String::isNotEmpty)
            Tokenized(listOf(name.lowercase()), parts, parts.joinToString(" "), mcp = false)
        }
    }

    /**
     * 对 [candidates] 评分并返回最高分的若干命中，分数降序、同分按名字稳定排序。
     *
     * 查询语法（与 expressive 对齐）：
     * - `select:name1,name2`：按名字精确选择，不做模糊匹配；
     * - `+term`：term 必须在名字分词或描述里出现，其余词只参与排序；
     * - 空格分隔关键词：全部词都要命中（AND），按综合得分排序。
     */
    fun search(
        query: String,
        candidates: List<Candidate>,
        maxResults: Int = DEFAULT_RESULTS,
    ): List<Hit> {
        if (candidates.isEmpty()) return emptyList()
        val select = Regex("""^select:(.+)$""", RegexOption.IGNORE_CASE).find(query.trim())
        if (select != null) {
            val byName = candidates.associateBy { it.name.lowercase() }
            return select.groupValues[1].split(',')
                .mapNotNull { requested ->
                    val name = requested.trim().lowercase()
                    byName[name]?.let { Hit(it.name, it.groupId, Int.MAX_VALUE) }
                }
                .distinctBy { it.name }
                .take(maxResults.coerceAtLeast(1))
        }
        val text = query.lowercase().trim()
        if (text.isEmpty()) return emptyList()
        // MCP 工具名前缀直达：模型看到组索引里的 mcp_ 名后常会直接抄前缀。
        if (text.startsWith("mcp_")) {
            val prefixHits = candidates
                .filter { it.name.lowercase().startsWith(text) }
                .take(maxResults.coerceAtLeast(1))
                .map { Hit(it.name, it.groupId, Int.MAX_VALUE) }
            if (prefixHits.isNotEmpty()) return prefixHits
        }
        // 查询侧也要分词：候选名被拆成 parts，查询却按整串比，
        // 于是模型照抄带下划线的原始工具名（apk_workspace_open）必然 0 分 → NO_MATCHING_TOOLS。
        // 这里把整串与它的分词结果都作为关键词，整串额外给权重，保证精确抄名也能命中。
        val rawTerms = text.split(' ').filter(String::isNotEmpty)
        val expanded = rawTerms.flatMap { term ->
            val stripped = term.removePrefix("+")
            if (stripped.contains('_') || stripped.contains('.') || stripped.contains('-')) {
                listOf(term, stripped) + stripped.split('_', '.', '-').filter(String::isNotEmpty)
            } else {
                listOf(term)
            }
        }.distinct()
        val required = expanded.filter { it.length > 1 && it.startsWith("+") }.map { it.drop(1) }
        val keywords = if (required.isEmpty()) {
            expanded
        } else {
            required + expanded.filter { it.length <= 1 || !it.startsWith("+") }
        }
        // \b 基于 ASCII \w：中文词两侧都是非 \w，词边界恒不成立，描述里的中文关键词永远匹配不上。
        // 含非 ASCII 的词改用纯 contains。
        val patterns = keywords.associateWith { term ->
            if (term.all { it.code < 128 }) Regex("\\b${Regex.escape(term)}\\b") else null
        }
        return candidates.asSequence()
            .map { candidate -> candidate to tokenize(candidate) }
            .mapNotNull { (candidate, tokenized) ->
                val description = candidate.description?.lowercase().orEmpty()
                // 组 id（如 mcp:a8c4c85c）与组摘要也算可匹配文本：
                // 模型常按「服务器/组」而不是按单个工具名搜索，早前这类查询必然 0 分。
                val hint = (candidate.searchHint.orEmpty() + " " + candidate.groupId).lowercase()
                // 必含词不满足直接淘汰：这是模型表达「必须是这类工具」的手段。
                val matched = required.all { term ->
                    tokenized.parts.any { part -> part.contains(term) } ||
                        tokenized.coarse.any { part -> part.contains(term) } ||
                        patterns[term]?.containsMatchIn(description) == true ||
                        patterns[term]?.containsMatchIn(hint) == true
                }
                if (!matched) return@mapNotNull null
                var score = 0
                for (term in keywords) {
                    val mcpBonus = if (tokenized.mcp) 2 else 0
                    when {
                        tokenized.parts.contains(term) -> score += 10 + mcpBonus
                        tokenized.parts.any { part -> part.contains(term) } -> score += 5 + mcpBonus
                    }
                    when {
                        tokenized.coarse.contains(term) -> score += 10 + mcpBonus
                        tokenized.coarse.any { part -> part.contains(term) } -> score += 3 + mcpBonus
                    }
                    // 整串（含下划线原样抄名）命中给高权重：这是精确抄名的最强信号。
                    if (tokenized.parts.joinToString("_") == term) score += 12 + mcpBonus
                    if (tokenized.full.contains(term) && score == 0) score += 3
                    if (hint.isNotEmpty() && patterns[term]?.containsMatchIn(hint) == true) score += 4
                    if (patterns[term]?.containsMatchIn(description) == true) score += 2
                }
                if (score <= 0) null else Hit(candidate.name, candidate.groupId, score)
            }
            .sortedWith(compareByDescending<Hit> { it.score }.thenBy(Hit::name))
            .take(maxResults.coerceAtLeast(1))
            .toList()
    }
}

/**
 * `tools_search` 的命中/空结果回执；schema 由 [AgentToolGroupCatalog] 统一下发，
 * 执行体在 [AgentLoop]（与 tools_use_group 同一族：只改 run 内开组状态，不碰设备）。
 */
internal object AgentToolSearchCatalog {

    /**
     * 命中回执。列出命中的工具（按组分节）与其参数 schema（tool_docs），并说明解锁语义：
     * 与 tools_use_group 相同的开组语义——命中的组本轮已打开，
     * 当轮即可经 tool_call 调用，下一轮起按全名转正为普通函数直调。
     *
     * [unlockedGroups] 是本次真正打开的组；[alreadyOpenGroups] 是命中但此前已打开的组；
     * [unavailableGroups] 是命中但被开关/白名单挡住开不了的组，明确告知模型别再尝试。
     */
    fun result(
        query: String,
        hits: List<AgentToolSearch.Hit>,
        labels: Map<String, String>,
        toolDocs: List<Pair<String, JSONObject>>,
        unlockedGroups: Set<String>,
        alreadyOpenGroups: Set<String>,
        unavailableGroups: Map<String, String>,
        /**
         * 窄放行档下真正放行的**工具名**（不是组）。
         *
         * 必须单开一个参数：塞进 [unlockedGroups] 会让 `unlocked_groups` 字段里混进工具名，
         * 模型按组名去 `tools_use_group` 打开时必然失败。
         */
        unlockedTools: Set<String> = emptySet(),
    ): String {
        val byGroup = hits.groupBy { it.groupId }
        val lines = JSONArray()
        byGroup.forEach { (groupId, groupHits) ->
            lines.put(
                JSONObject()
                    .put("group", groupId)
                    .put("group_label", labels[groupId] ?: groupId)
                    .put("matched_tools", JSONArray(groupHits.map { it.name })),
            )
        }
        val docs = JSONArray()
        toolDocs.forEach { (name, parameters) ->
            docs.put(JSONObject().put("name", name).put("parameters", parameters))
        }
        val payload = JSONObject()
            .put("ok", true)
            .put("query", query)
            .put("matches", lines)
            .put("tool_docs", docs)
            .put("unlocked_groups", JSONArray(unlockedGroups.sorted()))
        if (unlockedTools.isNotEmpty()) {
            payload.put("unlocked_tools", JSONArray(unlockedTools.sorted()))
        }
        if (alreadyOpenGroups.isNotEmpty()) {
            payload.put("already_open_groups", JSONArray(alreadyOpenGroups.sorted()))
        }
        if (unavailableGroups.isNotEmpty()) {
            payload.put("unavailable_groups", JSONObject(unavailableGroups))
        }
        payload.put(
            "message",
            if (unlockedTools.isNotEmpty()) {
                // 窄放行档：只放行命中的工具，同组其它工具仍不下发，文案必须说清边界，
                // 否则模型会去调同组的「兄弟工具」并撞 UNKNOWN_TOOL。
                "命中工具已放行：本轮即可经 ${AgentToolGroupCatalog.CALL}" +
                    "(tool=\"工具名\", arguments=\"{参数 JSON}\") 调用，参数见 tool_docs；" +
                    "只调用上面列出的名字（同组其它工具本轮未放行）。" +
                    "unavailable_groups 里的组开不了，不要重试。"
            } else {
                "命中的工具所属组已打开：本轮即可经 ${AgentToolGroupCatalog.CALL}" +
                    "(tool=\"工具名\", arguments=\"{参数 JSON}\") 调用，参数见 tool_docs；" +
                    "下一轮起组内工具按全名转正下发，直接按工具名调用即可。" +
                    "只调用上面列出的名字；unavailable_groups 里的组开不了，不要重试。"
            },
        )
        return payload.toString()
    }

    fun noMatches(query: String, knownGroups: List<String>, openedGroups: List<String> = emptyList()): String =
        JSONObject()
            .put("ok", false)
            .put("code", "NO_MATCHING_TOOLS")
            .put("query", query)
            .put("available_groups", JSONArray(knownGroups.sorted()))
            .apply {
                if (openedGroups.isNotEmpty()) put("opened_groups", JSONArray(openedGroups.sorted()))
            }
            .put(
                "message",
                "没有匹配的延迟工具。" +
                    (if (openedGroups.isNotEmpty()) {
                        // 已开组的工具已经转正下发，再搜当然搜不到；早前文案只提「本轮目录里已有的
                        // 工具」，模型会误以为搜索坏了而反复重试。
                        "已打开的组（${openedGroups.sorted().joinToString(",")}）里的工具已转正，" +
                            "直接按工具全名调用即可，不需要再搜索；"
                    } else {
                        "本轮目录里已有的工具不在此搜索范围、无需加载；"
                    }) +
                    "其余情况检查拼写、换更宽泛的关键词（支持下划线原样抄名与中文描述词），" +
                    "或明确知道要哪一组时用 " + AgentToolGroupCatalog.USE_GROUP + " 直接整组打开。",
            )
            .put("retryable", true)
            .put(
                "next_step",
                "换更宽泛的关键词重新 tools_search，或明确知道组时用 tools_use_group 整组打开；" +
                    "已开组工具直接按全名调用。",
            )
            .toString()

    fun invalidQuery(): String = AgentToolErrorEnvelope.json(
        code = "INVALID_TOOL_ARGUMENTS",
        message = "query 必须是非空字符串；示例：{\"query\":\"发送文本\"} 或 {\"query\":\"select:tap,terminal\"}。",
        retryable = true,
        nextStep = "把 query 改成非空字符串后重新调用 tools_search；不要原样重发。",
    )
}
