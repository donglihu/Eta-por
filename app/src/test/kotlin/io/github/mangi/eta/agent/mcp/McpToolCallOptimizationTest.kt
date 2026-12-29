package io.github.mangi.eta.agent.mcp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.testsupport.EtaRobolectricTestRunner
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * MCP 侧工具调用优化回归：
 * 1. 超时单独编码 MCP_TIMEOUT + retryable=false + 结果未知勿盲重试；失败信封四字段统一；
 * 2. OAuth 逐 server 隔离，失效台 unavailable 上报、健康台照常加载；
 * 3. wire 上限与图片上限对齐、structuredContent 超限预览、重名/空名去重、BUSY 带 retry_after。
 */
@RunWith(EtaRobolectricTestRunner::class)
@Config(sdk = [36])
class McpToolCallOptimizationTest {

    // ---------- 1. 失败分类与信封 ----------

    @Test
    fun timeoutIsClassifiedSeparatelyAndNotRetryable() {
        val fromClient = classifyMcpFailure(McpTimeoutException())
        assertEquals("MCP_TIMEOUT", fromClient.code)
        assertFalse(fromClient.retryable)
        assertTrue(fromClient.nextStep.contains("结果未知"))
        assertTrue(fromClient.nextStep.contains("勿盲重试"))

        val rawSocket = classifyMcpFailure(SocketTimeoutException("Read timed out"))
        assertEquals("MCP_TIMEOUT", rawSocket.code)
        assertFalse(rawSocket.retryable)
    }

    @Test
    fun busyAndRateLimitCarryRetryAfter() {
        val busy = classifyMcpFailure(McpBusyException("MCP 客户端正在执行其他请求"))
        assertEquals("MCP_BUSY", busy.code)
        assertTrue(busy.retryable)
        assertEquals(2_000L, busy.retryAfterMs)

        val limited = classifyMcpFailure(
            McpHttpStatusException(code = 429, safeMessage = "slow down", retryAfterMs = 7_000L),
        )
        assertTrue(limited.retryable)
        assertEquals(7_000L, limited.retryAfterMs)
    }

    @Test
    fun authServerAndRpcFailuresAreNotBlindlyRetryable() {
        val auth = classifyMcpFailure(McpHttpStatusException(code = 401, safeMessage = "expired"))
        assertEquals("MCP_AUTH_FAILED", auth.code)
        assertFalse(auth.retryable)
        assertTrue(auth.nextStep.contains("重新授权") || auth.nextStep.contains("更新"))

        val serverError = classifyMcpFailure(McpHttpStatusException(code = 500, safeMessage = "boom"))
        assertEquals("MCP_CALL_FAILED", serverError.code)
        assertFalse(serverError.retryable)
        assertTrue(serverError.nextStep.isNotBlank())

        val rpc = classifyMcpFailure(McpJsonRpcException(code = -32602, safeMessage = "bad params"))
        assertEquals("MCP_CALL_FAILED", rpc.code)
        assertFalse(rpc.retryable)

        val tooLarge = classifyMcpFailure(McpResponseTooLargeException(McpHttpClient.MAX_RESPONSE_BYTES))
        assertEquals("MCP_RESPONSE_TOO_LARGE", tooLarge.code)
        assertFalse(tooLarge.retryable)
        assertTrue(tooLarge.nextStep.contains("分页"))

        val connect = classifyMcpFailure(ConnectException("Connection refused"))
        assertTrue(connect.retryable)
    }

    @Test
    fun errorSummarySanitizesSensitiveFieldsAndTruncates() {
        val body = JSONObject(
            """{"error":{"code":-32000,"message":"upstream failed Bearer abc.def-123 token=supersecret","data":{"reason":"quota","access_token":"leak-me","nested":{"password":"leak-too","hint":"retry later"}}}}""",
        )
        val summary = sanitizeMcpErrorSummary(body)
        assertNotNull(summary)
        assertTrue(summary!!.contains("upstream failed"))
        assertTrue(summary.contains("quota"))
        assertFalse(summary.contains("supersecret"))
        assertFalse(summary.contains("abc.def-123"))
        assertFalse(summary.contains("leak-me"))
        assertFalse(summary.contains("leak-too"))
        assertTrue(summary.length <= McpHttpClient.MAX_ERROR_CHARS)

        val long = JSONObject().put(
            "error",
            JSONObject().put("message", "x".repeat(500)),
        )
        assertEquals(
            McpHttpClient.MAX_ERROR_CHARS,
            sanitizeMcpErrorSummary(long)!!.length,
        )
    }

