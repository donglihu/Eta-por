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

    // ── 灵屏下线后的画布场景：activeRunId 恒为 null ──────────────────────
    // 旧实现在这里永远返回 null，胶囊停止/暂停/插话全部静默无操作。

    @Test
    fun fallsBackToTheSoleLiveBoundRunWhenVirtualScreenHasNoBinding() {
        val resolved = CapsuleTargetResolver.resolve(
            virtualScreenRunId = null,
            guiOwnerRunId = null,
            boundRunIds = listOf("run-finished", "run-live"),
            isLive = { it == "run-live" },
        )
        assertEquals("run-live", resolved)
    }

    @Test
    fun neverGuessesBetweenMultipleLiveBoundRuns() {
        // 多个候选并存时选任何一个都可能串台，必须无目标。
        val resolved = CapsuleTargetResolver.resolve(
            virtualScreenRunId = null,
            guiOwnerRunId = null,
            boundRunIds = listOf("run-A", "run-B"),
            isLive = { true },
        )
        assertNull(resolved)
    }

    @Test
    fun guiOwnerWinsOverSoleBoundRun() {
        // 画布只有一个，操作权持有者就是胶囊要控制的那个 run。
        val resolved = CapsuleTargetResolver.resolve(
            virtualScreenRunId = null,
            guiOwnerRunId = "run-owner",
            boundRunIds = listOf("run-other"),
            isLive = { true },
        )
        assertEquals("run-owner", resolved)
    }

    @Test
    fun externalGuiOwnerBlocksFallbackToLocalRun() {
        // MCP 外部会话持有画布时，本进程的 run 不能被顶替成停止目标。
        val resolved = CapsuleTargetResolver.resolve(
            virtualScreenRunId = null,
            guiOwnerRunId = "mcp-external-1",
            boundRunIds = listOf("run-local"),
            isLive = { it == "run-local" },
        )
        assertNull(resolved)
    }

    @Test
    fun staleVirtualScreenBindingFallsThroughToSoleLiveBoundRun() {
        val resolved = CapsuleTargetResolver.resolve(
            virtualScreenRunId = "run-finished",
            guiOwnerRunId = null,
            boundRunIds = listOf("run-live"),
            isLive = { it == "run-live" },
        )
        assertEquals("run-live", resolved)
    }

    @Test
    fun duplicateAndBlankBoundIdsDoNotCreateAmbiguity() {
        val resolved = CapsuleTargetResolver.resolve(
            virtualScreenRunId = " ",
            guiOwnerRunId = "",
            boundRunIds = listOf("", "run-live", "run-live"),
            isLive = { it == "run-live" },
        )
        assertEquals("run-live", resolved)
    }
}
