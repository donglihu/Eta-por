package io.github.mangi.eta.agent.model

import org.json.JSONObject

/**
 * 工具分组表：给「按需加载」提供唯一的组定义。
 *
 * 设计取舍（与 `docs/TOOL_GROUP_LOADING.md` 的差异都写在这里，便于 review 对照）：
 *
 * 1. **组表是静态的，不在运行时从 `AgentToolRequirements` 反推**。方案原文要求「唯一事实源是
 *    `AgentToolRequirements` 的域登记」，但域（[io.github.mangi.eta.agent.tool.ToolDomain]）表达的是
 *    并发闸门槽位，不是使用场景：`search_contacts` 与 `get_logcat` 都登记为 `NONE`，
 *    按域分组会把它们塞进同一个「什么都不碰」的组，模型仍要一次背 30 多个 schema。
 *    分组必须按用途切，而用途只有人知道；写成常量表 + 单测断言「每个登记工具恰属一组」，
 *    漏登记是可失败的断言，不是静默漏能力。
 * 2. **`basic` 常驻组放的是「别的工具要用它」与「几乎每轮都要」的工具**：审批（ask_user）、
 *    计划（update_plan）、上下文（get_current_context）、记忆（memory_*）、技能正文（skills_read）、
 *    任务与子代理编排。提示词里直接点名这些工具（`AgentPromptBuilder` 的技能索引段就写着
 *    「先调用 skills_read 读取对应 SKILL.md」），把它们延迟会导致「提示词教模型用、请求里没有」的错位。
 * 3. **MCP 工具不进静态分组表，但参与按需加载**。它们是第三方 schema，体积不可控、生命周期随
 *    server，写进常量表会随 server 增删漂移；因此走**动态组**：每个已连接 server 一个
 *    `mcp:<serverPart8>` 组（成员/摘要来自 run 开始时冻结的 [io.github.mangi.eta.agent.mcp.McpRunSnapshot]）。
 *    动态组**不放全局可变状态**——por 允许并发 run（同会话没有忙碌锁、子代理与体验复盘并行），
 *    全局注入会让不同 run 互相覆盖、还会把上一个 run 的 server 列表泄露给下一个 run。
 *    每个 run 用 [AgentToolGroupView] 冻结一份视图，沿链路显式传递；静态表保持全局只读。
 */
internal object AgentToolGroups {

    /** 常驻组 id：成员始终随请求下发，不经 `tools_use_group` 打开。 */
    const val BASIC = "basic"

    /** MCP 动态组 id 前缀：`mcp:<serverId>`。与 `McpRunSnapshot.MCP_GROUP_PREFIX` 保持一致。 */
    const val MCP_GROUP_PREFIX = "mcp:"

