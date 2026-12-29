package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * 「工具按需加载」的三个入口、run 级开组状态与转发解包。
 *
 * 与 `docs/TOOL_GROUP_LOADING.md` 的关键差异（有意为之，理由都在这里）：
 *
 * 1. **解包点唯一**：只在 [AgentLoop.executeTool] 的入口处把 `tool_call` 还原成真实工具调用，
 *    之后五道闸（计划模式、专家白名单、工具白名单、复盘白名单、能力码）、资源域键、审批卡、
 *    逐工具开关看到的都是真名。[AgentLocalTools] 内递归展开会让所有闸门只看到 `tool_call`，
 *    等于给被禁工具开一条通用后门。
 * 2. **nativeGroups（组转正）**：已打开的组在下一轮由 [AgentToolDirectory.holdDeferredGroups]
 *    把组内工具按全名转正并入目录，tools 前缀随开组变化，由 `toolsForRound` 每轮重算。
 *    转发解包（[resolve]）仍保留：未开组的组内调用与转正前的首轮都要经过它，解包点依旧唯一。
 *    弱模型写不对 `arguments` 的风险由 schema 内的完整示例与 `INVALID_TOOL_ARGUMENTS` 回灌兜住。
 * 3. **不做关键词预开组**：命中率靠猜，猜错就是白付一组 schema 或反复开组。
 */
internal object AgentToolGroupCatalog {

    /** 打开整组。 */
    const val USE_GROUP = "tools_use_group"

    /** 转发到组内工具。 */
    const val CALL = "tool_call"

    /** 按关键词搜索延迟工具（命中解锁所属组）。 */
    const val SEARCH = "tools_search"

    /** 三个入口自身：任何模式下都要在目录里，否则机制不可用。 */
    val entryToolNames: Set<String> = setOf(USE_GROUP, CALL, SEARCH)

    /**
     * 把两个入口追加到目录末尾。
     *
     * 顺序固定（先 `tools_use_group` 再 `tool_call`），保证同一档位下请求字节稳定。
     * 两个入口同样过逐工具开关：关掉后不声明，「关了就不出现」的语义与其它工具一致。
     */
    fun appendSchemas(
        tools: JSONArray,
        includeUseGroup: Boolean = true,
        includeCall: Boolean = true,
        includeSearch: Boolean = true,
    ) {
        if (includeUseGroup) tools.put(useGroupSchema())
        if (includeCall) tools.put(callSchema())
        if (includeSearch) tools.put(searchSchema())
    }

