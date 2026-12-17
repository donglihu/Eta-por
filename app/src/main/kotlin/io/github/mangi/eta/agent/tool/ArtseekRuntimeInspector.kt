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
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val binary = nativeDir?.takeIf { it.isNotBlank() }?.let { File(it, BINARY_NAME) }
        return RuntimeInspectorEngine.execute(
            args = args,
            enabled = enabled(),
            binaryPath = binary?.takeIf { it.isFile }?.absolutePath,
            binaryError = if (nativeDir.isNullOrBlank()) "原生库目录不可用" else "内置 artseek 可执行文件缺失",
            runner = { command, input, timeoutMillis, maxOutputBytes ->
                val result = root.execute(
                    command = command,
                    timeoutMillis = timeoutMillis,
                    maxOutputBytes = maxOutputBytes,
                    input = input,
                )
                InspectorCommandResult(
                    exitCode = result.exitCode,
                    stdout = result.stdout,
                    stderr = result.stderr,
                    timedOut = result.timedOut,
                    truncated = result.truncated,
                    errorCode = result.errorCode,
                )
            },
        )
    }

    private companion object {
        const val BINARY_NAME = "libartseek.so"
    }
}

internal data class InspectorCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean,
    val truncated: Boolean,
    val errorCode: String = "",
) {
    val ok: Boolean get() = exitCode == 0 && !timedOut && errorCode.isBlank()
}

/**
 * 纯 JVM 可测的执行编排：开关/二进制检查、NDJSON 请求、超限自动降低深度重试、
 * 错误映射、meta 透传与结果整形都在这里，Android 侧只负责提供二进制路径和 Root 执行器。
 */
internal object RuntimeInspectorEngine {
    const val TIMEOUT_MILLIS: Long = 20_000L
    const val MAX_OUTPUT_BYTES: Int = 2 * 1024 * 1024
    private val TREE_ACTIONS = setOf("tree", "texts")

    fun execute(
        args: JSONObject,
        enabled: Boolean,
        binaryPath: String?,
        binaryError: String = "内置 artseek 可执行文件缺失",
        runner: (String, ByteArray, Long, Int) -> InspectorCommandResult,
    ): String {
        if (!enabled) {
            return error("RUNTIME_INSPECTOR_DISABLED", "请先在设置中开启应用运行时透视")
        }
        if (binaryPath.isNullOrBlank()) {
            return error("RUNTIME_INSPECTOR_UNAVAILABLE", binaryError)
        }
        val packageName = args.optString("package_name").trim()
        val pid = args.optInt("pid", 0)
        if (packageName.isEmpty() && pid <= 0) {
            return error("INVALID_ARGUMENT", "缺少 package_name（或 pid）")
        }
        val action = args.optString("action", "texts").trim().lowercase()
        val request = runCatching {
            RuntimeInspectorProtocol.buildRequest(action, packageName, args)
        }.getOrElse { throwable ->
            return error("INVALID_ARGUMENT", throwable.message ?: "参数无效")
        }

        var depth = RuntimeInspectorProtocol.resolveMaxDepth(action, args)
        var result = runRequest(binaryPath, request, runner)
        var autoReducedDepth: Int? = null
        var retries = 0
        while (result.ok && result.truncated && action in TREE_ACTIONS && depth > 1 && retries < 2) {
            retries += 1
            depth = maxOf(1, depth / 2)
            val retryArgs = JSONObject(args.toString()).put("max_depth", depth)
            val retryRequest = RuntimeInspectorProtocol.buildRequest(action, packageName, retryArgs)
            result = runRequest(binaryPath, retryRequest, runner)
            autoReducedDepth = depth
        }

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
            val depthHint = if (depth > 1) "，已自动降低 max_depth 到 $depth 仍超限" else ""
            return error("RUNTIME_INSPECTOR_OUTPUT_TRUNCATED", "结果过大$depthHint；请降低 max_nodes / max_depth 或缩小查询范围")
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
        if (action == "view" && (data == null || data == JSONObject.NULL)) {
            return error(
                "RUNTIME_INSPECTOR_NOT_FOUND",
                "未找到匹配的 View：请确认目标在前台/可见，或先用 texts / tree 获取 text / a11y_view_id 再定位",
            )
        }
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

        val out = JSONObject()
            .put("ok", true)
            .put("tool", "runtime_inspect")
            .put("package_name", packageName)
            .put("action", action)
            .put("data", shaped)
        response.optJSONObject("meta")?.let { meta ->
            out.put("elapsed_ms", meta.optLong("elapsedMs", 0L))
            if (meta.optBoolean("recalibrated", false)) out.put("recalibrated", true)
        }
        autoReducedDepth?.let { out.put("auto_reduced_depth", it) }
        return out.toString()
    }