    /** 组索引行里出现的组顺序即这里声明的顺序，保证系统提示字节稳定。 */
    private val definitions: List<Group> = listOf(
        Group(
            id = BASIC,
            summary = "常驻：提问、计划清单、上下文与设备概览、应用搜索与启动、AppFunctions、记忆、技能正文读取、自动任务、子代理与专家编排、MCP 服务器管理。",
            resident = true,
            toolNames = setOf(
                "ask_user", "update_plan", "update_goal", "get_current_context", "device_status", "network_info",
                "search_apps", "launch_app", "open_uri", "app_functions",
                "memory_get", "memory_write", "character_memory_get", "character_memory_write",
                "mind_read", "mind_update", "mind_write_brief", "mind_forget",
                "skills_list", "skills_list_curated", "skills_read", "skills_read_resource", "skills_manage",
                "scheduled_tasks", "scheduled_task_update_memo", "scheduled_task_report",
                "subagent", "subagent_profile", "expert_manage",
                // MCP 服务器管理与 expert_manage 同性质：用户开口就要能直接办，
                // 延迟加载会让模型先去开组、甚至退回「请去设置页手动添加」。
                "list_mcp_servers", "manage_mcp_servers",
                "wait", "wait_for_text", "wait_for_package",
            ),
        ),
        Group(
            id = "screen",
            summary = "屏幕观察、运行时透视与 GUI 操作：观察节点/截图、原生 View 树/内存查询、点击、长按、滑动、滚动、文本输入、系统按键、剪贴板。",
            toolNames = setOf(
                "observe_screen", "runtime_inspect", "tap", "tap_area", "tap_smart", "tap_element",
                "long_press", "long_press_element", "swipe", "scroll", "scroll_element",
                "type_text", "press_key", "open_system_panel",
                "get_clipboard", "set_clipboard",
                ),
        ),
        Group(
            id = "file",
            summary = "文件读写与检索：读写/编辑文件、列目录、stat、glob、grep、读图片。",
            toolNames = setOf(
                "read_file", "write_file", "edit_file", "list_directory", "stat_file",
                "glob_files", "grep_files", "read_image",
            ),
        ),
        Group(
            id = "terminal",
            summary = "终端与后台任务：Android/Linux 命令、后台任务与常驻服务、日志读取。",
            toolNames = setOf("terminal", "terminal_job", "terminal_daemon", "get_logcat"),
        ),
        Group(
            id = "browser",
            summary = "网页：本地搜索、静态抓取正文、离屏浏览器（JS/登录/截图）。",
            toolNames = setOf("browser_use", "web_search", "fetch_url"),
        ),
        Group(
            id = "device",
            summary = "设备控制写入：系统设置、网络与开关、亮度与息屏、音量与铃声、免打扰、手电、热点、应用启停、媒体控制、闹钟与计时器。",
            toolNames = setOf(
                "set_setting", "set_device_state", "set_brightness", "set_screen_timeout",
                "set_volume", "set_sound_mode", "set_do_not_disturb",
                "set_flashlight", "set_hotspot", "app_state_control", "media_control",
                "set_alarm", "set_alarm_enabled", "update_alarm_time", "delete_alarm", "set_timer",
            ),
        ),
        Group(
            id = "device_state",
            summary = "设备状态与个人上下文读取：设置项、显示/声音/手电/热点、安装应用、内存与存储占用、闹钟与计时器、通知、位置、使用时长、健康、Wi-Fi、短信验证码。",
            toolNames = setOf(
                "get_setting", "get_device_state", "get_display_state", "get_sound_state",
                "get_flashlight", "get_hotspot", "inspect_app",
                "top_memory_apps", "top_storage_apps", "list_alarms", "list_active_timers",
                "recent_notifications", "recent_app_activity", "app_usage_summary",
                "get_current_location", "get_device_environment", "get_health_summary",
                "wifi_credentials", "read_sms_code",
            ),
        ),
        Group(
            id = "calendar",
            summary = "日历读写：列可写日历、按 event_id 读写、增删改日程与提醒、检索日程与日历待办。",
            toolNames = setOf(
                "list_calendars", "read_calendar_event", "search_calendar_events", "search_calendar_todos",
                "create_calendar_event", "create_calendar_events",
                "update_calendar_event", "delete_calendar_event",
            ),
        ),
        Group(
            id = "personal",
            summary = "个人内容：短信/通话/通讯录/便签/录音/文件与下载/账单与订单/行程/聊天图片/媒体语义检索。",
            toolNames = setOf(
                "create_note", "read_note", "delete_note", "read_personal_item", "summarize_bills",
                "search_notes", "search_system_memories", "search_memory_collections",
                "search_coloros_recordings", "search_recording_summaries", "search_recordings",
                "search_messages", "search_call_history", "search_contacts",
                "search_clipboard_history", "search_notification_history",
                "search_bills", "search_todos", "search_daily_events",
                "search_flights", "search_hotels", "search_trains",
                "search_personal_orders", "search_files", "search_downloads",
                "search_media", "search_audio",
                "search_qq_chat_images", "search_wechat_chat_images", "search_saved_places",
            ),
        ),
        Group(
            id = "skill",
            summary = "技能安装：从公开 GitHub 仓库检查与安装 Skill（读取正文用常驻的 skills_read）。",
            toolNames = setOf("skills_inspect_github", "skills_install_from_github"),
        ),
    )

    internal data class Group(
        val id: String,
        val summary: String,
        val toolNames: Set<String>,
        val resident: Boolean = false,
    )

    private val byId: Map<String, Group> = definitions.associateBy(Group::id)

    private val byTool: Map<String, Group> = buildMap {
        definitions.forEach { group -> group.toolNames.forEach { name -> put(name, group) } }
    }

