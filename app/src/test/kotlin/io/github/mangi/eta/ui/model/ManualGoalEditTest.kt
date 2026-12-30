package io.github.mangi.eta.ui.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * 回归：未发送的新对话里手动保存目标后，面板占位、再开编辑为空。
 *
 * 保存路径的数据层口径抽成 [applyManualGoalEdit] 后，这里锁定：
 * 新对话（无消息、目标为空）保存必须产出可立即回显的目标与验收条件。
 */
class ManualGoalEditTest {

    private fun newConversationState() = AgentChatHomeUiState(
        messages = emptyList(),
        input = "",
        isStreaming = false,
        thinkingEnabled = false,
        runMode = AGENT_RUN_MODE_GOAL,
    )

    @Test
    fun manualSaveInUnsentConversationProducesVisibleGoal() {
        val edited = applyManualGoalEdit(
            newConversationState(),
            goalText = "  把周报发给团队  ",
            criteriaLines = listOf("周报已发送", "  ", "抄送主管", "周报已发送"),
        )
        assertEquals("把周报发给团队", edited?.goalText)
        assertEquals(
            listOf("周报已发送", "抄送主管"),
            edited?.goalCriteria?.map { it.text },
        )
        assertEquals(AGENT_RUN_MODE_GOAL, edited?.runMode)
    }

    @Test
    fun invalidManualEditIsRejected() {
        assertNull(applyManualGoalEdit(newConversationState(), "  ", listOf("条件")))
        assertNull(applyManualGoalEdit(newConversationState(), "目标", listOf(" ", "")))
        assertNull(applyManualGoalEdit(newConversationState(), "目标", emptyList()))
    }

    @Test
    fun unchangedManualEditReturnsSameState() {
        val state = newConversationState().copy(
            goalText = "目标",
            goalCriteria = listOf(PlanStepUi("条件一", PLAN_STEP_DONE)),
        )
        assertSame(state, applyManualGoalEdit(state, "目标", listOf("条件一")))
    }

    @Test
    fun editingGoalKeepsAcceptedCriteriaStatus() {
        val state = newConversationState().copy(
            goalText = "旧目标",
            goalCriteria = listOf(PlanStepUi("条件一", PLAN_STEP_DONE)),
        )
        val edited = applyManualGoalEdit(state, "新目标", listOf("条件一", "条件二"))
        assertEquals("新目标", edited?.goalText)
        assertEquals(PLAN_STEP_DONE, edited?.goalCriteria?.get(0)?.status)
        assertEquals(PLAN_STEP_PENDING, edited?.goalCriteria?.get(1)?.status)
    }
}
