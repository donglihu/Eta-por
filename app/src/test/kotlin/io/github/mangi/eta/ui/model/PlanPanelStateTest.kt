package io.github.mangi.eta.ui.model

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 计划面板状态判定与步骤状态归一。
 *
 * 这里锁的是此前真实出过的两个显示错误：
 * 3/3 全部完成仍显示「执行中」、7/7 全部完成仍显示「规划中」。
 * 判定只看完成度与 run 存活，不看输入框的 planMode 开关。
 */
class PlanPanelStateTest {
    @Test
    fun allDoneShowsDoneEvenWhileStillRunning() {
        // 模型把最后一步标成 done，但这一轮还在收尾：不能停在「执行中」。
        assertEquals(
            PlanPanelState.DONE,
            planPanelState(steps = allDone(3), isRunning = true),
        )
        assertEquals(
            PlanPanelState.DONE,
            planPanelState(steps = allDone(7), isRunning = false),
        )
    }

    @Test
    fun allPendingWhileRunningIsPlanning() {
        assertEquals(
            PlanPanelState.PLANNING,
            planPanelState(steps = step(PLAN_STEP_PENDING, count = 3), isRunning = true),
        )
    }

    @Test
    fun anyStartedStepWhileRunningIsExecuting() {
        assertEquals(
            PlanPanelState.EXECUTING,
            planPanelState(
                steps = listOf(
                    PlanStepUi("a", PLAN_STEP_DONE),
                    PlanStepUi("b", PLAN_STEP_ACTIVE),
                    PlanStepUi("c", PLAN_STEP_PENDING),
                ),
                isRunning = true,
            ),
        )
    }

    @Test
    fun finishedRunWithUnfinishedStepsIsEnded() {
        // 中断、出错，或模型没把最后一步标成 done：既不是执行中，也不是已完成。
        assertEquals(
            PlanPanelState.ENDED,
            planPanelState(
                steps = listOf(PlanStepUi("a", PLAN_STEP_DONE), PlanStepUi("b", PLAN_STEP_PENDING)),
                isRunning = false,
            ),
        )
    }

    @Test
    fun singleStepPlanIsDoneOnceCompleted() {
        assertEquals(
            PlanPanelState.DONE,
            planPanelState(steps = allDone(1), isRunning = false),
        )
    }

    @Test
    fun stepStatusSynonymsNormalizeToOneOfThreeValues() {
        val done = listOf("done", "DONE", "completed", "complete", "finished", "success", "ok", "1")
        val active = listOf("in_progress", "in-progress", "active", "doing", "running", "current", "2")
        val pending = listOf("pending", "todo", "", "   ", "unknown", "3", null)

        done.forEach { assertEquals("done -> $it", PLAN_STEP_DONE, normalizePlanStepStatus(it)) }
        active.forEach { assertEquals("active -> $it", PLAN_STEP_ACTIVE, normalizePlanStepStatus(it)) }
        pending.forEach { assertEquals("pending -> $it", PLAN_STEP_PENDING, normalizePlanStepStatus(it)) }
    }

    @Test
    fun negatedStatusesAreNotMisreadAsDone() {
        // contains("done") 旧实现的误判：not_done / undone / 未完成 都不是完成。
        listOf("not_done", "not-done", "undone", "incomplete", "unfinished", "not_completed", "未完成", "未通过")
            .forEach { assertEquals("pending -> $it", PLAN_STEP_PENDING, normalizePlanStepStatus(it)) }
    }

    @Test
    fun blockedAndSkippedStatusesNormalize() {
        listOf("blocked", "BLOCKED", "stuck", "on_hold", "受阻", "被阻塞")
            .forEach { assertEquals("blocked -> $it", PLAN_STEP_BLOCKED, normalizePlanStepStatus(it)) }
        listOf("skipped", "skip", "cancelled", "wont_do", "已跳过", "取消")
            .forEach { assertEquals("skipped -> $it", PLAN_STEP_SKIPPED, normalizePlanStepStatus(it)) }
    }

