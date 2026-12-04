package io.github.mangi.eta.agent.model

import org.json.JSONArray

/**
 * MCP 工具的按需暴露投影。
 *
 * 实现方（[io.github.mangi.eta.agent.mcp.McpRunSnapshot]）负责把「冻结在 run 起点的 MCP 快照」
 * 投影成两类东西：可以下发的 schema（[appendTools]），以及可被 `tools_search` 检索的描述
 * （[toolDescriptions]）。目录侧、搜索语料侧与开组回执侧都从这一份投影取数，
 * 不再各自从 `additionalTools` 反推，避免三处口径分叉。
 *
 * 声明为 `internal interface`：返回值里的 [AgentToolGroups.Group] 是 internal 类型，
 * 声明成 public 会直接编译失败（exposes its internal type）。
 */
internal interface McpToolProjection {

    /** 本 run 可延迟的 MCP 组（一台 server 一个组），用于并入 run 级组视图。 */
    fun deferredGroups(): List<AgentToolGroups.Group>

    /** `AgentToolGroupView.of` 需要的 server → 工具名集合。 */
    fun serverGroups(): Map<String, Set<String>>

    /**
     * 把已打开组的工具 schema 追加进 [destination]。
     *
     * [openedGroupIds] 为 null 表示全量下发（OFF 档与预览页沿用旧语义）。
     */
    fun appendTools(destination: JSONArray, openedGroupIds: Set<String>?)

    /** 工具名 → 与下发 description **同源**的描述文本（供 `tools_search` 语料）。 */
    fun toolDescriptions(): Map<String, String>

    /** 从模型侧工具名反查所属组 id。 */
    fun openedGroupIdsFrom(toolNames: Collection<String>): Set<String>
}
