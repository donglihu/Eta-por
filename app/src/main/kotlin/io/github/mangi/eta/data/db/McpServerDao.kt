package io.github.mangi.eta.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
internal interface McpServerDao : ChunkedTextDao {
    @Query("SELECT * FROM mcp_servers ORDER BY sort_order ASC")
    fun serversFlowRows(): Flow<List<McpServerEntity>>

    @Query("SELECT * FROM mcp_servers ORDER BY sort_order ASC")
    suspend fun serverRows(): List<McpServerEntity>

    @Transaction
    suspend fun servers(): List<McpServerEntity> = serverRows().map { restoreServer(it) }

    @Query("SELECT * FROM mcp_servers WHERE id = :id")
    suspend fun serverRowById(id: String): McpServerEntity?

    @Transaction
    suspend fun serverById(id: String): McpServerEntity? = serverRowById(id)?.let { restoreServer(it) }

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRow(server: McpServerEntity)

    @Transaction
    suspend fun insert(server: McpServerEntity) {
        insertRow(storeServer(server))
    }

    @Update
    suspend fun updateRow(server: McpServerEntity): Int

    @Transaction
    suspend fun update(server: McpServerEntity): Int = updateRow(storeServer(server))

    @Query("DELETE FROM mcp_servers WHERE id = :id")
    suspend fun delete(id: String): Int

    /**
     * 只更新 discovery 结果里的标量列，**绝不碰** `tools_json` / `enabled_tool_names_json`
     * 这两个分块列。
     *
     * 为什么不复用 [update]：那条路会走 [storeServer] 重建整表分块（`tools_json` 实测可达
     * 733 块），既贵又会和 UI 的 `setToolEnabled` 抢写同一行——读改写交错时，
     * 后写的那份会把前一份的工具集或勾选状态整行覆盖掉。
     *
     * `tools_json` 为空（`null` 或空串）时用 `COALESCE(NULLIF(...))` 保持原值：
     * 只刷新协议版本/过期时间这类标量，不该顺手把工具集清空。
     */
    @Query(
        "UPDATE mcp_servers SET " +
            "tools_json = COALESCE(NULLIF(:toolsJson, ''), tools_json), " +
            "last_protocol_version = :version, " +
            "tools_expire_at = :expireAt, " +
            "tools_truncation_reason = :truncation, " +
            "last_refreshed_at = :refreshedAt " +
            "WHERE id = :id"
    )
    suspend fun updateDiscoveryColumn(
        id: String,
        toolsJson: String?,
        version: String?,
        expireAt: Long?,
        truncation: String?,
        refreshedAt: Long,
    ): Int

    /**
     * 只重建 `tools` 字段的分块，返回新的列头。
     *
     * **不碰 `enabled_tools`**：discovery 回写只需要更新工具集，
     * 而 [storeServer] 会把用户勾选那一列也一起 delete + 重建，
     * 用的是 run 起点读到的旧快照，会把 discovery 期间用户刚点的勾选覆盖掉。
     */
    suspend fun storeToolsText(id: String, toolsJson: String): String =
        storeText("mcp_servers", id, "tools", toolsJson)

    suspend fun storeServer(row: McpServerEntity): McpServerEntity = row.copy(
        toolsJson = storeText("mcp_servers", row.id, "tools", row.toolsJson),
        enabledToolNamesJson = storeText("mcp_servers", row.id, "enabled_tools", row.enabledToolNamesJson),
    )

