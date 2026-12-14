package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolCatalogTest {
    @Test
    fun featureFlagsProduceExactUniqueToolUnions() {
        val base = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
        ).toolNames()
        val baseTools = base.toSet()
        val variants = listOf(
            ToolVariant(terminalTools = false, browserTools = false, addedTools = emptySet()),
            ToolVariant(terminalTools = false, browserTools = true, addedTools = BROWSER_TOOLS),
            ToolVariant(terminalTools = true, browserTools = false, addedTools = TERMINAL_TOOLS),
            ToolVariant(
                terminalTools = true,
                browserTools = true,
                addedTools = BROWSER_TOOLS + TERMINAL_TOOLS,
            ),
        )

        assertEquals(base.size, baseTools.size)
        assertTrue(
            base.containsAll(
                setOf("observe_screen", "skills_list", "skills_read", "skills_read_resource"),
            ),
        )
        assertFalse("browser_use" in base)
        assertFalse("web_search" in base)
        assertFalse("fetch_url" in base)
        assertFalse("terminal" in base)

        variants.forEach { variant ->
            val names = AgentToolCatalog.build(
                terminalTools = variant.terminalTools,
                browserTools = variant.browserTools,
            ).toolNames()
            val label = "terminal=${variant.terminalTools}, browser=${variant.browserTools}"

            assertEquals("$label must not contain duplicate tools", names.size, names.toSet().size)
            assertEquals("$label must be an exact union", baseTools + variant.addedTools, names.toSet())
        }
    }

    @Test
    fun browserToolAllowsArbitraryUrlsAndFormSubmission() {
        val function = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = true,
        ).function("browser_use")
        val properties = function
            .getJSONObject("parameters")
            .getJSONObject("properties")

        assertEquals("string", properties.getJSONObject("url").getString("type"))
        assertEquals("boolean", properties.getJSONObject("submit").getString("type"))
        assertFalse(properties.getJSONObject("url").getString("description").contains("HTTPS"))
        assertFalse(function.getString("description").contains("拦截"))
    }

    @Test
    fun elementToolsRequireObservationIdFromTheSameObservation() {
        val tools = AgentToolCatalog.build(terminalTools = false, browserTools = false)

        listOf("tap_element", "long_press_element", "scroll_element").forEach { name ->
            val function = tools.function(name)
            val parameters = function.getJSONObject("parameters")
            val properties = parameters.getJSONObject("properties")

            assertEquals("string", properties.getJSONObject("observation_id").getString("type"))
            assertTrue("observation_id must be required for $name", "observation_id" in parameters.requiredNames())
            assertTrue(function.getString("description").contains("同一次"))
            assertTrue(function.getString("description").contains("observe_screen"))
            assertTrue(function.getString("description").contains("重新观察"))
        }
    }

    @Test
    fun screenObservationDefaultsToTreeAndDescribesVisualEscalation() {
        val function = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
        ).function("observe_screen")
        val properties = function.getJSONObject("parameters").getJSONObject("properties")

        assertFalse(properties.getJSONObject("include_screenshot").getBoolean("default"))
        assertTrue(properties.getJSONObject("include_ui_tree").getBoolean("default"))
        assertEquals(60, properties.getJSONObject("max_nodes").getInt("default"))
        assertEquals(1, properties.getJSONObject("max_nodes").getInt("minimum"))
        assertEquals(120, properties.getJSONObject("max_nodes").getInt("maximum"))
        assertTrue(function.getString("description").contains("默认只返回"))
        assertTrue(function.getString("description").contains("include_screenshot=true"))
        assertTrue(function.getString("description").contains("保持 include_ui_tree=true"))
        assertTrue(function.getString("description").contains("禁止把新截图与旧节点混用"))
    }

    @Test
    fun scrollDirectionsUseContentBrowsingSemantics() {
        val tools = AgentToolCatalog.build(terminalTools = false, browserTools = false)
        val expectedDirections = listOf("up", "down", "left", "right")

        listOf("scroll", "scroll_element").forEach { name ->
            val function = tools.function(name)
            val directions = function
                .getJSONObject("parameters")
                .getJSONObject("properties")
                .getJSONObject("direction")
                .getJSONArray("enum")
                .stringValues()

            assertEquals(expectedDirections, directions)
            assertTrue(function.getString("description").contains("down 显示下方内容"))
            assertTrue(function.getString("description").contains("up 显示上方内容"))
        }
    }

    @Test
    fun typeTextReplacesLegacyTextToolsAndDescribesObservationPairing() {
        val tools = AgentToolCatalog.build(terminalTools = false, browserTools = false)
        val names = (0 until tools.length()).map { tools.getJSONObject(it).getJSONObject("function").getString("name") }
        listOf("input_text", "replace_text", "clear_text", "paste_text").forEach { legacy ->
            assertFalse("$legacy 不再向模型暴露", legacy in names)
        }

        val function = tools.function("type_text")
        val parameters = function.getJSONObject("parameters")
        val properties = parameters.getJSONObject("properties")
        assertEquals(listOf("text"), parameters.requiredNames().toList())
        assertEquals(listOf("replace", "append"), properties.getJSONObject("mode").getJSONArray("enum").stringValues())
        assertEquals("boolean", properties.getJSONObject("submit").getString("type"))
        assertTrue(properties.getJSONObject("index").getString("description").contains("observation_id"))
    }

    @Test
    fun textToolsDeclareTheSameLimitsAsRuntime() {
        val tools = AgentToolCatalog.build(terminalTools = false, browserTools = false)

        assertEquals(4_000, tools.maxTextLength("type_text"))
        assertEquals(20_000, tools.maxTextLength("set_clipboard"))
    }

    @Test
    fun terminalSeparatesAndroidAndLinuxEnvironments() {
        val terminal = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = false,
        ).function("terminal")
        val environment = terminal
            .getJSONObject("parameters")
            .getJSONObject("properties")
            .getJSONObject("environment")

        assertEquals(listOf("android", "linux"), environment.getJSONArray("enum").stringValues())
        assertTrue(environment.getString("description").contains("android"))
        assertTrue(environment.getString("description").contains("linux"))
    }

    @Test
    fun memoryToolsAreExposedOnlyWhenEnabledAndDeclareBoundedOperations() {
        val disabled = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
            memoryTools = false,
        ).toolNames()
        assertFalse("memory_get" in disabled)
        assertFalse("memory_write" in disabled)

        val enabled = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
            memoryTools = true,
        )
        assertTrue("memory_get" in enabled.toolNames())
        val write = enabled.function("memory_write")
        val properties = write.getJSONObject("parameters").getJSONObject("properties")
        assertEquals(3_500, properties.getJSONObject("content").getInt("maxLength"))
        assertEquals(
            listOf("replace_range", "append", "clear"),
            properties.getJSONObject("mode").getJSONArray("enum").stringValues(),
        )
    }

    /**
     * 计划清单工具只在启用计划模式时声明。
     *
     * 回归背景（2026-11-22）：以前无条件追加 `update_plan`，模型照着工具描述
     * 「先提交计划清单再执行」在非计划模式里也会调它，于是没勾开关也冒出任务待办面板。
     */
    @Test
    fun planToolIsDeclaredOnlyWhenPlanModeEnabled() {
        val off = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            capabilities = AgentToolCapabilities(rootAvailable = true, planMode = false),
        ).toolNames()
        // 普通模式不声明 update_plan，但会声明 update_goal（对齐 Nexo：聊天里可自建目标并升级）。
        assertFalse("非计划模式不得声明 update_plan", "update_plan" in off)
        assertTrue("普通模式要能自建目标", "update_goal" in off)

        val on = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            capabilities = AgentToolCapabilities(rootAvailable = true, planMode = true),
        )
        assertTrue("计划模式必须声明 update_plan", "update_plan" in on.toolNames())
        // 计划开关只该增删 update_plan；普通模式自带的 update_goal 在计划模式要被拿掉。
        assertEquals(on.toolNames().toSet() - "update_plan", off.toSet() - "update_goal")
        assertTrue(on.function("update_plan").getString("description").contains("只有本轮启用计划模式时才使用它"))
    }

    /**
     * 目标清单工具只在启用目标模式时声明；与计划工具各自独立，不因开关互相带出。
     *
     * 回归背景：`update_goal` 若在非目标模式声明，模型会照描述写目标清单，
     * 目标面板就在普通会话里冒出来——和 2026-11-22 的 `update_plan` 是同一类问题。
     */
    @Test
    fun goalToolIsDeclaredOnlyWhenGoalModeEnabled() {
        val off = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            capabilities = AgentToolCapabilities(rootAvailable = true, goalMode = false),
        ).toolNames()
        // 普通模式也声明 update_goal：Nexo 的 goal_manage(create) 同样允许在聊天里建目标并升级模式。
        assertTrue("普通模式也应能自建目标", "update_goal" in off)

        val on = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            capabilities = AgentToolCapabilities(rootAvailable = true, goalMode = true),
        )
        assertTrue("目标模式必须声明 update_goal", "update_goal" in on.toolNames())
        // 普通模式与目标模式的工具集合相同：update_goal 两边都声明，差异只在运行时语义
        // （目标模式强制首轮建目标、普通模式允许自建后自动升级）。
        assertEquals(on.toolNames().toSet(), off.toSet())

        val goalFunction = on.function("update_goal")
        assertEquals(setOf("goal"), goalFunction.getJSONObject("parameters").requiredNames())

        // 两条通道互不串味：目标模式不声明 update_plan，计划模式不声明 update_goal。
        val planOnly = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            capabilities = AgentToolCapabilities(rootAvailable = true, planMode = true),
        ).toolNames()
        assertFalse("计划模式不得声明 update_goal", "update_goal" in planOnly)
        assertFalse("目标模式不得声明 update_plan", "update_plan" in on.toolNames())
    }

    private fun JSONArray.toolNames(): List<String> =
        (0 until length()).map { index ->
            getJSONObject(index).getJSONObject("function").getString("name")
        }

    private fun JSONArray.function(name: String): JSONObject =
        (0 until length())
            .asSequence()
            .map { index -> getJSONObject(index).getJSONObject("function") }
            .first { function -> function.getString("name") == name }

    private fun JSONObject.requiredNames(): Set<String> =
        optJSONArray("required")?.stringValues()?.toSet().orEmpty()

    private fun JSONArray.stringValues(): List<String> =
        (0 until length()).map(::getString)

    private fun JSONArray.maxTextLength(name: String): Int =
        function(name)
            .getJSONObject("parameters")
            .getJSONObject("properties")
            .getJSONObject("text")
            .getInt("maxLength")

    private data class ToolVariant(
        val terminalTools: Boolean,
        val browserTools: Boolean,
        val addedTools: Set<String>,
    )

    private companion object {
        val BROWSER_TOOLS = setOf("browser_use", "web_search", "fetch_url")
        val TERMINAL_TOOLS = setOf(
            "read_image",
            "terminal",
            "terminal_job",
            "terminal_daemon",
            "read_file",
            "edit_file",
            "stat_file",
            "glob_files",
            "grep_files",
            "write_file",
            "list_directory",
        )
    }
}
