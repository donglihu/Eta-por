package io.github.mangi.eta.agent.display

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualScreenIdleTimerTest {

    @Test
    fun `running session never expires regardless of elapsed time`() {
        var now = 0L
        val timer = VirtualScreenIdleTimer(10, { now }, active = true)
        now = 11L * 60_000L
        assertFalse(timer.expired())
    }

    @Test
    fun `idle session expires after timeout`() {
        var now = 0L
        val timer = VirtualScreenIdleTimer(10, { now })
        now = 9L * 60_000L
        assertFalse(timer.expired())
        now = 10L * 60_000L
        assertTrue(timer.expired())
    }

    @Test
    fun `zero timeout never expires`() {
        var now = 0L
        val timer = VirtualScreenIdleTimer(0, { now })
        now = 24L * 60 * 60_000L
        assertFalse(timer.expired())
    }

    @Test
    fun `touch resets the idle clock`() {
        var now = 0L
        val timer = VirtualScreenIdleTimer(10, { now })
        now = 9L * 60_000L
        timer.touch()
        now = 18L * 60_000L
        assertFalse(timer.expired())
        now = 19L * 60_000L
        assertTrue(timer.expired())
    }

    /**
     * 观看态不能被当成「有任务在跑」。
     *
     * 回归背景：早前 App 侧把 `watchProfile != null` 并进 activeRun，浮窗一开就恒 true，
     * helper 的 expired() 永不成立，屏与唤醒锁常驻不回收。
     * 现在观看态只是把阈值放宽 [VirtualScreenIdleTimer.WATCH_GRACE_FACTOR] 倍，仍会到期。
     */
    @Test
    fun `watching session expires after the grace window`() {
        var now = 0L
        val timer = VirtualScreenIdleTimer(5, { now }, active = false, watched = true)
        // 普通阈值 5 分钟：有人看时不能立刻回收。
        now = 5L * 60_000L
        assertFalse(timer.expired())
        // 宽限期内仍保留。
        now = 20L * 60_000L
        assertFalse(timer.expired())
        // 宽限期（5 × 5 = 25 分钟）到点必须回收。
        now = 25L * 60_000L
        assertTrue(timer.expired())
    }

    @Test
    fun `watching flag is dropped when the viewer goes away`() {
        var now = 0L
        val timer = VirtualScreenIdleTimer(5, { now }, active = false, watched = true)
        now = 6L * 60_000L
        assertFalse(timer.expired())
        // 用户离开（浮窗收起／接管页退出）：立刻回到普通阈值。
        timer.update(5, active = false, watched = false)
        assertTrue(timer.expired())
    }

    @Test
    fun `running takes precedence over watching`() {
        var now = 0L
        val timer = VirtualScreenIdleTimer(5, { now }, active = true, watched = true)
        now = 100L * 60_000L
        assertFalse(timer.expired())
    }
}
