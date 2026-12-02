package io.github.mangi.eta.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纯 JVM 单测：锁定 MCP activeTools 的空白名单语义。
 *
 * discover 不回填 enabledToolNames，历史数据 enabled_tool_names_json=[] 会把注册数清零，
 * 所有 MCP 调用永远 UNKNOWN_TOOL（2026-12-02 事故根因）。语义与专家工具白名单对齐：
 * 空白名单=继承全量；想全关就关掉整个服务器（enabled=false）。
 */
class McpServerActiveToolsTest {

    private fun server(
        enabled: Boolean = true,
        toolNames: List<String> = listOf("device_ping", "ui_dump", "script_run"),
        enabledToolNames: Set<String> = emptySet(),
    ): McpServerSetting = McpServerSetting(
        id = "srv-1",
        name = "test",
        url = "http://127.0.0.1:1/mcp",
        enabled = enabled,
        tools = toolNames.map { McpToolDefinition(name = it, inputSchemaJson = "{}") },
        enabledToolNames = enabledToolNames,
    )

    @Test
    fun emptyWhitelistInheritsAllDiscoveredTools() {
        val s = server()
        assertEquals(setOf("device_ping", "ui_dump", "script_run"), s.activeTools.map { it.name }.toSet())
    }

    @Test
    fun disabledServerExposesNothingEvenWithEmptyWhitelist() {
        assertTrue(server(enabled = false).activeTools.isEmpty())
    }

    @Test
    fun nonEmptyWhitelistFiltersTools() {
        val s = server(enabledToolNames = setOf("ui_dump"))
        assertEquals(listOf("ui_dump"), s.activeTools.map { it.name })
    }
}