    /** 已在执行侧登记、但只做旧 transcript 兼容、不再出现在模型目录的工具。 */
    private val executionOnly: Set<String> =
        setOf("input_text", "replace_text", "clear_text", "paste_text")

    /** 分组表覆盖的全部工具名（含常驻组）。 */
    val toolNames: Set<String> get() = byTool.keys

    /** `basic` 之外的组：只有这些组需要模型显式打开（静态表；MCP 动态组见 [AgentToolGroupView]）。 */
    val deferredGroups: List<Group> get() = definitions.filterNot(Group::resident)

    /** 工具所属组；未分组（含 executionOnly 与 MCP 工具）返回 null。 */
    fun groupOf(toolName: String): String? = byTool[toolName]?.id

    fun group(id: String): Group? = byId[id]

    /** 组内成员；组不存在返回 null。 */
    fun members(id: String): Set<String>? = byId[id]?.toolNames

    /** 是否 MCP 动态组 id（`mcp:` 前缀）。 */
    fun isMcpGroupId(id: String): Boolean = id.startsWith(MCP_GROUP_PREFIX)

    /**
     * 系统提示里的组索引段。
     *
     * 内容**只依赖可选组集合**，不依赖「已打开哪些组」：否则每开一次组就要重写 system，
     * 把「一次前缀重付」变成两次（tools + system 双改）。
     * @param groups 组列表；run 级视图传入「静态延迟组 + 本 run 的 MCP 动态组」。
     */
    fun indexMessage(groups: List<Group> = deferredGroups): String = buildString {
        appendLine("延迟加载的工具组（schema 未随本轮请求下发，调用前先打开）：")
        groups.forEach { group ->
            appendLine("- ").append(group.id).append("：").append(group.summary)
        }
        append(
            "需要某组时先调用 ${AgentToolGroupCatalog.USE_GROUP}(group, reason) 打开整组；" +
                "当轮即可经 ${AgentToolGroupCatalog.CALL}(tool, arguments) 调用已开组工具，" +
                "下一轮起组内工具（含 MCP 组）按全名转正下发，直接按工具名调用即可，不要再经 ${AgentToolGroupCatalog.CALL} 转发。" +
                "只需要一两个工具时也可以用 ${AgentToolGroupCatalog.SEARCH}(query) 按关键词搜索：命中即解锁所属组，回执列出命中工具与参数。" +
                "MCP 工具名以开组回执 tools 列表为准（含末尾摘要）。" +
                "常驻组（$BASIC）的工具直接调用。只开当前任务真正要用的组。",
        )
    }

    /** 会话首个 run 最多预开多少个组：再多就抵掉了「按需加载」省下的 schema。 */
    const val MAX_PREDICTED_GROUPS = 3

    /**
     * 首轮预开组的本地关键词预测（P2-6，移植自 expressive 的 predictFromText）。
     *
     * 只在会话首个 run 使用（调用方以历史为空判定）：把「几乎肯定要用」的组提前并进
     * run 级开组状态，模型就不必在 run 中途花一轮开组。命中不明确时宁可不预开——
     * 多开一组要付它的 schema，误判比漏判更贵。[allowed] 由调用方按视图裁决
     * （组存在且非常驻即放行；组开关/专家白名单在目录与执行侧另有把关）。
     */
    fun predictFromText(text: String, allowed: (String) -> Boolean): Set<String> {
        if (text.isBlank()) return emptySet()
        val normalized = text.lowercase()
        val predicted = linkedSetOf<String>()
        for (group in deferredGroups) {
            if (predicted.size >= MAX_PREDICTED_GROUPS) break
            if (!allowed(group.id)) continue
            val keywords = PREFETCH_KEYWORDS[group.id] ?: continue
            if (keywords.any { normalized.contains(it) }) predicted += group.id
        }
        return predicted
    }

