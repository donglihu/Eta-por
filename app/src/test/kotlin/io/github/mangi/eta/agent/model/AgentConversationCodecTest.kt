package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.runtime.AgentLegacyConversationProjection
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentConversationCodecTest {
    @Test
    fun forwardedArgumentDiagnosticsPreserveInputKindsWithoutLoggingValuesOrPersistingMetadata() {
        val source = JSONObject().put("role", "assistant").put("content", JSONObject.NULL)
        val nested = JSONObject("""{"function":{"name":"fixture-target","arguments":{"value":"fixture-private"}}}""")
        val payloads = listOf(null, JSONObject.NULL, JSONArray().put("fixture-array"), "{}", nested)
        val calls = JSONArray()
        payloads.forEachIndexed { index, payload ->
            val function = JSONObject().put("name", AgentToolGroupCatalog.CALL)
            if (payload != null) function.put("arguments", payload)
            calls.put(JSONObject().put("id", "fixture-$index").put("function", function))
        }
        source.put("tool_calls", calls)
        val parsed = AgentConversationCodec.parseToolCalls(source)
        assertEquals(listOf("missing", "null", "array", "string", "object"), parsed.map { it.forwardedInputKind })
        assertEquals(List(4) { "{}" }, parsed.take(4).map { it.argumentsJson })
        val shape = AgentToolGroupCatalog.forwardArgumentShape(parsed.last())
        assertEquals(
            "input=object envelope=object tool=missing tool_name=missing function=object name=missing arguments=missing " +
                "function_name=string function_arguments=object",
            shape,
        )
        assertFalse(shape.contains("fixture-"))
        val history = AgentConversationCodec.assistantHistoryMessage(source, parsed)
        val durable = AgentConversationCodec.durableMessage(history)
        val replay = AgentConversationCodec.toJsonObject(durable)
        assertFalse(replay.toString().contains("forwardedInputKind"))
        assertFalse(replay.toString().contains("function_arguments"))
        val reparsed = AgentConversationCodec.parseToolCalls(replay)
        assertEquals(parsed.map { it.id }, reparsed.map { it.id })
        assertEquals(parsed.map { it.argumentsJson }, reparsed.map { it.argumentsJson })
        assertEquals(List(5) { "string" }, reparsed.map { it.forwardedInputKind })
    }

    @Test
    fun toolRoundTripPreservesReasoningContentForCompatibleProviders() {
        val assistant = JSONObject()
            .put("role", "assistant")
            .put("content", JSONObject.NULL)
            .put("reasoning_content", "先分析工具参数")
            .put(
                "tool_calls",
                JSONArray().put(
                    JSONObject()
                        .put("id", "call-1")
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", "device_info")
                                .put("arguments", "{}")
                        )
                )
            )

        val durable = AgentConversationCodec.durableMessage(assistant)
        val replayed = AgentConversationCodec.toJsonObject(durable)

        assertEquals("先分析工具参数", replayed.getString("reasoning_content"))
        assertEquals("call-1", replayed.getJSONArray("tool_calls").getJSONObject(0).getString("id"))
    }

    @Test
    fun durableImageObservationNeverPersistsBase64Payload() {
        val message = AgentConversationCodec.durableMessage(
            AgentConversationCodec.userMessage(
                text = "屏幕观察",
                images = listOf(
                    AgentModelClient.ModelImage(
                        reference = "data:image/png;base64,${"A".repeat(20_000)}",
                        mimeType = "image/png",
                        bytes = 15_000,
                    )
                ),
            )
        )

        assertFalse(message.contentJson.contains("base64"))
        assertTrue(message.contentJson.contains("未写入持久会话"))
    }

    @Test
    fun ipcTranscriptHasHardBudgetAndNeverStartsWithOrphanToolResult() {
        val messages = buildList {
            repeat(20) { index ->
                add(
                    AgentModelClient.ConversationMessage(
                        role = "assistant",
                        content = "回答-$index-${"x".repeat(20_000)}",
                    )
                )
                add(
                    AgentModelClient.ConversationMessage(
                        role = "tool",
                        toolCallId = "call-$index",
                        content = "结果-${"y".repeat(20_000)}",
                    )
                )
            }
            add(AgentModelClient.ConversationMessage(role = "assistant", content = "最终答案"))
        }

        val encoded = AgentLegacyConversationProjection.encode(messages, AgentLegacyConversationProjection.DIRECT_CHARS)
        val decoded = AgentConversationCodec.decodeTranscript(encoded)

        assertTrue(encoded.length <= AgentLegacyConversationProjection.DIRECT_CHARS)
        assertTrue(decoded.isNotEmpty())
        assertFalse(decoded.first().role == "tool")
        assertTrue(decoded.first().content.contains("容量上限已压缩"))
        assertTrue(decoded.last().content.contains("最终答案"))
    }

    @Test
    fun conversationCheckpointPreservesEveryMessageBeyondLegacyBudget() {
        val messages = buildList {
            repeat(20) { index ->
                add(
                    AgentModelClient.ConversationMessage(
                        role = "assistant",
                        content = "回答-$index-${"x".repeat(20_000)}",
                    )
                )
            }
            add(AgentModelClient.ConversationMessage(role = "user", content = "继续处理最新任务"))
        }

        val encoded = AgentConversationCodec.encodeConversationCheckpoint(messages)
        val decoded = AgentConversationCodec.decodeTranscript(encoded)

        assertTrue(encoded.length > 96_000)
        assertEquals(messages, decoded)
        assertEquals("继续处理最新任务", decoded.last().content)
    }

    @Test
    fun responsesOutputItemsStayInMemoryAndNeverEnterStableTranscript() {
        val source = JSONObject().put("role", "assistant").put("content", "完成")
        ResponsesEphemeralState.attachOutputItems(
            source,
            JSONArray().put(
                JSONObject()
                    .put("type", "reasoning")
                    .put("encrypted_content", "opaque-secret"),
            ),
        )
        val history = AgentConversationCodec.assistantHistoryMessage(source, emptyList())
        assertTrue(ResponsesEphemeralState.outputItems(history) != null)

        val stable = AgentConversationCodec.durableMessage(history)
        val encoded = AgentConversationCodec.encodeTranscriptForStorage(listOf(stable))
        assertFalse(encoded.contains("opaque-secret"))
        assertFalse(encoded.contains("_eta_responses_output_items"))
    }
}
