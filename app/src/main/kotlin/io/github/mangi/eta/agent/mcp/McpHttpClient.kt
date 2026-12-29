package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.agent.model.AgentHttpClient
import io.github.mangi.eta.data.model.McpDiscoveryTruncation
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicLong
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject

internal class McpHttpClient(
    private val server: McpServerSetting,
    bearerToken: String?,
    /** 用户配置的自定义请求头（Authorization: Basic、API-Key 之类），在 Bearer 之前写入。 */
    private val customHeaders: Map<String, String> = emptyMap(),
    /** OAuth 运行时 401 的单飞刷新回调：入参是被拒的令牌，返回新令牌；null 表示放弃重试。 */
    private val onUnauthorizedRefresh: ((rejectedToken: String) -> String?)? = null,
) : AutoCloseable {
    data class Discovery(
        val protocolVersion: String,
        val tools: List<McpToolDefinition>,
        val cacheTtlMs: Long?,
        val truncation: McpDiscoveryTruncation? = null,
        /** 被去重丢弃的工具名（重名保留首个；空名记为 ""），供上层记录而非静默消失。 */
        val droppedToolNames: List<String> = emptyList(),
    )

    private data class ToolList(
        val tools: List<McpToolDefinition>,
        val cacheTtlMs: Long?,
        val truncation: McpDiscoveryTruncation? = null,
        val droppedToolNames: List<String> = emptyList(),
    )

    private data class WireResponse(
        val json: JSONObject?,
        val sessionId: String?,
    )

    private val endpoint = validateMcpEndpoint(server.url)
    private val requestIds = AtomicLong(1)
    private val toolHeadersByName = mutableMapOf<String, McpToolHeaders>()
    private val lifecycleLock = Any()
    @Volatile
    private var currentToken: String? = bearerToken
    private var activeCall: Call? = null
    private var closed = false
    @Volatile
    private var negotiatedVersion: String? = null
    @Volatile
    private var legacySessionId: String? = null

    fun discoverTools(): Discovery {
        val requestedMode = server.protocolMode
        if (requestedMode == McpProtocolMode.LEGACY) return discoverLegacy()
        if (requestedMode == McpProtocolMode.LATEST) return discoverLatest()
        return try {
            discoverLatest()
        } catch (failure: McpProtocolCompatibilityException) {
            discoverLegacy()
        }
    }

    fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject {
        val version = negotiatedVersion ?: when (
            server.lastProtocolVersion ?: server.protocolMode
        ) {
            in SUPPORTED_LEGACY_PROTOCOL_VERSIONS -> initializeLegacy()
            else -> McpProtocolMode.LATEST.also { negotiatedVersion = it }
        }
        val parameterHeaders = if (version == McpProtocolMode.LATEST) {
            toolHeadersByName.getOrPut(tool.name) {
                McpToolHeaders.fromSchema(JSONObject(tool.inputSchemaJson))
            }.extract(arguments)
        } else {
            emptyMap()
        }
        fun invoke(sessionId: String?): JSONObject = unwrapResult(
            requireNotNull(
                request(
                    method = "tools/call",
                    name = tool.name,
                    params = JSONObject()
                        .put("name", tool.name)
                        .put("arguments", arguments),
                    protocolVersion = version,
                    sessionId = sessionId,
                    additionalHeaders = parameterHeaders,
                ).json,
            ) { "MCP 工具返回为空" },
        )
        return if (version in SUPPORTED_LEGACY_PROTOCOL_VERSIONS) {
            withLegacySessionRetry(::invoke)
        } else {
            invoke(sessionId = null)
        }
    }

    override fun close() {
        val call: Call?
        val sessionId: String?
        val protocolVersion: String?
        synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            call = activeCall
            activeCall = null
            sessionId = legacySessionId
            legacySessionId = null
            protocolVersion = negotiatedVersion
        }
        call?.cancel()
        if (sessionId != null && protocolVersion in SUPPORTED_LEGACY_PROTOCOL_VERSIONS) {
            releaseLegacySession(sessionId, requireNotNull(protocolVersion))
        }
    }

    private fun discoverLatest(): Discovery {
        negotiatedVersion = McpProtocolMode.LATEST
        return try {
            val listed = listTools(McpProtocolMode.LATEST, sessionId = null)
            Discovery(McpProtocolMode.LATEST, listed.tools, listed.cacheTtlMs, listed.truncation, listed.droppedToolNames)
        } catch (failure: McpHttpStatusException) {
            if (
                failure.code in setOf(400, 404, 405) &&
                failure.jsonRpcCode !in MODERN_JSON_RPC_ERRORS
            ) {
                throw McpProtocolCompatibilityException(failure)
            }
            throw failure
        } catch (failure: McpJsonRpcException) {
            if (failure.code == -32600) {
                throw McpProtocolCompatibilityException(failure)
            }
            throw failure
        }
    }

    private fun discoverLegacy(): Discovery {
        val listed = withLegacySessionRetry { sessionId ->
            listTools(requireNotNull(negotiatedVersion), sessionId)
        }
        return Discovery(
            protocolVersion = requireNotNull(negotiatedVersion),
            tools = listed.tools,
            cacheTtlMs = null,
            truncation = listed.truncation,
            droppedToolNames = listed.droppedToolNames,
        )
    }

    private fun <T> withLegacySessionRetry(block: (String?) -> T): T {
        initializeLegacy()
        val sessionId = legacySessionId
        return try {
            block(sessionId)
        } catch (failure: McpHttpStatusException) {
            if (sessionId == null || failure.code != 404) throw failure
            legacySessionId = null
            negotiatedVersion = null
            initializeLegacy()
            block(legacySessionId)
        }
    }

    private fun initializeLegacy(): String {
        val currentVersion = negotiatedVersion
        if (currentVersion in SUPPORTED_LEGACY_PROTOCOL_VERSIONS && legacySessionId != null) {
            return requireNotNull(currentVersion)
        }
        val initialized = request(
            method = "initialize",
            params = JSONObject()
                .put("protocolVersion", McpProtocolMode.LEGACY)
                .put("capabilities", JSONObject())
                .put(
                    "clientInfo",
                    JSONObject().put("name", "Eta").put("version", CLIENT_VERSION),
                ),
            protocolVersion = McpProtocolMode.LEGACY,
            sessionId = null,
        )
        val initializeResult = unwrapResult(
            requireNotNull(initialized.json) { "MCP initialize 返回为空" }
        )
        val protocolVersion = initializeResult.optString("protocolVersion")
        require(protocolVersion in SUPPORTED_LEGACY_PROTOCOL_VERSIONS) {
            "MCP 服务器返回了不支持的协议版本"
        }
        val newSessionId = initialized.sessionId
        val accepted = synchronized(lifecycleLock) {
            if (closed) {
                false
            } else {
                legacySessionId = newSessionId
                true
            }
        }
        if (!accepted) {
            newSessionId?.let { releaseLegacySession(it, protocolVersion) }
            error("MCP 客户端已关闭")
        }
        notification(
            method = "notifications/initialized",
            protocolVersion = protocolVersion,
            sessionId = legacySessionId,
        )
        negotiatedVersion = protocolVersion
        return protocolVersion
    }

    private fun listTools(protocolVersion: String, sessionId: String?): ToolList {
        val tools = mutableListOf<McpToolDefinition>()
        // 重名/空名去重：同名保留首个（模型名由 serverId+工具名派生，重名会互相覆盖、
        // 调用可能改投到后一个定义）；丢弃名单随 Discovery 上报记录，不静默消失。
        val seenToolNames = hashSetOf<String>()
        val droppedToolNames = mutableListOf<String>()
        val seenCursors = hashSetOf<String>()
        var cursor: String? = null
        var cacheTtlMs: Long? = null
        var catalogChars = 0
        repeat(MAX_LIST_PAGES) {
            val params = JSONObject()
            cursor?.let { params.put("cursor", it) }
            val response = request(
                method = "tools/list",
                params = params,
                protocolVersion = protocolVersion,
                sessionId = sessionId,
            ).json ?: error("MCP tools/list 返回为空")
            val result = unwrapResult(response)
            if (protocolVersion == McpProtocolMode.LATEST) {
                // 旧服务可能忽略现代协议元数据并仍以 200 返回，
                // 此时需要改走 initialize 协商。
                if (!result.has("resultType") || result.isNull("resultType")) {
                    throw McpProtocolCompatibilityException(
                        IOException("MCP tools/list 返回了旧协议结果")
                    )
                }
                require(result.optString("resultType") == "complete") {
                    "MCP tools/list 返回了不支持的结果类型"
                }
                val pageTtl = result.nullableLong("ttlMs")?.coerceAtLeast(0L) ?: 0L
                cacheTtlMs = cacheTtlMs?.let { minOf(it, pageTtl) } ?: pageTtl
            }
            val page = result.optJSONArray("tools") ?: JSONArray()
            for (index in 0 until page.length()) {
                val rawTool = page.optJSONObject(index) ?: continue
                if (tools.size >= MAX_DISCOVERED_TOOLS) {
                    return ToolList(tools, cacheTtlMs, McpDiscoveryTruncation.TOOL_LIMIT, droppedToolNames)
                }
                val parsed = parseTool(rawTool)
                if (parsed.name.isBlank() || !seenToolNames.add(parsed.name)) {
                    droppedToolNames += parsed.name
                    continue
                }
                val estimatedChars = estimatedToolChars(parsed)
                if (tools.isNotEmpty() && catalogChars + estimatedChars > MAX_CATALOG_CHARS) {
                    return ToolList(tools, cacheTtlMs, McpDiscoveryTruncation.SIZE_LIMIT, droppedToolNames)
                }
                tools += parsed
                catalogChars += estimatedChars
            }
            // MCP 规范要求将游标视为不透明字符串：空字符串也是合法游标，仅缺失或 null 表示结束。
            val nextCursor = if (result.has("nextCursor") && !result.isNull("nextCursor")) {
                result.optString("nextCursor")
            } else {
                null
            } ?: return ToolList(tools, cacheTtlMs, droppedToolNames = droppedToolNames)
            if (!seenCursors.add(nextCursor)) {
                return ToolList(tools, cacheTtlMs, McpDiscoveryTruncation.CURSOR_LOOP, droppedToolNames)
            }
            cursor = nextCursor
        }
        return ToolList(tools, cacheTtlMs, McpDiscoveryTruncation.PAGE_LIMIT, droppedToolNames)
    }

    private fun estimatedToolChars(tool: McpToolDefinition): Int =
        tool.name.length + tool.title.length + tool.description.length + tool.inputSchemaJson.length + 128

    private fun parseTool(source: JSONObject): McpToolDefinition {
        val name = source.optString("name").trim()
        val schema = source.optJSONObject("inputSchema")
        val annotations = source.optJSONObject("annotations")
        return McpToolDefinition(
            name = name,
            title = source.optString("title").ifBlank {
                annotations?.optString("title").orEmpty()
            }.take(MAX_TITLE_CHARS),
            description = source.optString("description").take(MAX_DESCRIPTION_CHARS),
            inputSchemaJson = (schema ?: JSONObject()).toString(),
            readOnlyHint = annotations?.nullableBoolean("readOnlyHint"),
            destructiveHint = annotations?.nullableBoolean("destructiveHint"),
            idempotentHint = annotations?.nullableBoolean("idempotentHint"),
            openWorldHint = annotations?.nullableBoolean("openWorldHint"),
        )
    }

    /**
     * JSON-RPC 调用入口：OAuth 令牌在运行中被服务端判 401 时，走一次单飞刷新并重试。
     * 重试只做一次，避免死循环；刷新失败则把原始 401 抛回去，让上层按「需重新授权」提示。
     */
    private fun request(
        method: String,
        params: JSONObject,
        protocolVersion: String,
        sessionId: String?,
        name: String? = null,
        additionalHeaders: Map<String, String> = emptyMap(),
    ): WireResponse {
        val sentToken = currentToken
        return try {
            requestOnce(method, params, protocolVersion, sessionId, name, additionalHeaders)
        } catch (failure: McpHttpStatusException) {
            if (failure.code != 401 || onUnauthorizedRefresh == null) throw failure
            val refreshed = onUnauthorizedRefresh.invoke(sentToken.orEmpty())
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?: throw failure
            currentToken = refreshed
            requestOnce(method, params, protocolVersion, sessionId, name, additionalHeaders)
        }
    }

    private fun requestOnce(
        method: String,
        params: JSONObject,
        protocolVersion: String,
        sessionId: String?,
        name: String? = null,
        additionalHeaders: Map<String, String> = emptyMap(),
    ): WireResponse {
        val id = requestIds.getAndIncrement()
        val decoratedParams = JSONObject(params.toString())
        if (protocolVersion == McpProtocolMode.LATEST) {
            decoratedParams.put(
                "_meta",
                (decoratedParams.optJSONObject("_meta") ?: JSONObject())
                    .put("io.modelcontextprotocol/protocolVersion", protocolVersion)
                    .put(
                        "io.modelcontextprotocol/clientInfo",
                        JSONObject().put("name", "Eta").put("version", CLIENT_VERSION),
                    )
                    .put("io.modelcontextprotocol/clientCapabilities", JSONObject()),
            )
        }
        val body = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", method)
            .put("params", decoratedParams)
        val httpRequest = Request.Builder()
            .url(endpoint)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json, text/event-stream")
            .header(HEADER_PROTOCOL_VERSION, protocolVersion)
            .header(HEADER_METHOD, method)
            .apply {
                name?.let {
                    header(
                        HEADER_NAME,
                        if (protocolVersion == McpProtocolMode.LATEST) {
                            encodeMcpHeaderValue(it)
                        } else {
                            it
                        },
                    )
                }
                sessionId?.let { header(HEADER_SESSION_ID, it) }
                additionalHeaders.forEach { (headerName, headerValue) ->
                    header(headerName, headerValue)
                }
            }
            .applyAuthorization()
            .build()
        return execute(httpRequest, expectsBody = true, expectedId = id)
    }

    private fun notification(
        method: String,
        protocolVersion: String,
        sessionId: String?,
    ) {
        val body = JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", method)
            .put("params", JSONObject())
        val httpRequest = Request.Builder()
            .url(endpoint)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json, text/event-stream")
            .header(HEADER_PROTOCOL_VERSION, protocolVersion)
            .header(HEADER_METHOD, method)
            .apply { sessionId?.let { header(HEADER_SESSION_ID, it) } }
            .applyAuthorization()
            .build()
        execute(httpRequest, expectsBody = false, expectedId = null)
    }

    private fun execute(
        request: Request,
        expectsBody: Boolean,
        expectedId: Long?,
    ): WireResponse {
        // mcpClient 带 callTimeout：到点由 OkHttp 主动 cancel，阻塞中的 execute 也会被打断，
        // activeCall 因此一定能在 finally 里释放，不会把后续请求永久堵死。
        val client = AgentHttpClient.mcpClient
        val call = client.newCall(request)
        synchronized(lifecycleLock) {
            check(!closed) { "MCP 客户端已关闭" }
            // 用专用异常而不是 IllegalStateException：上层才能把「暂时忙」与「真的坏了」分开报。
            if (activeCall != null) throw McpBusyException("MCP 客户端正在执行其他请求")
            activeCall = call
        }
        try {
            call.execute().use { response ->
                val sessionId = response.header(HEADER_SESSION_ID)
                if (response.isSuccessful && !expectsBody) return WireResponse(null, sessionId)
                val json = if (response.isSuccessful) {
                    response.readWireJson(expectedId)
                } else {
                    runCatching { response.readWireJson(expectedId) }.getOrNull()
                }
                if (!response.isSuccessful) {
                    throw McpHttpStatusException(
                        code = response.code,
                        // 透传净化后的 error 摘要（截断、去敏感字段），只报 reason phrase
                        // 时模型无从判断是参数错、限流还是服务端故障。
                        safeMessage = sanitizeMcpErrorSummary(json) ?: response.safeErrorSummary(),
                        jsonRpcCode = json?.optJSONObject("error")?.optInt("code"),
                        retryAfterMs = response.header("Retry-After")?.trim()?.toLongOrNull()
                            ?.takeIf { it >= 0 }?.times(1_000L),
                    )
                }
                if (json == null) throw IOException("MCP 响应正文为空")
                if (expectedId != null && json.opt("id")?.toString() != expectedId.toString()) {
                    throw IOException("MCP 响应 id 不匹配")
                }
                json.optJSONObject("error")?.let { error ->
                    throw McpJsonRpcException(
                        code = error.optInt("code"),
                        safeMessage = sanitizeMcpErrorSummary(json) ?: "无错误详情",
                    )
                }
                return WireResponse(json, sessionId)
            }
        } catch (failure: InterruptedIOException) {
            // callTimeout(60s)/readTimeout 到点：单独编码成 McpTimeoutException，
            // 上层才能报 MCP_TIMEOUT 并提示「结果未知勿盲重试」，而不是笼统的调用失败。
            // 主动 close() 取消走 IOException("Canceled")，不进这里。
            if (failure is SocketTimeoutException || failure.message?.contains("timeout", ignoreCase = true) == true) {
                throw McpTimeoutException()
            }
            throw failure
        } finally {
            synchronized(lifecycleLock) {
                if (activeCall === call) activeCall = null
            }
        }
    }

    private fun releaseLegacySession(sessionId: String, protocolVersion: String) {
        val request = Request.Builder()
            .url(endpoint)
            .delete()
            .header(HEADER_PROTOCOL_VERSION, protocolVersion)
            .header(HEADER_SESSION_ID, sessionId)
            .applyAuthorization()
            .build()
        AgentHttpClient.client.newCall(request).enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) = Unit

                override fun onResponse(call: Call, response: Response) {
                    response.close()
                }
            }
        )
    }

    /**
     * 先铺用户自定义请求头，再让 Bearer Token 覆盖同名 Authorization：
     * 用户在 Token 输入框里配的凭据是更具体的意图，冲突时以它为准。
     */
    private fun Request.Builder.applyAuthorization(): Request.Builder = apply {
        customHeaders.forEach { (name, value) ->
            if (name.isNotBlank() && value.isNotBlank()) {
                runCatching { header(name, value) }
            }
        }
        currentToken?.trim()?.takeIf { it.isNotBlank() }?.let { token ->
            header("Authorization", "Bearer $token")
        }
    }

    private fun unwrapResult(response: JSONObject): JSONObject =
        response.optJSONObject("result") ?: error("MCP 响应缺少 result")

    private fun Response.readWireJson(expectedId: Long?): JSONObject? =
        if (header("Content-Type").orEmpty().contains("text/event-stream", ignoreCase = true)) {
            readSseJson(expectedId)
        } else {
            readBoundedBody().takeIf(String::isNotBlank)?.let(::JSONObject)
        }

    private fun Response.readBoundedBody(): String {
        val bytes = body.source().use { source ->
            val buffer = Buffer()
            while (buffer.size <= MAX_RESPONSE_BYTES) {
                val read = source.read(
                    buffer,
                    minOf(8_192L, MAX_RESPONSE_BYTES + 1L - buffer.size),
                )
                if (read == -1L) break
            }
            buffer.readByteArray()
        }
        if (bytes.size > MAX_RESPONSE_BYTES) throw McpResponseTooLargeException(MAX_RESPONSE_BYTES)
        return bytes.toString(Charsets.UTF_8)
    }

    private fun Response.safeErrorSummary(): String =
        message.take(MAX_ERROR_CHARS).ifBlank { "HTTP $code" }

    private fun Response.readSseJson(expectedId: Long?): JSONObject? {
        val source = body.source()
        val dataLines = mutableListOf<String>()
        var totalBytes = 0L

        fun consumeEvent(): JSONObject? {
            if (dataLines.isEmpty()) return null
            val json = runCatching { JSONObject(dataLines.joinToString("\n")) }.getOrNull()
            dataLines.clear()
            return json?.takeIf { candidate ->
                expectedId == null || candidate.opt("id")?.toString() == expectedId.toString()
            }
        }

        while (true) {
            val line = source.readBoundedSseLine(MAX_RESPONSE_BYTES - totalBytes) ?: break
            totalBytes += line.toByteArray().size + 1L
            if (totalBytes > MAX_RESPONSE_BYTES) throw McpResponseTooLargeException(MAX_RESPONSE_BYTES)
            when {
                line.isEmpty() -> consumeEvent()?.let { return it }
                line.startsWith(":") -> Unit
                line.startsWith("data:") -> dataLines += line.removePrefix("data:").removePrefix(" ")
            }
        }
        return consumeEvent()
    }

    private fun okio.BufferedSource.readBoundedSseLine(remainingBytes: Long): String? {
        if (remainingBytes <= 0L) throw McpResponseTooLargeException(MAX_RESPONSE_BYTES)
        val newline = indexOf('\n'.code.toByte(), 0L, remainingBytes + 1L)
        if (newline >= 0L) {
            val line = readUtf8(newline)
            skip(1L)
            return line.removeSuffix("\r")
        }
        if (request(remainingBytes + 1L)) throw McpResponseTooLargeException(MAX_RESPONSE_BYTES)
        if (exhausted()) return null
        val tail = readUtf8().removeSuffix("\r")
        return tail.ifEmpty { null }
    }

    private fun JSONObject.nullableBoolean(key: String): Boolean? =
        if (has(key) && !isNull(key)) optBoolean(key) else null

    private fun JSONObject.nullableLong(key: String): Long? =
        if (has(key) && !isNull(key)) optLong(key) else null

    internal companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val CLIENT_VERSION = "1"
        const val HEADER_PROTOCOL_VERSION = "MCP-Protocol-Version"
        const val HEADER_METHOD = "Mcp-Method"
        const val HEADER_NAME = "Mcp-Name"
        const val HEADER_SESSION_ID = "Mcp-Session-Id"
        /**
         * wire 上限与图片上限对齐：单图上限 2 MiB（解码后），base64 后约 2.67 MiB，
         * 旧 1 MiB wire 上限会让合法图片结果在解析前整段失败。取 4 MiB 覆盖
         * 「2 MiB 图片 + 文本/信封」；单 client 同时只有一个在途请求，内存仍有界。
         */
        const val MAX_RESPONSE_BYTES = 4L * 1_048_576L
        const val MAX_ERROR_CHARS = 200
        const val MAX_TITLE_CHARS = 160
        const val MAX_DESCRIPTION_CHARS = 2_000
        const val MAX_DISCOVERED_TOOLS = 2_048
        const val MAX_LIST_PAGES = 64
        const val MAX_CATALOG_CHARS = 2_000_000
        val SUPPORTED_LEGACY_PROTOCOL_VERSIONS = setOf(
            "2024-11-05",
            "2025-03-26",
            "2025-06-18",
            McpProtocolMode.LEGACY,
        )
        val MODERN_JSON_RPC_ERRORS = setOf(-32601, -32020, -32021, -32022)
    }
}

