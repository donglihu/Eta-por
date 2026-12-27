package io.github.mangi.eta.ui.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheUsageDiagnosticsTest {

    @Test
    fun failedCompactionDoesNotStartPaybackTrackingOrResetCacheBaseline() {
        val messages = listOf(
            AgentMessageUi(
                id = "a1",
                content = "r1",
                usage = TokenUsageUi(
                    contextTokens = 100_000,
                    inputTokens = 98_000,
                    cachedTokens = 80_000,
                    outputTokens = 2_000,
                    stepCount = 1,
                ),
            ),
            SystemNoticeMessageUi(
                id = "c-fail",
                code = SystemNoticeCode.ContextCompaction,
                detail = "模型未返回完整且有界的摘要，原始上下文已保留。",
                compactionOutcome = CompactionOutcome.Failed,
            ),
            AgentMessageUi(
                id = "a2",
                content = "r2",
                usage = TokenUsageUi(
                    contextTokens = 102_000,
                    inputTokens = 100_000,
                    cachedTokens = 96_000,
                    outputTokens = 2_000,
                    stepCount = 1,
                ),
            ),
        )
        val report = CacheUsageDiagnostics.analyze(messages)
        assertEquals(null, report.lastCompactionPayback)
        assertEquals(0L, report.attribution.compactionRepayTokens)
        assertTrue(report.attribution.identityValid)
    }
}
