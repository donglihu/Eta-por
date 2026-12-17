package io.github.mangi.eta.agent.tool

import android.content.Context
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.config.Prefs
import java.io.File
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject

/**
 * 应用运行时透视后端：经 Root 执行内置 artseek（arm64-v8a ELF），
 * 用 NDJSON 单次请求读取目标进程 ART 堆与原生 View 树，不注入 Frida/Xposed。
 *
 * 只做只读查询；开关关闭、无 Root、二进制缺失或参数非法时返回结构化错误 JSON。
 */
internal class ArtseekRuntimeInspector(
    private val context: Context,
    private val root: BoundedRootCommandExecutor,
    private val enabled: () -> Boolean = {
        Prefs.isEnabled(Prefs.Keys.AGENT_RUNTIME_INSPECTOR_ENABLED)
    },
) {
    fun execute(args: JSONObject): String {
        if (!enabled()) {
            return error("RUNTIME_INSPECTOR_DISABLED", "请先在设置中开启应用运行时透视")
        }
        val nativeDir = context.applicationInfo.nativeLibraryDir
        if (nativeDir.isNullOrBlank()) {
            return error("RUNTIME_INSPECTOR_UNAVAILABLE", "原生库目录不可用")
        }
        val binary = File(nativeDir, BINARY_NAME)
        if (!binary.isFile) {
            return error("RUNTIME_INSPECTOR_UNAVAILABLE", "内置 artseek 可执行文件缺失")
        }
        val packageName = args.optString("package_name").trim()
        if (packageName.isEmpty()) return error("INVALID_ARGUMENT", "缺少 package_name")
        val action = args.optString("action", "texts").trim().lowercase()
        val request = runCatching {
            RuntimeInspectorProtocol.buildRequest(action, packageName, args)
        }.getOrElse { throwable ->
            return error("INVALID_ARGUMENT", throwable.message ?: "参数无效")
        }
        val result = root.execute(
            command = "exec " + RuntimeInspectorProtocol.shellQuote(binary.absolutePath),
            timeoutMillis = 20_000L,
            maxOutputBytes = 1024 * 1024,
            input = request.toString().toByteArray(StandardCharsets.UTF_8),
        )
        if (!result.ok) {
            val code = when {
                result.errorCode == "ROOT_REQUIRED" -> "ROOT_REQUIRED"
                result.timedOut || result.errorCode == "ROOT_TIMEOUT" -> "RUNTIME_INSPECTOR_TIMEOUT"
                result.errorCode.isNotBlank() -> result.errorCode
                else -> "RUNTIME_INSPECTOR_FAILED"
            }
            val message = when (code) {
                "ROOT_REQUIRED" -> "应用运行时透视需要 Root 授权"
                "RUNTIME_INSPECTOR_TIMEOUT" -> "artseek 执行超时"
                else -> result.stderr.lineSequence().lastOrNull { it.isNotBlank() }
                    ?: "artseek 执行失败（exit=${result.exitCode}）"
            }
            return error(code, message.take(300))
        }
        if (result.truncated) {
            return error("RUNTIME_INSPECTOR_OUTPUT_TRUNCATED", "结果过大，请降低 max_nodes / max_depth 或缩小查询范围")
        }
        val response = parseResponse(result.stdout)
            ?: return error("RUNTIME_INSPECTOR_BAD_OUTPUT", "artseek 返回无法解析")
        if (!response.optBoolean("ok", false)) {
            val err = response.optJSONObject("error")
            return error(
                err?.optString("code").orEmpty().ifBlank { "RUNTIME_INSPECTOR_ERROR" },
                err?.optString("message").orEmpty().ifBlank { "artseek 查询失败" }.take(300),
            )
        }
        val data = response.opt("data")
        val shaped = runCatching {
            when (action) {
                "texts" -> RuntimeInspectorProtocol.flattenTexts(
                    data as? JSONObject ?: JSONObject(),
                    args.optInt("max_nodes", 120),
                )
                "tree" -> RuntimeInspectorProtocol.compactTree(
                    data as? JSONObject ?: JSONObject(),
                    args.optInt("max_nodes", 120),
                )
                else -> data ?: JSONObject.NULL
            }
        }.getOrElse {
            return error("RUNTIME_INSPECTOR_BAD_OUTPUT", it.message ?: "解析 artseek 结果失败")
        }
        return JSONObject()
            .put("ok", true)
            .put("tool", "runtime_inspect")
            .put("package_name", packageName)
            .put("action", action)
            .put("data", shaped)
            .toString()
    }

    private fun parseResponse(stdout: String): JSONObject? {
        val line = stdout.lineSequence()
            .map { it.trim() }
            .lastOrNull { it.startsWith("{") && it.endsWith("}") }
            ?: return null
        return runCatching { JSONObject(line) }.getOrNull()
    }

    private fun error(code: String, message: String): String =
        JSONObject()
            .put("ok", false)
            .put("tool", "runtime_inspect")
            .put("code", code)
            .put("message", message)
            .toString()

    private companion object {
        const val BINARY_NAME = "libartseek.so"
    }
}

