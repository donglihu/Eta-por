package io.github.mangi.eta.core

/**
 * 崩溃记录内置查看：把 [CrashRecorder] 落盘的现场解析成可直接在诊断页看的摘要。
 *
 * 只取头部字段（时间/异常/信息等）与调用栈前段，**不带日志尾部**——logcat 尾部体积大、
 * 又最容易夹带请求头与令牌，内置查看和复制都不需要它；要整份现场仍走分享/诊断包。
 * 所有展示文本先过 [redact]：异常信息里可能拼进 URL、请求头或密钥形状的字符串，
 * 复制出去之前必须脱敏。纯逻辑、无 Android 依赖，可单测。
 */
internal object CrashRecordView {

    /** 调用栈摘要最多保留的行数与字符数，超出标 [Detail.stackTruncated]。 */
    const val MAX_STACK_LINES = 40
    const val MAX_STACK_CHARS = 6_000

    /** 异常信息单行上限，避免一条超长 message 撑爆弹窗与剪贴板。 */
    const val MAX_MESSAGE_CHARS = 500

    private const val STACK_MARKER = "=== 调用栈 ==="
    private const val LOG_TAIL_MARKER = "=== 日志尾部 ==="
    private const val HIDDEN = "<已隐藏>"

    data class Detail(
        val time: String?,
        val exceptionType: String?,
        val message: String?,
        /** 头部其余字段（线程/版本/Android/机型/进程），已脱敏，保持文件内顺序。 */
        val metaLines: List<String>,
        val stackSummary: String,
        val stackTruncated: Boolean,
    )

    /** 解析一份崩溃记录全文；旧格式/无标记时退化为「前若干行脱敏摘要」。 */
    fun parse(raw: String): Detail {
        val withoutTail = raw.substringBefore(LOG_TAIL_MARKER)
        val header = withoutTail.substringBefore(STACK_MARKER)
        val stackRaw = if (withoutTail.contains(STACK_MARKER)) {
            withoutTail.substringAfter(STACK_MARKER)
        } else {
            ""
        }
        var time: String? = null
        var exceptionType: String? = null
        var message: String? = null
        val meta = mutableListOf<String>()
        header.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach
            val separator = trimmed.indexOfFirst { it == '：' || it == ':' }
            val label = if (separator > 0) trimmed.substring(0, separator).trim() else ""
            val value = if (separator > 0) trimmed.substring(separator + 1).trim() else ""
            when (label) {
                "时间" -> time = value.ifBlank { null }
                "异常" -> exceptionType = value.ifBlank { null }
                "信息" -> message = value.ifBlank { null }
                else -> meta += trimmed
            }
        }
        // 无调用栈标记的旧记录：整份（已去掉日志尾部）前段当摘要，头部字段仍尽量解析。
        val stackSource = stackRaw.ifBlank { if (exceptionType == null) withoutTail else "" }
        val (stackSummary, truncated) = capStack(redact(stackSource.trim()))
        return Detail(
            time = time?.let(::redact),
            exceptionType = exceptionType?.let(::redact),
            message = message?.let { redact(it).take(MAX_MESSAGE_CHARS) },
            metaLines = meta.map(::redact),
            stackSummary = stackSummary,
            stackTruncated = truncated,
        )
    }

    /** 列表行用的异常简名（如 `NullPointerException`）；解析不到返回 null。只需文件头部文本。 */
    fun exceptionLabel(headText: String): String? =
        parse(headText).exceptionType
            ?.substringAfterLast('.')
            ?.takeIf { it.isNotBlank() }

    private fun capStack(text: String): Pair<String, Boolean> {
        if (text.isEmpty()) return "" to false
        val lines = text.lines()
        var truncated = lines.size > MAX_STACK_LINES
        var capped = lines.take(MAX_STACK_LINES).joinToString("\n")
        if (capped.length > MAX_STACK_CHARS) {
            capped = capped.take(MAX_STACK_CHARS)
            truncated = true
        }
        return capped to truncated
    }

    /**
     * 最小脱敏：请求头、Bearer、敏感键赋值（含 JSON 与 URL 参数）与常见密钥形状。
     * 规则与运行轨迹的展示脱敏（AgentTraceFormatter）同口径，但那份是命令专用的私有实现，
     * 这里独立一份面向崩溃文本，避免诊断页反向依赖模型轨迹模块。
     */
    fun redact(text: String): String = text
        .replace(SENSITIVE_HEADER) { match -> "${match.groupValues[1]}${match.groupValues[2]}$HIDDEN" }
        .replace(BEARER_TOKEN) { match -> "${match.groupValues[1]}$HIDDEN" }
        .replace(SENSITIVE_ASSIGNMENT) { match -> "${match.groupValues[1]}${match.groupValues[2]}$HIDDEN" }
        .replace(URL_SENSITIVE_PARAM) { match -> "${match.groupValues[1]}$HIDDEN" }
        .replace(KEY_SHAPE, HIDDEN)

    /** Authorization / X-Api-Key 等请求头整行值。 */
    private val SENSITIVE_HEADER = Regex(
        """(?i)\b(Authorization|Proxy-Authorization|X-Api-Key|Api-Key)(\s*:\s*)(?:(?:Bearer|Basic)\s+)?[^\s\r\n]+""",
    )

    /** Bearer <token>（请求头规则没覆盖到的裸出现）。 */
    private val BEARER_TOKEN = Regex("""(?i)\b(Bearer\s+)[A-Za-z0-9._~+/=-]{8,}""")

    /** api_key=… / "token": "…" / password: … 等敏感键赋值，保留键名与分隔符。 */
    private val SENSITIVE_ASSIGNMENT = Regex(
        """(?i)("[A-Z0-9_-]*(?:API[_-]?KEY|ACCESS[_-]?TOKEN|AUTH[_-]?TOKEN|REFRESH[_-]?TOKEN|TOKEN|PASSWORD|PASSWD|SECRET|CREDENTIAL)[A-Z0-9_-]*"|[A-Z0-9_-]*(?:API[_-]?KEY|ACCESS[_-]?TOKEN|AUTH[_-]?TOKEN|REFRESH[_-]?TOKEN|TOKEN|PASSWORD|PASSWD|SECRET|CREDENTIAL)[A-Z0-9_-]*)(\s*[:=]\s*)(?:"[^"]*"|'[^']*'|[^\s;&|,}\]]+)""",
    )

    /** URL 查询串里的敏感参数值（?token=…&key=…）。 */
    private val URL_SENSITIVE_PARAM = Regex(
        """(?i)([?&](?:api[_-]?key|access[_-]?token|auth[_-]?token|token|password|secret|key|sign|signature)=)[^&\s"']+""",
    )

    /** 常见密钥形状：sk-…、GitHub token、AWS access key、JWT。 */
    private val KEY_SHAPE = Regex(
        """\b(?:sk-(?:proj-)?[A-Za-z0-9_-]{16,}|gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|AKIA[A-Z0-9]{16}|eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{6,})\b""",
    )
}
