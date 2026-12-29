package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

/**
 * 回归：工具执行链路上的 `runCatching` 捕获的是 [Throwable]，取消与 OOM
 * 会被兜底分支吞成普通工具失败（TOOL_ERROR / submitted=false 等），
 * run 已取消却继续往下跑、OOM 后还试图拼回执。
 *
 * [rethrowCancellationAndOom] 是所有这些 `runCatching` 消费前的统一闸门：
 * 取消 / OOM 原样 rethrow，其余异常与成功值保持原有语义。
 */
class AgentLocalToolsFatalRethrowTest {

    @Test
    fun cancellationExceptionIsRethrown() {
        val cancelled = CancellationException("cancelled")
        try {
            runCatching<String> { throw cancelled }
                .rethrowCancellationAndOom()
                .getOrElse { "fallback" }
            fail("CancellationException 必须 rethrow，不能吞成兜底值")
        } catch (thrown: CancellationException) {
            assertSame(cancelled, thrown)
        }
    }

    @Test
    fun runCancelledExceptionIsRethrown() {
        val cancelled = AgentRunCancelledException()
        try {
            runCatching<String> { throw cancelled }
                .rethrowCancellationAndOom()
                .getOrNull()
            fail("AgentRunCancelledException 必须 rethrow，不能吞成 null")
        } catch (thrown: AgentRunCancelledException) {
            assertSame(cancelled, thrown)
        }
    }

    @Test
    fun outOfMemoryErrorIsRethrown() {
        val oom = OutOfMemoryError("simulated")
        try {
            runCatching<String> { throw oom }
                .rethrowCancellationAndOom()
                .getOrDefault("fallback")
            fail("OutOfMemoryError 必须 rethrow，不能吞成兜底值")
        } catch (thrown: OutOfMemoryError) {
            assertSame(oom, thrown)
        }
    }

    /** 反向对照：普通工具异常仍走原有兜底，不能把修复做成「什么都抛」。 */
    @Test
    fun ordinaryFailureStillFallsBack() {
        val value = runCatching<String> { throw IllegalStateException("boom") }
            .rethrowCancellationAndOom()
            .getOrElse { "fallback" }
        assertEquals("fallback", value)
    }

    /** 反向对照：成功值原样通过。 */
    @Test
    fun successPassesThrough() {
        val value = runCatching { "ok" }
            .rethrowCancellationAndOom()
            .getOrElse { "fallback" }
        assertEquals("ok", value)
    }
}
