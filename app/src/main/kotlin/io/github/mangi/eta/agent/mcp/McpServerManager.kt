package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.repository.McpServerRepository

internal object McpServerManager {
    fun discover(
        server: McpServerSetting,
        bearerToken: String?,
        headers: Map<String, String> = emptyMap(),
    ): McpServerSetting = McpHttpClient(server, bearerToken, headers).use { client ->
        val discovery = client.discoverTools()
        if (discovery.droppedToolNames.isNotEmpty()) {
            // 重名/空名去重记录：同名保留首个，丢弃名单留痕便于排查服务器目录问题。
            AndroidAgentLogger.warn(
                "MCP tool discovery dropped duplicate/blank tools: serverId=${server.id}, " +
                    "dropped=${discovery.droppedToolNames.take(16)}",
            )
        }
        discovery.truncation?.let { reason ->
            AndroidAgentLogger.warn(
                "MCP tool discovery truncated: serverId=${server.id}, " +
                    "imported=${discovery.tools.size}, reason=${reason.wireValue}",
            )
        }
        val refreshedAt = System.currentTimeMillis()
        server.copy(
            tools = discovery.tools,
            // 不再与可用名单取交集：服务器某次少返回一个工具（分页抖动、临时降级）时，
            // 交集会把用户已勾选的项**永久**抹掉，恢复后也回不来。
            // 逐工具可用性由 McpServerSetting.activeTools 按当前 tools 过滤，天然自愈。
            enabledToolNames = server.enabledToolNames,
            lastRefreshedAt = refreshedAt,
            lastProtocolVersion = discovery.protocolVersion,
            toolsExpireAt = discovery.cacheTtlMs?.let { ttl ->
                if (ttl > Long.MAX_VALUE - refreshedAt) Long.MAX_VALUE else refreshedAt + ttl
            },
            toolsTruncationReason = discovery.truncation,
        )
    }

    suspend fun refresh(serverId: String): McpServerSetting {
        val server = requireNotNull(McpServerRepository.serverById(serverId)) {
            "MCP 服务器不存在"
        }
        val refreshed = discover(
            server = server,
            bearerToken = McpServerRepository.bearerToken(serverId),
            headers = McpServerRepository.customHeaders(serverId),
        )
        // 走定向 UPDATE：update() 的 token 分支会清掉协议版本与 TTL，正好把这次发现的成果抹掉。
        McpServerRepository.updateDiscovery(refreshed)
        return refreshed
    }
}