/**
 * 纯 JVM 可测的协议编排：构建 artseek NDJSON 请求，并把 tree 输出压成紧凑结构。
 * 不依赖 Android，避免 arm64 上 Robolectric 用例被 assume 跳过。
 */
internal object RuntimeInspectorProtocol {
    val ACTIONS: Set<String> = linkedSetOf("texts", "tree", "roots", "view", "strsearch", "instances")
    private val PACKAGE_PATTERN = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")

    fun buildRequest(action: String, packageName: String, args: JSONObject): JSONObject {
        require(action in ACTIONS) { "不支持的 action：$action（可选 ${ACTIONS.joinToString("/")}）" }
        require(PACKAGE_PATTERN.matches(packageName)) { "package_name 格式无效" }
        val request = JSONObject().put("pkg", packageName)
        when (action) {
            "roots" -> request.put("op", "roots")
            "tree", "texts" -> {
                val defaultDepth = if (action == "texts") 12 else 8
                val depth = args.optInt("max_depth", defaultDepth).coerceIn(1, 32)
                val params = JSONObject()
                    .put("onlyFocused", args.optBoolean("only_focused", false))
                    .put("maxDepth", depth)
                request.put("op", "tree").put("params", params)
            }
            "view" -> {
                val selector = JSONObject().put("kind", "view")
                var hasFilter = false
                args.optString("text").takeIf { it.isNotBlank() }?.let { selector.put("text", it); hasFilter = true }
                args.optString("desc").takeIf { it.isNotBlank() }?.let { selector.put("desc", it); hasFilter = true }
                args.optString("class_name").takeIf { it.isNotBlank() }?.let { selector.put("className", it); hasFilter = true }
                val a11yId = args.optInt("a11y_view_id", 0)
                if (a11yId > 0) {
                    selector.put("a11yViewId", a11yId)
                    hasFilter = true
                }
                require(hasFilter) { "view 需要 text / desc / class_name / a11y_view_id 之一" }
                if (args.optBoolean("only_focused", false)) selector.put("onlyFocused", true)
                val steps = JSONArray().put(JSONObject().put("op", "view_meta"))
                request.put("op", "query").put(
                    "params",
                    JSONObject()
                        .put("root", selector)
                        .put("steps", steps)
                        .put("collection", false),
                )
            }
            "strsearch" -> {
                val needle = args.optString("needle")
                require(needle.isNotEmpty()) { "strsearch 需要 needle" }
                val params = JSONObject()
                    .put("needle", needle)
                    .put("limit", args.optInt("limit", 20).coerceIn(1, 100))
                    .put("includeOwnerPreview", false)
                request.put("op", "strsearch").put("params", params)
            }
            "instances" -> {
                val type = args.optString("type").trim()
                require(type.isNotEmpty()) { "instances 需要 type" }
                val params = JSONObject()
                    .put("type", type)
                    .put("limit", args.optInt("limit", 20).coerceIn(1, 100))
                request.put("op", "instances").put("params", params)
            }
        }
        return request
    }

    fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** 把若干根的原生 View 树压成紧凑结构，节点预算 maxNodes；只保留定位/动作所需字段。 */
    fun compactTree(data: JSONObject, maxNodes: Int): JSONObject {
        val budget = intArrayOf(maxNodes.coerceIn(1, 400))
        val truncated = booleanArrayOf(false)
        val rootsOut = JSONArray()
        val roots = data.optJSONArray("roots") ?: JSONArray()
        for (i in 0 until roots.length()) {
            val root = roots.optJSONObject(i) ?: continue
            val tree = root.optJSONObject("tree") ?: continue
            val compacted = compactNode(tree, budget, truncated)
            rootsOut.put(
                JSONObject()
                    .put("root_addr", root.optString("rootAddr"))
                    .put("activity_class", root.opt("activityClass") ?: JSONObject.NULL)
                    .put("has_window_focus", root.optBoolean("hasWindowFocus"))
                    .put("win_frame", root.optJSONObject("winFrame") ?: JSONObject.NULL)
                    .put("tree", compacted ?: JSONObject.NULL),
            )
        }
        return JSONObject()
            .put("roots", rootsOut)
            .put("truncated", truncated[0])
            .put("transform_source", data.opt("transformSource") ?: JSONObject.NULL)
    }

