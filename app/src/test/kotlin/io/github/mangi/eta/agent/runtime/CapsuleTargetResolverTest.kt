package io.github.mangi.eta.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 胶囊目标解析的回归测试。
 *
 * 对应真机缺陷：在 A 会话的虚拟屏栈里输入，消息却投进了另一个更早启动、还活着的
 * 会话（串台）。根因是旧实现取「sessions 插入顺序的第一个活跃 run」，
 * 而不是虚拟屏自己绑定的那个 run。
 */
class CapsuleTargetResolverTest {

    @Test
    fun targetsTheRunBoundToTheVirtualScreen() {
        // 虚拟屏绑的是 B；另一个更早的 A 还活着，也不能被选中。
        val resolved = CapsuleTargetResolver.resolve(
            virtualScreenRunId = "run-B",
            isLive = { it == "run-A" || it == "run-B" },
        )
        assertEquals("run-B", resolved)
    }

    @Test
    fun neverFallsBackToAnotherLiveRun() {
        // 虚拟屏没有绑定任何 run：即使还有别的 run 在跑，也必须返回 null。
        // 旧实现在这里会返回那个别的 run，正是串台来源。
        val resolved = CapsuleTargetResolver.resolve(
            virtualScreenRunId = null,
            isLive = { true },
        )
        assertNull(resolved)
    }

    @Test
    fun rejectsBlankRunId() {
        assertNull(CapsuleTargetResolver.resolve("", isLive = { true }))
        assertNull(CapsuleTargetResolver.resolve("   ", isLive = { true }))
    }

    @Test
    fun dropsRunThatIsNoLongerLive() {
        // 虚拟屏状态比 sessions 晚一拍：run 已终结时不能再当作目标。
        val resolved = CapsuleTargetResolver.resolve(
            virtualScreenRunId = "run-finished",
            isLive = { false },
        )
        assertNull(resolved)
    }

    @Test
    fun picksTheBoundRunEvenWhenItIsNotTheFirstStarted() {
        // 显式钉住「与启动顺序无关」：B 后启动，但只要虚拟屏绑的是它，就选它。
        val live = setOf("run-A", "run-B", "run-C")
        assertEquals(
            "run-C",
            CapsuleTargetResolver.resolve("run-C") { it in live },
        )
    }
}