    private fun useGroupSchema(): JSONObject = AgentToolSchema.function(
        name = USE_GROUP,
        description = "打开一个延迟加载的工具组，返回该组包含的工具清单与用法。打开后本轮即可用 " +
            "$CALL(tool, arguments) 调用组内工具。只开当前任务真正要用的组，不要一次全开。",
        parameters = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put(
                        "group",
                        JSONObject()
                            .put("type", "string")
                            .put("description", "组 id，取值见系统提示里的延迟加载工具组索引。"),
                    )
                    .put(
                        "reason",
                        JSONObject()
                            .put("type", "string")
                            .put("description", "一句话说明为什么需要这组工具。"),
                    ),
            )
            .put("required", JSONArray().put("group")),
    )

    private fun callSchema(): JSONObject = AgentToolSchema.function(
        name = CALL,
        description = "调用延迟加载组里的工具。必须同时提供 tool 与 arguments 两个字段（缺一会被拒绝）：tool 必须取自最近一次 $USE_GROUP / $SEARCH 回执 tools 列表，一字不差——本地工具用真名（如 tap、terminal），MCP 工具必须用完整全名（mcp_ 前缀、含末尾摘要，不要自行缩写或改写大小写）。arguments 填该工具参数的 JSON 对象" +
            "（字符串形式，不是嵌套结构）。示例：tool=\"tap\", arguments=\"{\\\"x\\\":500,\\\"y\\\":800," +
            "\\\"coordinate_space\\\":\\\"normalized\\\"}\"。常驻组（basic）的工具可直接调用，不要经本工具转发。MCP 示例：tool=\"mcp_a8c4c85c_device_ping_ab12cd34\", arguments=\"{}\"。",
        parameters = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put(
                        "tool",
                        JSONObject()
                            .put("type", "string")
                            .put("description", "要调用的工具名：取自最近一次 tools_use_group / tools_search 回执 tools 列表；本地工具用真名，MCP 工具用 mcp_ 前缀的完整全名（含末尾摘要）。"),
                    )
                    .put(
                        "arguments",
                        JSONObject()
                            .put("type", "string")
                            .put(
                                "description",
                                "该工具参数的 JSON 对象字符串，例如 {\"path\":\"/sdcard/a.txt\"}；" +
                                    "无参数时填 {}。",
                            ),
                    ),
            )
            .put("required", JSONArray().put("tool").put("arguments")),
    )

    private fun searchSchema(): JSONObject = AgentToolSchema.function(
        name = SEARCH,
        description = "按关键词搜索延迟加载的工具，命中的工具所属组自动打开（与 $USE_GROUP 相同的开组语义），" +
            "回执列出命中工具与参数，当轮即可经 $CALL 调用。只需要一两个工具时用本工具，不必打开整组。" +
            "查询语法：\"select:工具名1,工具名2\" 精确选择；空格分隔关键词（须全部命中）；" +
            "\"+词\" 表示该词必须出现在工具名或描述里。不支持正则。",
        parameters = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put(
                        "query",
                        JSONObject()
                            .put("type", "string")
                            .put("description", "关键词、\"+词\" 必含词，或 \"select:名字1,名字2\"。用组索引摘要里的词。"),
                    )
                    .put(
                        "max_results",
                        JSONObject()
                            .put("type", "integer")
                            .put("description", "最多返回的命中数（默认 5，最大 20）。"),
                    ),
            )
            .put("required", JSONArray().put("query")),
    )

    // —— 解包（纯函数，可单测，不碰 Android） ——

    internal sealed interface EffectiveCall {
        /** 不是转发入口，原样执行。 */
        data class Direct(val call: AgentModelClient.ToolCall) : EffectiveCall

        /** `tool_call`：内层才是真正要执行的工具。 */
        data class Forwarded(
            val outer: AgentModelClient.ToolCall,
            val inner: AgentModelClient.ToolCall,
            val group: String,
        ) : EffectiveCall

        /**
         * 转发不成立：以错误码回灌，不进闸门也不执行。
         *
         * [targetTool]/[targetGroup] 只在「目标明确、只是组未打开/未放行」时填写，
         * 供 [AgentLoop] 自动开组后同轮重解包；其余拒绝为 null，不触发自动开组。
         */
        data class Rejected(
            val code: String,
            val message: String,
            val targetTool: String? = null,
            val targetGroup: String? = null,
        ) : EffectiveCall
    }

    /**
     * 把一次工具调用还原成「实际要执行什么」。
     *
     * @param openedGroups 本次 run 已打开的组 id。
     * @param disabledTools 工具能力页关掉的工具名。
     *
     * 为什么这里也要判 [disabledTools]：被关掉的工具在目录侧已被过滤，
     * `heldSchemas` 里自然没有它，转发会在参数校验阶段报「不在目录里」——
     * 那是**另一套说法**，与 `OFF` 档直调时得到的 `TOOL_DISABLED` 不一致。
     * 验收口径是「同一个错误码」，所以这里早一步给出统一拒绝。
     */
    fun resolve(
        call: AgentModelClient.ToolCall,
        openedGroups: Set<String>,
        disabledTools: Set<String> = emptySet(),
        view: AgentToolGroupView = AgentToolGroupView.static(),
        /**
         * 窄放行过的组 id（只放行了其中部分工具）。
         *
         * [openedGroups] 是「按组统计」口径（回执、摘要都用它），窄放行的组也在里面；
         * 但**转发判定**必须知道哪些组只是子集放行，否则 `tool_call` 能调到未点名的兄弟工具，
         * 等于绕开窄放行。默认空集 = 没有窄放行组，行为与改动前逐字节一致。
         */
        narrowedGroups: Set<String> = emptySet(),
        /** 逐工具放行的工具名（窄放行档下真正可转发的名字）。 */
        openedToolNames: Set<String> = emptySet(),
    ): EffectiveCall {
        if (call.name != CALL) return EffectiveCall.Direct(call)
        val args = runCatching { JSONObject(call.argumentsJson.ifBlank { "{}" }) }.getOrNull()
            ?: return EffectiveCall.Rejected(
                "INVALID_TOOL_ARGUMENTS",
                "$CALL.arguments 必须是 JSON 对象字符串，例如 {\"tool\":\"tap\",\"arguments\":\"{}\"}",
            )
        // tool 是标准选择器；一旦给了它，其他平铺键可以是目标工具自己的参数。
        // 键名做大小写归一：模型偶尔写 Tool / TOOL / toolName，语义与 tool 完全相同，
        // 按精确键名判死会让一条完全可执行的调用白报「缺少 tool 字段」。
        val explicitTool = args.opt("tool") ?: args.optIgnoreCase("tool") ?: args.optIgnoreCase("toolName")
        if (args.has("tool") && explicitTool !is String) {
            return EffectiveCall.Rejected("INVALID_TOOL_ARGUMENTS", "$CALL.tool 必须是工具真名字符串")
        }
        // 信封套一层（{"arguments":{"tool":"x","arguments":"{}"}} 或
        // {"arguments":"{\"tool\":\"x\",\"arguments\":\"{}\"}"}）是模型最常见的写法之一。
        // 顶层只看到 arguments 时先解开这一层再判定，否则会误报「没有明确目标」。
        val unwrapped = unwrapNestedEnvelope(args)
        val effectiveArgs = unwrapped ?: args
        val canonical = (explicitTool as? String)?.trim().orEmpty()
            .ifEmpty { (effectiveArgs.opt("tool") as? String)?.trim().orEmpty() }
        val nestedFunction = effectiveArgs.optJSONObject("function")
        val alias = effectiveArgs.stringField("tool_name")
        val functionName = nestedFunction?.stringField("name") ?: effectiveArgs.stringField("function")
        if (canonical.isEmpty() && alias.isNotEmpty() && functionName.isNotEmpty() && alias != functionName) {
            return EffectiveCall.Rejected(
                "INVALID_TOOL_ARGUMENTS", "$CALL 内的目标字段互相冲突；请只使用 tool 字段指定一个工具",
            )
        }
        val targetKey = when {
            canonical.isNotEmpty() -> "tool"
            functionName.isNotEmpty() -> "function"
            alias.isNotEmpty() -> "tool_name"
            hasLegacyNamedEnvelope(effectiveArgs) -> "name"
            else -> return EffectiveCall.Rejected(
                "INVALID_TOOL_ARGUMENTS",
                "$CALL 缺少 tool 字段（本次没有明确目标，未执行）；从 $SEARCH 或开组回执取得完整名后重发。" +
                    "格式：{\"tool\":\"工具完整名\",\"arguments\":\"{}\"}",
            )
        }
        val tool = when (targetKey) {
            "tool" -> canonical
            "function" -> functionName
            else -> effectiveArgs.stringField(targetKey)
        }
        // 必须带 openedGroups：漏传会让短名一律判 null，tool_call 转发彻底失效。
        val mcpMatch = if (view.groupOf(tool) == null) {
            view.matchMcpName(tool)
        } else {
            null
        }
        mcpTargetProblem(mcpMatch)?.let { (code, message) -> return EffectiveCall.Rejected(code, message) }
        val resolvedTool = (mcpMatch as? AgentToolGroupView.McpMatch.Registered)?.modelName ?: tool
        val group = view.groupOf(resolvedTool)
        val deferred = group != null && group != AgentToolGroups.BASIC
        return when {
            group == null -> EffectiveCall.Rejected(
                "UNKNOWN_TOOL",
                unknownToolMessage(resolvedTool, view),
            )
            !deferred -> EffectiveCall.Rejected(
                "TOOL_NOT_DEFERRED",
                if (resolvedTool == "update_plan" || resolvedTool == "update_goal") {
                    // 计划/目标工具按模式二选一声明：说「直接调用即可」在对方模式下是错的，
                    // 目录里压根没有它。指路到本轮真正声明的那个。
                    "$resolvedTool 是常驻工具，不要经 $CALL 转发；它只在对应模式下声明" +
                        "（计划模式 update_plan / 目标模式 update_goal），" +
                        "若本轮目录里没有它，改用目录里声明的另一个，不要原样重试"
                } else {
                    "$resolvedTool 属于常驻组，直接调用即可，不要经 $CALL 转发"
                },
            )
            // 组级闸门必须同时认「整组已开」与「该组被窄放行」：
            // 调用方传进来的 openedGroups 是 fullyOpenedGroups()（已剔除窄放行组），
            // 只看它会让窄放行组直接命中这一支，下面的 TOOL_NOT_OPENED 永远不可达，
            // 连被点名放行的那个工具都调不了。
            group !in openedGroups && group !in narrowedGroups -> EffectiveCall.Rejected(
                "TOOL_GROUP_NOT_OPEN",
                "组 $group 未打开：先调用 $USE_GROUP(group=\"$group\")，再用 $CALL 调用 $resolvedTool",
                targetTool = resolvedTool,
                targetGroup = group,
            )
            // 窄放行的组只认点名的工具：未点名的兄弟工具必须回明确错误，
            // 而不是让它经 tool_call 偷偷跑起来（那样窄放行就只是目录层的装饰）。
            group in narrowedGroups && resolvedTool !in openedToolNames -> EffectiveCall.Rejected(
                "TOOL_NOT_OPENED",
                "工具 $resolvedTool 本轮未放行（组 $group 只放行了搜索结果命中的工具）；" +
                    "用 $SEARCH 搜到它，或先用 $USE_GROUP(group=\"$group\") 打开整组",
                targetTool = resolvedTool,
                targetGroup = group,
            )
            // 与 OFF 档的执行侧拒绝同一个码（AgentToolGuard.CODE_TOOL_DISABLED）。
            resolvedTool in disabledTools -> EffectiveCall.Rejected(
                "TOOL_DISABLED",
                "$resolvedTool 已在工具能力页关闭，本次未执行；需要时先在该页重新打开，下一轮生效",
            )
            else -> {
                val functionEnvelope = nestedFunction.takeIf { targetKey == "function" }
                val outerArguments = effectiveArgs.has("arguments")
                val nestedArguments = functionEnvelope?.has("arguments") == true
                if (outerArguments && nestedArguments) {
                    return EffectiveCall.Rejected(
                        "INVALID_TOOL_ARGUMENTS", "$CALL 同时收到两份参数；请只保留一份 arguments",
                    )
                }
                // 没有封装参数时，保留平铺业务键，只移除实际充当选择器的键。
                val raw = when {
                    outerArguments -> effectiveArgs.opt("arguments")
                    nestedArguments -> functionEnvelope?.opt("arguments")
                    else -> JSONObject(effectiveArgs.toString()).apply {
                        remove(targetKey)
                        if (targetKey == "function" && alias == tool) remove("tool_name")
                        if (targetKey != "tool") remove("tool")
                    }
                }
                val rawArguments = when {
                    raw == null || raw == JSONObject.NULL -> "{}"
                    raw is JSONObject -> raw.toString()
                    raw is String -> raw.ifBlank { "{}" }
                    else -> return EffectiveCall.Rejected(
                        "INVALID_TOOL_ARGUMENTS",
                        "$CALL.arguments 必须是该工具参数的 JSON 对象字符串",
                    )
                }
                EffectiveCall.Forwarded(
                    outer = call,
                    inner = call.copy(name = resolvedTool, argumentsJson = rawArguments),
                    group = group,
                )
            }
        }
    }

    private fun JSONObject.stringField(key: String): String = (opt(key) as? String)?.trim().orEmpty()

    /**
     * 单独的 name 可能是业务参数；兼容它的前提是外层确实长得像命名调用封装。
     *
     * 早前要求「除 name/arguments/tool 之外一个键都不许有」，于是
     * `{"name":"tap","arguments":"{}","reason":"..."}` 这种多带一个业务键的合法调用被判成
     * 「缺少 tool 字段」。现在只要求「name 非空 + arguments 类型合法」，
     * 额外键当作目标工具自己的平铺参数保留（与 tool 分支的处理一致）。
     */
    private fun hasLegacyNamedEnvelope(args: JSONObject): Boolean {
        val arguments = args.opt("arguments")
        return (arguments is JSONObject || arguments is String) && args.stringField("name").isNotEmpty()
    }

    /** 大小写不敏感取字段：模型写 Tool / TOOL / toolName 时语义相同。 */
    private fun JSONObject.optIgnoreCase(key: String): Any? {
        val direct = opt(key)
        if (direct != null) return direct
        val match = keys().asSequence().firstOrNull { it.equals(key, ignoreCase = true) } ?: return null
        return opt(match)
    }

    /**
     * 解开「信封套在 arguments 里」的一层。
     *
     * 两种写法都真实出现过：
     * 1. `{"arguments":{"tool":"tap","arguments":"{}"}}`
     * 2. `{"arguments":"{\"tool\":\"tap\",\"arguments\":\"{}\"}"}`
     *
     * 只在顶层没有可用选择器时解一层（不递归），避免把目标工具自己的
     * `arguments.tool` 业务字段误当成转发信封。
     */
    private fun unwrapNestedEnvelope(args: JSONObject): JSONObject? {
        if (args.has("tool") || args.has("tool_name") || args.has("function") || args.has("name")) return null
        val inner = when (val raw = args.opt("arguments")) {
            is JSONObject -> raw
            is String -> runCatching { JSONObject(raw) }.getOrNull()
            else -> null
        } ?: return null
        val hasSelector = inner.has("tool") || inner.has("tool_name") ||
            inner.has("function") || inner.has("name")
        return inner.takeIf { hasSelector }
    }

    /** 类型诊断用于落盘定位缺字段与类型错误，不包含任何参数值。 */
    fun argumentKind(value: Any?): String = when {
        value == null -> "missing"
        value === JSONObject.NULL -> "null"
        value is JSONObject -> "object"
        value is JSONArray -> "array"
        value is String -> "string"
        value is Number -> "number"
        value is Boolean -> "boolean"
        else -> "other"
    }

    fun forwardArgumentShape(call: AgentModelClient.ToolCall): String {
        val args = runCatching { JSONObject(call.argumentsJson) }.getOrNull()
        val fields = listOf("tool", "tool_name", "function", "name", "arguments").joinToString(" ") { key ->
            "$key=${argumentKind(args?.opt(key))}"
        }
        val function = args?.optJSONObject("function")
        return "input=${call.forwardedInputKind ?: "unknown"} envelope=${if (args == null) "invalid" else "object"} " +
            "$fields function_name=${argumentKind(function?.opt("name"))} " +
            "function_arguments=${argumentKind(function?.opt("arguments"))}"
    }

    internal data class RoundEntry(val name: String, val rejection: EffectiveCall.Rejected? = null)

    /** 原生直调只归一化明确带 MCP 前缀的名字；能否执行仍取决于该轮声明的目录。 */
    fun resolveRoundEntry(
        toolName: String,
        declaredNames: Set<String>,
        disabledTools: Set<String> = emptySet(),
        expertAllowed: ((String) -> Boolean)? = null,
        session: AgentToolGroupSession? = null,
    ): RoundEntry {
        if (toolName in declaredNames) return RoundEntry(toolName)
        val view = session?.view
        val match = if (view != null && toolName.startsWith("mcp_", ignoreCase = true)) {
            // 带上已打开组：短名只有落在已开组里才认，否则不许跨服务器静默改投。
            view.matchMcpName(toolName)
        } else {
            null
        }
        val canonical = (match as? AgentToolGroupView.McpMatch.Registered)?.modelName ?: toolName
        if (canonical in declaredNames) return RoundEntry(canonical)
        val (code, message) = when {
            canonical in disabledTools -> "TOOL_DISABLED" to
                "$canonical 已在工具能力页关闭，本轮未执行；需要时先在该页重新打开，下一轮生效"
            expertAllowed?.invoke(canonical) == false -> "TOOL_NOT_ALLOWED_BY_EXPERT" to
                "$canonical 不在当前专家的工具集内，本轮未执行；要放宽请修改专家定义或取消召唤"
            // 计划/目标工具按模式二选一声明（见 AgentToolCatalog）：对方模式下调它，
            // 通用「不在目录里」只会让模型再猜一轮。按本轮实际声明的那个明确指路，
            // 且必须排在 session 分支之前——组加载开/关两档都要给同一套说法。
            canonical == "update_plan" || canonical == "update_goal" ->
                planGoalModeGuidance(canonical, declaredNames)
            session != null -> notAvailableMessage(canonical, session.view, session.openedGroups())
            else -> {
                val suggestions = similarNames(canonical, declaredNames)
                val hint = if (suggestions.isEmpty()) {
                    "请使用本轮目录已声明的工具"
                } else {
                    "相近的已声明工具：" + suggestions.joinToString("、") + "；请确认是否写错了名字"
                }
                "TOOL_NOT_AVAILABLE" to
                    "工具「$canonical」不在本轮工具目录里（未声明或未开放），本次未执行。$hint"
            }
        }
        return RoundEntry(canonical, EffectiveCall.Rejected(code, message))
    }

    /**
     * 计划/目标工具跨模式调用的指路文案。
     *
     * 判据只看本轮目录实际声明了哪个：声明了对方工具 = 当前是对方模式，改用它；
     * 两个都没声明 = 本入口禁用清单工具（如子代理），直接推进、不要输出清单。
     * 不双声明两个工具：两块面板互斥是既有设计（见 AgentToolCatalog 注释）。
     */
    private fun planGoalModeGuidance(tool: String, declaredNames: Set<String>): Pair<String, String> = when {
        tool == "update_plan" && "update_goal" in declaredNames -> "PLAN_MODE_OFF" to
            "当前不是计划模式（本轮目录声明的是 update_goal），update_plan 不在目录里、本次未执行。" +
                "改用 update_goal 提交目标、验收条件与步骤；不要再调 update_plan，也不要用文字代替清单。"
        tool == "update_plan" -> "PLAN_MODE_OFF" to
            "update_plan 未在本轮目录声明（计划模式未开启或本入口禁用计划工具），本次未执行。" +
                "直接按用户要求推进任务，不要输出计划清单，也不要用文字代替清单。"
        "update_plan" in declaredNames -> "GOAL_MODE_OFF" to
            "当前是计划模式（本轮目录声明的是 update_plan），update_goal 不在目录里、本次未执行。" +
                "改用 update_plan 提交完整计划清单并回写状态；不要再调 update_goal。"
        else -> "GOAL_MODE_OFF" to
            "update_goal 未在本轮目录声明（目标模式未开启或本入口禁用目标工具），本次未执行。" +
                "直接按用户要求推进任务，不要输出目标清单，也不要用文字代替清单。"
    }

    private fun mcpTargetProblem(match: AgentToolGroupView.McpMatch?): Pair<String, String>? = when (match) {
        AgentToolGroupView.McpMatch.OmittedByLimit -> "MCP_TOOL_LIMIT_REACHED" to
            "目标在 MCP 目录中，但超出本次运行的注册上限；打开组或重试本次调用不会使其出现。"
        AgentToolGroupView.McpMatch.Ambiguous -> "AMBIGUOUS_MCP_TOOL" to
            "MCP 别名对应多个目标；请确认服务器并使用工具回执中的完整名。"
        // 短名命中但组未开：直接给出「先开哪一组、之后用哪个全名」。
        // 早前这里返回 null，上层只能回「未知工具：xxx」，模型于是放弃这台服务器
        // 或改用别的服务器的相近工具（用户看到的「引用 autojs，实际用了清风」）。
        else -> null
    }

    /**
     * UNKNOWN_TOOL 的纠正文案。
     *
     * MCP 名对不上时光说「用完整名」，模型往往还在猜：把该 server 组登记的真名直接列出来
     * （MCP 组成员就是 modelToolName），让它照抄。server 前缀认不出（组不存在）才退回
     * 通用文案；非 MCP 名维持原样。
     */
    private fun unknownToolMessage(tool: String, view: AgentToolGroupView): String {
        if (!tool.startsWith("mcp_", ignoreCase = true)) {
            val suggestions = similarNames(tool, knownToolNames(view))
            val hint = if (suggestions.isEmpty()) {
                "请改用本轮目录已声明的工具名"
            } else {
                "相近的工具名：" + suggestions.joinToString("、") + "；请确认是否写错了名字"
            }
            return "未知工具：$tool，不在本轮工具目录里。$hint"
        }
        val serverPart = tool.substring(4).substringBefore('_')
        val members = view.deferredGroups.firstOrNull {
            it.id.equals("${AgentToolGroups.MCP_GROUP_PREFIX}$serverPart", ignoreCase = true)
        }?.toolNames?.sorted().orEmpty()
        return if (members.isEmpty()) {
            "未知 MCP 工具：$tool；必须使用开组回执 tools 列表里的完整名（含末尾摘要，不要自行缩写），" +
                "或开组后的下一轮按全名直接调用"
        } else {
            "未知 MCP 工具：$tool；该服务器可用工具的真名：" + members.joinToString("、") +
                "。必须使用完整名（含末尾摘要，不要自行缩写），可经 $CALL 转发或开组后的下一轮按全名直接调用"
        }
    }

    /**
     * 目录里没有这个名字时给模型的说明。
     *
     * 延迟组工具**直接按真名调用**是最常见的失败模式（模型知道工具名，但没先开组）。
     * 通用文案「工具未在本轮能力目录中提供」会让它换工具硬凑；这里直接告诉它先开哪一组。
     */
    fun notAvailableMessage(
        toolName: String,
        view: AgentToolGroupView = AgentToolGroupView.static(),
        openedGroups: Set<String> = emptySet(),
    ): Pair<String, String> {
        val group = view.groupOf(toolName)
        if (group == null && toolName.startsWith("mcp_", ignoreCase = true)) {
            return mcpTargetProblem(view.matchMcpName(toolName))
                ?: ("UNKNOWN_TOOL" to unknownToolMessage(toolName, view))
        }
        if (group != null && group in openedGroups) {
            return "TOOL_NOT_AVAILABLE" to
                "组 $group 已打开，但 $toolName 尚未在该轮声明。若开组回执列出了该工具，当轮用 $CALL，或下一轮按完整名调用。"
        }
        return if (group != null && group != AgentToolGroups.BASIC) {
            "TOOL_GROUP_NOT_OPEN" to
                "$toolName 属于延迟加载的组 $group，schema 未随本轮请求下发。" +
                "先调用 $USE_GROUP(group=\"$group\") 打开，再用 $CALL(tool=\"$toolName\", arguments=\"{...}\") 调用。"
        } else {
            val suggestions = similarNames(toolName, knownToolNames(view))
            val hint = if (suggestions.isEmpty()) {
                "请使用本轮目录已声明的工具"
            } else {
                "相近的工具名：" + suggestions.joinToString("、") + "；请确认是否写错了名字"
            }
            "TOOL_NOT_AVAILABLE" to
                "工具「$toolName」不在本轮工具目录里（未声明或未开放），本次未执行。$hint"
        }
    }

    /** 相近名建议的已知名单：静态分组表 + 本 run 的 MCP 动态组成员。 */
    private fun knownToolNames(view: AgentToolGroupView): Set<String> =
        AgentToolGroups.toolNames +
            view.deferredGroups.flatMap { it.toolNames } +
            entryToolNames

    /**
     * `tools_use_group` 的回执。
     *
     * [schemas] 是成员的参数 schema（工具名 → parameters），由 [AgentLoop] 从本轮搜索语料
     * （[AgentToolSearch.Candidate]）取：本地延迟组开组当轮尚未转正、MCP 组的 schema 要下一轮
     * 才并入目录，不在这里带上参数，模型当轮经 `tool_call` 转发时只能盲猜参数，必然
     * INVALID_TOOL_ARGUMENTS（P0-4 的成因）。
     *
     * 文案按实际行为分档（对齐 expressive 的 callsViaToolCall 语义）：解包点对已开组当轮即
     * 放行转发，转正发生在下一轮的目录重建——两件事都说清，不再只教「下一轮」。
     */
    fun openedReceipt(group: String, members: Set<String>, schemas: Map<String, JSONObject> = emptyMap()): String {
        val mcp = group.startsWith(AgentToolGroups.MCP_GROUP_PREFIX)
        val docs = JSONArray()
        members.sorted().forEach { name ->
            schemas[name]?.let { docs.put(JSONObject().put("name", name).put("parameters", it)) }
        }
        val usage = if (mcp) {
            "以上 MCP 工具所属组已打开：本轮即可经 $CALL(tool=\"全名\", arguments=\"{参数 JSON}\") 调用，" +
                "参数见 tool_docs；工具名以本回执 tools 列表为准（含末尾摘要，不要自行缩写）。" +
                "下一轮起按全名转正下发，直接按工具名调用即可（无需 $CALL 转发）。"
        } else {
            "以上本地工具所属组已打开：本轮即可经 $CALL(tool=\"工具名\", arguments=\"{参数 JSON}\") 调用，" +
                "参数见 tool_docs；下一轮起已作为普通函数直接下发，直接按工具名调用即可（不要再经 $CALL 转发）。"
        }
        return JSONObject()
            .put("ok", true)
            .put("group", group)
            .put("tools", JSONArray(members.sorted()))
            .put("tool_docs", docs)
            .put("usage", usage)
            .put("call_via", CALL)
            .toString()
    }

    /** 统一错误信封：code/message/retryable/next_step 四字段齐全。 */
    fun rejection(code: String, message: String): String =
        AgentToolErrorEnvelope.json(code = code, message = message)
}

