package io.github.mangi.eta.agent.tool

import java.nio.charset.StandardCharsets
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 执行编排：开关门控、超限重试、错误映射与结果元信息。纯 JVM。 */
class RuntimeInspectorEngineTest {
    @Before
    fun clearInspectorCache() {
        RuntimeInspectorEngine.clearCacheForTests()
    }

    private fun args(action: String = "tree", maxDepth: Int = 8): JSONObject = JSONObject()
        .put("package_name", "com.example.app")
        .put("action", action)
        .put("max_depth", maxDepth)

    private fun successResponse(data: String, extra: String = ""): String =
        """{"ok":true,"meta":{"elapsedMs":12,"recalibrated":false}$extra,"data":$data,"error":null}"""

    @Test
    fun disabledSwitchShortCircuitsBeforeCommand() {
        var calls = 0
        val result = JSONObject(
            RuntimeInspectorEngine.execute(
                args = args(),
                enabled = false,
                binaryPath = "/fake/libartseek.so",
                runner = { _, _, _, _ -> calls++; InspectorCommandResult(0, "", "", false, false) },
            ),
        )
        assertFalse(result.getBoolean("ok"))
        assertEquals("RUNTIME_INSPECTOR_DISABLED", result.getString("code"))
        assertEquals(0, calls)
    }

    @Test
    fun missingBinaryReturnsUnavailable() {
        val result = JSONObject(
            RuntimeInspectorEngine.execute(
                args = args(),
                enabled = true,
                binaryPath = null,
                binaryError = "内置 artseek 可执行文件缺失",
                runner = { _, _, _, _ -> InspectorCommandResult(0, "", "", false, false) },
            ),
        )
        assertEquals("RUNTIME_INSPECTOR_UNAVAILABLE", result.getString("code"))
        assertEquals("内置 artseek 可执行文件缺失", result.getString("message"))
    }

    @Test
    fun truncatedOutputAutomaticallyRetriesWithReducedDepth() {
        val requests = mutableListOf<JSONObject>()
        var calls = 0
        val result = JSONObject(
            RuntimeInspectorEngine.execute(
                args = args(action = "texts", maxDepth = 8),
                enabled = true,
                binaryPath = "/fake/libartseek.so",
                runner = { _, input, _, _ ->
                    calls++
                    requests += JSONObject(String(input, StandardCharsets.UTF_8))
                    if (calls == 1) {
                        InspectorCommandResult(0, "", "", false, true)
                    } else {
                        InspectorCommandResult(
                            0,
                            successResponse("""{"roots":[],"transformSource":"unavailable"}"""),
                            "",
                            false,
                            false,
                        )
                    }
                },
            ),
        )
        assertTrue(result.getBoolean("ok"))
        assertEquals(2, calls)
        assertEquals(8, requests[0].getJSONObject("params").getInt("maxDepth"))
        assertEquals(4, requests[1].getJSONObject("params").getInt("maxDepth"))
        assertEquals(4, result.getInt("auto_reduced_depth"))
        assertEquals(12L, result.getLong("elapsed_ms"))
        val data = result.getJSONObject("data")
        assertEquals(0, data.getInt("node_count"))
        assertTrue(data.getString("hint").contains("ViewRoot"))
    }

    @Test
    fun viewNullBecomesNotFoundInsteadOfSuccess() {
        val result = JSONObject(
            RuntimeInspectorEngine.execute(
                args = args(action = "view").put("text", "不存在"),
                enabled = true,
                binaryPath = "/fake/libartseek.so",
                runner = { _, _, _, _ ->
                    InspectorCommandResult(0, successResponse("null"), "", false, false)
                },
            ),
        )
        assertFalse(result.getBoolean("ok"))
        assertEquals("RUNTIME_INSPECTOR_NOT_FOUND", result.getString("code"))
    }

    @Test
    fun artseekErrorCodeIsPreserved() {
        val result = JSONObject(
            RuntimeInspectorEngine.execute(
                args = args(),
                enabled = true,
                binaryPath = "/fake/libartseek.so",
                runner = { _, _, _, _ ->
                    InspectorCommandResult(
                        0,
                        """{"ok":false,"meta":{"elapsedMs":1},"data":null,"error":{"code":"PROCESS_NOT_FOUND","message":"package 'com.example.app' not running"}}""",
                        "",
                        false,
                        false,
                    )
                },
            ),
        )
        assertFalse(result.getBoolean("ok"))
        assertEquals("PROCESS_NOT_FOUND", result.getString("code"))
        assertTrue(result.getString("message").contains("not running"))
    }

    @Test
    fun rootFailureMapsToInspectorTimeoutCode() {
        val result = JSONObject(
            RuntimeInspectorEngine.execute(
                args = args(),
                enabled = true,
                binaryPath = "/fake/libartseek.so",
                runner = { _, _, _, _ ->
                    InspectorCommandResult(-2, "", "timeout", true, false, "")
                },
            ),
        )
        assertEquals("RUNTIME_INSPECTOR_TIMEOUT", result.getString("code"))
    }
}
