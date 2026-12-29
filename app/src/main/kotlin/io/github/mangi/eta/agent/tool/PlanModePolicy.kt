package io.github.mangi.eta.agent.tool

/**
 * Plan 模式的工具契约。
 *
 * 这里曾经做「写类工具目录级硬过滤」，现按需求下放：工具目录照常声明、照常可见，
 * 执行边界由两层负责：
 *
 * 1. 提示词自约束（`AgentPromptBuilder.PLAN_MODE_INSTRUCTION`）；
 * 2. **计划闸门**：本轮还没提交过计划清单时，除只读工具外的调用一律拒绝执行，
 *    返回 [CODE_PLAN_REQUIRED_FIRST]。这一层不是裁剪工具目录，只是把「先计划」变成
 *    确定行为——否则模型心情好就先规划、心情不好直接开工，表现为「开了开关偶尔不生效」。
 *
 * 计划一旦提交，闸门放开，本轮余下的执行路径与普通模式完全一致。
 */
internal object PlanModePolicy {
    /** 计划清单工具：plan 阶段产出、执行阶段回写，两种阶段都要在目录里。 */
    const val PLAN_TOOL_NAME = "update_plan"

    /** 计划未提交就想动手时的错误码，模型据此自我纠正。 */
    const val CODE_PLAN_REQUIRED_FIRST = "PLAN_REQUIRED_FIRST"

    /** 清单已交但用户还没批准就想动手时的错误码（「批准后执行」开启时）。 */
    const val CODE_PLAN_AWAITING_APPROVAL = "PLAN_AWAITING_APPROVAL"

    /** 计划清单步数上限：与目标步骤同口径，超出截断并在工具结果里回告模型。 */
    const val MAX_PLAN_STEPS = 40

    /**
     * 按前缀识别的只读工具。
     *
     * 只读是「不动设备、不改文件、不发外消息」：查询类工具全部按动词前缀归类，
     * 新增工具只要命名守约定就自动落在白名单里，不必每加一个工具回来登记。
     */
    private val READ_ONLY_PREFIXES = listOf(
        "get_", "search_", "read_", "list_", "stat_", "glob_", "grep_",
        "observe_", "inspect_", "check_", "query_", "find_",
    )

    /**
     * 命名不在前缀约定内、但计划阶段确实只读的工具。
     *
     * `browser_use` 不在这里：它能点击、能提交表单，计划阶段只该用 `fetch_url` 读正文。
     */
    private val READ_ONLY_TOOLS = setOf(
        PLAN_TOOL_NAME,
        "device_status",
        "network_info",
        "web_search",
        "fetch_url",
        // 规划阶段本来就要问清条件，问一句不算动手。
        "ask_user",
        "wait",
        "wait_for_text",
        "wait_for_package",
        "skills_list",
        "skills_read",
        "skills_list_curated",
        "skills_inspect_github",
        "memory_get",
        "character_memory_get",
        "conversation_history",
        // 运行时透视只读目标进程内存与 View 树，不改设备/文件/外发消息。
        "runtime_inspect",
        // 打开工具组只改一次 run 内的可见性，不碰设备也不碰文件；被计划模式拦下会让
        // 计划阶段的只读探索因为「组没打开」直接失败。tools_search 同理（命中即开组，
        // 也只改 run 内可见性）。`tool_call` 不在这里：
        // 它的只读性取决于内层工具，交给解包后的真名去判。
        io.github.mangi.eta.agent.model.AgentToolGroupCatalog.USE_GROUP,
        io.github.mangi.eta.agent.model.AgentToolGroupCatalog.SEARCH,
    )

    fun isReadOnlyTool(name: String): Boolean =
        name in READ_ONLY_TOOLS || READ_ONLY_PREFIXES.any { prefix -> name.startsWith(prefix) }

    /** 计划未提交时被拦下的工具统一回复，文案要能直接指导模型下一步。 */
    fun planRequiredFirstMessage(toolName: String): String =
        "Plan 模式：本轮还没提交计划清单，$toolName 未执行。" +
            "先用 $PLAN_TOOL_NAME 提交完整计划清单（一步一句话，写清交付结果与验收点），" +
            "再按清单逐项执行并回写状态。"

    /** 清单已交但未获批准时被拦下的统一回复：只读可继续，副作用必须等用户确认。 */
    fun planAwaitingApprovalMessage(toolName: String): String =
        "Plan 模式（批准后执行）：计划清单已提交但用户尚未确认，$toolName 未执行。" +
            "不要换方式绕过，也不要重复提交同一份清单刷确认卡；" +
            "可以继续只读查询，或停下等用户在确认卡上选择「确认执行 / 修改计划」。"
}