/**
 * 一次 run 的开组状态。
 *
 * 同轮工具调用是并行的（[AgentLoop] 会把 `subagent` 之外的工具逐个同步执行，但不同批次可能并发），
 * 所以开组判定必须原子：[opened] 用并发安全集合，`add` 的原子性即幂等语义。
 */
internal class AgentToolGroupSession(
    /** 本 run 冻结的分组视图（含 MCP 动态组）；构造后只读，不跨 run 共享。 */
    val view: AgentToolGroupView = AgentToolGroupView.static(),
) {
    private val opened = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 组内**逐工具**放行状态：`groupId -> 已放行的工具名`。
     *
     * 只有 [openTools] 会写入；[open] 走整组解锁时不写这里，
     * 所以 `openedSubsets` 里没有某组 = 该组按整组口径全放行（见 [isToolOpen]）。
     * 用并发集合：同轮工具调用可能并发，开组判定必须原子。
     */
    private val openedSubsets =
        java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()

    fun openedGroups(): Set<String> = opened

    /**
     * 打开一个组。
     *
     * @return null 表示成功（或已经打开过，幂等且不占配额）；否则返回拒绝回执正文。
     */
    fun open(groupId: String): String? {
        val group = view.group(groupId)
            ?: return AgentToolGroupCatalog.rejection(
                "UNKNOWN_TOOL_GROUP",
                "未知工具组：$groupId；可选组：" +
                    view.deferredGroups.joinToString("、") { it.id },
            )
        if (group.resident) {
            return AgentToolGroupCatalog.rejection(
                "UNKNOWN_TOOL_GROUP",
                "组 $groupId 是常驻组，成员已在目录里，直接调用即可",
            )
        }
        if (groupId.startsWith(AgentToolGroups.MCP_GROUP_PREFIX) && group.toolNames.isEmpty()) {
            return AgentToolGroupCatalog.rejection(
                "TOOL_GROUP_EMPTY",
                "组 $groupId 当前没有可用工具：该 MCP 服务器未连接或没有注册工具",
            )
        }
        // 整组语义优先于子集：先清 openedSubsets 再写组标记，
        // 顺序固定，避免出现「组已开且子集仍在」的第三种状态。
        // 不清子集的话，窄放行过的组再 open() 会因为 opened.add 返回 false 而提前返回，
        // 组永久停在「只放行子集」——而回执却宣称整组可用，模型会陷进死循环。
        openedSubsets.remove(groupId)
        if (!opened.add(groupId)) return null
        // 不设 run 级开组上限（对齐 expressive，P0-1）：写死上限会在第 4 组起直接拒绝且 run 内
        // 不可恢复，9 个静态组 + mcp:* 动态组的长任务必然撞墙。开多少组由模型按需决定，
        // 准入仍由组开关/专家白名单/逐工具开关把关；schema 成本由「未开组不下发」自控。
        return null
    }

    /**
     * 只放行组内指定工具（搜索命中后的窄放行）。
     *
     * 四段拒绝，缺一段就会开出一条不该有的口子：
     * 1. 未知组 → 组 id 抄错时必须回执明确，不能让模型反复重试；
     * 2. 常驻组 → 成员本就在目录里，走这里说明模型理解错了档位；
     * 3. 空组 → MCP 服务器没连上或没注册工具，放行任何名字都没有意义；
     * 4. 组内不存在的工具名 → **最关键的一段**：少了它，随便传一个别的组的工具名进来
     *    也会被记成「已放行」，等于绕过组边界。
     *
     * 组级标记照旧写入 [opened]：摘要、回执与 `opened_groups` 字段都按组口径统计，
     * 而「哪些工具真能下发」由 [isToolOpen] 按子集裁决。
     *
     * @return null 表示成功；否则返回拒绝回执正文。
     */
    fun openTools(groupId: String, toolNames: Collection<String>): String? {
        val group = view.group(groupId)
            ?: return AgentToolGroupCatalog.rejection(
                "UNKNOWN_TOOL_GROUP",
                "未知工具组：$groupId；可选组：" +
                    view.deferredGroups.joinToString("、") { it.id },
            )
        if (group.resident) {
            return AgentToolGroupCatalog.rejection(
                "UNKNOWN_TOOL_GROUP",
                "组 $groupId 是常驻组，成员已在目录里，直接调用即可",
            )
        }
        if (group.toolNames.isEmpty()) {
            return AgentToolGroupCatalog.rejection(
                "TOOL_GROUP_EMPTY",
                "组 $groupId 当前没有可用工具：该 MCP 服务器未连接或没有注册工具",
            )
        }
        // 空集合必须拒绝：否则组会被标记成「已开」却零放行，
        // isToolOpen 全 false、fullyOpenedGroups 不含它，回执却列出该组。
        if (toolNames.isEmpty()) {
            return AgentToolGroupCatalog.rejection(
                "TOOL_GROUP_EMPTY",
                "组 $groupId 没有指定要放行的工具；窄放行必须给出至少一个工具名。",
            )
        }
        val unknown = toolNames.filterNot { it in group.toolNames }
        if (unknown.isNotEmpty()) {
            return AgentToolGroupCatalog.rejection(
                "UNKNOWN_TOOL",
                "组 $groupId 里没有这些工具：${unknown.joinToString()}；" +
                    "可用的名字见该组的 tools_use_group 回执。",
            )
        }
        // 已经整组打开的组不再收窄：整组语义优先级更高，补写子集反而会把已放行的兄弟工具收回。
        // 用 fullyOpenedGroups() 判定而不是「在 opened 且无子集」：open() 现在会主动清子集，
        // 后者在「open 之后再 openTools」时仍会误判。
        if (groupId in fullyOpenedGroups()) return null
        opened.add(groupId)
        openedSubsets
            .computeIfAbsent(groupId) { java.util.concurrent.ConcurrentHashMap.newKeySet() }
            .addAll(toolNames)
        return null
    }

    /**
     * 某个工具当前是否已放行。
     *
     * 组没开 → false；组开了但 [openedSubsets] 里没有该组的记录 → true（整组解锁，老语义）；
     * 有记录 → 只认记录里的名字（窄放行）。
     */
    fun isToolOpen(groupId: String, toolName: String): Boolean {
        if (groupId !in opened) return false
        val subset = openedSubsets[groupId] ?: return true
        return toolName in subset
    }

    /** 本 run 通过 [openTools] 逐工具放行过的全部工具名（供目录侧并集判定与测试断言）。 */
    fun openedToolNames(): Set<String> =
        openedSubsets.values.flatMapTo(linkedSetOf()) { it }

    /**
     * 被窄放行过的组 id：这些组虽然在 [openedGroups] 里，但只放行了 [openedToolNames] 中的成员。
     *
     * 目录侧必须拿到它才能区分两种「组已打开」：
     * - 整组解锁（[open]）→ 组内所有工具都转正；
     * - 窄放行（[openTools]）→ 只有点名的工具转正，其余仍 hold。
     *
     * 少了这一层，[openTools] 写下的组级标记会让整组无条件放行，
     * 「只放行命中的工具」就变成了「照样整组下发」，C1 的收益归零。
     */
    fun narrowedGroups(): Set<String> = openedSubsets.keys.toSet()

    /**
     * 按「整组解锁」口径已打开的组：目录侧据此决定是否整组转正。
     *
     * 与 [openedGroups] 的差别就是剔掉了窄放行的组。回执、摘要、`opened_groups` 字段仍用
     * [openedGroups]（按组统计），只有**目录裁剪**必须用这一份。
     */
    fun fullyOpenedGroups(): Set<String> = opened - openedSubsets.keys
}

