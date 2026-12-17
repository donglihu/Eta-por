package io.github.mangi.eta.agent.tool

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 运行时透视协议与结果整形：纯 JVM 用例，不触达 Android。 */
class RuntimeInspectorProtocolTest {
    @Test
    fun textsUsesTreeWithBackgroundFriendlyDefaults() {
        val request = RuntimeInspectorProtocol.buildRequest(
            "texts",
            "com.example.app",
            JSONObject().put("package_name", "com.example.app"),
        )
        assertEquals("tree", request.getString("op"))
        assertEquals("com.example.app", request.getString("pkg"))
        val params = request.getJSONObject("params")
        assertEquals(12, params.getInt("maxDepth"))
        assertFalse(params.getBoolean("onlyFocused"))
    }

    @Test
    fun treeHonoursOnlyFocusedAndDepthBounds() {
        val request = RuntimeInspectorProtocol.buildRequest(
            "tree",
            "com.example.app",
            JSONObject().put("only_focused", true).put("max_depth", 999),
        )
        val params = request.getJSONObject("params")
        assertTrue(params.getBoolean("onlyFocused"))
        assertEquals(32, params.getInt("maxDepth"))
    }

    @Test
    fun viewBuildsViewMetaQuery() {
        val request = RuntimeInspectorProtocol.buildRequest(
            "view",
            "com.example.app",
            JSONObject().put("text", "提交").put("only_focused", true),
        )
        assertEquals("query", request.getString("op"))
        val params = request.getJSONObject("params")
        assertEquals("view", params.getJSONObject("root").getString("kind"))
        assertEquals("提交", params.getJSONObject("root").getString("text"))
        assertEquals("view_meta", params.getJSONArray("steps").getJSONObject(0).getString("op"))
        assertFalse(params.getBoolean("collection"))
    }

