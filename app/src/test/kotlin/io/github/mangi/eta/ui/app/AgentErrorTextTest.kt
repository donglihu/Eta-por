package io.github.mangi.eta.ui.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentErrorTextTest {

    @Test
    fun knownAndHttpCodesMapToChinese() {
        assertTrue(AgentErrorText.toChinese("PROVIDER_AUTH_FAILED").contains("鉴权"))
        assertTrue(AgentErrorText.toChinese("CONTEXT_OVERFLOW").contains("上下文"))
        assertTrue(AgentErrorText.toChinese("HTTP_503").contains("HTTP 503"))
        assertTrue(AgentErrorText.toChinese("http_429").contains("HTTP 429"))
    }

    @Test
    fun codeShapedUnknownShowsCodeOnly() {
        val text = AgentErrorText.toChinese("SOME_NEW_CODE")
        assertTrue(text.contains("SOME_NEW_CODE"))
        assertTrue(AgentErrorText.toChinese("MODEL_NEW_THING").contains("模型请求失败"))
    }

    @Test
    fun nonCodeEnglishFallsBack() {
        assertEquals(
            AgentErrorText.DEFAULT_FAILURE,
            AgentErrorText.toChinese("java.io.IOException: Connection reset by peer at 10.0.0.1"),
        )
        assertEquals("兜底", AgentErrorText.toChinese("ab", fallback = "兜底"))
        assertEquals("兜底", AgentErrorText.toChinese(null, fallback = "兜底"))
        assertEquals("兜底", AgentErrorText.toChinese("  ", fallback = "兜底"))
    }

    @Test
    fun chineseCuratedTextPassesButPathUrlAndOverlongFallBack() {
        assertEquals("模型连接中断，请重试。", AgentErrorText.toChinese("模型连接中断，请重试。"))
        assertEquals(
            AgentErrorText.DEFAULT_FAILURE,
            AgentErrorText.toChinese("读取失败：/data/user/0/app/files/secret.txt 不存在"),
        )
        assertEquals(
            AgentErrorText.DEFAULT_FAILURE,
            AgentErrorText.toChinese("请求失败 https://example.com/v1/chat?key=abc"),
        )
        assertEquals(
            AgentErrorText.DEFAULT_FAILURE,
            AgentErrorText.toChinese("失败".repeat(200)),
        )
        assertFalse(AgentErrorText.toChinese("失败 /etc/passwd 读取").contains("/etc"))
    }
}
