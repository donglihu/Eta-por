package io.github.mangi.eta.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 重复失败熔断轻量版：同工具同参数同错误码连败 3 次才注入提示。 */
class AgentToolFailureCircuitTest {

    private fun failure(code: String) =
        """{"ok":false,"code":"$code","message":"失败","retryable":true,"next_step":"修正后重试"}"""

    @Test
    fun thirdIdenticalFailureInjectsHintAndKeepsCounting() {
        val circuit = AgentToolFailureCircuit()
        assertNull(circuit.note("tap", """{"x":1,"y":2}""", failure("ACCESSIBILITY_UNAVAILABLE")))
        assertNull(circuit.note("tap", """{"x":1,"y":2}""", failure("ACCESSIBILITY_UNAVAILABLE")))
        val hint = circuit.note("tap", """{"x":1,"y":2}""", failure("ACCESSIBILITY_UNAVAILABLE"))
        assertNotNull(hint)
        assertTrue(hint!!.contains("连续 3 次"))
        assertTrue(hint.contains("停止原样重试"))
        // 第 4 次继续原样失败：提示再注入且计数递增（不拦截执行）。
        val fourth = circuit.note("tap", """{"x":1,"y":2}""", failure("ACCESSIBILITY_UNAVAILABLE"))
        assertTrue(fourth!!.contains("连续 4 次"))
    }

    @Test
    fun argumentKeyOrderDoesNotResetTheStreak() {
        val circuit = AgentToolFailureCircuit()
        assertNull(circuit.note("read_file", """{"path":"/a","offset":1}""", failure("FILE_NOT_FOUND")))
        assertNull(circuit.note("read_file", """{"offset":1,"path":"/a"}""", failure("FILE_NOT_FOUND")))
        assertNotNull(circuit.note("read_file", """{"path":"/a","offset":1}""", failure("FILE_NOT_FOUND")))
    }

    @Test
    fun differentArgumentsCodeOrToolResetTheStreak() {
        val circuit = AgentToolFailureCircuit()
        repeat(2) {
            assertNull(circuit.note("tap", """{"x":1}""", failure("CODE_A")))
        }
        // 换参数：重新计数，不在第 3 次误报。
        assertNull(circuit.note("tap", """{"x":2}""", failure("CODE_A")))
        assertNull(circuit.note("tap", """{"x":2}""", failure("CODE_A")))
        // 换错误码：重新计数。
        assertNull(circuit.note("tap", """{"x":2}""", failure("CODE_B")))
        // 换工具：重新计数。
        assertNull(circuit.note("swipe", """{"x":2}""", failure("CODE_B")))
        assertNull(circuit.note("swipe", """{"x":2}""", failure("CODE_B")))
        assertNotNull(circuit.note("swipe", """{"x":2}""", failure("CODE_B")))
    }

    @Test
    fun successAndExplicitResetClearTheStreak() {
        val circuit = AgentToolFailureCircuit()
        repeat(2) { assertNull(circuit.note("tap", "{}", failure("CODE_A"))) }
        assertNull(circuit.note("tap", "{}", """{"ok":true}"""))
        repeat(2) { assertNull(circuit.note("tap", "{}", failure("CODE_A"))) }
        circuit.reset()
        repeat(2) { assertNull(circuit.note("tap", "{}", failure("CODE_A"))) }
        assertNotNull(circuit.note("tap", "{}", failure("CODE_A")))
    }

    @Test
    fun codelessFailureCountsAndNonJsonResultIsSuccess() {
        val circuit = AgentToolFailureCircuit()
        // 终端非零退出这类 ok=false 无 code 的结果也计数，提示里用合成码。
        assertNull(circuit.note("terminal", """{"command":"false"}""", """{"ok":false,"exit_code":1}"""))
        assertNull(circuit.note("terminal", """{"command":"false"}""", """{"ok":false,"exit_code":1}"""))
        val hint = circuit.note("terminal", """{"command":"false"}""", """{"ok":false,"exit_code":1}""")
        assertTrue(hint!!.contains(AgentToolFailureCircuit.CODELESS_FAILURE))
        // 非 JSON 文本结果视为成功并重置。
        assertNull(circuit.note("terminal", """{"command":"ls"}""", "file.txt"))
        assertNull(circuit.note("terminal", """{"command":"false"}""", """{"ok":false,"exit_code":1}"""))
        // ok=true 即使带 code 字段也不是失败。
        assertNull(circuit.note("terminal", "{}", """{"ok":true,"code":200}"""))
        assertEquals(3, AgentToolFailureCircuit.DEFAULT_THRESHOLD)
    }
}
