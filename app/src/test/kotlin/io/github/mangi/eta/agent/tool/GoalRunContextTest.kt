package io.github.mangi.eta.agent.tool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 目标每 run 注入：原文、criteria、当前步骤都在系统段里，压缩后不丢。 */
class GoalRunContextTest {

    @Test
    fun renderKeepsGoalCriteriaAndCurrentStepVerbatim() {
        val context = GoalRunContext.fromJson(
            goal = "把周报发给团队并确认收到",
            criteriaJson = """[
                {"text":"周报已发送","status":"done"},
                {"text":"至少一人回复确认","status":"not_done"}
            ]""",
            stepsJson = """[
                {"text":"写周报","status":"done"},
                {"text":"发送周报","status":"in_progress"},
                {"text":"等回复","status":"pending"}
            ]""",
        )
        val rendered = context.render()!!
        assertTrue(rendered.contains("目标：把周报发给团队并确认收到"))
        assertTrue(rendered.contains("已通过 1/2"))
        assertTrue(rendered.contains("[done] 周报已发送"))
        // not_done 归一为 pending，不能显示成已通过。
        assertTrue(rendered.contains("[pending] 至少一人回复确认"))
        assertTrue(rendered.contains("当前步骤：[in_progress] 发送周报"))
        assertTrue(rendered.contains("未全部 done 不得宣称目标完成"))
    }

    @Test
    fun currentStepFallsBackToFirstUnsettled() {
        val context = GoalRunContext(
            goal = "目标",
            steps = listOf(
                GoalRunContext.Item("跳过的", PlanStepStatus.SKIPPED),
                GoalRunContext.Item("受阻的", PlanStepStatus.BLOCKED),
                GoalRunContext.Item("待办的", PlanStepStatus.PENDING),
            ),
        )
        assertEquals("受阻的", context.currentStep?.text)
    }

    @Test
    fun blankGoalRendersNothing() {
        assertNull(GoalRunContext(goal = "  ").render())
        assertNull(GoalRunContext.fromJson("", "not json", "").render())
    }

    @Test
    fun brokenJsonIsTolerated() {
        val context = GoalRunContext.fromJson("目标", "{broken", "[{\"text\":\"一步\"}]")
        assertTrue(context.criteria.isEmpty())
        assertEquals(1, context.steps.size)
        assertTrue(context.render()!!.contains("当前步骤：[pending] 一步"))
    }
}