/**
 * 同一 client 已有在途请求。
 *
 * 与 [McpHttpStatusException] 的区别：这不是「工具坏了」，而是**暂时忙**。
 * 上层据此映射成 `MCP_BUSY` 并提示模型稍后重试同一调用，
 * 不再统一归为 `MCP_CALL_FAILED`（模型会误判成永久故障而改用别的服务器工具，
 * 用户看到的就是「引用 A 检索 B」）。
 */
internal class McpBusyException(
    message: String,
    /** 建议等待毫秒数：上层以 retry_after/retry_after_ms 透传给模型。 */
    val retryAfterMs: Long = 2_000L,
) : IOException(message)

/**
 * MCP 请求超时（callTimeout 60s 或读超时）。
 *
 * 与普通失败的区别：服务端可能已经执行完工具、只是响应没回来，
 * 结果未知。上层映射 MCP_TIMEOUT + retryable=false，提示勿盲重试。
 */
internal class McpTimeoutException :
    IOException("MCP 请求超时（60s 上限），服务端可能已执行，结果未知")

/** 响应超过 wire 上限：工具可能已执行，同参数重试只会再次超限，须分页/缩小范围。 */
internal class McpResponseTooLargeException(val limitBytes: Long) :
    IOException(
        "MCP 响应超过大小限制（上限 ${limitBytes / 1_048_576L} MiB）；" +
            "请缩小查询范围或用分页/limit 参数分段取结果，不要同参数重试",
    )

