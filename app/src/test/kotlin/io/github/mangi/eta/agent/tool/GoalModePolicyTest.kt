package io.github.mangi.eta.agent.tool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 目标模式的运行时口径：与计划闸门是两条独立通道，工具名与拒绝码都不能复用计划模式的常量。
 */
class GoalModePolicyTest {

    @Test
    fun `goal tool name stays separate from plan tool name`() {
        assertEquals("update_goal", GoalModePolicy.GOAL_TOOL_NAME)
        assertFalse(GoalModePolicy.GOAL_TOOL_NAME == PlanModePolicy.PLAN_TOOL_NAME)
    }

    @Test
    fun `goal rejection codes do not collide with plan codes`() {
        assertFalse(GoalModePolicy.CODE_GOAL_MODE_OFF == PlanModePolicy.CODE_PLAN_REQUIRED_FIRST)
        assertFalse(GoalModePolicy.CODE_GOAL_TOOL_DISABLED == PlanModePolicy.CODE_PLAN_REQUIRED_FIRST)
        assertFalse(GoalModePolicy.CODE_GOAL_MODE_OFF == GoalModePolicy.CODE_GOAL_TOOL_DISABLED)
    }

    @Test
    fun `goal mode off message names the tool so the model stops retrying`() {
        val message = GoalModePolicy.goalModeOffMessage()
        assertTrue(message.contains(GoalModePolicy.GOAL_TOOL_NAME))
        assertTrue(message.contains("未执行"))
    }

    @Test
    fun `goal tool disabled message tells the caller the panel belongs to the main session`() {
        val message = GoalModePolicy.goalToolDisabledMessage()
        assertTrue(message.contains("主会话"))
        assertTrue(message.contains("未生效"))
    }

    @Test
    fun `missing acceptance criteria has its own code and actionable message`() {
        // 对齐 Nexo 的 GOAL_ACCEPTANCE_CRITERIA_REQUIRED：建目标必须同时给验收条件。
        assertEquals("GOAL_ACCEPTANCE_CRITERIA_REQUIRED", GoalModePolicy.CODE_GOAL_CRITERIA_REQUIRED)
        val message = GoalModePolicy.goalCriteriaRequiredMessage()
        assertTrue(message.contains("criteria"))
        assertTrue(message.contains("未执行"))
        assertTrue(message.contains(GoalModePolicy.GOAL_TOOL_NAME))
    }

    @Test
    fun `goal caps stay within the plan step budget`() {
        // 对齐 Nexo 的 goal_manage(create) 口径：objective 1–1200 字、criteria 1–30 条、每条 ≤500 字。
        assertTrue(GoalModePolicy.MAX_GOAL_TEXT_CHARS in 1..1200)
        assertEquals(1, GoalModePolicy.MIN_GOAL_CRITERIA)
        assertEquals(30, GoalModePolicy.MAX_GOAL_CRITERIA)
        assertEquals(500, GoalModePolicy.MAX_GOAL_CRITERION_CHARS)
        assertEquals(40, GoalModePolicy.MAX_GOAL_STEPS)
    }
}