/**
 * 档位决策：默认按组加载，按 `providerType` 灰度，用户设置优先。
 *
 * 白名单用 `providerType` 而不是 `providerId`：后者是用户自建的任意字符串，
 * 既无法枚举也无法预置。`custom` 覆盖各类自建中转，行为不可预期，先不纳入灰度。
 */
internal object AgentToolGroupLoadingPolicy {

    /** `Prefs` 里的取值：关闭（全量声明，回滚开关）。 */
    const val MODE_OFF = io.github.mangi.eta.config.Prefs.Keys.TOOL_GROUP_LOADING_OFF

    /** `Prefs` 里的取值：按组加载。 */
    const val MODE_GROUP = io.github.mangi.eta.config.Prefs.Keys.TOOL_GROUP_LOADING_GROUP

    /**
     * `Prefs` 里的取值：按工具搜索加载。
     *
     * 与 [MODE_GROUP] 的差别只在 `tools_search` 命中后的放行粒度：
     * 默认仍整组解锁；开启 `agent_tool_search_narrow_to_hits` 后才只放行命中的工具名。
     * 档位本身的灰度规则与未设置一致（都看 `providerType`），不额外放开 `custom`。
     */
    const val MODE_SEARCH = io.github.mangi.eta.config.Prefs.Keys.TOOL_GROUP_LOADING_SEARCH