    @Test
    fun doneAndSkippedTogetherCountAsPanelDone() {
        val steps = listOf(
            PlanStepUi("a", PLAN_STEP_DONE),
            PlanStepUi("b", PLAN_STEP_SKIPPED),
        )
        assertEquals(PlanPanelState.DONE, planPanelState(steps, isRunning = false))
        // 受阻未了结：run 结束仍是 ENDED，不能算完成。
        val blocked = listOf(PlanStepUi("a", PLAN_STEP_DONE), PlanStepUi("b", PLAN_STEP_BLOCKED))
        assertEquals(PlanPanelState.ENDED, planPanelState(blocked, isRunning = false))
        assertEquals(PlanPanelState.EXECUTING, planPanelState(blocked, isRunning = true))
    }

    @Test
    fun focusStepSkipsSkippedButKeepsBlocked() {
        val steps = listOf(
            PlanStepUi("跳过的", PLAN_STEP_SKIPPED),
            PlanStepUi("受阻的", PLAN_STEP_BLOCKED),
            PlanStepUi("待办的", PLAN_STEP_PENDING),
        )
        assertEquals("受阻的", planFocusStep(steps)?.text)
    }

    @Test
    fun codecRoundTripKeepsNormalizedStatus() {
        val steps = listOf(
            PlanStepUi("a", PLAN_STEP_DONE),
            PlanStepUi("b", PLAN_STEP_ACTIVE),
            PlanStepUi("c", PLAN_STEP_PENDING),
            PlanStepUi("d", PLAN_STEP_BLOCKED),
            PlanStepUi("e", PLAN_STEP_SKIPPED),
        )
        assertEquals(steps, PlanStepsCodec.decode(PlanStepsCodec.encode(steps)))
    }

    @Test
    fun codecDropsBlankStepsAndUnknownStatusBecomesPending() {
        val decoded = PlanStepsCodec.decode(
            """[{"text":"a","status":"weird"},{"text":"  "},{"step":"b"}]""",
        )
        assertEquals(
            listOf(PlanStepUi("a", PLAN_STEP_PENDING), PlanStepUi("b", PLAN_STEP_PENDING)),
            decoded,
        )
    }

    @Test
    fun codecToleratesBrokenJson() {
        assertEquals(emptyList<PlanStepUi>(), PlanStepsCodec.decode("not json"))
        assertEquals(emptyList<PlanStepUi>(), PlanStepsCodec.decode(""))
        assertEquals(emptyList<PlanStepUi>(), PlanStepsCodec.decode(null))
    }

    @Test
    fun focusStepPrefersRunningStep() {
        // 折叠态标题行挂的是「正在干什么」，不是「下一步干什么」。
        val steps = listOf(
            PlanStepUi("先做这个", PLAN_STEP_DONE),
            PlanStepUi("正在做这个", PLAN_STEP_ACTIVE),
            PlanStepUi("还没开始", PLAN_STEP_PENDING),
        )
        assertEquals("正在做这个", planFocusStep(steps)?.text)
    }

    @Test
    fun focusStepFallsBackToFirstUnfinished() {
        val steps = listOf(
            PlanStepUi("已完成", PLAN_STEP_DONE),
            PlanStepUi("接下来", PLAN_STEP_PENDING),
            PlanStepUi("再之后", PLAN_STEP_PENDING),
        )
        assertEquals("接下来", planFocusStep(steps)?.text)
    }

    @Test
    fun focusStepShowsLastStepWhenAllDone() {
        // 全部完成后折叠行仍要能看出这份计划是什么事。
        val steps = listOf(PlanStepUi("第一步", PLAN_STEP_DONE), PlanStepUi("收尾", PLAN_STEP_DONE))
        assertEquals("收尾", planFocusStep(steps)?.text)
    }

    @Test
    fun focusStepIsNullForEmptyPlan() {
        assertEquals(null, planFocusStep(emptyList()))
    }

    private fun allDone(count: Int) = step(PLAN_STEP_DONE, count)

    private fun step(status: String, count: Int) = List(count) { index ->
        PlanStepUi("step-$index", status)
    }
}
