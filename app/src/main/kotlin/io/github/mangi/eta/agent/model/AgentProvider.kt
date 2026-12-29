package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.data.provider.ProviderConnectionProfile
import org.json.JSONArray
import org.json.JSONObject

internal interface AgentProviderClient {
    val id: String
    val capabilities: ProviderCapabilities

    fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit = {}
    ): ProviderResponse
}

internal data class ProviderCapabilities(
    val endpoint: EndpointKind,
    val streamingText: Boolean,
    val streamingToolCalls: Boolean,
    val imageInput: Boolean,
    val toolResultImages: Boolean,
    val strictTools: Boolean,
    val parallelToolCalls: Boolean
)

internal enum class EndpointKind {
    CHAT_COMPLETIONS,
    RESPONSES,
    ANTHROPIC_MESSAGES,
    GEMINI_INTERACTIONS,
}

internal enum class ProviderRequestPurpose {
    CHAT, COMPACTION, REPLY_REWRITE, TRANSCRIPT_REFINE, TITLE_GENERATION, TOOL_REVIEW;

    val allowsTools: Boolean get() = this == CHAT
}

internal data class ProviderRequest(
    val config: AgentModelClient.ModelConfig,
    val messages: JSONArray,
    val tools: JSONArray,
    val sessionId: String = java.util.UUID.randomUUID().toString(),
    val purpose: ProviderRequestPurpose = ProviderRequestPurpose.CHAT,
) {
    val effectiveConfig: AgentModelClient.ModelConfig get() {
        val connected = ProviderConnectionProfile.forAuthMode(config.authMode)?.let { profile ->
            config.copy(
                baseUrl = profile.baseUrl,
                providerType = profile.providerType,
                providerSourceType = profile.sourceType,
                openAiEndpointMode = profile.endpointMode,
                apiKey = "",
            )
        } ?: config
        return if (!purpose.allowsTools && purpose != ProviderRequestPurpose.COMPACTION) {
            connected.copy(hostedWebSearchEnabled = false, extraBodyJson = "", customBody = emptyList())
        } else connected
    }
    val effectiveTools: JSONArray get() =
        if (purpose.allowsTools || purpose == ProviderRequestPurpose.COMPACTION) tools else JSONArray()
}

internal data class ProviderResponse(
    val assistantMessage: JSONObject
) {
    /**
     * 终止原因的唯一归一层：部分兼容端点带完整工具调用却报 stop / 空 / 未知原因
     * （含 Responses 的 incomplete），此时以可解析的调用为准归一为 [AssistantStopReason.TOOL_USE]，
     * 否则完整调用会被 Loop 当意外调用整批拒绝。OUTPUT_LIMIT / CONTENT_FILTER 表示参数可能
     * 被截断或回复被拦截，永不归一，仍由 Loop 拒绝执行。
     */
    val stopReason: AssistantStopReason
        get() {
            val wire = AssistantStopReason.fromWireValue(assistantMessage.optString("finish_reason"))
            return if (
                (wire == AssistantStopReason.END_TURN || wire == AssistantStopReason.UNKNOWN) &&
                assistantMessage.hasCompleteParseableToolCalls()
            ) {
                AssistantStopReason.TOOL_USE
            } else {
                wire
            }
        }
}

/**
 * 每个调用都须有非空函数名，且 arguments 为 JSON object（或可解析为 object 的字符串；
 * 缺失/空白按下游约定视为 `{}`，再由参数校验回灌缺失的必填项）。任一调用不完整则整批不归一。
 */
private fun JSONObject.hasCompleteParseableToolCalls(): Boolean {
    val calls = optJSONArray("tool_calls") ?: return false
    if (calls.length() == 0) return false
    for (index in 0 until calls.length()) {
        val function = calls.optJSONObject(index)?.optJSONObject("function") ?: return false
        if ((function.opt("name") as? String).isNullOrBlank()) return false
        val complete = when (val arguments = function.opt("arguments")) {
            null, JSONObject.NULL -> true
            is JSONObject -> true
            is String -> arguments.isBlank() || runCatching { JSONObject(arguments) }.isSuccess
            else -> false
        }
        if (!complete) return false
    }
    return true
}

internal enum class AssistantStopReason {
    END_TURN,
    TOOL_USE,
    OUTPUT_LIMIT,
    CONTENT_FILTER,
    UNKNOWN;

    companion object {
        fun fromWireValue(value: String?): AssistantStopReason =
            when (value?.trim()?.lowercase()) {
                "stop", "end_turn" -> END_TURN
                "tool_calls", "tool_use" -> TOOL_USE
                "length", "max_tokens" -> OUTPUT_LIMIT
                "content_filter", "refusal" -> CONTENT_FILTER
                else -> UNKNOWN
            }
    }
}

internal enum class AssistantBlockKind {
    TEXT,
    THINKING,
    TOOL_CALL,
}

internal sealed interface ProviderEvent {
    data object RequestStarted : ProviderEvent

    data class ResponseHeaders(
        val httpCode: Int
    ) : ProviderEvent

    data class BlockStart(
        val kind: AssistantBlockKind,
        val index: Int,
        val blockId: String? = null,
        val name: String? = null,
    ) : ProviderEvent

    data class BlockDelta(
        val kind: AssistantBlockKind,
        val index: Int,
        val delta: String,
    ) : ProviderEvent

    data class BlockEnd(
        val kind: AssistantBlockKind,
        val index: Int,
        val blockId: String? = null,
        val name: String? = null,
        val content: String = "",
        val replaceContent: Boolean = false,
    ) : ProviderEvent

    data class Usage(
        val usage: AgentTokenUsage,
        val contextInputTokens: Int? = usage.inputTokens,
    ) : ProviderEvent

    data class HostedToolStarted(
        val id: String,
        val name: String,
    ) : ProviderEvent

    data class HostedToolFinished(
        val id: String,
        val name: String,
        val success: Boolean,
    ) : ProviderEvent

    data class SearchSuggestions(
        val index: Int,
        val html: String,
    ) : ProviderEvent

    data class Completed(
        val reason: String?
    ) : ProviderEvent
}
