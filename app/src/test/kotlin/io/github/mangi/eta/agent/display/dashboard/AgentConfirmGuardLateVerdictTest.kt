package io.github.mangi.eta.agent.display.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 回归：用户「回复之后毫无反应、一直卡住」。
 *
 * 2026-12-14 真机两例（trace：`confirm.stale token=… expired` → 同 token `confirm.ask.timeout`）。
 *
 * 根因是卡片寿命（10 分钟）比工具线程的等待窗口（30 分钟）短：过了寿命
 * [AgentConfirmGuard.takeIfCurrent] 直接 `return null`，既不唤醒 `awaitVerdict` 上的线程，
 * 也不把回灌文案交回 UI，用户的答复就落进了黑洞——界面继续停在「正在执行」，
 * 只能手动点停止，或者干等 30 分钟超时。
 *
 * 修复口径：
 * 1. 寿命与等待窗口共用一个常量，不存在「看得见但已经不算数」的区间；
 * 2. 过期卡被点也一样走完整裁决链路（线程还在等就唤醒，线程走了就把文案交回 UI）；
 * 3. 等待方放弃时主动收卡，不留一张点了没反应的死卡。
 */
class AgentConfirmGuardLateVerdictTest {

    /** 每例前清掉「批准宽限期」，否则上一例的批准会把下一例的挂卡短路。 */
    @Before
    fun clearGrantWindow() {
        AgentConfirmGuard.clearGrants()
    }

    private fun lateAsk(ageMs: Long): String {
        val token = AgentConfirmGuard.registerAsk(
            context = null,
            question = "走哪条路？",
            body = "",
            options = listOf(
                PromptOption("a", "方案 A"),
                PromptOption("b", "方案 B"),
            ),
            createdAt = System.currentTimeMillis() - ageMs,
        )
        assertNotNull("ask 卡应能挂上", token)
        return token!!
    }

    private fun guardDraft() = ConfirmDraft(
        risk = ConfirmRisk.IRREVERSIBLE,
        title = "确认执行 terminal",
        fields = emptyList(),
    )

    /** 寿命必须等于等待窗口：不等就会重新长出「看得见但答复不算数」的死区。 */
    @Test
    fun cardLifetimeMatchesVerdictWait() {
        assertEquals(AgentConfirmGuard.VERDICT_WAIT_MS, PendingApproval.LIFETIME_MS)
    }

    /** 过期卡的答复，线程还在等 → 必须唤醒并拿到裁决（旧实现返回 null 且不写裁决）。 */
    @Test
    fun lateChooseStillReachesWaiter() {
        val token = lateAsk(PendingApproval.LIFETIME_MS + 60_000L)

        val returned = AgentConfirmGuard.choose(null, token, "a")
        assertNull("有等待者时由 completeVerdict 唤醒，不再附带回灌文案", returned)

        val outcome = AgentConfirmGuard.awaitVerdict(token, timeoutMs = 1_000L)
        assertNotNull("过期卡也必须取到裁决", outcome)
        assertTrue(outcome!!.reply.orEmpty().contains("方案 A"))
    }

    /** 同一条链路在「跳过」出口上也不能丢答复。 */
    @Test
    fun lateSkipStillReachesWaiter() {
        val token = lateAsk(PendingApproval.LIFETIME_MS + 60_000L)

        assertNull(AgentConfirmGuard.skip(null, token))
        val outcome = AgentConfirmGuard.awaitVerdict(token, timeoutMs = 1_000L)
        assertNotNull(outcome)
        assertTrue(outcome!!.reply.orEmpty().contains("跳过"))
    }

    /** 等待方放弃后必须收卡：否则 pendings 里留一张没人等的死卡，用户点它什么也不会发生。 */
    @Test
    fun timedOutCardIsReleased() {
        val token = lateAsk(0L)

        assertNull(AgentConfirmGuard.awaitVerdict(token, timeoutMs = 1L)?.reply)
        assertTrue(
            "超时后卡必须从 pendings 摘掉",
            AgentConfirmGuard.pendings.value.none { it.token == token },
        )
    }

    /** 过期卡上的「批准」不能顺手写 30 分钟免问窗口——那时用户可能只是补了个迟到点击。 */
    @Test
    fun lateApproveDoesNotGrantWindow() {
        val expired = AgentConfirmGuard.registerDraft(
            context = null,
            draft = guardDraft(),
            target = "TARGET_PATH_A",
            action = "terminal",
            createdAt = System.currentTimeMillis() - PendingApproval.LIFETIME_MS - 60_000L,
        )
        assertNotNull(expired)
        AgentConfirmGuard.choose(null, expired!!.token, PromptOptionId.APPROVE)

        val again = AgentConfirmGuard.registerDraft(
            context = null,
            draft = guardDraft(),
            target = "TARGET_PATH_A",
            action = "terminal",
        )
        assertNotNull("过期卡的批准不应写入宽限期，同一操作仍需再问", again)
    }

    /** 反向对照：未过期的批准仍然写宽限期，修复不能把免问窗口一并废掉。 */
    @Test
    fun freshApproveStillGrantsWindow() {
        val fresh = AgentConfirmGuard.registerDraft(
            context = null,
            draft = guardDraft(),
            target = "TARGET_PATH_B",
            action = "terminal",
        )
        assertNotNull(fresh)
        AgentConfirmGuard.choose(null, fresh!!.token, PromptOptionId.APPROVE)

        val again = AgentConfirmGuard.registerDraft(
            context = null,
            draft = guardDraft(),
            target = "TARGET_PATH_B",
            action = "terminal",
        )
        assertNull("宽限期内同一主体不再挂卡", again)
    }
}
