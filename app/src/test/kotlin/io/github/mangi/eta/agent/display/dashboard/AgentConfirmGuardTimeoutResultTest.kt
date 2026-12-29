package io.github.mangi.eta.agent.display.dashboard

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 回归：ask_user 等待裁决超时（或 run 被取消）仍无人应答时，早先回
 * `ok=true` / `AWAITING_USER`——模型读到「成功」却没拿到答案，容易自己猜答案、
 * 重复提问或把同一操作再发起一遍。
 *
 * 修复口径：无有效裁决一律失败语义 `ok=false` / `CONFIRM_TIMEOUT`，
 * 文案明说不要自动重试、不要重复提问、不要换方式重试。
 */
class AgentConfirmGuardTimeoutResultTest {

    @Before
    fun clearGrantWindow() {
        AgentConfirmGuard.clearGrants()
    }

    /** 超时回执本身：失败语义 + CONFIRM_TIMEOUT + 明说勿自动重试。 */
    @Test
    fun timeoutResultIsFailureWithNoAutoRetry() {
        val json = JSONObject(AgentConfirmGuard.timeoutResult("guard-test-token", "走哪条路？"))

        assertFalse("超时没有拿到裁决，不能回 ok=true", json.getBoolean("ok"))
        assertEquals("CONFIRM_TIMEOUT", json.getString("code"))
        assertEquals("guard-test-token", json.getString("token"))
        val message = json.getString("message")
        assertTrue("必须明说不要自动重试：$message", message.contains("不要自动重试"))
        assertTrue("必须明说不要重复提问：$message", message.contains("不要重复提问"))
        assertTrue("必须明说不要猜答案：$message", message.contains("不要自己猜答案"))
    }

    /**
     * ask 链路端到端：run 已取消（isCancelled 立即为真）时 awaitVerdict 无裁决返回，
     * ask 必须回 CONFIRM_TIMEOUT，而不是旧的 ok=true / AWAITING_USER。
     * （真超时同走 verdict 为空这一分支，只是要等满 30 分钟，单测用取消等价触发。）
     */
    @Test
    fun askWithoutVerdictReturnsConfirmTimeout() {
        val raw = AgentConfirmGuard.ask(
            context = null,
            question = "要用哪个方案？",
            body = "",
            options = listOf(
                PromptOption("a", "方案 A"),
                PromptOption("b", "方案 B"),
            ),
            isCancelled = { true },
        )
        val json = JSONObject(raw)

        assertFalse("无裁决不能回 ok=true：$raw", json.getBoolean("ok"))
        assertEquals("CONFIRM_TIMEOUT", json.getString("code"))
        assertTrue(json.getString("message").contains("不要自动重试"))
        assertTrue(
            "等待方放弃后卡必须被收掉，不留死卡",
            AgentConfirmGuard.pendings.value.none { it.token == json.getString("token") },
        )
    }
}
