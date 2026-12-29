package io.github.mangi.eta.data.repository

import android.content.Context
import androidx.room.withTransaction
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.toDomain
import io.github.mangi.eta.data.db.toEntity
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpOAuthCredential
import io.github.mangi.eta.data.model.McpServerSetting
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

internal object McpServerRepository {

    /** OAuth 2.1 凭据快照；未配置 OAuth 的服务器返回 null。 */
    fun oauthCredential(serverId: String): McpOAuthCredential? = secrets().oauthCredential(serverId)

    fun saveOAuthCredential(serverId: String, credential: McpOAuthCredential) {
        secrets().setOAuthCredential(serverId, credential)
    }

    fun clearOAuthCredential(serverId: String) {
        secrets().clearOAuthCredential(serverId)
    }
    @Volatile
    private lateinit var applicationContext: Context

    fun init(context: Context) {
        if (!::applicationContext.isInitialized) {
            applicationContext = context.applicationContext
        }
    }

    fun serversFlow(): Flow<List<McpServerSetting>> = dao().serversFlowRows().map { rows ->
        val db = EtaDatabase.get(context())
        db.withTransaction {
            val serverDao = db.mcpServerDao()
            rows.map { serverDao.restoreServer(it).toDomain() }
        }
    }

    suspend fun servers(): List<McpServerSetting> = dao().servers().map { it.toDomain() }

    suspend fun enabledServers(): List<McpServerSetting> = servers().filter(McpServerSetting::enabled)

    suspend fun serverById(id: String): McpServerSetting? = dao().serverById(id)?.toDomain()

    /**
     * @param headers 自定义请求头（如 `Authorization: Basic ...`），与 Bearer Token 分开加密存放；
     *   两者可以并存，发请求时 Bearer 优先覆盖同名 `Authorization`。
     */
    suspend fun add(
        server: McpServerSetting,
        bearerToken: String,
        headers: Map<String, String> = emptyMap(),
    ): McpServerSetting {
        val added = server.copy(
            id = server.id.ifBlank { UUID.randomUUID().toString() },
            sortOrder = (servers().maxOfOrNull { it.sortOrder } ?: -1) + 1,
        )
        val secretStore = secrets()
        updateSecret(secretStore, added, bearerToken)
        secretStore.setHeaders(added.id, headers)
        try {
            dao().insert(added.toEntity())
        } catch (failure: Throwable) {
            runCatching { secretStore.clearAll(added.id) }
            throw failure
        }
        return added
    }

    /**
     * 更新服务器。
     *
     * @param bearerToken 传 null 表示「不动现有 Token」；传空串表示清空。
     * @param headers 传 null 表示「不动现有请求头」；传 map（含空 map）表示整体覆盖。
     */
    suspend fun update(
        server: McpServerSetting,
        bearerToken: String? = null,
        headers: Map<String, String>? = null,
    ) {
        val previous = requireNotNull(serverById(server.id)) { "MCP 服务器不存在" }
        val secretStore = secrets()
        val previousToken = secretStore.bearerToken(server.id)
        val previousHeaders = secretStore.headers(server.id)
        val changesSecret = bearerToken != null || server.authorizationType == McpAuthorizationType.NONE
        val changesHeaders = headers != null && headers != previousHeaders
        val updated = if (bearerToken != null) {
            server.copy(lastProtocolVersion = null, toolsExpireAt = null)
        } else {
            server
        }
        if (changesSecret) updateSecret(secretStore, updated, bearerToken.orEmpty())
        if (changesHeaders) secretStore.setHeaders(server.id, requireNotNull(headers))
        try {
            require(dao().update(updated.toEntity()) == 1) { "MCP 服务器不存在" }
        } catch (failure: Throwable) {
            if (changesSecret) runCatching {
                updateSecret(secretStore, previous, previousToken.orEmpty())
            }
            if (changesHeaders) runCatching { secretStore.setHeaders(server.id, previousHeaders) }
            throw failure
        }
    }

