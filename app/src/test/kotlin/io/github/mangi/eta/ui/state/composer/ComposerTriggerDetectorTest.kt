package io.github.mangi.eta.ui.state.composer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerTriggerDetectorTest {
    @Test fun detectsSlashAndFullWidthCommandAtLeadingPosition() {
        val slash = ComposerTriggerDetector.detect("/skill")!!
        assertEquals(ComposerTriggerDetector.Kind.COMMAND, slash.kind)
        assertEquals("skill", slash.query)
        assertTrue(slash.leading)
        assertEquals("help", ComposerTriggerDetector.detect("／help")!!.query)
    }

    @Test fun detectsReferenceAfterTextAndKeepsExactReplacementRange() {
        val text = "请看 @历史记录"
        val hit = ComposerTriggerDetector.detect(text)!!
        assertEquals(ComposerTriggerDetector.Kind.REFERENCE, hit.kind)
        assertEquals("历史记录", hit.query)
        assertEquals("请看 [引用]", ComposerTriggerDetector.apply(text, hit, "[引用]"))
    }

    @Test fun avoidsEmailUrlsAndEmbeddedTriggers() {
        assertNull(ComposerTriggerDetector.detect("name@example.com"))
        assertNull(ComposerTriggerDetector.detect("https://example.com/path"))
        assertNull(ComposerTriggerDetector.detect("word/command"))
        assertNull(ComposerTriggerDetector.detect("foo@bar"))
    }

    @Test fun recognizesPunctuationBoundaryAndRespectsCursor() {
        val text = "( @note tail"
        val hit = ComposerTriggerDetector.detect(text, cursor = 7)!!
        assertEquals("note", hit.query)
        assertNull(ComposerTriggerDetector.detect("@note "))
    }

    @Test fun detectsAndReplacesOnlyTokenBeforeMidTextCursor() {
        val text = "before @history after"
        val cursor = text.indexOf(" after")
        val hit = ComposerTriggerDetector.detect(text, cursor = cursor)!!

        assertEquals(ComposerTriggerDetector.Kind.REFERENCE, hit.kind)
        assertEquals(text.indexOf('@'), hit.start)
        assertEquals(cursor, hit.end)
        assertEquals("history", hit.query)
        assertEquals("before [引用] after", ComposerTriggerDetector.apply(text, hit, "[引用]"))
    }

    @Test fun doesNotDetectTriggerWhenCursorIsAfterWhitespaceOrInsideAnotherToken() {
        val text = "before @history after"

        assertNull(ComposerTriggerDetector.detect(text, cursor = text.length))

        val cursor = text.indexOf("history") + 3
        val hit = ComposerTriggerDetector.detect(text, cursor = cursor)!!
        assertEquals("his", hit.query)
        assertEquals(cursor, hit.end)
        assertEquals("before [引用]tory after", ComposerTriggerDetector.apply(text, hit, "[引用]"))
    }

    @Test fun separatesTokensAtWhitespaceAndRejectsDoubleSlash() {
        assertNull(ComposerTriggerDetector.detect("//comment"))
        assertNull(ComposerTriggerDetector.detect("say /help now"))
        assertEquals("help", ComposerTriggerDetector.detect("say @x /help")!!.query)
    }
}