internal class McpHttpStatusException(
    val code: Int,
    safeMessage: String,
    val jsonRpcCode: Int? = null,
    /** 服务端 Retry-After（秒）换算的毫秒数；无此头为 null。 */
    val retryAfterMs: Long? = null,
) : IOException("MCP 请求失败：HTTP $code ${safeMessage.take(200)}")

internal class McpJsonRpcException(
    val code: Int,
    safeMessage: String,
) : IOException("MCP 协议错误：code=$code ${safeMessage.take(200)}")

private class McpProtocolCompatibilityException(cause: Throwable) : IOException(cause.message, cause)

/** error 摘要里绝不透传的字段名片段（小写匹配）。 */
private val MCP_SENSITIVE_KEY_PARTS = listOf(
    "token", "password", "passwd", "secret", "authorization", "api_key", "apikey",
    "access_key", "private_key", "credential", "cookie", "session_id", "refresh",
)

private fun isSensitiveMcpKey(key: String): Boolean {
    val lowered = key.lowercase()
    return MCP_SENSITIVE_KEY_PARTS.any { it in lowered }
}

/**
 * 从 HTTP/JSON-RPC 错误体提取可透传给模型的 error 摘要：截断 + 去敏感字段。
 *
 * 只取 `error.message`、`error.data`（递归删敏感键、限深限宽）、顶层 `message`/`error` 字符串；
 * 摘要正文再过一遍凭据形态脱敏（Bearer/Basic、key=value、URL 查询参数）。
 * 无可用详情返回 null，由调用方退回 HTTP reason phrase。
 */
