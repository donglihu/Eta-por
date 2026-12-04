package io.github.mangi.eta.agent.model

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 模块全局 OkHttp 客户端。
 *
 * 模型流与普通 HTTP 请求共享连接池，但独立设置读取等待与重试策略。
 */
internal object AgentHttpClient {

    private const val CONNECT_TIMEOUT_MS = 15_000L
    private const val READ_TIMEOUT_MS = 60_000L
    private const val WRITE_TIMEOUT_MS = 30_000L

    const val MODEL_READ_TIMEOUT_MS = 300_000L

    /** MCP 连接超时：第三方 server 可能跨网，给 10s。 */
    private const val MCP_CONNECT_TIMEOUT_MS = 10_000L
    /** MCP 单次读取超时：`tools/list` 分页与 `tools/call` 都走这条。 */
    private const val MCP_READ_TIMEOUT_MS = 60_000L
    /** MCP 整体 deadline：到点强制 cancel，保证 `activeCall` 一定会被释放。 */
    private const val MCP_CALL_TIMEOUT_MS = 120_000L

    val modelClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(MODEL_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val compactionClient: OkHttpClient by lazy {
        modelClient.newBuilder()
            .callTimeout(MODEL_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    fun modelClient(purpose: ProviderRequestPurpose): OkHttpClient =
        if (purpose == ProviderRequestPurpose.COMPACTION) compactionClient else modelClient

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    /**
     * MCP 专用客户端：短连接 + 可打断的整体 deadline。
     *
     * [client] 没有 `callTimeout`，首包慢时线程会一直挂在 socket 上（最长到 readTimeout），
     * 而 [io.github.mangi.eta.agent.mcp.McpHttpClient] 的 `activeCall` 在此期间不会清空，
     * 后续请求全部撞成「客户端正在执行其他请求」。
     *
     * `callTimeout` 是**整体** deadline：到点后 OkHttp 会主动 `cancel()` 这次调用，
     * 连阻塞中的 `call.execute()` 一起打断，`activeCall` 得以在 finally 里释放。
     * 单独依赖协程取消做不到这一点——取消只让协程抛异常，打不断阻塞的 socket 读。
     */
    val mcpClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(MCP_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(MCP_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(MCP_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }
}
