package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.core.AgentLogger
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * H2 回归：手动终端新会话默认普通身份。
 *
 * root 可用时不传 identity 也应以 user 身份打开（root 需显式开启）；
 * 修复前默认 root，这里会因为执行侧 root 不可用而打开失败。
 */
class UserTerminalDefaultIdentityTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun newAndroidSessionDefaultsToUserIdentityEvenWhenRootAvailable() {
        val controller = UserTerminalController(
            logger = NoopLogger,
            rootAvailable = { true },
        )
        try {
            val open = controller.openSession(
                TerminalEnvironment.ANDROID,
                cwd = temporaryFolder.root.absolutePath,
            )
            assertTrue("$open", open is UserTerminalController.OpenResult.Ready)
        } finally {
            controller.close()
        }
    }

    private object NoopLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
