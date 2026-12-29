package io.github.mangi.eta.ui.app

/**
 * 运行错误码 → 中文提示。
 *
 * 只翻"给人看的那一层"：错误码仍旧原样写进自留日志和工具结果，模型与内部逻辑照旧按码判断，
 * 界面上只出中文。所以这里**只**处理会话级失败文案，不碰 INVALID_ARGUMENT、ROOT_REQUIRED 这类
 * 工具层稳定标识。
 *
 * 规则：
 * 1. 空 → 用调用方给的兜底文案；
 * 2. 认识的码（含 `HTTP_<状态码>` 前缀）→ 对应中文；
 * 3. 码形合法（`^[A-Z][A-Z0-9_]{2,60}$`）但不认识 → "运行出错，请重试。（代码：XXX）"；
 * 4. 含汉字的策划文案 → 原样返回，但限长且拦截路径/URL 形状（异常原文常带这两样）；
 * 5. 其余（英文句子、脏字符串）→ 兜底文案，原文不直达界面。
 */
internal object AgentErrorText {

    const val DEFAULT_FAILURE = "运行出错，请重试。"

    /** 含汉字文案的展示上限：策划文案远短于此，超长基本是异常原文。 */
    private const val MAX_CHINESE_CHARS = 240

    private val CODE_SHAPE = Regex("^[A-Z][A-Z0-9_]{2,60}$")
    private val HTTP_CODE = Regex("^HTTP_(\\d{3})$")

    /** 路径/URL 形状：`scheme://`、`/a/b` 式绝对路径、Windows 盘符路径。 */
    private val PATH_OR_URL_SHAPE = Regex(
        "://|/[A-Za-z0-9_.-]+/|[A-Za-z]:\\\\",
    )

    fun toChinese(raw: String?, fallback: String = DEFAULT_FAILURE): String {
        val text = raw?.trim().orEmpty()
        if (text.isBlank()) return fallback
        known[text.uppercase()]?.let { return it }
        HTTP_CODE.matchEntire(text.uppercase())?.let { match ->
            return "模型服务返回错误（HTTP ${match.groupValues[1]}），请检查网络或模型配置后重试。"
        }
        val upper = text.uppercase()
        if (CODE_SHAPE.matches(upper)) {
            return if (upper.startsWith("MODEL_") || upper.startsWith("PROVIDER_")) {
                "模型请求失败，请检查网络或模型配置后重试。（代码：$upper）"
            } else {
                "运行出错，请重试。（代码：$upper）"
            }
        }
        if (text.any { char -> char in '\u4e00'..'\u9fff' }) {
            return if (text.length <= MAX_CHINESE_CHARS && !PATH_OR_URL_SHAPE.containsMatchIn(text)) {
                text
            } else {
                fallback
            }
        }
        return fallback
    }

    private val known = mapOf(
        "RUNTIME_CONCURRENCY_LIMIT" to
            "同时运行的会话已达上限，本条没有执行；等有会话跑完会自动开始，也可以点「继续」重试。",
        "RUN_REJECTED" to "本条没有执行，请稍后重试。",
        "AUTOMATION_RUNTIME_BUSY" to "已有会话在运行，这条自动任务这次没有执行，稍后会自动重试。",
        "AUTOMATION_RUNTIME_UNAVAILABLE" to "运行时还没准备好，这条自动任务没有执行，稍后会自动重试。",
        "RUNTIME_BUSY" to "运行时正忙，本条没有执行，请稍后重试。",
        "RUN_FAILED" to "运行失败，请重试。",
        "CANCELLED" to "已停止。",
        "CANCELED" to "已停止。",
        "TASK_CANCELLED" to "已停止。",
        "AGENT RUN CANCELLED" to "已停止。",
        "AGENT RUN STOPPED" to "已停止。",
        "RUN_STOPPED" to "已停止。",
        "SERVICE_TIMEOUT" to "等待服务响应超时，请重试。",
        "RUNTIME_TIMEOUT" to "运行超时，请重试。",
        // 以下与 AgentModelFailure 实际产出的码对齐（旧表 MODEL_HTTP_ERROR /
        // MODEL_AUTH_FAILED / CONTEXT_LIMIT_EXCEEDED 等从未被产出，已移除）。
        "PROVIDER_AUTH_FAILED" to "模型服务鉴权失败，请检查 API Key 配置。",
        "PROVIDER_STREAM_ERROR" to "模型服务返回错误，请检查网络或模型配置后重试。",
        "CONTEXT_OVERFLOW" to "上下文超出模型上限，请调低工具档或新开会话后重试。",
        "MODEL_TIMEOUT" to "模型响应超时，请重试。",
        "MODEL_TLS_FAILED" to "模型连接 TLS 握手失败，请检查系统时间与代理/网关配置。",
        "MODEL_PROTOCOL_ERROR" to "模型接口协议层错误，请检查接口地址、代理与中转网关。",
        "MODEL_CONNECTION_FAILED" to "模型连接中断或暂时无法建立，请检查网络与服务商状态。",
        "MODEL_UNEXPECTED" to "模型请求发生未分类异常，请重试；若再次出现请导出诊断日志。",
        "STREAM_INCOMPLETE" to "模型响应中途中断，请重试。",
        "NETWORK_UNAVAILABLE" to "当前没有网络，请连上网后重试。",
        "STORAGE_FULL" to "存储空间不足，请清理后重试。",
    )
}
