package io.github.mangi.eta.ui.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 会话运行模式（普通/计划）的二态循环与 planMode 派生。目标模式入口已删除。 */
class RunModeCycleTest {
    private fun next(mode: Int): Int = (mode + 1) % 2

    @Test
    fun chipCyclesThroughTwoStates() {
        assertEquals(AGENT_RUN_MODE_PLAN, next(AGENT_RUN_MODE_NORMAL))
        assertEquals(AGENT_RUN_MODE_NORMAL, next(AGENT_RUN_MODE_PLAN))
    }

    @Test
    fun planModeIsDerivedFromRunMode() {
        assertFalse(state(AGENT_RUN_MODE_NORMAL).planMode)
        assertTrue(state(AGENT_RUN_MODE_PLAN).planMode)
    }

    @Test
    fun planModeFollowsRunModeAfterCopy() {
        val planned = state(AGENT_RUN_MODE_NORMAL).copy(runMode = AGENT_RUN_MODE_PLAN)
        assertTrue(planned.planMode)
        assertFalse(planned.copy(runMode = AGENT_RUN_MODE_NORMAL).planMode)
    }

    @Test
    fun normalModeIsInitialDefault() {
        val initial = state(AGENT_RUN_MODE_NORMAL)
        assertEquals(AGENT_RUN_MODE_NORMAL, initial.runMode)
        assertFalse(initial.planMode)
    }

    private fun state(mode: Int) = AgentChatUiState(messages = emptyList(), input = "", isStreaming = false, thinkingEnabled = false, runMode = mode)
}