    /** 预开关键词：组 id → 小写匹配片段。只放强信号，避免「打开」这类泛词误开整组。 */
    private val PREFETCH_KEYWORDS: Map<String, List<String>> = mapOf(
        "screen" to listOf(
            "屏幕", "截图", "界面", "点击", "点一下", "滑动", "输入框", "灵屏", "剪贴板",
            "screenshot", "tap ", "swipe", "observe_screen",
        ),
        "file" to listOf(
            "文件", "目录", "读一下", "编辑", "写文件", "glob", "grep", "read_file", "write_file", "read_image",
        ),
        "terminal" to listOf(
            "终端", "命令", "shell", "编译", "git", "脚本", "apk", "安装包", "python", "node ", "logcat", "后台任务",
        ),
        "browser" to listOf(
            "网页", "浏览器", "网站", "链接", "http://", "https://", "抓取", "browser", "url", "搜一下",
        ),
        "device" to listOf(
            "闹钟", "计时器", "音量", "铃声", "勿扰", "静音", "亮度", "飞行模式", "手电", "热点",
            "播放", "暂停", "卸载", "安装应用",
        ),
        "device_state" to listOf(
            "电量", "存储空间", "剩余空间", "通知栏", "定位", "内存占用", "wi-fi", "wifi", "验证码",
        ),
        "calendar" to listOf("日程", "日历", "提醒", "会议", "约会", "行程", "calendar"),
        "personal" to listOf(
            "联系人", "短信", "通话记录", "相册", "照片", "账单", "待办", "录音", "便签", "订单", "机票", "酒店", "火车",
        ),
        "skill" to listOf("安装技能", "技能仓库", "github"),
    )

    /** 压缩边界标记前缀：压缩摘要用它保留已开组与全名清单（见 AgentContextCompactor）。 */
    const val OPENED_GROUPS_MARKER_PREFIX = "[Eta opened tool groups v1]"

    /**
     * 从历史里挑出**可信的**标记来源：只取 `role=assistant` 且 `contextSummary=true` 的消息正文。
     *
     * 这是唯一的安全边界：`read_file` 读到的文件、`fetch_url` 抓的网页、MCP 工具返回、
     * 用户消息都属于不可信输入，只要其中出现一行标记，扫全量历史就会把任意组解锁。
     * 合法的标记只由 [AgentContextCompactor] 写进它生成的那条摘要消息。
     *
     * 抽成函数而不是内联在调用点，是为了让测试断言的就是生产逻辑本身——
     * 在测试里复刻一遍过滤，改坏生产代码照样通过。
     */
    fun trustedMarkerContents(history: List<AgentModelClient.ConversationMessage>): List<String> =
        history
            .filter { message -> message.role == "assistant" && message.contextSummary }
            .mapNotNull { message -> message.content.takeIf { it.isNotBlank() } }

    /**
     * 解析压缩摘要里的开组标记，返回（已开组 id, 组内已知工具名）。
     *
     * 双格式兼容：
     * - 对象数组 `[{"group":"mcp:abc","tools":["mcp_abc_ping_1a2b3c4d"]}]` —— **当前写端格式**，
     *   组 + 工具全名（读端收紧到只认摘要消息后，工具名必须写在这里）；
     * - 字符串数组 `["mcp:abc","screen"]` —— 旧格式，只有组没有工具名，仍可解析。
     *
     * 结束位置必须用**方括号深度计数**找，不能 `indexOf(']')`：对象数组里嵌套着 `tools` 数组，
     * 第一个 `]` 是内层的，按它截断会得到半截 JSON，解析必然失败，标记就白写了。
     *
     * @return 两个集合都可能为空；内容不是合法 JSON 时按「没有标记」处理，不抛异常。
     */
    fun openedGroupsFromMarkers(contents: List<String>): Pair<Set<String>, Set<String>> {
        val groups = linkedSetOf<String>()
        val tools = linkedSetOf<String>()
        contents.forEach { content ->
            if (!content.contains(OPENED_GROUPS_MARKER_PREFIX)) return@forEach
            val start = content.indexOf(OPENED_GROUPS_MARKER_PREFIX) + OPENED_GROUPS_MARKER_PREFIX.length
            val open = content.indexOf('[', start)
            if (open < 0) return@forEach
            val close = matchingBracket(content, open) ?: return@forEach
            val raw = content.substring(open, close + 1)
            val array = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return@forEach
            for (index in 0 until array.length()) {
                when (val item = array.opt(index)) {
                    is String -> item.trim().takeIf { it.isNotEmpty() }?.let(groups::add)
                    is JSONObject -> {
                        item.optString("group").trim().takeIf { it.isNotEmpty() }?.let(groups::add)
                        item.optJSONArray("tools")?.let { names ->
                            for (nameIndex in 0 until names.length()) {
                                names.optString(nameIndex).trim().takeIf { it.isNotEmpty() }?.let(tools::add)
                            }
                        }
                    }
                    else -> Unit
                }
            }
        }
        return groups to tools
    }

