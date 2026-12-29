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

    /** 返回给模型的序列化结果上限：节点预算之外再兜一层字符预算，避免长文本列表撑爆上下文。 */
    const val MAX_RESULT_CHARS: Int = 60_000

    /** 相同请求的短时缓存：只吸收模型紧接着的重复调用，2 秒后必然重新读取，避免拿到过期界面。 */
    private const val CACHE_TTL_MILLIS: Long = 2_000L
    private const val MAX_CACHE_ENTRIES: Int = 8
    private val TREE_ACTIONS = setOf("tree", "texts")
    private val ACTION_ALIASES = mapOf(
        "text" to "texts", "list" to "texts", "lists" to "texts",
        "hierarchy" to "tree", "root" to "roots", "windows" to "roots",
        "find" to "view", "view_meta" to "view",
        "search" to "strsearch", "string_search" to "strsearch", "str_search" to "strsearch",
        "instance" to "instances", "class_instances" to "instances",
    )

    private data class CacheEntry(val storedAtMillis: Long, val payload: String)

    private val cache = LinkedHashMap<String, CacheEntry>()

    /** 仅供单元测试隔离用例间缓存：成功结果缓存 2 秒会串到同参数的错误用例。 */
    @Synchronized
    internal fun clearCacheForTests() {
        cache.clear()
    }

    fun execute(
        args: JSONObject,
        enabled: Boolean,
        binaryPath: String?,
        binaryError: String = "内置 artseek 可执行文件缺失",
        runner: (String, ByteArray, Long, Int) -> InspectorCommandResult,
        nowMillis: () -> Long = System::currentTimeMillis,
    ): String {
        if (!enabled) {
            return error("RUNTIME_INSPECTOR_DISABLED", "请先在设置中开启应用运行时透视")
        }
        if (binaryPath.isNullOrBlank()) {
            return error("RUNTIME_INSPECTOR_UNAVAILABLE", binaryError)
        }
        val effectiveArgs = normalizeArgs(args)
        val packageName = effectiveArgs.optString("package_name").trim()
        val pid = effectiveArgs.optInt("pid", 0)
        if (packageName.isEmpty() && pid <= 0) {
            return error("INVALID_ARGUMENT", "缺少 package_name（或 pid）")
        }
        val action = effectiveArgs.optString("action", "texts")
        val request = runCatching {
            RuntimeInspectorProtocol.buildRequest(action, packageName, effectiveArgs)
        }.getOrElse { throwable ->
            return error("INVALID_ARGUMENT", throwable.message ?: "参数无效")
        }

        // max_nodes 只影响本地整形、不进 NDJSON 请求，必须进缓存键，否则会串用不同预算的结果。
        val cacheKey = binaryPath + "\n" + request.toString() +
            "\nmax_nodes=" + effectiveArgs.optInt("max_nodes", 120)
        cachedPayload(cacheKey, nowMillis())?.let { return it }

        var depth = RuntimeInspectorProtocol.resolveMaxDepth(action, effectiveArgs)
        var result = runRequest(binaryPath, request, runner)
        var autoReducedDepth: Int? = null
        var retriedAfterTimeout = false
        var truncatedRecovered = false
        var retries = 0
        while (retries < 2) {
            // BoundedRootCommandExecutor 的 truncated 是 stdout||stderr 合并标志：stderr 被截断时
            // stdout 往往仍是完整的单行 NDJSON，此前会误判超限并白白重试/报错。能解析出完整
            // ok 响应就直接采用，不再重试。
            if (result.ok && result.truncated &&
                parseResponse(result.stdout)?.optBoolean("ok", false) == true
            ) {
                truncatedRecovered = true
                break
            }
            val reduceForTruncation = result.ok && result.truncated && depth > 1
            // 超时只降深重试一次：目标进程卡死时反复等满 20 秒只会更慢。
            val reduceForTimeout = result.timedOut && depth > 4 && !retriedAfterTimeout
            if (action !in TREE_ACTIONS || (!reduceForTruncation && !reduceForTimeout)) break
            if (reduceForTimeout) retriedAfterTimeout = true
            retries += 1
            depth = maxOf(1, depth / 2)
            val retryArgs = JSONObject(effectiveArgs.toString()).put("max_depth", depth)
            val retryRequest = RuntimeInspectorProtocol.buildRequest(action, packageName, retryArgs)
            result = runRequest(binaryPath, retryRequest, runner)
            autoReducedDepth = depth
        }

        if (!result.ok) return failureError(result)
        if (result.truncated && !truncatedRecovered) {
            val depthHint = if (depth > 1) "，已自动降低 max_depth 到 $depth 仍超限" else ""
            return error(
                "RUNTIME_INSPECTOR_OUTPUT_TRUNCATED",
                "结果过大$depthHint；请降低 max_nodes / max_depth 或缩小查询范围",
            )
        }

        val response = parseResponse(result.stdout) ?: return error(
            "RUNTIME_INSPECTOR_BAD_OUTPUT",
            "artseek 返回无法解析",
            detail = "exit=${result.exitCode}，stdout ${result.stdout.length} 字符" +
                result.stderr.lineSequence().lastOrNull { it.isNotBlank() }
                    ?.let { "，stderr 尾行：${it.take(200)}" }.orEmpty(),
        )
        if (!response.optBoolean("ok", false)) {
            val err = response.optJSONObject("error")
            return artseekError(
                err?.optString("code").orEmpty().ifBlank { "RUNTIME_INSPECTOR_ERROR" },
                err?.optString("message").orEmpty().ifBlank { "artseek 查询失败" },
            )
        }
        val data = response.opt("data")
        if (action == "view" && (data == null || data == JSONObject.NULL)) {
            return error(
                "RUNTIME_INSPECTOR_NOT_FOUND",
                "未找到匹配的 View：请确认目标在前台/可见，或先用 texts / tree 获取 text / a11y_view_id 再定位",
                extra = JSONObject().put("selector", selectorEcho(effectiveArgs)),
            )
        }

        var nodeBudget = effectiveArgs.optInt("max_nodes", 120).coerceIn(1, 400)
        var capLevel = 0
        var outputReduced = false
        fun buildOut(): JSONObject {
            val shaped = shapeData(action, data, nodeBudget, capLevel)
            val summary = RuntimeInspectorProtocol.summarize(action, shaped)
            val out = JSONObject()
                .put("ok", true)
                .put("tool", "runtime_inspect")
                .put("package_name", packageName)
                .put("action", action)
                .put("summary_text", summaryText(action, summary))
                .put("summary", summary)
                .put("effective", effectiveEcho(action, effectiveArgs, depth, nodeBudget))
                .put("data", shaped)
            if (pid > 0) out.put("pid", pid)
            response.optJSONObject("meta")?.let { meta ->
                out.put("elapsed_ms", meta.optLong("elapsedMs", 0L))
                if (meta.optBoolean("recalibrated", false)) out.put("recalibrated", true)
            }
            autoReducedDepth?.let { out.put("auto_reduced_depth", it) }
            if (retriedAfterTimeout) out.put("retried_after_timeout", true)
            if (truncatedRecovered) out.put("truncated_output_recovered", true)
            if (outputReduced) {
                if (action in TREE_ACTIONS) out.put("output_reduced_to_nodes", nodeBudget)
                else out.put("output_capped", true)
            }
            return out
        }
        var out = runCatching { buildOut() }.getOrElse {
            return error("RUNTIME_INSPECTOR_BAD_OUTPUT", it.message ?: "解析 artseek 结果失败")
        }
        // 字符预算兜底：优先砍节点数/字符串长度，保留 summary 与靠前（焦点窗口）节点。
        while (out.toString().length > MAX_RESULT_CHARS) {
            when {
                action in TREE_ACTIONS && nodeBudget > 10 -> nodeBudget = maxOf(10, nodeBudget / 2)
                action !in TREE_ACTIONS && capLevel < CAP_LEVELS.lastIndex -> capLevel += 1
                else -> break
            }
            outputReduced = true
            out = runCatching { buildOut() }.getOrElse {
                return error("RUNTIME_INSPECTOR_BAD_OUTPUT", it.message ?: "解析 artseek 结果失败")
            }
        }
        val payload = out.toString()
        storeCache(cacheKey, payload, nowMillis())
        return payload
    }

    private val CAP_LEVELS = listOf(512 to 100, 160 to 50, 48 to 20)

    private fun shapeData(action: String, data: Any?, nodeBudget: Int, capLevel: Int): Any = when (action) {
        "texts" -> RuntimeInspectorProtocol.flattenTexts(data as? JSONObject ?: JSONObject(), nodeBudget)
        "tree" -> RuntimeInspectorProtocol.compactTree(data as? JSONObject ?: JSONObject(), nodeBudget)
        // roots/view/strsearch/instances 此前原样透传：单条字符串或数组可达 MB 级。
        // 统一做字符串/数组/键数封顶，结构与字段名保持 artseek 原样。
        else -> {
            val (maxStringChars, maxArrayItems) = CAP_LEVELS[capLevel]
            RuntimeInspectorProtocol.capData(data ?: JSONObject.NULL, maxStringChars, maxArrayItems)
                ?: JSONObject.NULL
        }
    }

    /** 容忍模型常见的参数写法：别名字段、字符串 pid、action 别名/连字符。只做等价归一，不放宽校验。 */
    private fun normalizeArgs(raw: JSONObject): JSONObject {
        val args = JSONObject(raw.toString())
        if (args.optString("package_name").isBlank()) {
            for (key in listOf("package", "pkg", "target_package")) {
                val value = args.optString(key).trim()
                if (value.isNotEmpty()) {
                    args.put("package_name", value)
                    break
                }
            }
        }
        if (args.optInt("pid", 0) <= 0) {
            args.optString("pid").trim().toIntOrNull()?.takeIf { it > 0 }?.let { args.put("pid", it) }
        }
        val rawAction = args.optString("action", "texts").trim().lowercase()
            .replace('-', '_').replace(' ', '_')
        args.put("action", ACTION_ALIASES[rawAction] ?: rawAction)
        if (!args.has("max_nodes") && args.has("limit")) args.put("max_nodes", args.optInt("limit"))
        if (!args.has("max_depth") && args.has("depth")) args.put("max_depth", args.optInt("depth"))
        return args
    }

    @Synchronized
    private fun cachedPayload(key: String, now: Long): String? {
        val entry = cache[key] ?: return null
        val age = now - entry.storedAtMillis
        if (age < 0 || age > CACHE_TTL_MILLIS) {
            cache.remove(key)
            return null
        }
        return runCatching {
            JSONObject(entry.payload)
                .put("cached", true)
                .put("cache_age_ms", age)
                .toString()
        }.getOrNull()
    }

    @Synchronized
    private fun storeCache(key: String, payload: String, now: Long) {
        cache.entries.removeAll { now - it.value.storedAtMillis > CACHE_TTL_MILLIS }
        cache[key] = CacheEntry(now, payload)
        while (cache.size > MAX_CACHE_ENTRIES) cache.remove(cache.keys.first())
    }

    private fun effectiveEcho(action: String, args: JSONObject, depth: Int, nodeBudget: Int): JSONObject {
        val out = JSONObject()
            .put("only_focused", args.optBoolean("only_focused", false))
            .put("freeze", args.optBoolean("freeze", false))
        if (action in TREE_ACTIONS) {
            out.put("max_depth", depth).put("max_nodes", nodeBudget)
        }
        if (action == "strsearch" || action == "instances") {
            out.put("limit", args.optInt("limit", 20).coerceIn(1, 100))
        }
        args.optString("root_addr").trim().takeIf { it.isNotEmpty() }?.let { out.put("root_addr", it) }
        return out
    }

    private fun selectorEcho(args: JSONObject): JSONObject {
        val out = JSONObject()
        for (key in listOf("text", "desc", "class_name")) {
            args.optString(key).takeIf { it.isNotBlank() }?.let { out.put(key, it) }
        }
        args.optInt("a11y_view_id", 0).takeIf { it > 0 }?.let { out.put("a11y_view_id", it) }
        return out
    }

    private fun summaryText(action: String, summary: JSONObject): String = when (action) {
        "texts" -> "texts：${summary.optInt("roots_count")} 个窗口根，返回 ${summary.optInt("node_count")} 个节点" +
            "（文本 ${summary.optInt("text_nodes")}、可点 ${summary.optInt("clickable_nodes")}、" +
            "输入框 ${summary.optInt("editable_nodes")}、可滚 ${summary.optInt("scrollable_nodes")}）" +
            if (summary.optBoolean("truncated")) "，已截断" else ""
        "tree" -> "tree：${summary.optInt("roots_count")} 个窗口根，返回 ${summary.optInt("returned_nodes")} 个节点" +
            if (summary.optBoolean("truncated")) "，已截断" else ""
        else -> "$action：返回 ${summary.optInt("item_count")} 条" +
            if (summary.optBoolean("capped")) "（已封顶截断）" else ""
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

    /** Root 执行层失败：区分无 Root、超时与 artseek 自身退出，并把 stderr 归类成可读原因。 */
    private fun failureError(result: InspectorCommandResult): String {
        val stderrTail = result.stderr.lineSequence().lastOrNull { it.isNotBlank() }?.trim()
        val classified = classifyFailure(result.errorCode, stderrTail.orEmpty())
        val code = when {
            result.errorCode == "ROOT_REQUIRED" -> "ROOT_REQUIRED"
            result.timedOut || result.errorCode == "ROOT_TIMEOUT" -> "RUNTIME_INSPECTOR_TIMEOUT"
            result.errorCode.isNotBlank() -> result.errorCode
            classified != null -> classified
            else -> "RUNTIME_INSPECTOR_FAILED"
        }
        val message = when (code) {
            "ROOT_REQUIRED" -> "应用运行时透视需要 Root 授权"
            "RUNTIME_INSPECTOR_TIMEOUT" -> "artseek 执行超时（${TIMEOUT_MILLIS / 1000} 秒未返回）"
            "PROCESS_NOT_FOUND" -> "目标进程不存在或已退出"
            "RUNTIME_INSPECTOR_PERMISSION_DENIED" -> "无权读取目标进程（ptrace/权限被拒）"
            "RUNTIME_INSPECTOR_UNAVAILABLE" -> "内置 artseek 无法执行（架构不符或文件损坏）"
            else -> stderrTail ?: "artseek 执行失败（exit=${result.exitCode}）"
        }
        return error(
            code,
            message.take(300),
            detail = buildString {
                append("exit=${result.exitCode}")
                stderrTail?.takeIf { it != message }?.let { append("，stderr 尾行：").append(it.take(200)) }
            },
        )
    }

    /** artseek 结构化错误：保留原始 code 与原文（便于对照日志），前面补中文归类与下一步。 */
    private fun artseekError(code: String, originalMessage: String): String {
        val classified = classifyFailure(code, originalMessage)
        val friendly = when (classified ?: code) {
            "PROCESS_NOT_FOUND" -> "目标进程不存在或未运行"
            "RUNTIME_INSPECTOR_PERMISSION_DENIED" -> "无权读取目标进程（ptrace/权限被拒）"
            "RUNTIME_INSPECTOR_TIMEOUT" -> "artseek 查询超时"
            else -> null
        }
        val message = if (friendly == null) originalMessage else "$friendly（artseek: $originalMessage）"
        return error(code, message.take(300), nextStepCode = classified ?: code)
    }

    /** 把 artseek/stderr 的英文错误归到稳定类别；无法识别时返回 null，不臆测。 */
    private fun classifyFailure(code: String, text: String): String? {
        val haystack = (code + " " + text).lowercase()
        return when {
            listOf("process_not_found", "not running", "no such process", "process not found",
                "no process", "target exited").any { it in haystack } -> "PROCESS_NOT_FOUND"
            listOf("permission denied", "operation not permitted", "ptrace", "attach failed",
                "eacces", "eperm").any { it in haystack } -> "RUNTIME_INSPECTOR_PERMISSION_DENIED"
            listOf("exec format", "cannot execute", "no such file").any { it in haystack } ->
                "RUNTIME_INSPECTOR_UNAVAILABLE"
            "timeout" in haystack || "timed out" in haystack -> "RUNTIME_INSPECTOR_TIMEOUT"
            else -> null
        }
    }

    private fun nextStepFor(code: String): String? = when (code) {
        "RUNTIME_INSPECTOR_DISABLED" ->
            "在设置中搜索「应用运行时透视」并开启（需 Root）后重试；开启前工具不会出现在目录中"
        "RUNTIME_INSPECTOR_UNAVAILABLE" ->
            "确认设备为 arm64 且安装包完整（内置 libartseek.so）；重装完整包后重试，不要改用其他二进制"
        "INVALID_ARGUMENT" ->
            "按 message 修正参数后重试；action 可选 texts/tree/roots/view/strsearch/instances"
        "ROOT_REQUIRED" ->
            "在 Root 管理器（Magisk/KernelSU 等）中给 Eta 授予 Root 后重试；无法授权时改用 observe_screen"
        "RUNTIME_INSPECTOR_TIMEOUT" ->
            "先用 action=roots 确认目标进程存活；降低 max_depth/max_nodes、关闭 freeze、缩小 limit 后重试；" +
                "目标应用卡死时先恢复目标再查"
        "RUNTIME_INSPECTOR_OUTPUT_TRUNCATED" ->
            "降低 max_nodes/max_depth，或 only_focused=true、root_addr 只查焦点窗口后重试"
        "RUNTIME_INSPECTOR_BAD_OUTPUT" ->
            "同参数重试一次；持续出现时记录 detail 中的 exit 与 stdout 长度反馈，不要反复重试"
        "RUNTIME_INSPECTOR_NOT_FOUND" ->
            "先用 texts/tree 确认目标在前台且控件可见，再用返回的 text/a11y_view_id 定位"
        "PROCESS_NOT_FOUND" ->
            "先把目标应用启动到前台再重试；确认 package_name 拼写；多进程应用用 pid 指定具体进程"
        "RUNTIME_INSPECTOR_PERMISSION_DENIED" ->
            "确认 Root 已授权给 Eta；系统受保护进程可能拒绝读取，改查普通应用进程或用 observe_screen"
        "ROOT_UNAVAILABLE", "ROOT_OUTPUT_FAILED", "ROOT_INPUT_FAILED" ->
            "Root 执行通道暂时不可用，同参数重试一次；持续失败检查 Root 管理器状态"
        "ROOT_EXECUTOR_CLOSED" -> "执行器已关闭，等待 Agent 重启后再试"
        else -> null
    }

    private fun error(
        code: String,
        message: String,
        detail: String? = null,
        extra: JSONObject? = null,
        nextStepCode: String = code,
    ): String {
        val out = JSONObject()
            .put("ok", false)
            .put("tool", "runtime_inspect")
            .put("code", code)
            .put("message", message)
            // retryable 只表示「同参数重试可能成功」；需改参数/先处理前置条件的为 false。
            .put("retryable", code in RETRYABLE_CODES)
        nextStepFor(nextStepCode)?.let { out.put("next_step", it) }
        detail?.takeIf { it.isNotBlank() }?.let { out.put("detail", it.take(400)) }
        extra?.keys()?.forEach { key -> out.put(key, extra.opt(key)) }
        return out.toString()
    }

    private val RETRYABLE_CODES = setOf(
        "RUNTIME_INSPECTOR_TIMEOUT", "RUNTIME_INSPECTOR_BAD_OUTPUT",
        "ROOT_UNAVAILABLE", "ROOT_OUTPUT_FAILED", "ROOT_INPUT_FAILED",
    )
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

    private const val HINT_TRUNCATED_NODES =
        "已达 max_nodes 上限，后面的窗口/节点未返回：可提高 max_nodes（≤400）、only_focused=true，" +
            "或用 root_addr 只查焦点窗口；列表场景滚动后重新 texts 取下一屏"

    /**
     * 焦点窗口排前：节点预算是跨根共享的，此前按 artseek 原序分配，后台/弹窗根可能先耗尽预算，
     * 前台窗口反而被截断。稳定排序保持同焦点状态内的原序。
     */
    private fun sortedRoots(data: JSONObject): List<JSONObject> {
        val roots = data.optJSONArray("roots") ?: return emptyList()
        val list = ArrayList<JSONObject>(roots.length())
        for (i in 0 until roots.length()) roots.optJSONObject(i)?.let(list::add)
        return list.sortedByDescending { it.optBoolean("hasWindowFocus") }
    }

    /** 把若干根的原生 View 树压成紧凑结构，节点预算 maxNodes；只保留定位/动作所需字段。 */
    fun compactTree(data: JSONObject, maxNodes: Int): JSONObject {
        val limit = maxNodes.coerceIn(1, 400)
        val budget = intArrayOf(limit)
        val truncated = booleanArrayOf(false)
        val scanned = intArrayOf(0)
        val rootsOut = JSONArray()
        val roots = sortedRoots(data)
        for (root in roots) {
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
            .put("roots_count", roots.size)
            .put("focused_roots", roots.count { it.optBoolean("hasWindowFocus") })
            .put("returned_nodes", limit - budget[0])
            .put("scanned_nodes", scanned[0])
            .put("truncated", truncated[0])
            .put("transform_source", data.opt("transformSource") ?: JSONObject.NULL)
        when {
            roots.isEmpty() -> out.put("hint", HINT_NO_ROOTS)
            truncated[0] -> out.put("hint", HINT_TRUNCATED_NODES)
        }
        return out
    }

    /** 扁平化可见的文本/描述/可点/可滚节点，供列表提取与无无障碍页面观察。 */
    fun flattenTexts(data: JSONObject, maxNodes: Int): JSONObject {
        val limit = maxNodes.coerceIn(1, 400)
        val state = FlattenState(limit)
        val rootsOut = JSONArray()
        var total = 0
        val roots = sortedRoots(data)
        for (root in roots) {
            val tree = root.optJSONObject("tree") ?: continue
            val nodes = JSONArray()
            flattenNode(tree, nodes, state)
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
            .put("roots_count", roots.size)
            .put("focused_roots", roots.count { it.optBoolean("hasWindowFocus") })
            .put("node_count", total)
            .put("text_nodes", state.textNodes)
            .put("clickable_nodes", state.clickableNodes)
            .put("editable_nodes", state.editableNodes)
            .put("scrollable_nodes", state.scrollableNodes)
            .put("duplicates_collapsed", state.duplicatesCollapsed)
            .put("truncated", state.truncated)
            .put("transform_source", data.opt("transformSource") ?: JSONObject.NULL)
        when {
            total == 0 -> out.put("hint", if (roots.isEmpty()) HINT_NO_ROOTS else HINT_NO_VISIBLE_NODES)
            state.truncated -> out.put("hint", HINT_TRUNCATED_NODES)
        }
        return out
    }

    /** texts 整形的跨根状态：预算、截断、分类计数与完全重复节点的折叠表。 */
    private class FlattenState(limit: Int) {
        var remaining: Int = limit
        var truncated: Boolean = false
        var textNodes: Int = 0
        var clickableNodes: Int = 0
        var editableNodes: Int = 0
        var scrollableNodes: Int = 0
        var duplicatesCollapsed: Int = 0

        /** key = 类名|文本|描述|bounds；同文不同位置的列表项 bounds 不同，不会被误折叠。 */
        val seen: MutableMap<String, JSONObject> = HashMap()
    }

    /**
     * 透传结果封顶（roots/view/strsearch/instances）：递归限制字符串长度、数组条数、对象键数与深度，
     * 截断处留显式标记。字段名与结构保持 artseek 原样，只砍体积。
     */
    fun capData(value: Any?, maxStringChars: Int, maxArrayItems: Int, depth: Int = 0): Any? = when {
        value == null || value == JSONObject.NULL -> value
        value is String ->
            if (value.length <= maxStringChars) value
            else value.take(maxStringChars) + "…[已截断 ${value.length - maxStringChars} 字符]"
        value is JSONArray -> {
            val out = JSONArray()
            val kept = minOf(value.length(), maxArrayItems)
            for (i in 0 until kept) out.put(capData(value.opt(i), maxStringChars, maxArrayItems, depth + 1))
            if (value.length() > kept) {
                out.put(JSONObject().put("_truncated_items", value.length() - kept))
            }
            out
        }
        value is JSONObject -> {
            if (depth >= 8) {
                JSONObject().put("_truncated_depth", true)
            } else {
                val out = JSONObject()
                var kept = 0
                val keys = value.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (kept >= 64) {
                        out.put("_truncated_keys", value.length() - kept)
                        break
                    }
                    out.put(key, capData(value.opt(key), maxStringChars, maxArrayItems, depth + 1))
                    kept += 1
                }
                out
            }
        }
        else -> value
    }

    /** 顶层 summary：texts/tree 直接取整形计数，其余 action 统计条目数与是否被封顶。 */
    fun summarize(action: String, shaped: Any?): JSONObject {
        if ((action == "texts" || action == "tree") && shaped is JSONObject) {
            val out = JSONObject()
                .put("roots_count", shaped.optInt("roots_count"))
                .put("focused_roots", shaped.optInt("focused_roots"))
                .put("truncated", shaped.optBoolean("truncated"))
            if (action == "texts") {
                out.put("node_count", shaped.optInt("node_count"))
                    .put("text_nodes", shaped.optInt("text_nodes"))
                    .put("clickable_nodes", shaped.optInt("clickable_nodes"))
                    .put("editable_nodes", shaped.optInt("editable_nodes"))
                    .put("scrollable_nodes", shaped.optInt("scrollable_nodes"))
                    .put("duplicates_collapsed", shaped.optInt("duplicates_collapsed"))
            } else {
                out.put("returned_nodes", shaped.optInt("returned_nodes"))
                    .put("scanned_nodes", shaped.optInt("scanned_nodes"))
            }
            return out
        }
        val text = shaped?.toString().orEmpty()
        val itemCount = when (shaped) {
            is JSONArray -> shaped.length()
            is JSONObject -> {
                var arrays = 0
                var items = 0
                val keys = shaped.keys()
                while (keys.hasNext()) {
                    val v = shaped.opt(keys.next())
                    if (v is JSONArray) {
                        arrays += 1
                        items += v.length()
                    }
                }
                if (arrays > 0) items else shaped.length()
            }
            null, JSONObject.NULL -> 0
            else -> 1
        }
        return JSONObject()
            .put("item_count", itemCount)
            .put("capped", "_truncated" in text || "已截断" in text)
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
        // 空 text/desc、-1 的 a11y id、全零 bounds 对定位无信息量，只占上下文，一律省略；
        // 有值时字段名与此前一致。
        val out = JSONObject()
            .put("class_name", node.optString("className"))
            .put("addr", node.optString("addr"))
            .put("visibility", node.optString("visibility"))
            .put("effective_visible", node.optBoolean("effectiveVisible", true))
            .put("clickable", node.optBoolean("clickable"))
            .put("scrollable", node.optBoolean("scrollable"))
            .put("enabled", node.optBoolean("enabled", true))
            .put("in_viewport", node.optBoolean("inViewport", true))
        node.optInt("a11yViewId", -1).takeIf { it >= 0 }?.let { out.put("a11y_view_id", it) }
        node.optString("text").takeIf { it.isNotBlank() }?.let { out.put("text", it) }
        node.optString("desc").takeIf { it.isNotBlank() }?.let { out.put("desc", it) }
        boundsOf(node).takeIf { !isZeroBounds(it) }?.let { out.put("bounds", it) }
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

    private fun flattenNode(node: JSONObject, out: JSONArray, state: FlattenState) {
        if (state.truncated) return
        val text = node.optString("text")
        val desc = node.optString("desc")
        val clickable = node.optBoolean("clickable")
        val scrollable = node.optBoolean("scrollable")
        val visible = node.optBoolean("effectiveVisible", true)
        val qualifies = visible && (text.isNotBlank() || desc.isNotBlank() || clickable || scrollable)
        if (qualifies) {
            val bounds = boundsOf(node)
            val left = bounds.optInt("left")
            val top = bounds.optInt("top")
            val right = bounds.optInt("right")
            val bottom = bounds.optInt("bottom")
            // 完全重复（同类名/文本/描述/位置，多为叠加层副本）折叠成一条并计数，不占节点预算；
            // 同文不同位置的真实列表项 bounds 不同，不受影响。
            val dedupKey = node.optString("className") + "|" + text + "|" + desc +
                "|" + clickable + "|" + scrollable +
                "|" + left + "," + top + "," + right + "," + bottom
            val existing = state.seen[dedupKey]
            if (existing != null) {
                existing.put("repeat_count", existing.optInt("repeat_count", 1) + 1)
                state.duplicatesCollapsed += 1
            } else {
                if (state.remaining <= 0) {
                    state.truncated = true
                    return
                }
                state.remaining -= 1
                val editable = isEditableNode(node)
                val item = JSONObject()
                    .put("class_name", node.optString("className"))
                    .put("addr", node.optString("addr"))
                    .put("clickable", clickable)
                    .put("scrollable", scrollable)
                    .put("editable", editable)
                    .put("enabled", node.optBoolean("enabled", true))
                    .put("in_viewport", node.optBoolean("inViewport", true))
                node.optInt("a11yViewId", -1).takeIf { it >= 0 }?.let { item.put("a11y_view_id", it) }
                if (text.isNotBlank()) item.put("text", text)
                if (desc.isNotBlank()) item.put("desc", desc)
                if (!isZeroBounds(bounds)) item.put("bounds", bounds)
                putSuperClasses(item, node)
                if (right > left && bottom > top) {
                    item.put("center_x", (left + right) / 2).put("center_y", (top + bottom) / 2)
                }
                state.seen[dedupKey] = item
                if (text.isNotBlank() || desc.isNotBlank()) state.textNodes += 1
                if (clickable) state.clickableNodes += 1
                if (editable) state.editableNodes += 1
                if (scrollable) state.scrollableNodes += 1
                out.put(item)
            }
        }
        val children = node.optJSONArray("children") ?: return
        for (i in 0 until children.length()) {
            val child = children.optJSONObject(i) ?: continue
            flattenNode(child, out, state)
            if (state.truncated) return
        }
    }

    private fun isZeroBounds(bounds: JSONObject): Boolean =
        bounds.optInt("left") == 0 && bounds.optInt("top") == 0 &&
            bounds.optInt("right") == 0 && bounds.optInt("bottom") == 0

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
