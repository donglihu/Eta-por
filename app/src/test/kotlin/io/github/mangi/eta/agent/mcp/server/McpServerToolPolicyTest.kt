package io.github.mangi.eta.agent.mcp.server

import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.agent.tool.AgentToolRequirements
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import io.github.mangi.eta.testsupport.EtaRobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(EtaRobolectricTestRunner::class)
@Config(sdk = [36])
class McpServerToolPolicyTest {
    /** 新增本地工具时必须显式决定是否对外：要么归入分级，要么登记在这里的不对外清单。 */
    @Test
    fun everyLocalToolIsClassifiedOrExplicitlyExcluded() {
        val excluded = setOf(
            "app_functions",
            "memory_get", "memory_write", "character_memory_get", "character_memory_write",
            "mind_read", "mind_update", "mind_write_brief", "mind_forget",
            "skills_list", "skills_read", "skills_read_resource", "skills_list_curated",
            "skills_inspect_github", "skills_install_from_github", "generate_image",
            // main 分叉新增、不对外：Eta 自身的计划/提问、子智能体与专家管理、定时任务、
            // 技能安装（FS 写副作用），以及「工具按需加载」的三个入口（只在 Eta 运行内有意义）。
            // update_goal 是 main 分叉的目标面板工具，与 update_plan 同级：只对 Eta 自身运行有意义，
            // 由外部 Agent 调用会绕过目标清单的展示与验收流程，故同样不对外。
            "update_goal",
            "ask_user", "update_plan", "expert_manage", "subagent", "subagent_profile",
            "scheduled_tasks", "scheduled_task_update_memo", "scheduled_task_report",
            "skills_manage", "tools_use_group", "tool_call", "tools_search",
            // 运行时透视要读目标进程内存：只在 Eta 本机内由模型按设置开关调用，不对外开放。
            "runtime_inspect",
            // MCP 服务器管理：改的是 Eta 自身的 MCP 客户端配置与加密凭据，
            // 对外开放等于让外部 Agent 给自己加服务器/换令牌，绝不对外。
            "list_mcp_servers", "manage_mcp_servers",
        )
        val unclassified = AgentToolRequirements.toolNames - McpServerToolPolicy.classifiedToolNames - excluded
        assertEquals(emptySet<String>(), unclassified)
        excluded.forEach { assertNull(it, McpServerToolPolicy.tierOf(it)) }
    }

    @Test
    fun toolResultMapsErrorsAndDataUrlImages() {
        val result = McpServerToolBridge.toCallToolResult(
            AgentModelClient.ToolResult(
                content = JSONObject().put("ok", false).put("code", "NO_OBSERVATION").toString(),
                images = listOf(
                    AgentModelClient.ModelImage(reference = "data:image/png;base64,AAAA", mimeType = "image/png", bytes = 3),
                    AgentModelClient.ModelImage(reference = "/sdcard/a.png", mimeType = "image/png", bytes = 3),
                ),
            ),
        )
        assertTrue(result.getBoolean("isError"))
        val content = result.getJSONArray("content")
        assertEquals(3, content.length())
        assertEquals("NO_OBSERVATION", JSONObject(content.getJSONObject(0).getString("text")).getString("code"))
        assertEquals("image", content.getJSONObject(1).getString("type"))
        assertEquals("image/png", content.getJSONObject(1).getString("mimeType"))
        assertEquals("AAAA", content.getJSONObject(1).getString("data"))
        assertEquals("text", content.getJSONObject(2).getString("type"))

        val ok = McpServerToolBridge.toCallToolResult(AgentModelClient.ToolResult("{\"ok\":true}"))
        assertFalse(ok.getBoolean("isError"))
    }
}
