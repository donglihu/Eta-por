package io.github.mangi.eta.agent.display

import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.agent.tool.AgentLocalTools
import io.github.mangi.eta.core.AgentLogger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import io.github.mangi.eta.testsupport.EtaRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 灵屏（独立 display 会话）2026-12-02 已下线，接线摘除、文件保留：
 * 原文件里按 [VirtualScreenRoutingPolicy] 断言「工具被改道到虚拟屏」「虚拟树缺失降级」
 * 「回退主屏授权」的七条用例随功能一起作废，只留下仍然成立的执行顺序口径。
 *
 * 保留原因：这条断言守的是「Root / 逐工具开关在工具真正派发之前就拦住」，
 * 与灵屏无关，删掉会让闸门顺序失去回归保护。
 */
@RunWith(EtaRobolectricTestRunner::class)
@Config(sdk = [36])
class VirtualScreenRoutingTest {
    @Test
    fun rootAndDirectToolPermissionAreCheckedBeforeDispatch() {
        var root = false
        var direct = true
        tools(root = { root }, direct = { direct }).use { tools ->
            val call = AgentModelClient.ToolCall("call", "tap", "{}")
            assertEquals("ROOT_REQUIRED", JSONObject(tools.execute(call).content).getString("code"))
            root = true; direct = false
            assertEquals(
                "DEVICE_DIRECT_TOOLS_DISABLED",
                JSONObject(tools.execute(call).content).getString("code")
            )
        }
    }

    private fun tools(
        root: () -> Boolean = { true },
        direct: () -> Boolean = { true },
        before: (String) -> io.github.mangi.eta.agent.tool.ToolExecutionDecision =
            { io.github.mangi.eta.agent.tool.ToolExecutionDecision.Allow },
    ) = AgentLocalTools(
        RuntimeEnvironment.getApplication(), NoOpLogger, browserRunId = "gate-test",
        deviceDirectToolsEnabled = direct, rootAvailable = root, beforeToolExecution = before,
    )

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
