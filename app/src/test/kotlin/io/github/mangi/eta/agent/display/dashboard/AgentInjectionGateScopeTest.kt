package io.github.mangi.eta.agent.display.dashboard

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 回归：注入门必须按 run 定向。
 *
 * 背景（2026-12-01）：用户接管灵屏后，**非本会话**的任务也被暂停。
 * 根因有两层，其中一层是 [AgentInjectionGate] 早前是进程级全局单例：
 * 一个 `forcedClosed: AtomicBoolean` + 全局 `currentMode()` 判定，
 * 于是「接管 A 屏」会把进程里所有会话的 AI 注入一起拒掉（`USER_TAKEOVER`）。
 *
 * 现在改成按 runId 记录封禁集合，本测试钉住「只封被接管的那一个 run」。
 */
class AgentInjectionGateScopeTest {

    @Before
    fun setUp() {
        AgentInjectionGate.clear()
    }

    @After
    fun tearDown() {
        AgentInjectionGate.clear()
    }

    @Test
    fun closingOneRunDoesNotBlockAnother() {
        AgentInjectionGate.close("run-a")

        assertFalse("被接管的 run 必须封门", AgentInjectionGate.isOpen("run-a"))
        assertTrue("并发会话的 run 不能被连带封门", AgentInjectionGate.isOpen("run-b"))
    }

    @Test
    fun openingOneRunDoesNotOpenAnother() {
        AgentInjectionGate.close("run-a")
        AgentInjectionGate.close("run-b")

        AgentInjectionGate.open("run-a")

        assertTrue(AgentInjectionGate.isOpen("run-a"))
        assertFalse("开 A 的门不能把 B 也放行", AgentInjectionGate.isOpen("run-b"))
    }

    @Test
    fun unknownRunIsOpenByDefault() {
        assertTrue(AgentInjectionGate.isOpen("never-closed"))
    }

    @Test
    fun blankRunIsOpen() {
        AgentInjectionGate.close("run-a")

        assertTrue("归属不到具体 run 时放行，别把整条注入面焊死", AgentInjectionGate.isOpen(null))
        assertTrue(AgentInjectionGate.isOpen(""))
    }

    @Test
    fun closeAndOpenAreIdempotent() {
        AgentInjectionGate.close("run-a")
        AgentInjectionGate.close("run-a")
        assertFalse(AgentInjectionGate.isOpen("run-a"))

        AgentInjectionGate.open("run-a")
        AgentInjectionGate.open("run-a")
        assertTrue(AgentInjectionGate.isOpen("run-a"))
    }

    @Test
    fun blankRunIsIgnoredByClose() {
        AgentInjectionGate.close("")
        AgentInjectionGate.close("   ")

        assertTrue(AgentInjectionGate.isOpen(""))
        assertTrue(AgentInjectionGate.isOpen("run-a"))
    }

    @Test
    fun clearReopensEverything() {
        AgentInjectionGate.close("run-a")
        AgentInjectionGate.close("run-b")

        AgentInjectionGate.clear()

        assertTrue(AgentInjectionGate.isOpen("run-a"))
        assertTrue(AgentInjectionGate.isOpen("run-b"))
    }
}
