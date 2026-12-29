package io.github.mangi.eta.agent.tool

import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 运行时透视可用性优化：错误下一步、超时降深重试、截断误判恢复、短缓存、
 * 焦点窗口优先、重复节点折叠、透传封顶与结果字符预算。纯 JVM，不触达 Android。
 * 注意：引擎带 2 秒成功缓存，每个用例使用互不相同的包名，避免跨用例串缓存。
 */
class RuntimeInspectorUsabilityTest {
    @Before
    fun clearInspectorCache() {
        RuntimeInspectorEngine.clearCacheForTests()
    }

    private fun successResponse(data: String): String =
        """{"ok":true,"meta":{"elapsedMs":5},"data":$data,"error":null}"""

    private fun run(
        args: JSONObject,
        runner: (String, ByteArray, Long, Int) -> InspectorCommandResult,
    ): JSONObject = JSONObject(
        RuntimeInspectorEngine.execute(
            args = args,
            enabled = true,
            binaryPath = "/fake/libartseek.so",
            runner = runner,
        ),
    )

    @Test
    fun errorsCarryNextStepAndRetryable() {
        val disabled = JSONObject(
            RuntimeInspectorEngine.execute(
                args = JSONObject().put("package_name", "com.example.disabled"),
                enabled = false,
                binaryPath = "/fake/libartseek.so",
                runner = { _, _, _, _ -> InspectorCommandResult(0, "", "", false, false) },
            ),
        )
        assertTrue(disabled.getString("next_step").contains("应用运行时透视"))
        assertFalse(disabled.getBoolean("retryable"))

        val noRoot = run(JSONObject().put("package_name", "com.example.noroot")) { _, _, _, _ ->
            InspectorCommandResult(-1, "", "", false, false, "ROOT_REQUIRED")
        }
        assertEquals("ROOT_REQUIRED", noRoot.getString("code"))
        assertTrue(noRoot.getString("next_step").contains("observe_screen"))
        assertTrue(noRoot.getString("detail").contains("exit="))
    }

    @Test
    fun processNotFoundKeepsOriginalMessageWithFriendlyPrefix() {
        val result = run(JSONObject().put("package_name", "com.example.gone")) { _, _, _, _ ->
            InspectorCommandResult(
                0,
                """{"ok":false,"data":null,"error":{"code":"PROCESS_NOT_FOUND","message":"package not running"}}""",
                "",
                false,
                false,
            )
        }
        assertEquals("PROCESS_NOT_FOUND", result.getString("code"))
        assertTrue(result.getString("message").contains("目标进程不存在"))
        assertTrue(result.getString("message").contains("not running"))
        assertTrue(result.getString("next_step").contains("前台"))
    }

    @Test
    fun stderrPermissionFailureIsClassified() {
        val result = run(JSONObject().put("package_name", "com.example.perm")) { _, _, _, _ ->
            InspectorCommandResult(1, "", "ptrace attach failed: Operation not permitted", false, false)
        }
        assertEquals("RUNTIME_INSPECTOR_PERMISSION_DENIED", result.getString("code"))
        assertTrue(result.getString("next_step").contains("Root"))
    }

    @Test
    fun timeoutRetriesOnceWithReducedDepth() {
        val depths = mutableListOf<Int>()
        var calls = 0
        val result = run(
            JSONObject().put("package_name", "com.example.slow").put("action", "texts"),
        ) { _, input, _, _ ->
            calls++
            depths += JSONObject(String(input, StandardCharsets.UTF_8))
                .getJSONObject("params").getInt("maxDepth")
            if (calls == 1) {
                InspectorCommandResult(-2, "", "", true, false)
            } else {
                InspectorCommandResult(0, successResponse("""{"roots":[]}"""), "", false, false)
            }
        }
        assertTrue(result.getBoolean("ok"))
        assertEquals(listOf(12, 6), depths)
        assertTrue(result.getBoolean("retried_after_timeout"))
        assertEquals(6, result.getInt("auto_reduced_depth"))
    }

    @Test
    fun truncatedFlagWithParseableStdoutIsAcceptedWithoutRetry() {
        var calls = 0
        val result = run(
            JSONObject().put("package_name", "com.example.stderrtrunc").put("action", "texts"),
        ) { _, _, _, _ ->
            calls++
            // stderr 被截断时合并 truncated=true，但 stdout 是完整 NDJSON。
            InspectorCommandResult(0, successResponse("""{"roots":[]}"""), "x".repeat(10), false, true)
        }
        assertTrue(result.getBoolean("ok"))
        assertEquals(1, calls)
        assertTrue(result.getBoolean("truncated_output_recovered"))
    }

    @Test
    fun identicalRequestWithinTtlUsesCache() {
        var calls = 0
        var now = 1_000L
        val args = JSONObject().put("package_name", "com.example.cached").put("action", "roots")
        val runner: (String, ByteArray, Long, Int) -> InspectorCommandResult = { _, _, _, _ ->
            calls++
            InspectorCommandResult(0, successResponse("""[{"rootAddr":"0x10"}]"""), "", false, false)
        }
        val first = JSONObject(
            RuntimeInspectorEngine.execute(args, true, "/fake/libartseek.so", runner = runner, nowMillis = { now }),
        )
        now += 500L
        val second = JSONObject(
            RuntimeInspectorEngine.execute(args, true, "/fake/libartseek.so", runner = runner, nowMillis = { now }),
        )
        assertFalse(first.optBoolean("cached"))
        assertTrue(second.getBoolean("cached"))
        assertEquals(500L, second.getLong("cache_age_ms"))
        assertEquals(1, calls)

        now += 3_000L
        JSONObject(
            RuntimeInspectorEngine.execute(args, true, "/fake/libartseek.so", runner = runner, nowMillis = { now }),
        )
        assertEquals(2, calls)
    }

