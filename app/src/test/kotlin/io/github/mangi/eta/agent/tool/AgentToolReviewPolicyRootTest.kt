package io.github.mangi.eta.agent.tool

import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * root 身份不设独立审批闸（用户要求恢复完全授权）：
 * root 命令与普通身份一样按当前审查模式裁决——AUTO/完全放行不弹，
 * STANDARD/SMART 只走既有风险规则，READ_ONLY 仍拒绝。
 * 默认身份仍 user，显式 identity=root 照常。
 */
class AgentToolReviewPolicyRootTest {

    private fun decide(
        mode: ToolReviewMode,
        toolName: String = "terminal",
        args: JSONObject,
    ): ToolReviewOutcome = AgentToolReviewPolicy.decide(
        mode = mode,
        toolName = toolName,
        args = args,
        riskDetector = { null },
        arbiter = { _, _ -> false },
    )

    @Test
    fun explicitRootCommandDoesNotAskInStandardSmartAndAuto() {
        val args = JSONObject()
            .put("action", "exec")
            .put("command", "id")
            .put("identity", "root")
        assertTrue(decide(ToolReviewMode.STANDARD, args = args) is ToolReviewOutcome.Delegate)
        assertTrue(decide(ToolReviewMode.AUTO, args = args) is ToolReviewOutcome.Delegate)
        assertTrue(decide(ToolReviewMode.SMART, args = args) is ToolReviewOutcome.Delegate)
    }

    @Test
    fun omittedIdentityAsksWhenRootIsDefault() {
        // identity 缺省 = 执行侧默认 user 身份（H2 翻转后），不弹 root 卡。
        val args = JSONObject().put("command", "id")
        assertTrue(decide(ToolReviewMode.STANDARD, args = args) is ToolReviewOutcome.Delegate)
    }

    @Test
    fun userIdentityCommandKeepsModeBehavior() {
        val args = JSONObject()
            .put("command", "ls -la")
            .put("identity", "user")
        assertTrue(decide(ToolReviewMode.STANDARD, args = args) is ToolReviewOutcome.Delegate)
        assertTrue(decide(ToolReviewMode.AUTO, args = args) is ToolReviewOutcome.Delegate)
    }

    @Test
    fun sessionExecDoesNotAskForRootSession() {
        // 会话身份为 root 也不额外弹卡，按审查模式走。
        val args = JSONObject()
            .put("command", "id")
            .put("identity", "user")
            .put("session_id", "term_12345678")
        assertTrue(decide(ToolReviewMode.STANDARD, args = args) is ToolReviewOutcome.Delegate)
        assertTrue(decide(ToolReviewMode.AUTO, args = args) is ToolReviewOutcome.Delegate)
    }

    @Test
    fun nonExecutingTerminalActionsDoNotAsk() {
        val open = JSONObject().put("action", "open").put("identity", "root")
        assertTrue(decide(ToolReviewMode.STANDARD, args = open) is ToolReviewOutcome.Delegate)
        val list = JSONObject().put("action", "list")
        assertTrue(
            decide(ToolReviewMode.STANDARD, toolName = "terminal_job", args = list)
                is ToolReviewOutcome.Delegate,
        )
    }

    @Test
    fun backgroundRootStartDoesNotAsk() {
        val args = JSONObject()
            .put("action", "start")
            .put("command", "sleep 60")
            .put("identity", "root")
        assertTrue(
            decide(ToolReviewMode.STANDARD, toolName = "terminal_job", args = args)
                is ToolReviewOutcome.Delegate,
        )
        assertTrue(
            decide(ToolReviewMode.AUTO, toolName = "terminal_daemon", args = args)
                is ToolReviewOutcome.Delegate,
        )
    }

    @Test
    fun readOnlyModeStillRejectsRootTerminal() {
        val args = JSONObject().put("command", "id").put("identity", "root")
        assertTrue(decide(ToolReviewMode.READ_ONLY, args = args) is ToolReviewOutcome.Reject)
    }
}