    private val grayscaleProviderTypes = setOf(
        io.github.mangi.eta.data.model.ProviderTypes.ANTHROPIC,
        io.github.mangi.eta.data.model.ProviderTypes.OPENAI_COMPATIBLE,
        io.github.mangi.eta.data.model.ProviderTypes.GEMINI,
    )

    /**
     * 按 provider 与用户设置裁决本次 run 是否按组加载。
     *
     * @param configuredMode `Prefs` 原值：`off` / `group` / 空串（未设置）。
     *   未设置时按 [grayscaleProviderTypes] 灰度，`custom` 这类自建中转先不放开——
     *   它们的行为不可预期（中转层可能改写 tools 数组），先观察再放。
     */
    fun enabled(
        providerType: String,
        configuredMode: String = io.github.mangi.eta.config.Prefs.toolGroupLoadingMode(),
    ): Boolean = when (configuredMode) {
        MODE_OFF -> false
        MODE_GROUP -> true
        // search 档只改「搜索命中后放行到哪一层」，是否按需加载本身仍按 provider 灰度裁决：
        // 对 custom 这类自建中转保持全量，避免中转层改写 tools 数组时行为不可预期。
        MODE_SEARCH -> providerType in grayscaleProviderTypes
        // 未设置或未知值：只对白名单内的 provider 生效，其余一律保持全量。
        else -> providerType in grayscaleProviderTypes
    }
}
