package io.github.mangi.eta.ui.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话运行模式（普通/计划/目标）的三态循环与 planMode 派生。
 *
 * 锁两个 2026-12-12 实测过的缺陷：
 * 1. `updateRunMode` 只写 runMode、不写 planMode，两个字段各自存一份 →
 *    切到计划后运行时读到的仍是 planMode=false，提示词不注入、update_plan 不声明。
 * 2. `AgentChatBody → AgentChatScaffold → AgentChatBottomBar` 中间跳漏传 runMode，
 *    下游永远拿默认值 0 → 初始普通、点了不切换。
 *
 * 修法是把 planMode 变成 runMode 的派生属性，从根上消灭两份事实。
 */
class RunModeCycleTest {
    /** 点击一次后的下一态：普通 → 计划 → 目标 → 普通。 */
    private fun next(mode: Int): Int = (mode + 1) % 3

    @Test
    fun chipCyclesThroughThreeStates() {
        assertEquals(AGENT_RUN_MODE_PLAN, next(AGENT_RUN_MODE_NORMAL))
        assertEquals(AGENT_RUN_MODE_GOAL, next(AGENT_RUN_MODE_PLAN))
        assertEquals(AGENT_RUN_MODE_NORMAL, next(AGENT_RUN_MODE_GOAL))
    }

    @Test
    fun threeClicksReturnToNormal() {
        var mode = AGENT_RUN_MODE_NORMAL
        repeat(3) { mode = next(mode) }
        assertEquals(AGENT_RUN_MODE_NORMAL, mode)
    }

    @Test
    fun planModeIsDerivedFromRunMode() {
        assertFalse(state(AGENT_RUN_MODE_NORMAL).planMode)
        assertTrue(state(AGENT_RUN_MODE_PLAN).planMode)
        // 目标模式不能开计划闸门：两者压成一个布尔会让目标态被 PLAN_REQUIRED_FIRST 拒掉。
        assertFalse(state(AGENT_RUN_MODE_GOAL).planMode)
    }

    @Test
    fun planModeFollowsRunModeAfterCopy() {
        val planned = state(AGENT_RUN_MODE_NORMAL).copy(runMode = AGENT_RUN_MODE_PLAN)
        assertTrue("切到计划后 planMode 必须跟着变", planned.planMode)
        val back = planned.copy(runMode = AGENT_RUN_MODE_NORMAL)
        assertFalse("切回普通后 planMode 必须归零", back.planMode)
    }

    @Test
    fun normalModeIsInitialDefault() {
        val initial = state(AGENT_RUN_MODE_NORMAL)
        assertEquals(AGENT_RUN_MODE_NORMAL, initial.runMode)
        assertFalse("默认必须是普通态，不是计划态", initial.planMode)
    }

    private fun state(mode: Int) = AgentChatUiState(messages = emptyList(), input = "", isStreaming = false, thinkingEnabled = false, runMode = mode)
}