    @Test
    fun httpErrorEnvelopeCarriesSanitizedSummaryAndFourFields() {
        val server = localServer { exchange ->
            exchange.respond(
                500,
                """{"jsonrpc":"2.0","id":1,"error":{"code":-32000,"message":"db down, api_key=should-not-leak","data":{"detail":"primary unreachable","secret":"nope"}}}""",
            )
        }
        try {
            val payload = executeAgainst(server)
            assertEquals(false, payload.getBoolean("ok"))
            assertEquals("MCP_CALL_FAILED", payload.getString("code"))
            assertFalse(payload.getBoolean("retryable"))
            assertTrue(payload.getString("next_step").isNotBlank())
            assertTrue(payload.getString("message").contains("db down"))
            assertFalse(payload.toString().contains("should-not-leak"))
            assertFalse(payload.toString().contains("nope"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun jsonRpcErrorEnvelopeIsSanitized() {
        val server = localServer { exchange ->
            exchange.respond(
                200,
                """{"jsonrpc":"2.0","id":1,"error":{"code":-32602,"message":"invalid cursor; Authorization: Bearer tok-12345"}}""",
            )
        }
        try {
            val payload = executeAgainst(server)
            assertEquals("MCP_CALL_FAILED", payload.getString("code"))
            assertFalse(payload.getBoolean("retryable"))
            assertTrue(payload.getString("message").contains("invalid cursor"))
            assertFalse(payload.toString().contains("tok-12345"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun unknownToolEnvelopeHasFourFields() {
        val executor = McpToolExecutor(McpRunSnapshot.EMPTY)
        val payload = JSONObject(
            executor.execute(AgentModelClient.ToolCall("c1", "mcp_missing_tool", "{}")).content,
        )
        assertEquals("UNKNOWN_MCP_TOOL", payload.getString("code"))
        assertTrue(payload.has("message"))
        assertFalse(payload.getBoolean("retryable"))
        assertTrue(payload.getString("next_step").isNotBlank())
    }

    @Test
    fun toolReportedErrorUsesUnifiedEnvelope() {
        val server = localServer { exchange ->
            exchange.respond(
                200,
                """{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","isError":true,"content":[{"type":"text","text":"file not found"}]}}""",
            )
        }
        try {
            val payload = executeAgainst(server)
            assertEquals(false, payload.getBoolean("ok"))
            assertEquals("MCP_TOOL_ERROR", payload.getString("code"))
            assertTrue(payload.getString("message").isNotBlank())
            assertFalse(payload.getBoolean("retryable"))
            assertTrue(payload.getString("next_step").contains("不要同参数盲重试"))
        } finally {
            server.stop(0)
        }
    }

    // ---------- 2. OAuth 逐 server 隔离 ----------

    @Test
    fun tokenFailureIsolatesOnlyThatServer() {
        fun server(id: String, name: String) = McpServerSetting(
            id = id,
            name = name,
            url = "https://example.com/mcp",
            lastProtocolVersion = McpProtocolMode.LATEST,
            tools = listOf(McpToolDefinition(name = "echo", inputSchemaJson = """{"type":"object"}""")),
        )
        val healthy = server("healthy", "Healthy")
        val expired = server("expired", "Expired")
        val (configured, unavailable) = McpRunSnapshot.resolveServerTokens(
            listOf(expired, healthy),
        ) { candidate ->
            if (candidate.id == "expired") {
                throw McpOAuthException(
                    "mcp_oauth_reauth_required",
                    "MCP OAuth 授权已失效，请重新授权",
                    requiresReauthorization = true,
                )
            }
            "token-${candidate.id}"
        }

        assertEquals(listOf("healthy"), configured.map { it.first.id })
        assertEquals(1, unavailable.size)
        assertEquals("Expired", unavailable.single().serverName)
        assertEquals("mcp_oauth_reauth_required", unavailable.single().reasonCode)
        assertTrue(unavailable.single().requiresReauthorization)

        val snapshot = McpRunSnapshot.project(configured, unavailable)
        assertEquals(1, snapshot.tools.size)
        assertEquals("healthy", snapshot.tools.single().server.id)
        val notice = snapshot.truncationNotice()
        assertNotNull(notice)
        assertTrue(notice!!.contains("Expired"))
        assertTrue(notice.contains("unavailable"))
        assertTrue(notice.contains("重新授权"))
    }

    // ---------- 3. 结果上限 / 去重 / BUSY ----------

    @Test
    fun wireLimitAdmitsImageAboveOldOneMiBLimit() {
        // 1.2 MiB 解码图片 -> base64 后约 1.6 MiB，旧 1 MiB wire 上限会整段失败。
        val imageBase64 = Base64.getEncoder().encodeToString(ByteArray(1_200_000))
        val server = localServer { exchange ->
            exchange.respond(
                200,
                """{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","content":[{"type":"image","mimeType":"image/png","data":"$imageBase64"}]}}""",
            )
        }
        try {
            val (payload, images) = executeAgainstWithImages(server)
            assertTrue(payload.getBoolean("ok"))
            assertEquals(1, images)
            assertTrue(McpHttpClient.MAX_RESPONSE_BYTES >= 3L * 1_048_576L)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun oversizeResponseFailsWithPaginationHint() {
        val server = localServer { exchange ->
            exchange.respond(
                200,
                """{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","content":[{"type":"text","text":"${"x".repeat(4_300_000)}"}]}}""",
            )
        }
        try {
            val payload = executeAgainst(server)
            assertEquals("MCP_RESPONSE_TOO_LARGE", payload.getString("code"))
            assertFalse(payload.getBoolean("retryable"))
            assertTrue(payload.getString("next_step").contains("分页"))
            assertTrue(payload.getString("message").contains("缩小"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun structuredContentOverLimitReturnsPreviewAndTotalBytes() {
        val bigValue = "y".repeat(80_000)
        val server = localServer { exchange ->
            exchange.respond(
                200,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", 1)
                    .put(
                        "result",
                        JSONObject()
                            .put("resultType", "complete")
                            .put("content", org.json.JSONArray())
                            .put("structuredContent", JSONObject().put("rows", bigValue)),
                    )
                    .toString(),
            )
        }
        try {
            val payload = executeAgainst(server)
            assertTrue(payload.getBoolean("ok"))
            assertFalse(payload.has("structured_content"))
            assertTrue(payload.getBoolean("structured_content_truncated"))
            assertTrue(payload.getInt("structured_content_total_bytes") > 80_000)
            val preview = payload.getString("structured_content_preview")
            assertTrue(preview.isNotEmpty())
            assertTrue(preview.toByteArray().size <= 16 * 1024)
            assertTrue(payload.getBoolean("truncated"))
            assertTrue(payload.getString("next_step").contains("分页"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun projectionDeduplicatesDuplicateAndBlankToolNamesKeepingFirst() {
        val definition = { name: String, description: String ->
            McpToolDefinition(
                name = name,
                description = description,
                inputSchemaJson = """{"type":"object"}""",
            )
        }
        val server = McpServerSetting(
            id = "alpha",
            name = "Alpha",
            url = "https://example.com/mcp",
            tools = listOf(
                definition("echo", "first"),
                definition("echo", "second"),
                definition("", "blank"),
                definition("list", "other"),
            ),
        )
        val snapshot = McpRunSnapshot.project(listOf(server to null))

        assertEquals(listOf("echo", "list"), snapshot.tools.map { it.definition.name })
        assertEquals("first", snapshot.tools.first().definition.description)
        assertEquals(listOf("echo", ""), snapshot.droppedDuplicateToolsByServer["Alpha"])
        val notice = snapshot.truncationNotice()
        assertNotNull(notice)
        assertTrue(notice!!.contains("去重"))
        assertTrue(notice.contains("echo"))
    }

    @Test
    fun discoveryDeduplicatesDuplicateAndBlankToolNames() {
        val server = localServer { exchange ->
            exchange.respond(
                200,
                """{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","ttlMs":1000,"tools":[{"name":"echo","description":"first","inputSchema":{"type":"object"}},{"name":"echo","description":"second","inputSchema":{"type":"object"}},{"name":"  ","inputSchema":{"type":"object"}},{"name":"list","inputSchema":{"type":"object"}}]}}""",
            )
        }
        try {
            val configured = McpServerSetting(id = "test", name = "Test", url = server.url())
            val discovery = McpHttpClient(configured, bearerToken = null).use { it.discoverTools() }
            assertEquals(listOf("echo", "list"), discovery.tools.map { it.name })
            assertEquals("first", discovery.tools.first().description)
            assertEquals(listOf("echo", ""), discovery.droppedToolNames)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun secondConcurrentCallOnSameServerIsBusyWithRetryAfter() {
        val requestStarted = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val server = localServer { exchange ->
            requestStarted.countDown()
            releaseServer.await(5, TimeUnit.SECONDS)
            runCatching {
                exchange.respond(
                    200,
                    """{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","content":[]}}""",
                )
            }
        }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val configured = McpServerSetting(
                id = "test",
                name = "Test",
                url = server.url(),
                lastProtocolVersion = McpProtocolMode.LATEST,
            )
            val tool = McpToolDefinition(name = "echo", inputSchemaJson = """{"type":"object"}""")
            McpHttpClient(configured, bearerToken = null).use { client ->
                val first = pool.submit<JSONObject> { client.callTool(tool, JSONObject()) }
                check(requestStarted.await(2, TimeUnit.SECONDS)) { "first request did not start" }
                val busy = runCatching { client.callTool(tool, JSONObject()) }.exceptionOrNull()
                assertTrue(busy is McpBusyException)
                assertEquals(2_000L, (busy as McpBusyException).retryAfterMs)
                releaseServer.countDown()
                assertNotNull(first.get(2, TimeUnit.SECONDS))
            }
        } finally {
            releaseServer.countDown()
            pool.shutdownNow()
            server.stop(0)
        }
    }

    // ---------- helpers ----------

    private fun executeAgainst(server: HttpServer): JSONObject =
        executeAgainstWithImages(server).first

    private fun executeAgainstWithImages(server: HttpServer): Pair<JSONObject, Int> {
        val definition = McpToolDefinition(name = "search", inputSchemaJson = """{"type":"object"}""")
        val setting = McpServerSetting(
            id = "server",
            name = "Server",
            url = server.url(),
            lastProtocolVersion = McpProtocolMode.LATEST,
            tools = listOf(definition),
            enabledToolNames = setOf(definition.name),
        )
        val executor = McpToolExecutor(
            McpRunSnapshot(listOf(McpRunTool("mcp_server_search", setting, definition, null))),
        )
        try {
            val result = executor.execute(
                AgentModelClient.ToolCall("call-1", "mcp_server_search", "{}"),
            )
            return JSONObject(result.content) to result.images.size
        } finally {
            executor.close()
        }
    }

    private fun localServer(handler: (HttpExchange) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            // daemon 线程池：默认 dispatcher 串行处理，handler 阻塞（BUSY/大响应）会拖住
            // 后续请求与 stop；daemon 保证测试 JVM 不被残留 handler 挂住。
            executor = Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "mcp-test-server").apply { isDaemon = true }
            }
            createContext("/mcp", handler)
            start()
        }

    private fun HttpServer.url(): String = "http://127.0.0.1:${address.port}/mcp"

    private fun HttpExchange.respond(body: String) = respond(200, body)

    private fun HttpExchange.respond(status: Int, body: String) {
        responseHeaders.set("Content-Type", "application/json")
        val bytes = body.toByteArray()
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}
