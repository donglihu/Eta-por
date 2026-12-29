package io.github.mangi.eta.agent.model

import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * 重复失败熔断（轻量版）：同一工具 + 同一参数 + 同一错误码连续失败达到阈值时，
 * 给模型注入「停止原样重试、换方法」的提示。
 *
 * 只注入提示、不拦截执行、不设轮次上限：模型若有正当理由（如等资源释放）仍可重试，
 * 但每次继续原样失败都会再收到提示且计数递增。成功或换了工具/参数/错误码即重置
 * 连续计数；用户补充指令（新一轮）由 [AgentLoop] 调 [reset] 清零。
 *
 * 参数只存 SHA-256 摘要（键序归一后），不留原文：参数里可能有路径、文本等敏感内容，
 * 熔断只需要「是不是同一份参数」。
 */
internal class AgentToolFailureCircuit(
    private val threshold: Int = DEFAULT_THRESHOLD,
) {
    private var lastKey: String? = null
    private var streak: Int = 0

    fun reset() {
        lastKey = null
        streak = 0
    }

    /**
     * 记录一次工具结果；达到阈值时返回注入提示，否则 null。
     *
     * 失败判定与界面口径一致（见 AgentTraceFormatter.isSuccessResult）：
     * JSON 结果 `ok=false`，或无 `ok` 但带 `code`。无 `code` 的失败
     * （如终端非零退出）统一记为 [CODELESS_FAILURE]，仍按同工具同参数计数。
     * 非 JSON 结果视为成功并重置。
     */
    fun note(toolName: String, argumentsJson: String, resultContent: String): String? {
        val code = failureCode(resultContent)
        if (code == null) {
            reset()
            return null
        }
        val key = toolName + "\u0000" + argumentsDigest(argumentsJson) + "\u0000" + code
        streak = if (key == lastKey) streak + 1 else 1
        lastKey = key
        if (streak < threshold) return null
        return "[重复失败熔断] $toolName 已用相同参数连续 $streak 次以 $code 失败。" +
            "停止原样重试：换一种方法或工具，或先用只读工具核对前置条件（状态、权限、参数取值）再改参数调用；" +
            "仍不行就向用户说明卡点，不要继续循环调用。"
    }

    private fun failureCode(resultContent: String): String? {
        val json = runCatching { JSONObject(resultContent) }.getOrNull() ?: return null
        val code = json.optString("code").takeIf { it.isNotBlank() }
        val failed = if (json.has("ok")) !json.optBoolean("ok", true) else code != null
        return if (failed) code ?: CODELESS_FAILURE else null
    }

    private fun argumentsDigest(argumentsJson: String): String {
        val canonical = runCatching { canonicalValue(JSONObject(argumentsJson)) }
            .getOrElse { argumentsJson.trim() }
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** 键序归一的 JSON 规范形：`{"a":1,"b":2}` 与 `{"b":2,"a":1}` 视为同一份参数。 */
    private fun canonicalValue(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().toList().sorted()
            .joinToString(",", "{", "}") { key ->
                JSONObject.quote(key) + ":" + canonicalValue(value.opt(key))
            }
        is JSONArray -> (0 until value.length())
            .joinToString(",", "[", "]") { index -> canonicalValue(value.opt(index)) }
        is String -> JSONObject.quote(value)
        is Number, is Boolean -> value.toString()
        else -> JSONObject.quote(value.toString())
    }

    companion object {
        const val DEFAULT_THRESHOLD = 3
        const val CODELESS_FAILURE = "TOOL_FAILED"
    }
}
