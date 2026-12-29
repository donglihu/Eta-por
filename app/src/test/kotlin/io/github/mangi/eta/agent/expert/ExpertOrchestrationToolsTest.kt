package io.github.mangi.eta.agent.expert

import io.github.mangi.eta.agent.model.AgentExpertToolCatalog
import io.github.mangi.eta.agent.prompt.AgentToolPolicy
import io.github.mangi.eta.agent.prompt.ToolPolicyMode
import io.github.mangi.eta.agent.subagent.AgentSubagentToolCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纯 JVM 单测：锁定编排工具豁免集合只有一个事实源。
 * 刻意不依赖 Android 与 org.json（arm64 上 Robolectric 会被静默跳过）。
 */
class ExpertOrchestrationToolsTest {

    @Test
    fun `shared set contains expected orchestration tools`() {
        assertEquals(
            setOf(
                AgentSubagentToolCatalog.TOOL_NAME,
                AgentSubagentToolCatalog.PROFILE_TOOL_NAME,
                AgentExpertToolCatalog.TOOL_NAME,
                "ask_user",
                "list_mcp_servers",
                "manage_mcp_servers",
            ),
            ExpertOrchestrationTools.ALWAYS_ALLOWED,
        )
    }

    @Test
    fun `expert exemption references the shared set`() {
        assertEquals(ExpertOrchestrationTools.ALWAYS_ALLOWED, Expert.ORCHESTRATION_TOOLS)
    }

    @Test
    fun `tool policy unconditionally allows the shared set under allow list`() {
        val policy = AgentToolPolicy(mode = ToolPolicyMode.ALLOW_LIST, allowedTools = emptySet())
        ExpertOrchestrationTools.ALWAYS_ALLOWED.forEach { name -> assertTrue(policy.allows(name)) }
        assertTrue(!policy.allows("search_contacts"))
    }
}