    @Test
    fun strsearchAndInstancesRequireArguments() {
        val search = RuntimeInspectorProtocol.buildRequest(
            "strsearch",
            "com.example.app",
            JSONObject().put("needle", "flag{").put("limit", 500),
        )
        assertEquals("strsearch", search.getString("op"))
        assertEquals(100, search.getJSONObject("params").getInt("limit"))
        assertFalse(search.getJSONObject("params").getBoolean("includeOwnerPreview"))

        val instances = RuntimeInspectorProtocol.buildRequest(
            "instances",
            "com.example.app",
            JSONObject().put("type", "*Session"),
        )
        assertEquals("instances", instances.getString("op"))
        assertEquals("*Session", instances.getJSONObject("params").getString("type"))

        var failed = false
        try {
            RuntimeInspectorProtocol.buildRequest("strsearch", "com.example.app", JSONObject())
        } catch (ignored: IllegalArgumentException) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun invalidPackageAndActionAreRejected() {
        var failed = 0
        try {
            RuntimeInspectorProtocol.buildRequest("texts", "bad package name", JSONObject())
        } catch (ignored: IllegalArgumentException) {
            failed++
        }
        try {
            RuntimeInspectorProtocol.buildRequest("raw", "com.example.app", JSONObject())
        } catch (ignored: IllegalArgumentException) {
            failed++
        }
        assertEquals(2, failed)
    }

    @Test
    fun flattenTextsKeepsOnlyVisibleTextOrActionableNodes() {
        val data = JSONObject().put(
            "roots",
            JSONArray().put(
                JSONObject()
                    .put("rootAddr", "0x10")
                    .put("activityClass", "com.example.MainActivity")
                    .put("hasWindowFocus", true)
                    .put(
                        "tree",
                        JSONObject()
                            .put("className", "android.view.ViewGroup")
                            .put("addr", "0x20")
                            .put("effectiveVisible", true)
                            .put("clickable", false)
                            .put(
                                "children",
                                JSONArray()
                                    .put(
                                        JSONObject()
                                            .put("className", "android.widget.TextView")
                                            .put("addr", "0x30")
                                            .put("text", "列表项 A")
                                            .put("effectiveVisible", true)
                                            .put("screenBounds", JSONObject().put("left", 0).put("top", 10).put("right", 100).put("bottom", 30)),
                                    )
                                    .put(
                                        JSONObject()
                                            .put("className", "android.view.View")
                                            .put("addr", "0x40")
                                            .put("clickable", true)
                                            .put("effectiveVisible", true)
                                            .put("visibleBounds", JSONObject().put("left", 0).put("top", 40).put("right", 100).put("bottom", 80)),
                                    )
                                    .put(
                                        JSONObject()
                                            .put("className", "android.view.View")
                                            .put("addr", "0x50")
                                            .put("effectiveVisible", false)
                                            .put("text", "不可见"),
                                    ),
                            ),
                    ),
            ),
        )
        val flattened = RuntimeInspectorProtocol.flattenTexts(data, maxNodes = 10)
        val nodes = flattened.getJSONArray("roots").getJSONObject(0).getJSONArray("nodes")
        assertEquals(2, nodes.length())
        assertEquals("列表项 A", nodes.getJSONObject(0).getString("text"))
        assertEquals(50, nodes.getJSONObject(0).getInt("center_x"))
        assertEquals(20, nodes.getJSONObject(0).getInt("center_y"))
        assertEquals("0x40", nodes.getJSONObject(1).getString("addr"))
        assertTrue(nodes.getJSONObject(1).getBoolean("clickable"))
        assertFalse(flattened.getBoolean("truncated"))

        val limited = RuntimeInspectorProtocol.flattenTexts(data, maxNodes = 1)
        assertTrue(limited.getBoolean("truncated"))
        assertEquals(1, limited.getInt("node_count"))
    }

    @Test
    fun compactTreeCapsBudgetAndDropsRawArtseekFields() {
        val data = JSONObject()
            .put("transformSource", "rendernode")
            .put(
                "roots",
                JSONArray().put(
                    JSONObject()
                        .put("rootAddr", "0x10")
                        .put(
                            "tree",
                            JSONObject()
                                .put("className", "android.view.ViewGroup")
                                .put("addr", "0x20")
                                .put("superClasses", JSONArray().put("android.view.View"))
                                .put("text", "")
                                .put(
                                    "children",
                                    JSONArray()
                                        .put(JSONObject().put("className", "android.widget.TextView").put("addr", "0x30").put("text", "A"))
                                        .put(JSONObject().put("className", "android.widget.TextView").put("addr", "0x40").put("text", "B")),
                                ),
                        ),
                ),
            )
        val compacted = RuntimeInspectorProtocol.compactTree(data, maxNodes = 2)
        assertTrue(compacted.getBoolean("truncated"))
        assertEquals("rendernode", compacted.getString("transform_source"))
        val tree = compacted.getJSONArray("roots").getJSONObject(0).getJSONObject("tree")
        assertFalse(tree.has("superClasses"))
        assertEquals(1, tree.getJSONArray("children").length())
        assertEquals("A", tree.getJSONArray("children").getJSONObject(0).getString("text"))
    }

    @Test
    fun shellQuoteHandlesSingleQuote() {
        assertEquals("'/data/app/lib/libartseek.so'", RuntimeInspectorProtocol.shellQuote("/data/app/lib/libartseek.so"))
        assertEquals("'a'\\''b'", RuntimeInspectorProtocol.shellQuote("a'b"))
    }

    @Test
    fun compactTreeExactBudgetIsNotTruncated() {
        val data = JSONObject().put(
            "roots",
            JSONArray().put(
                JSONObject()
                    .put("rootAddr", "0x10")
                    .put(
                        "tree",
                        JSONObject()
                            .put("className", "android.view.ViewGroup")
                            .put("addr", "0x20")
                            .put(
                                "children",
                                JSONArray()
                                    .put(JSONObject().put("className", "android.widget.TextView").put("addr", "0x30").put("text", "A"))
                                    .put(JSONObject().put("className", "android.widget.TextView").put("addr", "0x40").put("text", "B")),
                            ),
                    ),
            ),
        )
        val exact = RuntimeInspectorProtocol.compactTree(data, maxNodes = 3)
        assertFalse("节点数恰好等于预算时不应标记截断", exact.getBoolean("truncated"))
        assertEquals(3, exact.getInt("returned_nodes"))
        val tree = exact.getJSONArray("roots").getJSONObject(0).getJSONObject("tree")
        assertEquals(2, tree.getJSONArray("children").length())
    }

    @Test
    fun buildRequestSupportsRootAddrPidFreezeAndBoundedLengths() {
        val request = RuntimeInspectorProtocol.buildRequest(
            "tree",
            "com.example.app",
            JSONObject()
                .put("pid", 4321)
                .put("freeze", true)
                .put("only_focused", true)
                .put("root_addr", "0x1234abcd")
                .put("max_depth", 5),
        )
        assertEquals(4321, request.getInt("pid"))
        assertTrue(request.getBoolean("freeze"))
        val params = request.getJSONObject("params")
        assertEquals("0x1234abcd", params.getString("rootAddr"))
        assertTrue(params.getBoolean("onlyFocused"))
        assertEquals(5, params.getInt("maxDepth"))

        val failures = mutableListOf<String>()
        try {
            RuntimeInspectorProtocol.buildRequest("view", "com.example.app", JSONObject().put("text", "x".repeat(257)))
            failures += "text-too-long"
        } catch (_: IllegalArgumentException) {
        }
        try {
            RuntimeInspectorProtocol.buildRequest("strsearch", "com.example.app", JSONObject().put("needle", "x".repeat(1025)))
            failures += "needle-too-long"
        } catch (_: IllegalArgumentException) {
        }
        try {
            RuntimeInspectorProtocol.buildRequest("tree", "com.example.app", JSONObject().put("root_addr", "not-hex"))
            failures += "bad-root-addr"
        } catch (_: IllegalArgumentException) {
        }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun flattenTextsEmitsHintsWhenNoVisibleNodesOrRoots() {
        val backgroundTree = JSONObject().put(
            "roots",
            JSONArray().put(
                JSONObject()
                    .put("rootAddr", "0x10")
                    .put(
                        "tree",
                        JSONObject()
                            .put("className", "android.widget.TextView")
                            .put("addr", "0x20")
                            .put("text", "后台不可见")
                            .put("effectiveVisible", false),
                    ),
            ),
        )
        val background = RuntimeInspectorProtocol.flattenTexts(backgroundTree, maxNodes = 10)
        assertEquals(0, background.getInt("node_count"))
        assertEquals(1, background.getInt("roots_count"))
        assertTrue(background.getString("hint").contains("Compose"))

        val empty = RuntimeInspectorProtocol.flattenTexts(JSONObject().put("roots", JSONArray()), maxNodes = 10)
        assertEquals(0, empty.getInt("roots_count"))
        assertTrue(empty.getString("hint").contains("ViewRoot"))
    }

    @Test
    fun flattenTextsExposesSuperClassesAndEditable() {
        val data = JSONObject().put(
            "roots",
            JSONArray().put(
                JSONObject()
                    .put("rootAddr", "0x10")
                    .put(
                        "tree",
                        JSONObject()
                            .put("className", "android.view.ViewGroup")
                            .put("addr", "0x20")
                            .put(
                                "children",
                                JSONArray()
                                    .put(
                                        JSONObject()
                                            .put("className", "a1")
                                            .put("addr", "0x30")
                                            .put("text", "输入框")
                                            .put("effectiveVisible", true)
                                            .put("superClasses", JSONArray().put("android.widget.EditText").put("android.view.View")),
                                    )
                                    .put(
                                        JSONObject()
                                            .put("className", "android.widget.TextView")
                                            .put("addr", "0x40")
                                            .put("text", "标题")
                                            .put("effectiveVisible", true)
                                            .put("superClasses", JSONArray().put("android.view.View")),
                                    ),
                            ),
                    ),
            ),
        )
        val flattened = RuntimeInspectorProtocol.flattenTexts(data, maxNodes = 10)
        val nodes = flattened.getJSONArray("roots").getJSONObject(0).getJSONArray("nodes")
        assertEquals(2, nodes.length())
        val input = nodes.getJSONObject(0)
        assertTrue(input.getBoolean("editable"))
        assertEquals("android.widget.EditText", input.getJSONArray("super_classes").getString(0))
        assertFalse(nodes.getJSONObject(1).getBoolean("editable"))
        assertEquals("android.view.View", nodes.getJSONObject(1).getJSONArray("super_classes").getString(0))
    }

}
