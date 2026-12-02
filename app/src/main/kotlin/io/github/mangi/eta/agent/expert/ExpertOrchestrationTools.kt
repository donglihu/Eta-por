package io.github.mangi.eta.agent.expert

/**
 * 编排/交互类工具豁免集合的唯一事实源。
 *
 * 成员是「编排类」工具：子代理、专家管理、主动提问——它们自己不碰设备、不改文件，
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
    )
}
