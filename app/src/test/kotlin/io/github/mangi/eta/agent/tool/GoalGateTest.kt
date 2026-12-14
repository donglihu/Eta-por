package io.github.mangi.eta.agent.tool

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 目标闸门的行为契约（对齐 Nexo：GOAL 模式下先建目标，create 必须带 completion_criteria）。
 */
class GoalGateTest {

    @Test
    fun `inactive gate never blocks anything`() {
        val gate = GoalGate(active = false, established = false)
        assertTrue(gate.isReleased)
        assertTrue(gate.allowsTool("terminal"))
    }

    @Test
    fun `goal mode without an established goal blocks every tool except the goal tool`() {
        val gate = GoalGate(active = true, established = false)
        assertFalse(gate.isReleased)
        assertTrue(gate.allowsTool(GoalModePolicy.GOAL_TOOL_NAME))
        assertFalse(gate.allowsTool("terminal"))
        // 只读也挡：目标模式第一件事就是钉住终点，先侦察会让目标跟着过程漂移。
        assertFalse(gate.allowsTool("read_file"))
    }

    @Test
    fun `accepted goal releases the gate for the rest of the run`() {
        val gate = GoalGate(active = true, established = false)
        gate.onGoalAccepted()
        assertTrue(gate.isReleased)
        assertTrue(gate.allowsTool("terminal"))
    }

    @Test
    fun `an already established goal starts released`() {
        val gate = GoalGate(active = true, established = true)
        assertTrue(gate.isReleased)
        assertTrue(gate.allowsTool("terminal"))
    }

    @Test
    fun `rejected goal keeps the gate closed`() {
        val gate = GoalGate(active = true, established = false)
        // 参数不合法时运行侧不会调用 onGoalAccepted，闸门必须继续挡。
        assertFalse(gate.allowsTool("terminal"))
        assertFalse(gate.isReleased)
    }
}