    private fun runRequest(
        binaryPath: String,
        request: JSONObject,
        runner: (String, ByteArray, Long, Int) -> InspectorCommandResult,
    ): InspectorCommandResult = runner(
        "exec " + RuntimeInspectorProtocol.shellQuote(binaryPath),
        request.toString().toByteArray(StandardCharsets.UTF_8),
        TIMEOUT_MILLIS,
        MAX_OUTPUT_BYTES,
    )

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
}

/**
 * 纯 JVM 可测的协议编排：构建 artseek NDJSON 请求，并把 tree 输出压成紧凑结构。
 * 不依赖 Android，避免 arm64 上 Robolectric 用例被 assume 跳过。
 */
internal object RuntimeInspectorProtocol {
    val ACTIONS: Set<String> = linkedSetOf("texts", "tree", "roots", "view", "strsearch", "instances")
    private val PACKAGE_PATTERN = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")
    private val ROOT_ADDR_PATTERN = Regex("^0x[0-9A-Fa-f]+$")
    private const val MAX_FILTER_CHARS = 256
    private const val MAX_QUERY_CHARS = 1024
    private const val MAX_PACKAGE_CHARS = 128
    private const val HINT_NO_ROOTS =
        "目标进程没有可见 ViewRoot（应用可能没有窗口、已退出或窗口未附加）；可先用 action=roots 检查"
    private const val HINT_NO_VISIBLE_NODES =
        "找到窗口但无可见文本/可点控件：目标可能是 Compose / WebView / 自绘界面，或窗口不在前台可见状态；可尝试 action=tree 或 strsearch / instances"

    fun resolveMaxDepth(action: String, args: JSONObject): Int {
        val defaultDepth = if (action == "texts") 12 else 8
        return args.optInt("max_depth", defaultDepth).coerceIn(1, 32)
    }

