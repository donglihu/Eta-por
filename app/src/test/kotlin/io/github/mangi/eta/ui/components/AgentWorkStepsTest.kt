package io.github.mangi.eta.ui.components

import io.github.mangi.eta.ui.model.ThinkingMessageUi
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolActivityStatusUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentWorkStepsTest {

    @Test
    fun consecutiveSameToolCallsFormOneGroup() {
        val steps = listOf(
            tool("t1", "read_file"),
            tool("t2", "read_file"),
            tool("t3", "read_file"),
            tool("t4", "run_command"),
        ).toWorkSteps()

        assertEquals(2, steps.size)
        val group = steps[0] as AgentWorkStep.ToolGroup
        assertEquals(listOf("t1", "t2", "t3"), group.calls.map { it.id })
        assertTrue(steps[1] is AgentWorkStep.Single)
    }

    @Test
    fun thinkingBreaksToolGroup() {
        val steps = listOf(
            tool("t1", "read_file"),
            ThinkingMessageUi(id = "k1", content = "想", isStreaming = false),
            tool("t2", "read_file"),
        ).toWorkSteps()

        assertEquals(listOf("t1", "k1", "t2"), steps.map { it.key })
    }

    @Test
    fun browserCallsStayIndividual() {
        val steps = listOf(tool("b1", "browser_use"), tool("b2", "browser_use")).toWorkSteps()

        assertEquals(2, steps.size)
        assertTrue(steps.all { it is AgentWorkStep.Single })
    }

    @Test
    fun groupKeyStaysStableWhileCallsAppend() {
        val first = listOf(tool("t1", "read_file"), tool("t2", "read_file")).toWorkSteps()
        val next = listOf(tool("t1", "read_file"), tool("t2", "read_file"), tool("t3", "read_file")).toWorkSteps()

        assertEquals(first.single().key, next.single().key)
    }

    @Test
    fun terminalOutcomeUsesLastOutputLine() {
        val message = tool("t1", "run_command", resultSummary = "执行完成\nline 1\nline 2\n…")

        assertEquals("line 2", message.outcomeLine())
    }

    @Test
    fun trivialSuccessHasNoOutcome() {
        assertNull(tool("t1", "observe_screen", resultSummary = "完成").outcomeLine())
        assertEquals("2 张图片", tool("t2", "observe_screen", resultSummary = "完成 · 2 张图片").outcomeLine())
    }

    @Test
    fun failureOutcomeStripsPrefixAndCode() {
        val message = tool(
            "t1",
            "tap",
            status = ToolActivityStatusUi.Failed,
            resultSummary = "失败 · 找不到元素 · code=E_NOT_FOUND",
        )

        assertEquals("找不到元素", message.outcomeLine())
    }

    @Test
    fun failedTerminalFallsBackToOutput() {
        val message = tool(
            "t1",
            "run_command",
            status = ToolActivityStatusUi.Failed,
            resultSummary = "失败 · 退出码 1\nno such file",
        )

        assertEquals("退出码 1", message.outcomeLine())
    }

    @Test
    fun failedToolWithoutSummaryStillShowsFailure() {
        assertEquals(
            "失败",
            tool("t1", "tap", status = ToolActivityStatusUi.Failed, resultSummary = null).outcomeLine(),
        )
        assertEquals(
            "失败",
            tool("t2", "tap", status = ToolActivityStatusUi.Failed, resultSummary = "失败").outcomeLine(),
        )
        assertEquals(
            "失败",
            tool("t3", "tap", status = ToolActivityStatusUi.Unknown, resultSummary = "  ").outcomeLine(),
        )
        assertNull(tool("t4", "tap", resultSummary = null).outcomeLine())
    }

    @Test
    fun runningToolHasNoOutcome() {
        assertNull(tool("t1", "read_file", status = ToolActivityStatusUi.Running, resultSummary = "x").outcomeLine())
    }

    /** 并行批次里后发的调用先完成，序号按本轮工具条数算，不会从 3 掉回 2。 */
    @Test
    fun parallelBatchKeepsOrdinalWhenLaterCallFinishesFirst() {
        val summary = listOf(
            tool("t1", "read_file", status = ToolActivityStatusUi.Running),
            tool("t2", "read_file", status = ToolActivityStatusUi.Running),
            tool("t3", "read_file"),
        ).runningStepSummary()

        assertEquals("t2", summary.running?.id)
        assertEquals(3, summary.ordinal)
    }

    /** 串行执行时最后一条 Running 就是最后一条工具，序号与该切片的工具条数相等。 */
    @Test
    fun serialToolsOrdinalEqualsToolCount() {
        val summary = listOf(
            tool("t1", "read_file"),
            tool("t2", "run_command"),
            tool("t3", "observe_screen", status = ToolActivityStatusUi.Running),
        ).runningStepSummary()

        assertEquals("t3", summary.running?.id)
        assertEquals(3, summary.ordinal)
    }

    /** 没有 Running 工具时不给「第 N 步」：running 为空，序号归零。 */
    @Test
    fun withoutRunningToolSummaryIsEmpty() {
        val summary = listOf(
            tool("t1", "read_file"),
            ThinkingMessageUi(id = "k1", content = "想", isStreaming = false),
            tool("t2", "run_command", status = ToolActivityStatusUi.Failed),
        ).runningStepSummary()

        assertNull(summary.running)
        assertEquals(0, summary.ordinal)
    }

    private fun tool(
        id: String,
        name: String,
        status: ToolActivityStatusUi = ToolActivityStatusUi.Success,
        resultSummary: String? = null,
    ) = ToolActivityMessageUi(
        id = id,
        toolName = name,
        status = status,
        argumentsSummary = name,
        resultSummary = resultSummary,
    )
}
