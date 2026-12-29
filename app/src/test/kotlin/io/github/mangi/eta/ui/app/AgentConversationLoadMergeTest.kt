package io.github.mangi.eta.ui.app

import io.github.mangi.eta.ui.model.AGENT_RUN_MODE_GOAL
import io.github.mangi.eta.ui.model.AgentChatHomeUiState
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.PLAN_STEP_DONE
import io.github.mangi.eta.ui.model.PLAN_STEP_PENDING
import io.github.mangi.eta.ui.model.PlanStepUi
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 回归：真机「目标手动保存丢失」。
 *
 * 打开占位会话后立刻在目标面板保存，补载随后落地——旧合并只保留草稿类瞬时字段，
 * 刚保存的目标被库里的旧值（空）冲掉，保存不回显、再打开编辑为空。
 */
class AgentConversationLoadMergeTest {

    private fun state() = AgentChatHomeUiState(
        messages = emptyList(),
        input = "",
        isStreaming = false,
        thinkingEnabled = false,
    )

    @Test
    fun manuallySavedGoalSurvivesConversationLoadMerge() {
        val loadedFromDb = state().copy(
            messages = listOf(AgentMessageUi(id = "m1", content = "历史消息")),
            goalText = "",
            goalCriteria = emptyList(),
        )
        // 补载窗口内用户手改并保存的目标（内存 base）。
        val editedInMemory = state().copy(
            runMode = AGENT_RUN_MODE_GOAL,
            goalText = "把周报发给团队",
            goalCriteria = listOf(PlanStepUi("周报已发送", PLAN_STEP_PENDING)),
            goalSteps = listOf(PlanStepUi("写周报", PLAN_STEP_DONE)),
            planSteps = listOf(PlanStepUi("计划一步", PLAN_STEP_PENDING)),
        )
        val merged = mergeLoadedConversationState(loadedFromDb, editedInMemory, "")
        // 消息以库为准，目标/计划/模式以内存手改值为准。
        assertEquals(1, merged.messages.size)
        assertEquals(AGENT_RUN_MODE_GOAL, merged.runMode)
        assertEquals("把周报发给团队", merged.goalText)
        assertEquals(editedInMemory.goalCriteria, merged.goalCriteria)
        assertEquals(editedInMemory.goalSteps, merged.goalSteps)
        assertEquals(editedInMemory.planSteps, merged.planSteps)
    }

    @Test
    fun mergeWithoutBaseReturnsLoadedState() {
        val loaded = state().copy(goalText = "库里的目标")
        assertEquals(loaded, mergeLoadedConversationState(loaded, null, "草稿"))
    }

    @Test
    fun draftInputStillFallsBackToPlaceholder() {
        val merged = mergeLoadedConversationState(state(), state(), "占位草稿")
        assertEquals("占位草稿", merged.input)
    }
}
