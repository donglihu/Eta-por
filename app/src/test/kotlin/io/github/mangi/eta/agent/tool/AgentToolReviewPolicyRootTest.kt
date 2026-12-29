package io.github.mangi.eta.agent.tool

import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H2 回归：root 终端命令逐条审批。
 *
 * 标准档原先只拦规则命中的命令，root shell 里没命中规则的命令直接放行；
 * 现在实际以 root 身份执行的终端命令不论档位（含 AUTO）都先 Ask，
 * 普通身份终端保持各档原行为。
 */
class AgentToolReviewPolicyRootTest {

    private fun decide(
        mode: ToolReviewMode,
        toolName: String = "terminal",
        args: JSONObject,
        rootAvailable: Boolean = true,
    ): ToolReviewOutcome = AgentToolReviewPolicy.decide(
        mode = mode,
        toolName = toolName,
        args = args,
        riskDetector = { null },
        arbiter = { _, _ -> false },
        rootAvailable = { rootAvailable },
    )

    @Test
    fun explicitRootCommandAsksInStandardAndAuto() {
        val args = JSONObject()
            .put("action", "exec")
            .put("command", "id")
            .put("identity", "root")
        assertTrue(decide(ToolReviewMode.STANDARD, args = args) is ToolReviewOutcome.Ask)
        assertTrue(decide(ToolReviewMode.AUTO, args = args) is ToolReviewOutcome.Ask)
        assertTrue(decide(ToolReviewMode.SMART, args = args) is ToolReviewOutcome.Ask)
    }

    @Test
    fun omittedIdentityAsksWhenRootIsDefault() {
        // identity 缺省 = 执行侧默认 user 身份（H2 翻转后），不弹 root 卡。
        val args = JSONObject().put("command", "id")
        assertTrue(decide(ToolReviewMode.STANDARD, args = args) is ToolReviewOutcome.Delegate)
        assertTrue(
            decide(ToolReviewMode.STANDARD, args = args, rootAvailable = false)
                is ToolReviewOutcome.Delegate,
        )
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
    fun sessionExecAsksBecauseSessionIdentityIsAuthoritative() {
        // 带 session_id 时执行侧忽略参数 identity，策略层无法确认会话身份，
        // 谎报 identity=user 也不能绕过逐条审批。
        val args = JSONObject()
            .put("command", "id")
            .put("identity", "user")
            .put("session_id", "term_12345678")
        assertTrue(decide(ToolReviewMode.STANDARD, args = args) is ToolReviewOutcome.Ask)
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
    fun backgroundRootStartAsks() {
        val args = JSONObject()
            .put("action", "start")
            .put("command", "sleep 60")
            .put("identity", "root")
        assertTrue(
            decide(ToolReviewMode.STANDARD, toolName = "terminal_job", args = args)
                is ToolReviewOutcome.Ask,
        )
        assertTrue(
            decide(ToolReviewMode.AUTO, toolName = "terminal_daemon", args = args)
                is ToolReviewOutcome.Ask,
        )
    }

    @Test
    fun readOnlyModeStillRejectsRootTerminal() {
        val args = JSONObject().put("command", "id").put("identity", "root")
        assertTrue(decide(ToolReviewMode.READ_ONLY, args = args) is ToolReviewOutcome.Reject)
    }
}
