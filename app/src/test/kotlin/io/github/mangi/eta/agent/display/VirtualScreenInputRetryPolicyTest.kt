package io.github.mangi.eta.agent.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 注入泵「重投轮丢弃 move」的语义（回归背景见 VirtualScreenInputPump 的 dropTouchMoveOnRetry）。
 *
 * 早前判断里没有 attempt，所有 touch/move 一律被丢，连续手势通道被写死成「只投 down/up」。
 * 这里钉住两条：首次必须投，重投必须丢。
 */
class VirtualScreenInputRetryPolicyTest {

    @Test
    fun `first attempt of touch move is injected`() {
        assertFalse(dropTouchMoveOnRetry("touch", "move", 1))
    }

    @Test
    fun `retry attempts of touch move are dropped`() {
        assertTrue(dropTouchMoveOnRetry("touch", "move", 2))
        assertTrue(dropTouchMoveOnRetry("touch", "move", 3))
    }

    @Test
    fun `touch down and up are never dropped`() {
        assertFalse(dropTouchMoveOnRetry("touch", "down", 1))
        assertFalse(dropTouchMoveOnRetry("touch", "down", 2))
        assertFalse(dropTouchMoveOnRetry("touch", "up", 1))
        assertFalse(dropTouchMoveOnRetry("touch", "up", 3))
    }

    @Test
    fun `non touch actions with move phase are never dropped`() {
        assertFalse(dropTouchMoveOnRetry("swipe", "move", 2))
        assertFalse(dropTouchMoveOnRetry("tap", "move", 2))
    }

    @Test
    fun `unknown phase on touch is never dropped`() {
        assertFalse(dropTouchMoveOnRetry("touch", "", 2))
    }
}

/**
 * 接管页退出判据（回归背景见 TakeoverActivity 的 takeoverExitReason）。
 *
 * 点 ↗ 跳真机后本页不销毁，idle 兜底不能把接管页踢掉，否则「回到灵屏」常驻通知被撤。
 */
class VirtualScreenTakeoverExitReasonTest {

    @Test
    fun `idle exits when the user is still on the takeover screen`() {
        assertEquals("idle", takeoverExitReason(moved = false, idleExit = true, jumpedToPhysical = false))
    }

    @Test
    fun `idle is suppressed after jumping to the physical app`() {
        assertNull(takeoverExitReason(moved = false, idleExit = true, jumpedToPhysical = true))
    }

    @Test
    fun `package change still exits after jumping to the physical app`() {
        assertEquals("package_changed", takeoverExitReason(moved = true, idleExit = false, jumpedToPhysical = true))
        assertEquals("package_changed", takeoverExitReason(moved = true, idleExit = true, jumpedToPhysical = true))
    }

    @Test
    fun `no exit while active`() {
        assertNull(takeoverExitReason(moved = false, idleExit = false, jumpedToPhysical = false))
        assertNull(takeoverExitReason(moved = false, idleExit = false, jumpedToPhysical = true))
    }
}

/**
 * wait_for_text / wait_for_package 后续轮的前台包取值（回归背景见 resolveWaitFocusedPackage）。
 *
 * 早前后续轮直接用 displayForOwner 的 focusedPackage，只有 probe 分支才回写，
 * 用户在等待期间切 App 就会拿旧包名过滤 → 恒不匹配 → 一直等到 TIMEOUT。
 */
class VirtualScreenWaitFocusedPackageTest {

    @Test
    fun `fresh probe package wins over the pinned one`() {
        assertEquals(
            "com.example.next",
            resolveWaitFocusedPackage(probeOk = true, probedPackage = "com.example.next", pinnedPackage = "com.example.old"),
        )
    }

    @Test
    fun `probe failure falls back to the pinned package`() {
        assertEquals(
            "com.example.old",
            resolveWaitFocusedPackage(probeOk = false, probedPackage = "", pinnedPackage = "com.example.old"),
        )
        assertEquals(
            "com.example.old",
            resolveWaitFocusedPackage(probeOk = false, probedPackage = "com.example.busy", pinnedPackage = "com.example.old"),
        )
    }

    @Test
    fun `blank probe package falls back to the pinned package`() {
        assertEquals(
            "com.example.old",
            resolveWaitFocusedPackage(probeOk = true, probedPackage = "", pinnedPackage = "com.example.old"),
        )
        assertEquals(
            "com.example.old",
            resolveWaitFocusedPackage(probeOk = true, probedPackage = "   ", pinnedPackage = "com.example.old"),
        )
    }

    @Test
    fun `blank probe package with blank pin stays blank`() {
        assertEquals(
            "",
            resolveWaitFocusedPackage(probeOk = true, probedPackage = "", pinnedPackage = ""),
        )
    }
}
