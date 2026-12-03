package io.github.mangi.eta.agent.overlay

import io.github.mangi.eta.agent.runtime.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRuntimeWire
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 上游 `AgentOverlayVisibilityPolicyTest` 的本地对齐版。
 *
 * 差异只在一处：上游用 `AgentEvent.GuiControlChanged(Acquired)` 表示「拿到手机操作权」，
 * 本地运行时是 sessions 并发模型、没有 GUI 锁，因此该边沿由
 * `ToolFinished(前台操作工具)` / `ToolImagesAttached(前台操作工具)` 承担——
 * 与上游 `completedForegroundToolsRevealTheOverlayAndAreRecordedAfterPreparation` 的断言同源。
 * 其余用例（让位公式、结果卡判定、工具分类）与上游逐条一致。
 */
class AgentOverlayVisibilityPolicyTest {

    private fun finished(name: String, success: Boolean = true) =
        AgentEvent.ToolFinished(
            round = 1,
            toolCallId = "call-$name",
            name = name,
            resultSummary = "ok",
            imageCount = 0,
            imageBytes = 0,
            success = success,
        )

    @Test
    fun completedForegroundToolsRevealTheOverlayAndAreRecordedAfterPreparation() {
        val done = AgentEvent.ToolFinished(1, "observe-1", "observe_screen", "完成", 0, 0, success = true)
        assertTrue(AgentOverlayVisibilityPolicy.shouldRevealFor(done))
        assertFalse(AgentOverlayVisibilityPolicy.shouldRecordForegroundExecution(done, false))
        assertTrue(AgentOverlayVisibilityPolicy.shouldRecordForegroundExecution(done, true))
        assertFalse(AgentOverlayVisibilityPolicy.shouldRecordForegroundExecution(done.copy(success = false), true))
    }

    @Test
    fun plannedButNotYetExecutedToolsDoNotRevealOrDismissTheEntrySurface() {
        // 上游同一条：计划阶段（只生成了工具参数 / 刚发起）不揭示、不让位。
        val events = listOf(
            AgentEvent.AssistantBlockStart(1, AgentEvent.AssistantBlockKind.TOOL_CALL, 0, name = "tap"),
            AgentEvent.AssistantReceived(1, 0, "", listOf("launch_app", "observe_screen")),
            AgentEvent.ToolStarted(1, "tap-1", "tap", "点击"),
            AgentEvent.ToolStarted(1, "alarm-1", "set_alarm", "创建闹钟"),
        )
        events.forEach {
            assertFalse(AgentOverlayVisibilityPolicy.shouldRevealFor(it))
            assertFalse(AgentOverlayVisibilityPolicy.shouldDismissEntrySurfaceFor(it))
        }
    }

    @Test
    fun completedForegroundToolsAlsoDismissTheEntrySurface() {
        // 本地适配点：前台操作工具「完成」这个边沿同时承担上游 Acquired 的揭示与让位两件事。
        assertTrue(AgentOverlayVisibilityPolicy.shouldDismissEntrySurfaceFor(finished("tap")))
        assertFalse(AgentOverlayVisibilityPolicy.shouldDismissEntrySurfaceFor(finished("terminal")))
    }

    @Test
    fun foregroundOperationIsDistinguishedFromForegroundIntentOnly() {
        // 前台操作工具（需要 GUI 控制）与仅"有前台意图"的工具（如 set_alarm）判定必须分开：
        // 前者点亮浮窗，后者只让入口窗口让位。
        assertTrue(AgentOverlayVisibilityPolicy.isForegroundOperationTool("tap"))
        assertTrue(AgentOverlayVisibilityPolicy.isForegroundOperationTool("observe_screen"))
        assertFalse(AgentOverlayVisibilityPolicy.isForegroundOperationTool("set_alarm"))
        assertTrue(AgentOverlayVisibilityPolicy.requiresEntrySurfaceDismissal("tap"))
        assertTrue(AgentOverlayVisibilityPolicy.requiresEntrySurfaceDismissal("set_alarm"))
    }

    @Test
    fun backgroundToolsAndReleaseHaveNoForegroundSideEffects() {
        listOf("terminal", "terminal_job", "read_file", "browser_use", "web_search", "release_gui", "get_current_context")
            .forEach { name ->
                assertFalse(name, AgentOverlayVisibilityPolicy.shouldRevealFor(finished(name)))
                assertFalse(name, AgentOverlayVisibilityPolicy.requiresEntrySurfaceDismissal(name))
            }
        assertTrue(AgentOverlayVisibilityPolicy.requiresEntrySurfaceDismissal("set_alarm"))
        assertFalse(AgentOverlayVisibilityPolicy.isForegroundOperationTool("set_alarm"))
    }

    @Test
    fun etaUiRunsSuppressOverlayAndResultCardOnlyWhileEtaIsInForeground() {
        assertTrue(
            AgentOverlayVisibilityPolicy.shouldSuppressOverlayInEtaUi(
                handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                etaUiInForeground = true,
            ),
        )
        assertFalse(
            AgentOverlayVisibilityPolicy.shouldSuppressOverlayInEtaUi(
                handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                etaUiInForeground = true,
                virtualDisplayActive = true,
            ),
        )
        assertFalse(
            AgentOverlayVisibilityPolicy.shouldSuppressOverlayInEtaUi(
                handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                etaUiInForeground = false,
            ),
        )
        assertFalse(
            AgentOverlayVisibilityPolicy.shouldSuppressOverlayInEtaUi(
                handoffSource = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
                etaUiInForeground = true,
            ),
        )

        assertFalse(
            AgentOverlayVisibilityPolicy.shouldShowResultCard(
                hasExecutedForegroundTool = true,
                handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                etaUiInForeground = true,
            ),
        )
        assertTrue(
            AgentOverlayVisibilityPolicy.shouldShowResultCard(
                hasExecutedForegroundTool = true,
                handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                etaUiInForeground = false,
            ),
        )
        assertTrue(
            AgentOverlayVisibilityPolicy.shouldShowResultCard(
                hasExecutedForegroundTool = true,
                handoffSource = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
                etaUiInForeground = true,
            ),
        )
        assertFalse(
            AgentOverlayVisibilityPolicy.shouldShowResultCard(
                hasExecutedForegroundTool = false,
                handoffSource = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
                etaUiInForeground = false,
            ),
        )
    }
}
