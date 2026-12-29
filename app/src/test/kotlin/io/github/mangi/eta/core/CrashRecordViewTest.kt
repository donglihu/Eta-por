package io.github.mangi.eta.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashRecordViewTest {

    private fun sample(
        message: String = "boom",
        stackLines: Int = 3,
        logTail: String = "secret log tail",
    ): String = buildString {
        append("时间：2026-12-29 20:00:00\n")
        append("线程：main\n")
        append("异常：java.lang.NullPointerException\n")
        append("信息：").append(message).append('\n')
        append("版本：4.0.1 (401)\n")
        append("Android：16（SDK 36）\n")
        append("机型：Xiaomi 14\n")
        append("进程：io.github.mangi.eta\n\n")
        append("=== 调用栈 ===\n")
        append("java.lang.NullPointerException: ").append(message).append('\n')
        repeat(stackLines) { append("\tat io.github.mangi.eta.Foo.bar(Foo.kt:").append(it).append(")\n") }
        append("\n=== 日志尾部 ===\n")
        append(logTail)
    }

    @Test
    fun parseExtractsHeaderAndStackWithoutLogTail() {
        val detail = CrashRecordView.parse(sample())
        assertEquals("2026-12-29 20:00:00", detail.time)
        assertEquals("java.lang.NullPointerException", detail.exceptionType)
        assertEquals("boom", detail.message)
        assertTrue(detail.metaLines.any { it.startsWith("线程") })
        assertTrue(detail.metaLines.any { it.startsWith("版本") })
        assertTrue(detail.stackSummary.contains("Foo.bar"))
        assertFalse(detail.stackSummary.contains("secret log tail"))
        assertFalse(detail.stackTruncated)
    }

    @Test
    fun parseCapsStackLinesAndMarksTruncated() {
        val detail = CrashRecordView.parse(sample(stackLines = 200))
        assertTrue(detail.stackTruncated)
        assertEquals(CrashRecordView.MAX_STACK_LINES, detail.stackSummary.lines().size)
    }

    @Test
    fun parseCapsVeryLongStackChars() {
        val detail = CrashRecordView.parse(sample(message = "x".repeat(20_000), stackLines = 1))
        assertTrue(detail.stackSummary.length <= CrashRecordView.MAX_STACK_CHARS)
        assertEquals(CrashRecordView.MAX_MESSAGE_CHARS, detail.message?.length)
    }

    @Test
    fun parseRedactsSecretsInMessageAndStack() {
        val detail = CrashRecordView.parse(
            sample(
                message = "request failed Authorization: Bearer abcdefgh12345678 " +
                    "api_key=sk-1234567890abcdefghij url=https://x.test/a?token=tok123456&ok=1",
            ),
        )
        val all = listOfNotNull(detail.message, detail.stackSummary).joinToString("\n")
        assertFalse(all.contains("abcdefgh12345678"))
        assertFalse(all.contains("sk-1234567890abcdefghij"))
        assertFalse(all.contains("tok123456"))
        assertTrue(all.contains("<已隐藏>"))
        // 非敏感部分保留，便于定位。
        assertTrue(all.contains("ok=1"))
        assertTrue(all.contains("request failed"))
    }

    @Test
    fun redactCoversHeadersAssignmentsJsonAndKeyShapes() {
        val redacted = CrashRecordView.redact(
            """
            X-Api-Key: plain-secret-value
            password=hunter2secret
            {"access_token": "json-secret-value"}
            Authorization: Basic dXNlcjpwYXNz
            token eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.signaturepart
            ghp_1234567890abcdefghij1234567890
            普通文本 NullPointerException at Foo.kt:12
            """.trimIndent(),
        )
        listOf(
            "plain-secret-value", "hunter2secret", "json-secret-value",
            "dXNlcjpwYXNz", "eyJhbGciOiJIUzI1NiJ9", "ghp_1234567890",
        ).forEach { assertFalse("leaked: $it", redacted.contains(it)) }
        assertTrue(redacted.contains("NullPointerException"))
        assertTrue(redacted.contains("Foo.kt:12"))
    }

    @Test
    fun parseFallsBackForLegacyRecordWithoutMarkers() {
        val detail = CrashRecordView.parse("旧格式第一行\n第二行 token=abc123456\n第三行")
        assertNull(detail.exceptionType)
        assertTrue(detail.stackSummary.contains("旧格式第一行"))
        assertFalse(detail.stackSummary.contains("abc123456"))
    }

    @Test
    fun exceptionLabelReturnsSimpleNameFromHead() {
        assertEquals("NullPointerException", CrashRecordView.exceptionLabel(sample()))
        assertNull(CrashRecordView.exceptionLabel("没有异常字段"))
    }
}
