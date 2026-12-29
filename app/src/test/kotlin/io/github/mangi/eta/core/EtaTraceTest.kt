package io.github.mangi.eta.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class EtaTraceTest {

    @Test
    fun sanitizeMessageFlattensBreaksAndCapsLength() {
        val flattened = EtaTrace.sanitizeMessage("line1\nline2\r\nline3\tend")
        assertFalse(flattened.contains('\n'))
        assertFalse(flattened.contains('\r'))
        assertEquals("line1 line2 line3 end", flattened)

        val capped = EtaTrace.sanitizeMessage("x".repeat(2_000))
        assertEquals(EtaTrace.MAX_MESSAGE_CHARS, capped.length)
    }

    @Test
    fun inferLevelTreatsFailureAreaSuffixAsError() {
        assertEquals(AppLogLevel.ERROR, EtaTrace.inferLevel("run.fail", "runId=1"))
        assertEquals(AppLogLevel.ERROR, EtaTrace.inferLevel("mcp.call.failed", "code=X"))
        assertEquals(AppLogLevel.ERROR, EtaTrace.inferLevel("tool.error", "name=tap"))
        assertEquals(AppLogLevel.ERROR, EtaTrace.inferLevel("tool.fail", "name=tap ms=3 code="))
    }

    @Test
    fun inferLevelKeepsNeutralAreaAndMessageAtInfo() {
        assertEquals(AppLogLevel.INFO, EtaTrace.inferLevel("completion.skip", "foreground"))
        assertEquals(AppLogLevel.WARN, EtaTrace.inferLevel("gate.wait", "fallback used"))
        assertEquals(AppLogLevel.ERROR, EtaTrace.inferLevel("gate.timeout", "waited_ms=5 timeout"))
    }
}