    /** 扁平化可见的文本/描述/可点/可滚节点，供列表提取与无无障碍页面观察。 */
    fun flattenTexts(data: JSONObject, maxNodes: Int): JSONObject {
        val limit = maxNodes.coerceIn(1, 400)
        val remaining = intArrayOf(limit)
        val truncated = booleanArrayOf(false)
        val rootsOut = JSONArray()
        var total = 0
        val roots = data.optJSONArray("roots") ?: JSONArray()
        for (i in 0 until roots.length()) {
            val root = roots.optJSONObject(i) ?: continue
            val tree = root.optJSONObject("tree") ?: continue
            val nodes = JSONArray()
            flattenNode(tree, nodes, remaining, truncated)
            total += nodes.length()
            rootsOut.put(
                JSONObject()
                    .put("root_addr", root.optString("rootAddr"))
                    .put("activity_class", root.opt("activityClass") ?: JSONObject.NULL)
                    .put("has_window_focus", root.optBoolean("hasWindowFocus"))
                    .put("win_frame", root.optJSONObject("winFrame") ?: JSONObject.NULL)
                    .put("nodes", nodes),
            )
        }
        return JSONObject()
            .put("roots", rootsOut)
            .put("node_count", total)
            .put("truncated", truncated[0])
            .put("transform_source", data.opt("transformSource") ?: JSONObject.NULL)
    }

    private fun compactNode(node: JSONObject, budget: IntArray, truncated: BooleanArray): JSONObject? {
        if (budget[0] <= 0) {
            truncated[0] = true
            return null
        }
        budget[0] -= 1
        val out = JSONObject()
            .put("class_name", node.optString("className"))
            .put("addr", node.optString("addr"))
            .put("a11y_view_id", node.optInt("a11yViewId", -1))
            .put("text", node.optString("text"))
            .put("desc", node.optString("desc"))
            .put("visibility", node.optString("visibility"))
            .put("effective_visible", node.optBoolean("effectiveVisible", true))
            .put("clickable", node.optBoolean("clickable"))
            .put("scrollable", node.optBoolean("scrollable"))
            .put("enabled", node.optBoolean("enabled", true))
            .put("bounds", boundsOf(node))
            .put("in_viewport", node.optBoolean("inViewport", true))
        val children = JSONArray()
        val rawChildren = node.optJSONArray("children")
        if (rawChildren != null) {
            for (i in 0 until rawChildren.length()) {
                val child = rawChildren.optJSONObject(i) ?: continue
                compactNode(child, budget, truncated)?.let(children::put)
                if (budget[0] <= 0) {
                    truncated[0] = true
                    break
                }
            }
        }
        out.put("children", children)
        return out
    }

    private fun flattenNode(
        node: JSONObject,
        out: JSONArray,
        remaining: IntArray,
        truncated: BooleanArray,
    ) {
        val text = node.optString("text")
        val desc = node.optString("desc")
        val clickable = node.optBoolean("clickable")
        val scrollable = node.optBoolean("scrollable")
        val visible = node.optBoolean("effectiveVisible", true)
        val qualifies = visible && (text.isNotBlank() || desc.isNotBlank() || clickable || scrollable)
        if (qualifies) {
            if (remaining[0] <= 0) {
                truncated[0] = true
            } else {
                remaining[0] -= 1
                val bounds = boundsOf(node)
                val left = bounds.optInt("left")
                val top = bounds.optInt("top")
                val right = bounds.optInt("right")
                val bottom = bounds.optInt("bottom")
                val item = JSONObject()
                    .put("class_name", node.optString("className"))
                    .put("addr", node.optString("addr"))
                    .put("a11y_view_id", node.optInt("a11yViewId", -1))
                    .put("text", text)
                    .put("desc", desc)
                    .put("clickable", clickable)
                    .put("scrollable", scrollable)
                    .put("enabled", node.optBoolean("enabled", true))
                    .put("bounds", bounds)
                    .put("in_viewport", node.optBoolean("inViewport", true))
                if (right > left && bottom > top) {
                    item.put("center_x", (left + right) / 2).put("center_y", (top + bottom) / 2)
                }
                out.put(item)
            }
        }
        val children = node.optJSONArray("children") ?: return
        for (i in 0 until children.length()) {
            val child = children.optJSONObject(i) ?: continue
            flattenNode(child, out, remaining, truncated)
        }
    }

    private fun boundsOf(node: JSONObject): JSONObject {
        val visible = node.optJSONObject("visibleBounds")
        val bounds = if (visible != null && visible.optInt("right") > visible.optInt("left") &&
            visible.optInt("bottom") > visible.optInt("top")
        ) visible else node.optJSONObject("screenBounds") ?: visible ?: JSONObject()
        return JSONObject()
            .put("left", bounds.optInt("left"))
            .put("top", bounds.optInt("top"))
            .put("right", bounds.optInt("right"))
            .put("bottom", bounds.optInt("bottom"))
    }
}
