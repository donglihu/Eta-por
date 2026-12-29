package io.github.mangi.eta.agent.expert

/**
 * 编排/交互类工具豁免集合的唯一事实源。
 *
 * 成员是「编排类」工具：子代理、专家管理、主动提问、MCP 服务器管理——
 * 它们自己不碰设备、不改文件（MCP 管理只改本应用配置表，写操作另有确认卡闸门），
 * 只决定「本轮允许模型做什么」。提示词直接点名它们，专家白名单
 * （[Expert.toolAllowed]）与工具白名单（[io.github.mangi.eta.agent.prompt.AgentToolPolicy]）
 * 若不含就会出现「提示词教模型用、请求里却没有」的错位，因此无条件放行。
 * 黑名单（disallowedTools）仍优先于本集合。
 */
object ExpertOrchestrationTools {
    val ALWAYS_ALLOWED: Set<String> = setOf(
        io.github.mangi.eta.agent.subagent.AgentSubagentToolCatalog.TOOL_NAME,
        io.github.mangi.eta.agent.subagent.AgentSubagentToolCatalog.PROFILE_TOOL_NAME,
        io.github.mangi.eta.agent.model.AgentExpertToolCatalog.TOOL_NAME,
        "ask_user",
        // MCP 服务器管理与 expert_manage 同性质：用户开口就要能直接办。旧白名单清单
        // 里没有这两个新工具名，不豁免就会被 ALLOW_LIST 旧清单静默滤掉（真机实测
        // TOOL_NOT_AVAILABLE + tools_search 无命中）。写操作仍过确认卡，不靠目录层拦。
        io.github.mangi.eta.agent.mcp.McpServerManageToolCatalog.LIST_TOOL_NAME,
        io.github.mangi.eta.agent.mcp.McpServerManageToolCatalog.MANAGE_TOOL_NAME,
    )
}
