package io.github.mangi.eta.ui.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionStatsProjectionTest {
    @Test
    fun foldAccumulatesLongTokensAndLiveTurnUsage() {
        val fold = SessionStatsFold()
            .acceptMessages(
                listOf(
                    AgentMessageUi(
                        id = "m1",
                        content = "answer",
                        usage = TokenUsageUi(
                            contextTokens = 4_000,
                            inputTokens = 100,
                            outputTokens = 50,
                            cachedTokens = 10,
                            cacheWriteTokens = 20,
                            stepCount = 2,
                            llmMs = 100L,
                            toolMs = 20L,
                            ttftMs = 10L,
                            ttftSteps = 1,
                            decodeMs = 30L,
                            decodeTokens = 50,
                        ),
                    ),
                ),
            )
            .acceptLiveTurnUsage(
                LiveTurnUsageUi(TokenUsageUi(inputTokens = 7, outputTokens = 5)),
            )
        val summary = fold.toSummary()
        assertEquals(2, summary.turns)
        assertEquals(3, summary.steps)
        assertEquals(107L, summary.promptTokens)
        assertEquals(77L, summary.uncachedInputTokens)
        assertEquals(10L, summary.cachedTokens)
        assertEquals(20L, summary.cacheWriteTokens)
        assertEquals(55L, summary.outputTokens)
        assertEquals(100L, summary.llmMs)
        assertEquals(20L, summary.toolMs)
        assertEquals(10L, summary.ttftMs)
        assertEquals(1, summary.ttftSteps)
        assertEquals(30L, summary.decodeMs)
        assertEquals(50L, summary.decodeTokens)
        assertEquals(4_000, fold.toPrefixState().latestContextTokens)
    }

    @Test
    fun compactedNoticeResetsContextAndRecordsCompactionCounters() {
        val fold = SessionStatsFold().acceptMessages(
            listOf(
                AgentMessageUi(
                    id = "a",
                    content = "x",
                    usage = TokenUsageUi(contextTokens = 3_000),
                ),
                SystemNoticeMessageUi(
                    id = "c",
                    code = SystemNoticeCode.ContextCompaction,
                    detail = "compacted",
                    running = false,
                    usage = TokenUsageUi(inputTokens = 100, outputTokens = 20),
                    archiveId = "arch-1",
                    tokensBefore = 3_000,
                ),
            ),
        )
        val summary = fold.toSummary()
        assertEquals(1, summary.compactionCount)
        assertEquals(100L, summary.compactionPromptTokens)
        assertEquals(20L, summary.compactionOutputTokens)
        assertEquals("arch-1", summary.lastCompactionArchiveId)
        assertNull(fold.toPrefixState().latestContextTokens)
    }

    @Test
    fun clearedLiveUsageSkipsContextWatermark() {
        val fold = SessionStatsFold().acceptLiveTurnUsage(
            LiveTurnUsageUi(
                usage = TokenUsageUi(contextTokens = 9_000, outputTokens = 3),
                contextClearedByCompaction = true,
            ),
        )
        val summary = fold.toSummary()
        assertEquals(3L, summary.outputTokens)
        assertNull(fold.toPrefixState().latestContextTokens)
    }
}
