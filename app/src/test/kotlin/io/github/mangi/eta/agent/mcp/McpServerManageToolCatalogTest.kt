package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.agent.model.AgentSensitiveToolPolicy
import io.github.mangi.eta.agent.model.AgentToolGroups
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.AgentToolNaming
import io.github.mangi.eta.agent.tool.AgentToolRequirements
import io.github.mangi.eta.agent.tool.PlanModePolicy
import io.github.mangi.eta.agent.tool.RootRequirement
import io.github.mangi.eta.agent.tool.ToolDomain
import io.github.mangi.eta.agent.tool.ToolReviewMode
import io.github.mangi.eta.agent.tool.AgentToolReviewPolicy
import io.github.mangi.eta.agent.tool.ToolReviewOutcome
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MCP 管理工具的声明与登记一致性：目录可见、常驻组、敏感标记、需求登记、审查档位。
 * 纯 JVM（与 AgentToolGroupsTest 同口径，不加 Robolectric）。
 */
class McpServerManageToolCatalogTest {

    @Test
    fun schemasDeclareBothToolsWithoutMcpPrefixCollision() {
        val tools = JSONArray().also(McpServerManageToolCatalog::appendTo)
        val names = (0 until tools.length()).map {
            tools.getJSONObject(it).getJSONObject("function").getString("name")
        }
        assertEquals(listOf("list_mcp_servers", "manage_mcp_servers"), names)
        // mcp_ 前缀是远端工具命名空间，本地管理工具不能撞进去。
        assertTrue(names.none { it.startsWith("mcp_") })
        val manage = tools.getJSONObject(1).getJSONObject("function")
        val actions = manage.getJSONObject("parameters")
            .getJSONObject("properties").getJSONObject("action").getJSONArray("enum")
        assertEquals(
            listOf("add", "import", "update", "remove", "enable", "disable", "test"),
            (0 until actions.length()).map { actions.getString(it) },
        )
    }

    @Test
    fun capabilitiesProjectionDeclaresToolsExactlyOnce() {
        val capabilities = AgentToolCapabilities(rootAvailable = false)
        val projected = capabilities.project(JSONArray())
        val names = (0 until projected.length()).map {
            projected.getJSONObject(it).getJSONObject("function").getString("name")
        }
        assertEquals(listOf("list_mcp_servers", "manage_mcp_servers"), names)
        // 已声明的目录再投影不重复追加。
        val again = capabilities.project(projected)
        assertEquals(names.size, again.length())
    }

    @Test
    fun registrationIsComplete() {
        McpServerManageToolCatalog.toolNames.forEach { name ->
            assertEquals("$name 应常驻", AgentToolGroups.BASIC, AgentToolGroups.groupOf(name))
            assertTrue("$name 应标敏感", AgentSensitiveToolPolicy.isSensitive(name))
            assertEquals(RootRequirement.NONE, AgentToolRequirements.rootRequirement(name))
            assertTrue(
                "$name 应有中文名",
                AgentToolNaming.face(name).category != AgentToolNaming.CATEGORY_OTHER,
            )
        }
        assertEquals(ToolDomain.NONE, AgentToolRequirements.domainOf("list_mcp_servers"))
        assertEquals(ToolDomain.MCP, AgentToolRequirements.domainOf("manage_mcp_servers"))
    }

    @Test
    fun reviewModesTreatListAsReadOnlyAndManageAsWrite() {
        assertTrue(PlanModePolicy.isReadOnlyTool("list_mcp_servers"))
        assertFalse(PlanModePolicy.isReadOnlyTool("manage_mcp_servers"))
        val args = JSONObject().put("action", "add")
        val readOnlyList = AgentToolReviewPolicy.decide(
            mode = ToolReviewMode.READ_ONLY,
            toolName = "list_mcp_servers",
            args = JSONObject(),
            riskDetector = { null },
        )
        assertTrue(readOnlyList is ToolReviewOutcome.Delegate)
        val readOnlyManage = AgentToolReviewPolicy.decide(
            mode = ToolReviewMode.READ_ONLY,
            toolName = "manage_mcp_servers",
            args = args,
            riskDetector = { null },
        )
        assertTrue(readOnlyManage is ToolReviewOutcome.Reject)
    }

    @Test
    fun redactArgsMasksSecretsButKeepsDecisionFields() {
        val args = JSONObject()
            .put("action", "add")
            .put("name", "demo")
            .put("url", "https://mcp.example.com/mcp?api_key=secret123")
            .put("bearer_token", "tok-abcdef")
            .put("headers", JSONObject().put("X-Api-Key", "key-abcdef"))
            .put("config_json", "{\"mcpServers\":{\"a\":{\"headers\":{\"Authorization\":\"Bearer x\"}}}}")
        val redacted = McpServerManageToolCatalog.redactArgs(args).toString()
        assertFalse(redacted.contains("tok-abcdef"))
        assertFalse(redacted.contains("key-abcdef"))
        assertFalse(redacted.contains("secret123"))
        assertFalse(redacted.contains("Bearer x"))
        assertTrue(redacted.contains("demo"))
        assertTrue(redacted.contains("X-Api-Key"))
        // 原 args 不被改动，执行侧仍能拿到真令牌。
        assertEquals("tok-abcdef", args.getString("bearer_token"))
    }
}