    /**
     * 找与 [open] 处 `[` 匹配的 `]` 下标（深度计数，跳过 JSON 字符串内部的括号）。
     *
     * 只数方括号不够：工具名与描述里可能出现 `[`/`]`，落在字符串内必须跳过，
     * 否则深度会算错、截出半截数组。
     */
    private fun matchingBracket(text: String, open: Int): Int? {
        var depth = 0
        var inString = false
        var escaped = false
        for (index in open until text.length) {
            val char = text[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == '"' -> inString = false
                }
                continue
            }
            when (char) {
                '"' -> inString = true
                '[' -> depth += 1
                ']' -> {
                    depth -= 1
                    if (depth == 0) return index
                }
            }
        }
        return null
    }


    /** 供单测断言「分组表恰好覆盖目录里的工具」。 */
    internal fun ungrouped(names: Set<String>): Set<String> =
        names.filterNot { it in toolNames || it in executionOnly || it.startsWith("mcp_") }.toSet()
}

/**
 * 一次 run 冻结的分组视图（[AgentToolGroups] 静态表 + 本 run 的 MCP 动态组）。
 *
 * 动态组刻意不放全局可变状态：por 允许并发 run（同会话无忙碌锁，子代理与体验复盘并行），
 * 全局注入会让不同 run 互相覆盖，还会把上一个 run 的 server 列表泄露给下一个 run。
 * 视图在 run 开始时由快照派生一次，随 [AgentToolGroupSession] 全程持有，构造后只读。
 */