    /**
     * discovery 回写的整体事务：读现状 → 比较工具集 → 按需重建 tools 分块 → 写标量列。
     *
     * 必须整体包在事务里，否则分块 delete/insert 与主行列头写入分属两个事务：
     * 中间窗口里并发读者会读到「旧列头 + 新分块」，`restoreText` 的
     * `length mismatch` / `chunk missing` 直接抛异常，且失败后该行永远修不回来
     * （下次发现第一步 `serverById` 就炸）。
     *
     * `enabled_tools` 分块完全不参与：用户勾选只由 UI 的 [update] 路径写。
     *
     * @return 受影响行数；0 表示该 server 已被删除。
     */
    @Transaction
    suspend fun updateDiscoveryInTransaction(
        server: McpServerEntity,
        version: String?,
        expireAt: Long?,
        truncation: String?,
        refreshedAt: Long,
    ): Int {
        // 行已删就不要再写分块，否则会留下永远没人回收的孤儿 chunk。
        val existing = serverRowById(server.id) ?: return 0
        val existingTools = runCatching { restoreServer(existing) }.getOrNull()
        // 用「顺序无关的内容指纹」比较，而不是整串 JSON 字面比较。
        // 服务端每次返回的工具顺序、schema 键序、空白都可能不同，字面比较会把
        // 「内容没变」判成「变了」，于是每次发现都重写一遍分块（实测可达 733 块），
        // C4 的性能收益在真实服务器上根本拿不到。
        val toolsJson = if (!sameTools(existingTools?.toolsJson, server.toolsJson)) {
            storeToolsText(server.id, server.toolsJson)
        } else {
            null
        }
        return updateDiscoveryColumn(
            id = server.id,
            toolsJson = toolsJson,
            version = version,
            expireAt = expireAt,
            truncation = truncation,
            refreshedAt = refreshedAt,
        )
    }

    /**
     * 两份工具集 JSON 是否**内容等价**（忽略顺序与空白）。
     *
     * 解析失败一律视为「变了」：宁可多重写一次，也不能把一份坏数据当成「没变」而留着。
     *
     * 比较 name 排序后的 (name, inputSchemaJson, description, readOnlyHint) 四元组：
     * - **必须包含 description**：它正是下发给模型的文本，服务端只修正描述时若不重写，
     *   旧描述会永久滞留到 name/schema 变化为止；
     * - **必须包含 readOnlyHint**：它决定「风险工具确认弹窗」是否跳过
     *   （McpServersScreen 的只读判定）。服务端把某工具从只读改成可写而其它字段不变时，
     *   不重写会让确认护栏被静默跳过——那是安全语义，不是展示字段；
     * - 不含 title 与其它三个 hint：纯展示/提示，不值得触发一次 733 块的重建。
     */
    fun sameTools(left: String?, right: String?): Boolean {
        if (left == right) return true
        if (left.isNullOrBlank() || right.isNullOrBlank()) return false
        val leftKeys = runCatching { toolsFingerprint(left) }.getOrNull() ?: return false
        val rightKeys = runCatching { toolsFingerprint(right) }.getOrNull() ?: return false
        return leftKeys == rightKeys
    }

    private fun toolsFingerprint(json: String): List<String> {
        val array = org.json.JSONArray(json)
        val entries = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            val tool = array.optJSONObject(index) ?: continue
            // 拼成单串再排序：四元组没有现成的 data class，用分隔符拼比嵌套 Triple 更清楚。
            // readOnlyHint 用三态字符串（true/false/未标注）而不是 optBoolean 的默认 false，
            // 否则「未标注」与「显式 false」会被判成等价。
            val readOnly = if (tool.has("readOnlyHint") && !tool.isNull("readOnlyHint")) {
                tool.optBoolean("readOnlyHint").toString()
            } else {
                "unset"
            }
            entries += listOf(
                tool.optString("name"),
                tool.optString("inputSchemaJson"),
                tool.optString("description"),
                readOnly,
            ).joinToString("\u0000")
        }
        return entries.sorted()
    }

    suspend fun restoreServer(row: McpServerEntity): McpServerEntity = row.copy(
        toolsJson = restoreText("mcp_servers", row.id, "tools", row.toolsJson),
        enabledToolNamesJson = restoreText("mcp_servers", row.id, "enabled_tools", row.enabledToolNamesJson),
    )
}