    fun buildRequest(action: String, packageName: String, args: JSONObject): JSONObject {
        require(action in ACTIONS) { "不支持的 action：$action（可选 ${ACTIONS.joinToString("/")}）" }
        val pkg = packageName.trim()
        val pid = args.optInt("pid", 0)
        if (pkg.isNotEmpty()) require(PACKAGE_PATTERN.matches(pkg) && pkg.length <= MAX_PACKAGE_CHARS) {
            "package_name 格式无效"
        }
        require(pkg.isNotEmpty() || pid > 0) { "需要 package_name 或 pid" }
        val request = JSONObject()
        if (pkg.isNotEmpty()) request.put("pkg", pkg)
        if (pid > 0) request.put("pid", pid)
        if (args.optBoolean("freeze", false)) request.put("freeze", true)

        when (action) {
            "roots" -> request.put("op", "roots")
            "tree", "texts" -> {
                val params = JSONObject()
                    .put("onlyFocused", args.optBoolean("only_focused", false))
                    .put("maxDepth", resolveMaxDepth(action, args))
                optionalRootAddr(args)?.let { params.put("rootAddr", it) }
                request.put("op", "tree").put("params", params)
            }
            "view" -> {
                val selector = JSONObject().put("kind", "view")
                var hasFilter = false
                optionalFilter(args, "text")?.let { selector.put("text", it); hasFilter = true }
                optionalFilter(args, "desc")?.let { selector.put("desc", it); hasFilter = true }
                optionalFilter(args, "class_name")?.let { selector.put("className", it); hasFilter = true }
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
                val needle = requiredQuery(args, "needle")
                val params = JSONObject()
                    .put("needle", needle)
                    .put("limit", args.optInt("limit", 20).coerceIn(1, 100))
                    .put("includeOwnerPreview", false)
                request.put("op", "strsearch").put("params", params)
            }
            "instances" -> {
                val type = requiredQuery(args, "type")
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
        val limit = maxNodes.coerceIn(1, 400)
        val budget = intArrayOf(limit)
        val truncated = booleanArrayOf(false)
        val scanned = intArrayOf(0)
        val rootsOut = JSONArray()
        val roots = data.optJSONArray("roots") ?: JSONArray()
        for (i in 0 until roots.length()) {
            val root = roots.optJSONObject(i) ?: continue
            val tree = root.optJSONObject("tree") ?: continue
            val compacted = compactNode(tree, budget, truncated, scanned)
            rootsOut.put(
                JSONObject()
                    .put("root_addr", root.optString("rootAddr"))
                    .put("activity_class", root.opt("activityClass") ?: JSONObject.NULL)
                    .put("has_window_focus", root.optBoolean("hasWindowFocus"))
                    .put("win_frame", root.optJSONObject("winFrame") ?: JSONObject.NULL)
                    .put("tree", compacted ?: JSONObject.NULL),
            )
        }
        val out = JSONObject()
            .put("roots", rootsOut)
            .put("roots_count", roots.length())
            .put("returned_nodes", limit - budget[0])
            .put("scanned_nodes", scanned[0])
            .put("truncated", truncated[0])
            .put("transform_source", data.opt("transformSource") ?: JSONObject.NULL)
        if (roots.length() == 0) out.put("hint", HINT_NO_ROOTS)
        return out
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
        val out = JSONObject()
            .put("roots", rootsOut)
            .put("roots_count", roots.length())
            .put("node_count", total)
            .put("truncated", truncated[0])
            .put("transform_source", data.opt("transformSource") ?: JSONObject.NULL)
        if (total == 0) {
            out.put("hint", if (roots.length() == 0) HINT_NO_ROOTS else HINT_NO_VISIBLE_NODES)
        }
        return out
    }

    private fun compactNode(
        node: JSONObject,
        budget: IntArray,
        truncated: BooleanArray,
        scanned: IntArray,
    ): JSONObject? {
        scanned[0] += 1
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
        putSuperClasses(out, node)
        val rawChildren = node.optJSONArray("children")
        if (rawChildren != null && rawChildren.length() > 0) {
            val children = JSONArray()
            for (i in 0 until rawChildren.length()) {
                val child = rawChildren.optJSONObject(i) ?: continue
                if (budget[0] <= 0) {
                    truncated[0] = true
                    break
                }
                compactNode(child, budget, truncated, scanned)?.let(children::put)
            }
            out.put("children", children)
        }
        return out
    }

    private fun flattenNode(
        node: JSONObject,
        out: JSONArray,
        remaining: IntArray,
        truncated: BooleanArray,
    ) {
        if (truncated[0]) return
        val text = node.optString("text")
        val desc = node.optString("desc")
        val clickable = node.optBoolean("clickable")
        val scrollable = node.optBoolean("scrollable")
        val visible = node.optBoolean("effectiveVisible", true)
        val qualifies = visible && (text.isNotBlank() || desc.isNotBlank() || clickable || scrollable)
        if (qualifies) {
            if (remaining[0] <= 0) {
                truncated[0] = true
                return
            }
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
                .put("editable", isEditableNode(node))
                .put("enabled", node.optBoolean("enabled", true))
                .put("bounds", bounds)
                .put("in_viewport", node.optBoolean("inViewport", true))
            putSuperClasses(item, node)
            if (right > left && bottom > top) {
                item.put("center_x", (left + right) / 2).put("center_y", (top + bottom) / 2)
            }
            out.put(item)
        }
        val children = node.optJSONArray("children") ?: return
        for (i in 0 until children.length()) {
            val child = children.optJSONObject(i) ?: continue
            flattenNode(child, out, remaining, truncated)
            if (truncated[0]) return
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

    private fun putSuperClasses(out: JSONObject, node: JSONObject) {
        val src = node.optJSONArray("superClasses") ?: return
        val classes = JSONArray()
        for (i in 0 until src.length()) {
            val name = src.optString(i)
            if (name.isBlank()) continue
            classes.put(name)
            if (classes.length() >= 6) break
        }
        if (classes.length() > 0) out.put("super_classes", classes)
    }

    private fun isEditableNode(node: JSONObject): Boolean {
        fun matches(name: String): Boolean =
            name.contains("EditText", ignoreCase = true) || name.contains("AutoCompleteTextView", ignoreCase = true)
        if (matches(node.optString("className"))) return true
        val src = node.optJSONArray("superClasses") ?: return false
        for (i in 0 until src.length()) {
            if (matches(src.optString(i))) return true
        }
        return false
    }

    private fun optionalFilter(args: JSONObject, key: String): String? =
        optionalString(args, key, MAX_FILTER_CHARS)

    private fun optionalString(args: JSONObject, key: String, maxChars: Int): String? {
        val value = args.optString(key)
        if (value.isBlank()) return null
        require(value.length <= maxChars) { "$key 过长（最多 $maxChars 字符）" }
        return value
    }

    private fun requiredQuery(args: JSONObject, key: String): String {
        val value = args.optString(key).trim()
        require(value.isNotEmpty()) { "$key 不能为空" }
        require(value.length <= MAX_QUERY_CHARS) { "$key 过长（最多 $MAX_QUERY_CHARS 字符）" }
        return value
    }

    private fun optionalRootAddr(args: JSONObject): String? {
        val value = args.optString("root_addr").trim()
        if (value.isEmpty()) return null
        require(ROOT_ADDR_PATTERN.matches(value)) { "root_addr 格式应为 0x 开头的十六进制地址" }
        return value
    }
}