    @Test
    fun argumentAliasesAndStringPidAreNormalized() {
        val requests = mutableListOf<JSONObject>()
        val result = run(
            JSONObject().put("pkg", "com.example.alias").put("action", "list").put("pid", "4321"),
        ) { _, input, _, _ ->
            requests += JSONObject(String(input, StandardCharsets.UTF_8))
            InspectorCommandResult(0, successResponse("""{"roots":[]}"""), "", false, false)
        }
        assertTrue(result.getBoolean("ok"))
        assertEquals("texts", result.getString("action"))
        assertEquals(4321, result.getInt("pid"))
        assertEquals("com.example.alias", requests[0].getString("pkg"))
        assertEquals(4321, requests[0].getInt("pid"))
    }

    @Test
    fun flattenTextsPrioritizesFocusedRootAndCollapsesDuplicates() {
        fun textNode(addr: String, text: String, top: Int) = JSONObject()
            .put("className", "android.widget.TextView").put("addr", addr).put("text", text)
            .put("effectiveVisible", true)
            .put("screenBounds", JSONObject().put("left", 0).put("top", top).put("right", 100).put("bottom", top + 20))
        val data = JSONObject().put(
            "roots",
            JSONArray()
                .put(
                    JSONObject().put("rootAddr", "0xbg").put("hasWindowFocus", false).put(
                        "tree",
                        JSONObject().put("className", "android.view.ViewGroup").put("addr", "0x1")
                            .put("children", JSONArray().put(textNode("0x2", "后台", 0))),
                    ),
                )
                .put(
                    JSONObject().put("rootAddr", "0xfg").put("hasWindowFocus", true).put(
                        "tree",
                        JSONObject().put("className", "android.view.ViewGroup").put("addr", "0x3")
                            .put(
                                "children",
                                JSONArray()
                                    .put(textNode("0x4", "标题", 0))
                                    .put(textNode("0x5", "标题", 0))
                                    .put(textNode("0x6", "标题", 40)),
                            ),
                    ),
                ),
        )
        // 预算只有 2：焦点根的两个不同位置节点应先拿到，后台根被截断。
        val flattened = RuntimeInspectorProtocol.flattenTexts(data, maxNodes = 2)
        val roots = flattened.getJSONArray("roots")
        assertEquals("0xfg", roots.getJSONObject(0).getString("root_addr"))
        assertEquals(2, roots.getJSONObject(0).getJSONArray("nodes").length())
        assertEquals(2, flattened.getInt("node_count"))
        assertEquals(1, flattened.getInt("duplicates_collapsed"))
        assertEquals(2, roots.getJSONObject(0).getJSONArray("nodes").getJSONObject(0).getInt("repeat_count"))
        assertTrue(flattened.getBoolean("truncated"))
        assertTrue(flattened.getString("hint").contains("max_nodes"))
        // 空 desc 不再占位。
        assertFalse(roots.getJSONObject(0).getJSONArray("nodes").getJSONObject(0).has("desc"))
    }

    @Test
    fun passthroughDataIsCappedWithMarkers() {
        val longString = "a".repeat(2_000)
        val result = run(
            JSONObject().put("package_name", "com.example.heap")
                .put("action", "strsearch").put("needle", "flag"),
        ) { _, _, _, _ ->
            InspectorCommandResult(
                0,
                successResponse("""{"matches":[{"value":"$longString"}]}"""),
                "",
                false,
                false,
            )
        }
        assertTrue(result.getBoolean("ok"))
        val value = result.getJSONObject("data").getJSONArray("matches")
            .getJSONObject(0).getString("value")
        assertTrue(value.length < 600)
        assertTrue(value.contains("已截断"))
        assertTrue(result.getJSONObject("summary").getBoolean("capped"))
        assertTrue(result.getString("summary_text").contains("strsearch"))
    }

    @Test
    fun oversizedTextsResultIsReducedToCharBudget() {
        val children = JSONArray()
        for (i in 0 until 120) {
            children.put(
                JSONObject()
                    .put("className", "android.widget.TextView").put("addr", "0x$i")
                    .put("text", "长文本$i-" + "x".repeat(800))
                    .put("effectiveVisible", true)
                    .put(
                        "screenBounds",
                        JSONObject().put("left", 0).put("top", i * 10).put("right", 100).put("bottom", i * 10 + 9),
                    ),
            )
        }
        val data = JSONObject().put(
            "roots",
            JSONArray().put(
                JSONObject().put("rootAddr", "0x10").put("hasWindowFocus", true).put(
                    "tree",
                    JSONObject().put("className", "android.view.ViewGroup").put("addr", "0x1")
                        .put("children", children),
                ),
            ),
        )
        val payload = RuntimeInspectorEngine.execute(
            args = JSONObject().put("package_name", "com.example.big").put("action", "texts"),
            enabled = true,
            binaryPath = "/fake/libartseek.so",
            runner = { _, _, _, _ ->
                InspectorCommandResult(
                    0,
                    JSONObject().put("ok", true).put("data", data).toString(),
                    "",
                    false,
                    false,
                )
            },
        )
        assertTrue(payload.length <= RuntimeInspectorEngine.MAX_RESULT_CHARS)
        val result = JSONObject(payload)
        assertTrue(result.getBoolean("ok"))
        assertTrue(result.has("output_reduced_to_nodes"))
        assertTrue(result.getJSONObject("data").getInt("node_count") in 1..60)
    }
}