internal fun sanitizeMcpErrorSummary(json: JSONObject?): String? {
    if (json == null) return null
    val parts = mutableListOf<String>()
    val errorObject = json.optJSONObject("error")
    if (errorObject != null) {
        errorObject.optString("message").takeIf { it.isNotBlank() }?.let(parts::add)
        errorObject.opt("data")?.takeUnless { it == JSONObject.NULL }?.let { data ->
            sanitizeMcpErrorValue(data, depth = 0)?.let(parts::add)
        }
    }
    if (parts.isEmpty()) {
        json.optString("message").takeIf { it.isNotBlank() }?.let(parts::add)
        json.optString("error").takeIf { it.isNotBlank() }?.let(parts::add)
        json.optString("detail").takeIf { it.isNotBlank() }?.let(parts::add)
    }
    val joined = parts.joinToString("；") { redactMcpSecrets(it) }
        .replace(Regex("\\s+"), " ")
        .trim()
    return joined.takeIf { it.isNotBlank() }?.take(McpHttpClient.MAX_ERROR_CHARS)
}

/** 递归净化 error.data：删敏感键、限深 3 层、每层最多 8 项，标量转字符串。 */
private fun sanitizeMcpErrorValue(value: Any, depth: Int): String? = when (value) {
    is JSONObject -> {
        if (depth >= 3) {
            "{…}"
        } else {
            val entries = mutableListOf<String>()
            val keys = value.keys()
            while (keys.hasNext() && entries.size < 8) {
                val key = keys.next()
                if (isSensitiveMcpKey(key)) continue
                val child = value.opt(key)?.takeUnless { it == JSONObject.NULL } ?: continue
                sanitizeMcpErrorValue(child, depth + 1)?.let { entries += "$key=$it" }
            }
            entries.takeIf { it.isNotEmpty() }?.joinToString(", ", "{", "}")
        }
    }
    is JSONArray -> {
        if (depth >= 3) {
            "[…]"
        } else {
            val items = (0 until minOf(value.length(), 8)).mapNotNull { index ->
                value.opt(index)?.takeUnless { it == JSONObject.NULL }
                    ?.let { sanitizeMcpErrorValue(it, depth + 1) }
            }
            items.takeIf { it.isNotEmpty() }?.joinToString(", ", "[", "]")
        }
    }
    is String -> value.takeIf { it.isNotBlank() }
    is Number, is Boolean -> value.toString()
    else -> null
}

/** 正文形态脱敏：Authorization 头、敏感 key=value / "key":"value"、URL 查询参数。 */
internal fun redactMcpSecrets(text: String): String {
    var out = text
    out = out.replace(Regex("(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9._~+/=-]+"), "$1 [redacted]")
    val keys = MCP_SENSITIVE_KEY_PARTS.joinToString("|")
    out = out.replace(
        Regex("(?i)([\"']?[A-Za-z0-9_-]*(?:$keys)[A-Za-z0-9_-]*[\"']?\\s*[:=]\\s*[\"']?)[^\\s,;&\"'}]+"),
        "$1[redacted]",
    )
    return out
}

internal fun validateMcpEndpoint(raw: String): okhttp3.HttpUrl {
    return raw.trim().toHttpUrlOrNull() ?: error("MCP 地址无效")
}
