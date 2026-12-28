package io.github.mangi.eta.agent.runtime

import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.data.model.ReasoningEffort
import org.json.JSONObject

/**
 * Generic handoff payload for runs initiated outside the first-party Agent UI.
 *
 * Entry adapters may include their own opaque adapter payload, but the core UI
 * only reads the archive fields below. This keeps app-specific adapter details
 * out of the Agent conversation model.
 */
internal data class AgentExternalArchivePayload(
    val userText: String,
    val conversationKey: String,
    val title: String,
    val thinkingEnabled: Boolean? = null,
    val reasoningEffort: ReasoningEffort? = null,
    val adapterPayload: JSONObject = JSONObject(),
    val agentInitiated: Boolean = false,
    val originSummary: String? = null,
    val briefSlug: String? = null,
    val dispatchId: String? = null,
    val pendingActionJson: String? = null,
) {
    fun hasArchivableOutput(
        assistantContent: String,
        transcript: List<AgentModelClient.ConversationMessage>,
    ): Boolean {
        if (!agentInitiated || userText.isNotBlank()) return true
        if (assistantContent.isNotBlank()) return true
        return transcript.any { message ->
            message.content.isNotBlank() ||
                message.contentJson.isNotBlank() ||
                message.toolCallsJson.isNotBlank()
        }
    }

    fun toJson(): String =
        JSONObject()
            .put("type", TYPE)
            .put("version", VERSION)
            .put("userText", userText)
            .put("conversationKey", conversationKey)
            .put("title", title)
            .also { json ->
                (thinkingEnabled ?: reasoningEffort?.enablesReasoning)
                    ?.let { json.put("thinkingEnabled", it) }
                reasoningEffort?.let { json.put("reasoningEffort", it.wireValue) }
                if (adapterPayload.length() > 0) {
                    json.put("adapterPayload", adapterPayload)
                }
                if (agentInitiated) {
                    json.put("agentInitiated", true)
                }
                originSummary?.takeIf { it.isNotBlank() }?.let { json.put("originSummary", it) }
                briefSlug?.takeIf { it.isNotBlank() }?.let { json.put("briefSlug", it) }
                dispatchId?.takeIf { it.isNotBlank() }?.let { json.put("dispatchId", it) }
                pendingActionJson?.takeIf { it.isNotBlank() }?.let { json.put("pendingActionJson", it) }
            }
            .toString()

    companion object {
        private const val TYPE = "external_archive"
        private const val VERSION = 1

        private fun JSONObject.optNonBlankString(key: String): String? {
            if (!has(key) || isNull(key)) return null
            return optString(key).takeIf { it.isNotBlank() }
        }

        fun conversationId(source: String, conversationKey: String): String {
            val prefix = if (source == AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE) "assistant-" else "archive-"
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest("$source:$conversationKey".toByteArray(Charsets.UTF_8))
                .take(12).joinToString("") { "%02x".format(it) }
            return prefix + digest
        }

        fun from(raw: String): AgentExternalArchivePayload? =
            runCatching {
                val json = JSONObject(raw)
                if (json.optString("type") != TYPE) return null
                AgentExternalArchivePayload(
                    userText = json.optString("userText"),
                    conversationKey = json.optString("conversationKey"),
                    title = json.optString("title"),
                    thinkingEnabled = if (json.has("thinkingEnabled") && !json.isNull("thinkingEnabled")) {
                        json.optBoolean("thinkingEnabled")
                    } else {
                        null
                    },
                    reasoningEffort = if (json.has("reasoningEffort") && !json.isNull("reasoningEffort")) {
                        ReasoningEffort.fromWireValue(json.optString("reasoningEffort"))
                            ?: ReasoningEffort.DEFAULT
                    } else {
                        null
                    },
                    adapterPayload = json.optJSONObject("adapterPayload") ?: JSONObject(),
                    agentInitiated = json.optBoolean("agentInitiated", false),
                    originSummary = json.optNonBlankString("originSummary"),
                    briefSlug = json.optNonBlankString("briefSlug"),
                    dispatchId = json.optNonBlankString("dispatchId"),
                    pendingActionJson = json.optNonBlankString("pendingActionJson"),
                )
            }.getOrNull()?.takeIf { payload ->
                payload.conversationKey.isNotBlank() &&
                    (payload.agentInitiated || payload.userText.isNotBlank())
            }
    }
}
