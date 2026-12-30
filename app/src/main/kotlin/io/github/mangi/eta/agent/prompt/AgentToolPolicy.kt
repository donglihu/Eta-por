package io.github.mangi.eta.agent.prompt

import io.github.mangi.eta.agent.expert.ExpertOrchestrationTools
import io.github.mangi.eta.config.Prefs
import org.json.JSONArray
import org.json.JSONObject

/** 工具开放范围：全部开放，或只开放白名单里的工具。 */
internal enum class ToolPolicyMode {
    ALLOW_ALL,
    ALLOW_LIST,
}

/**
 * 工具白名单与能力开关的正式配置。
 *
 * 与"界面隐藏"不同，这里同时作用于两处：请求里的 tools 数组按白名单过滤，
 * 执行侧再用 [allows] 兜底拒绝，避免模型从历史或复述里拼出未授权工具调用。
 */
internal data class AgentToolPolicy(
    val mode: ToolPolicyMode = ToolPolicyMode.ALLOW_ALL,
    val allowedTools: Set<String> = emptySet(),
    val version: Int = 0,
) {
    fun allows(toolName: String): Boolean = allows(toolName, runtimeInspectorEnabled = false)

    /**
     * [runtimeInspectorEnabled] 为设置页「应用运行时透视」开关的本轮快照。
     *
     * runtime_inspect 在 screen 延迟组里，旧白名单清单没有这个名字时会被
     * [filterTools] 在目录构建期静默滤掉：tools_search 语料取自裁剪后目录，
     * 于是搜索无命中、tool_call 报不在本轮目录（真机复现，开关开也调不到）。
     * 开关本身就是用户对这个只读透视工具的显式授权，与 MCP 管理工具进
     * ALWAYS_ALLOWED 同理：开关开时目录与执行侧都放行，不再要求白名单里
     * 另有一份名字；开关关时照常声明（全部开放档）或被白名单滤掉，
     * 执行侧返回 RUNTIME_INSPECTOR_DISABLED 指引开启。逐工具禁用与
     * Root 要求仍在目录/执行侧把关，不靠这里拦。
     */
    fun allows(toolName: String, runtimeInspectorEnabled: Boolean): Boolean =
        mode == ToolPolicyMode.ALLOW_ALL || toolName in allowedTools ||
            toolName in ALWAYS_ALLOWED ||
            (runtimeInspectorEnabled && toolName == RUNTIME_INSPECT_TOOL)


    /**
     * 白名单模式下被「无条件放行」的工具。
     *
     * 这些工具是**编排类**的：它们自己不碰设备、不改文件，只是决定「本轮允许模型做什么」。
     * 提示词里已经按开关声明了它们（见 [io.github.mangi.eta.agent.model.AgentPromptBuilder]
     * 的 subagent 段），如果白名单把它们滤掉，就会出现「提示词教模型用 subagent，
     * 请求里却没有这个工具」的错位——模型一调就是 TOOL_NOT_AVAILABLE，
     * 而用户在设置页的白名单清单里根本找不到它可勾选（2026-11-20 实测）。
     *
     * 真正的边界仍然在执行侧：[io.github.mangi.eta.agent.tool.AgentLocalTools] 的
     * 审批闸门与子代理自身的工具白名单照常生效，这里只是不让编排工具在目录层消失。
     */
    // 编排/交互类工具的唯一豁免集合；成员与理由见 ExpertOrchestrationTools（同源单测锁定）。
    internal val ALWAYS_ALLOWED: Set<String> = ExpertOrchestrationTools.ALWAYS_ALLOWED

    fun filterTools(tools: JSONArray, runtimeInspectorEnabled: Boolean = false): JSONArray {
        if (mode == ToolPolicyMode.ALLOW_ALL) return tools
        val filtered = JSONArray()
        for (index in 0 until tools.length()) {
            val schema = tools.optJSONObject(index) ?: continue
            val name = schema.optJSONObject("function")?.optString("name").orEmpty()
            if (name.isNotEmpty() && allows(name, runtimeInspectorEnabled)) filtered.put(schema)
        }
        return filtered
    }

    fun withMode(mode: ToolPolicyMode): AgentToolPolicy = copy(mode = mode, version = version + 1)

    fun withAllowed(allowedTools: Set<String>): AgentToolPolicy =
        copy(allowedTools = allowedTools, version = version + 1)

    fun toJson(): JSONObject = JSONObject()
        .put("mode", mode.name)
        .put("allowed", JSONArray().also { array -> allowedTools.sorted().forEach(array::put) })
        .put("version", version)

    companion object {
        const val RUNTIME_INSPECT_TOOL = "runtime_inspect"

        fun decode(raw: String?): AgentToolPolicy =
            if (raw.isNullOrBlank()) {
                AgentToolPolicy()
            } else {
                runCatching { fromJson(JSONObject(raw)) }.getOrElse { AgentToolPolicy() }
            }

        fun fromJson(json: JSONObject): AgentToolPolicy {
            val allowed = json.optJSONArray("allowed")?.let { array ->
                (0 until array.length()).mapNotNull { index -> array.optString(index).takeIf(String::isNotBlank) }
                    .toSet()
            }.orEmpty()
            return AgentToolPolicy(
                mode = runCatching { ToolPolicyMode.valueOf(json.optString("mode")) }
                    .getOrDefault(ToolPolicyMode.ALLOW_ALL),
                allowedTools = allowed,
                version = json.optInt("version", 0),
            )
        }
    }
}

internal object AgentToolPolicyStore {
    private const val KEY = "agent_tool_policy_json"

    @Volatile
    private var cachedRaw: String? = null

    @Volatile
    private var cachedValue: AgentToolPolicy = AgentToolPolicy()

    fun load(): AgentToolPolicy {
        val preferences = Prefs.localAgentPreferences() ?: return AgentToolPolicy()
        val raw = runCatching { preferences.getString(KEY, null) }.getOrNull()
        if (raw == cachedRaw) return cachedValue
        val value = AgentToolPolicy.decode(raw)
        cachedRaw = raw
        cachedValue = value
        return value
    }

    fun save(value: AgentToolPolicy): Boolean {
        val preferences = Prefs.localAgentPreferences() ?: return false
        val raw = value.toJson().toString()
        val written = runCatching { preferences.edit().putString(KEY, raw).commit() }.getOrDefault(false)
        if (written) {
            cachedRaw = raw
            cachedValue = value
        }
        return written
    }
}
