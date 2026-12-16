package io.github.mangi.eta.agent.device

import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService.NodeSnapshotStatus
import io.github.mangi.eta.agent.tool.AgentToolRequirements
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenObservationMetadataTest {
    @Test
    fun `uiTreeStatus follows the state machine`() {
        assertEquals("not_requested", ScreenObservationMetadata.uiTreeStatus(false, null, null, 0))
        assertEquals(
            "no_window",
            ScreenObservationMetadata.uiTreeStatus(true, NodeSnapshotStatus.NO_WINDOW, null, 0),
        )
        assertEquals(
            "timeout",
            ScreenObservationMetadata.uiTreeStatus(true, NodeSnapshotStatus.TIMEOUT, null, 0),
        )
        assertEquals(
            "available",
            ScreenObservationMetadata.uiTreeStatus(true, null, ShellActionOutcomePolicy.Outcome.SUCCEEDED, 3),
        )
        assertEquals(
            "empty",
            ScreenObservationMetadata.uiTreeStatus(true, null, ShellActionOutcomePolicy.Outcome.SUCCEEDED, 0),
        )
        assertEquals(
            "query_failed",
            ScreenObservationMetadata.uiTreeStatus(true, null, ShellActionOutcomePolicy.Outcome.FAILED, 0),
        )
        assertEquals(
            "timeout",
            ScreenObservationMetadata.uiTreeStatus(true, null, ShellActionOutcomePolicy.Outcome.TIMED_OUT, 0),
        )
        assertEquals("service_unavailable", ScreenObservationMetadata.uiTreeStatus(true, null, null, 0))
    }

    @Test
    fun `uiTreeNote appends screenshot hint only for actionable statuses`() {
        assertEquals("本次未请求节点树", ScreenObservationMetadata.uiTreeNote("not_requested", false))
        assertEquals("节点树可用", ScreenObservationMetadata.uiTreeNote("available", false))
        assertTrue(ScreenObservationMetadata.uiTreeNote("empty", true).endsWith("；可结合本次截图观察界面"))
        assertTrue(ScreenObservationMetadata.uiTreeNote("timeout", false).endsWith("；可请求截图确认当前界面"))
    }

    @Test
    fun `overlay tool sets migrated to AgentToolRequirements keep old judgement`() {
        // foreground operation（含 observe_screen）
        assertTrue(AgentToolRequirements.requiresGuiControl("observe_screen"))
        assertTrue(AgentToolRequirements.requiresGuiControl("launch_app"))
        assertTrue(AgentToolRequirements.requiresGuiControl("type_text"))
        // foreground driving（不含 observe_screen）
        assertTrue(AgentToolRequirements.drivesForeground("tap"))
        assertFalse(AgentToolRequirements.drivesForeground("observe_screen"))
        // entry surface dismissal = gui + 前台意图兜底
        assertTrue(AgentToolRequirements.requiresGuiControl("press_key"))
        assertFalse(AgentToolRequirements.requiresGuiControl("set_alarm"))
        assertFalse(AgentToolRequirements.hasForegroundIntentFallback("set_volume"))
        assertTrue(AgentToolRequirements.hasForegroundIntentFallback("set_timer"))
        // 背景工具两个口径都不命中
        assertFalse(AgentToolRequirements.requiresGuiControl("terminal"))
        assertFalse(AgentToolRequirements.drivesForeground("web_search"))
    }
    @Test
    fun `auto screenshot fallback only fires on empty observe_screen trees for vision models`() {
        assertTrue(
            ScreenObservationMetadata.shouldAutoAttachScreenshot(
                includeScreenshotRequested = false,
                includeUiTree = true,
                uiNodeCount = 0,
                supportsImageInput = true,
                isExcludedPackage = false,
                allowAutoFallback = true,
            ),
        )
        assertFalse(
            ScreenObservationMetadata.shouldAutoAttachScreenshot(
                includeScreenshotRequested = true,
                includeUiTree = true,
                uiNodeCount = 0,
                supportsImageInput = true,
                isExcludedPackage = false,
                allowAutoFallback = true,
            ),
        )
        assertFalse(
            ScreenObservationMetadata.shouldAutoAttachScreenshot(
                includeScreenshotRequested = false,
                includeUiTree = true,
                uiNodeCount = 4,
                supportsImageInput = true,
                isExcludedPackage = false,
                allowAutoFallback = true,
            ),
        )
        assertFalse(
            ScreenObservationMetadata.shouldAutoAttachScreenshot(
                includeScreenshotRequested = false,
                includeUiTree = true,
                uiNodeCount = 0,
                supportsImageInput = false,
                isExcludedPackage = false,
                allowAutoFallback = true,
            ),
        )
        assertFalse(
            ScreenObservationMetadata.shouldAutoAttachScreenshot(
                includeScreenshotRequested = false,
                includeUiTree = true,
                uiNodeCount = 0,
                supportsImageInput = true,
                isExcludedPackage = true,
                allowAutoFallback = true,
            ),
        )
        assertFalse(
            ScreenObservationMetadata.shouldAutoAttachScreenshot(
                includeScreenshotRequested = false,
                includeUiTree = true,
                uiNodeCount = 0,
                supportsImageInput = true,
                isExcludedPackage = false,
                allowAutoFallback = false,
            ),
        )
    }

}