internal class AgentToolGroupView private constructor(
    private val mcpGroups: Map<String, AgentToolGroups.Group>,
    private val truncationNotice: String?,
    originalMcpNames: Map<String, String>,
    omittedMcpNames: Map<String, String>,
) {
    /** 本次 run 的全部可选组：静态延迟组在前，MCP 动态组按注入顺序殿后。 */
    val deferredGroups: List<AgentToolGroups.Group> = AgentToolGroups.deferredGroups + mcpGroups.values

    /** 工具所属组：先查静态表，再查本 run 的 MCP 动态组成员。 */
    fun groupOf(toolName: String): String? =
        AgentToolGroups.groupOf(toolName)
            ?: mcpGroups.entries.firstOrNull { toolName in it.value.toolNames }?.key

    fun group(id: String): AgentToolGroups.Group? = AgentToolGroups.group(id) ?: mcpGroups[id]

    fun members(id: String): Set<String>? = group(id)?.toolNames

    internal sealed interface McpMatch {
        data class Registered(val modelName: String) : McpMatch
        data object OmittedByLimit : McpMatch
        data object Ambiguous : McpMatch

    }

    private data class McpCandidate(
        val modelName: String,
        val registered: Boolean,
        val serverPart: String,
        val body: String,
        val stem: String,
        val rawName: String?,
    ) {
        /** 该工具所属动态组 id，与开组状态同一口径。 */
        val groupId: String get() = "${AgentToolGroups.MCP_GROUP_PREFIX}$serverPart"
    }

    private val mcpDigest = Regex("_[0-9a-f]{8}$", RegexOption.IGNORE_CASE)
    private val nonAliasCharacter = Regex("[^A-Za-z0-9_-]")
    private val mcpCandidates = buildList {
        fun addName(modelName: String, rawName: String?, registered: Boolean) {
            val qualified = modelName.split('_', limit = 3)
            if (qualified.size != 3 || qualified[0] != "mcp") return
            val body = qualified[2]
            add(McpCandidate(modelName, registered, qualified[1], body, mcpDigest.replace(body, ""), rawName))
        }
        mcpGroups.values.forEach { group ->
            group.toolNames.forEach { name -> addName(name, originalMcpNames[name], registered = true) }
        }
        omittedMcpNames.forEach { (name, raw) -> addName(name, raw, registered = false) }
    }

    /** 只比较快照里的名字；输入指定服务器时，绝不跨服务器回退。 */
    fun matchMcpName(toolName: String): McpMatch? {
        val name = toolName.trim()
        if (name.isEmpty()) return null
        val qualified = name.startsWith("mcp_", ignoreCase = true)
        val parts = if (qualified) name.split('_', limit = 3) else emptyList()
        if (qualified && (parts.size != 3 || parts[1].isEmpty() || parts[2].isEmpty())) return null
        val scope = if (qualified) mcpCandidates.filter { it.serverPart.equals(parts[1], ignoreCase = true) } else mcpCandidates
        val exact = scope.filter { it.modelName == name }
        if (exact.isNotEmpty()) return exact.toMatch()
        val folded = scope.filter { it.modelName.equals(name, ignoreCase = true) }
        if (folded.isNotEmpty()) return folded.toMatch()

        val body = if (qualified) parts[2] else name
        // 请求若已带摘要但不匹配，可能指向被移除的旧工具；不可把它改投同名新工具。
        // （摘要由 serverId+工具名决定，同一工具不会无故换摘要：对不上就是名字抄错了，
        //  必须让模型回回执里重新取全名，而不是猜一个「最像」的改投过去。）
        if (qualified && mcpDigest.containsMatchIn(body)) {
            // 死路只出现在错误文案上：这里把「怎么拿到正确全名」直接写进 trace，
            // 排查时不用再猜是拼写错还是组没开。
            io.github.mangi.eta.core.EtaTrace.log(
                "tool.mcp.hash_mismatch",
                "requested=$name candidates=${scope.size}",
            )
            return null
        }
        val normalized = body.replace(nonAliasCharacter, "_").trim('_')
        val matched = scope.filter {
            it.rawName.equals(body, ignoreCase = true) ||
                normalized.isNotEmpty() && it.stem.equals(normalized, ignoreCase = true) ||
                !qualified && it.body.equals(body, ignoreCase = true)
        }
        // 唯一命中的短名直接接受：它不可能「改投」到别的服务器——匹配集合里只有一台。
        // 真正的跨服务器风险是「同名工具存在于多台服务器」（例如三台 GitHub 配置），
        // 那种情况 matched.size > 1，由 toMatch() 判为 Ambiguous，宁可让模型抄全名。
        return matched.toMatch()
    }

    private fun List<McpCandidate>.toMatch(): McpMatch? = when (size) {
        0 -> null
        1 -> single().let { if (it.registered) McpMatch.Registered(it.modelName) else McpMatch.OmittedByLimit }
        // 超限项也参与歧义判定；不能把没装载的同名目标改投已装载的服务器。
        else -> McpMatch.Ambiguous
    }

    /** 组索引段：静态表口径 + 本 run 的 MCP 行；有截断时追加一行显式说明。 */
    fun indexMessage(): String = buildString {
        append(AgentToolGroups.indexMessage(deferredGroups))
        truncationNotice?.let { append("\n").append(it) }
    }

    companion object {
        /** 纯静态视图（无 MCP 动态组）：OFF 档、既有测试与「目录里没有 mcp_ 工具」的 run。 */
        fun static(): AgentToolGroupView = AgentToolGroupView(emptyMap(), null, emptyMap(), emptyMap())

        /**
         * 从 run 冻结的 MCP 快照构造视图。
         * @param serverGroups `mcp:<serverPart8>` → 模型侧工具名集合（与 modelToolName 同源派生）。
         * @param summaries 组 id → 一行摘要（server 展示名 + 前 6 个工具）。
         * @param truncationNotice 超出单 run 上限的显式说明；null 表示无截断。
         * @param originalMcpNames 已注册模型名到原始名，供超长或被清洗的显式别名反查。
         * @param omittedMcpNames 超限名只参与分类和歧义判定，不进入工具组。
         */
        fun of(
            serverGroups: Map<String, Set<String>>,
            summaries: Map<String, String>,
            truncationNotice: String? = null,
            originalMcpNames: Map<String, String> = emptyMap(),
            omittedMcpNames: Map<String, String> = emptyMap(),
        ): AgentToolGroupView = AgentToolGroupView(
            mcpGroups = serverGroups.map { (id, names) ->
                id to AgentToolGroups.Group(
                    id = id,
                    summary = summaries[id] ?: "MCP 服务器动态组（${names.size} 个工具）",
                    toolNames = names,
                )
            }.toMap(),
            truncationNotice = truncationNotice,
            originalMcpNames = originalMcpNames,
            omittedMcpNames = omittedMcpNames,
        )
    }
}