    /**
     * discovery 回写：只写 discovery 产生的标量列，工具集**仅在真的变了**时才重建分块。
     *
     * 为什么不走 [update]：
     * 1. [update] 的 `bearerToken != null` 分支会把 `lastProtocolVersion` / `toolsExpireAt`
     *    清空——发现流程回写时正好会把刚拿到的协议版本与 TTL 抹掉，热缓存永远无法生效；
     * 2. [update] 走 `storeServer` 重建整行分块（`tools_json` 实测可达 733 块），
     *    与 UI 的 [setToolEnabled] 读改写抢同一行，谁后写谁覆盖对方。
     *
     * 工具集未变化时传 `null` 让 SQL 的 `COALESCE(NULLIF(...))` 保留原值，
     * 既不重建分块也不动 `enabled_tool_names_json`（用户的逐工具勾选）。
     *
     * @return 受影响行数；0 表示该 server 已被删除（调用方无需处理，属正常竞态）。
     */
    suspend fun updateDiscovery(server: McpServerSetting): Int {
        // 整体交给 DAO 的事务方法：读现状、比较工具集、按需重建 tools 分块、写标量列，
        // 四步在同一事务内。拆开做会在「分块已重建、列头未更新」的窗口里让并发读者
        // 撞上 length mismatch，且失败后该行无法自愈（下次发现第一步就炸）。
        //
        // 刻意不走 storeServer：它会把 enabled_tools 分块也用 run 起点的旧快照重建，
        // 覆盖掉 discovery 期间用户刚点的勾选；勾选只由 UI 的 update() 路径写。
        val updated = dao().updateDiscoveryInTransaction(
            server = server.toEntity(),
            version = server.lastProtocolVersion,
            expireAt = server.toolsExpireAt,
            truncation = server.toolsTruncationReason?.wireValue,
            refreshedAt = server.lastRefreshedAt ?: System.currentTimeMillis(),
        )
        if (updated == 0) {
            // 0 = 该行已被删除（正常竞态，不抛）；但必须留痕，否则「工具集永远不更新」
            // 这类故障在日志里完全静默。
            AndroidAgentLogger.warnThrottled("mcp_discovery_row_missing") {
                "MCP discovery write skipped: server row missing, id=${server.id}"
            }
        }
        return updated
    }

    suspend fun setToolEnabled(serverId: String, toolName: String, enabled: Boolean) {
        val server = requireNotNull(serverById(serverId)) { "MCP 服务器不存在" }
        val names = server.enabledToolNames.toMutableSet()
        if (enabled) names += toolName else names -= toolName
        update(server.copy(enabledToolNames = names))
    }

    /** 批量启用/停用工具：一次事务写入，避免 46 个工具逐个 update。 */
    suspend fun setToolsEnabled(serverId: String, toolNames: Collection<String>, enabled: Boolean) {
        if (toolNames.isEmpty()) return
        val server = requireNotNull(serverById(serverId)) { "MCP 服务器不存在" }
        val names = server.enabledToolNames.toMutableSet()
        if (enabled) names += toolNames else names -= toolNames
        if (names == server.enabledToolNames) return
        update(server.copy(enabledToolNames = names))
    }

    suspend fun delete(serverId: String) {
        val previous = requireNotNull(serverById(serverId)) { "MCP 服务器不存在" }
        val secretStore = secrets()
        val previousToken = secretStore.bearerToken(serverId)
        val previousHeaders = secretStore.headers(serverId)
        secretStore.clearAll(serverId)
        try {
            require(dao().delete(serverId) == 1) { "MCP 服务器不存在" }
        } catch (failure: Throwable) {
            runCatching { updateSecret(secretStore, previous, previousToken.orEmpty()) }
            runCatching { secretStore.setHeaders(serverId, previousHeaders) }
            throw failure
        }
    }

    fun bearerToken(serverId: String): String? = secrets().bearerToken(serverId)

    /** 自定义请求头（已解密的明文 map，仅用于发请求与展示）。 */
    fun customHeaders(serverId: String): Map<String, String> = secrets().headers(serverId)

    /**
     * 凭据的脱敏摘要：只回答「配没配、配了哪些头名、OAuth 是否有效」，
     * 不把令牌/请求头的值交给调用方。agent 管理工具的 list 结果只能用这一份，
     * 避免为了数头名先把整份明文请求头读进工具层。
     */
    data class CredentialSummary(
        val hasBearerToken: Boolean,
        val headerNames: List<String>,
        val oauthAuthorized: Boolean,
        val oauthNeedsReauthorization: Boolean,
    )

    fun credentialSummary(serverId: String): CredentialSummary {
        val secretStore = secrets()
        val oauth = secretStore.oauthCredential(serverId)
        return CredentialSummary(
            hasBearerToken = !secretStore.bearerToken(serverId).isNullOrBlank(),
            headerNames = secretStore.headers(serverId).keys.sorted(),
            oauthAuthorized = oauth?.isAuthorized == true,
            oauthNeedsReauthorization = oauth?.needsReauthorization == true,
        )
    }

    private fun updateSecret(
        secretStore: McpSecretStore,
        server: McpServerSetting,
        bearerToken: String,
    ) {
        if (server.authorizationType == McpAuthorizationType.BEARER) {
            secretStore.setBearerToken(server.id, bearerToken)
        } else {
            secretStore.clear(server.id)
        }
    }

    private fun dao() = EtaDatabase.get(context()).mcpServerDao()

    private fun secrets() = McpSecretStore(context())

    private fun context(): Context {
        check(::applicationContext.isInitialized) {
            "McpServerRepository.init(context) must be called in Application.onCreate()"
        }
        return applicationContext
    }
}
