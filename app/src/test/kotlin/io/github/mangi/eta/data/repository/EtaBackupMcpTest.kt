package io.github.mangi.eta.data.repository

import android.content.Context
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.McpServerEntity
import io.github.mangi.eta.testsupport.EtaRobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 逻辑备份（eta-backup.json）必须把 MCP 配置与凭据密文一起带走。
 *
 * 回归的事故：备份与导入只含会话/消息/Provider，`mcp_servers` 完全不在文档里，
 * 导出一份新备份再把库换回空库后导入，MCP 列表就是 0 —— 用户看到的是「恢复备份后 MCP 被清空」。
 */
@RunWith(EtaRobolectricTestRunner::class)
@Config(sdk = [36])
class EtaBackupMcpTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
        context.getSharedPreferences("eta_mcp_secrets", Context.MODE_PRIVATE).edit().clear().commit()
        SettingsDataStore.init(context)
        ProviderRepository.init(context)
        AgentMemoryRepository.init(context)
        runBlocking {
            SettingsDataStore.setSelection(null, null)
            SettingsDataStore.setOfficialModelCatalogRevision(0)
        }
    }

    @Test
    fun logicalBackupRoundTripsMcpServersWithChunkedToolsAndCiphertextSecrets() = runBlocking {
        val dao = EtaDatabase.get(context).mcpServerDao()
        val toolsJson = "[{\"name\":\"chat\",\"description\":\"" + "x".repeat(20_000) + "\",\"inputSchemaJson\":\"{}\"}]"
        val server = McpServerEntity(
            id = "mcp-roundtrip",
            name = "fixture-mcp",
            url = "https://example.invalid/mcp",
            enabled = true,
            protocolMode = "auto",
            authorizationType = "bearer",
            toolsJson = toolsJson,
            enabledToolNamesJson = "[\"chat\"]",
            createdAt = 11L,
            sortOrder = 2,
            lastRefreshedAt = 22L,
            lastProtocolVersion = "2026-07-28",
            toolsExpireAt = 33L,
            toolsTruncationReason = null,
        )
        // 走 insert -> storeServer：tools_json 超过 16384 字符会切成 agent_text_chunks。
        dao.insert(server)
        context.getSharedPreferences("eta_mcp_secrets", Context.MODE_PRIVATE).edit()
            .putString("bearer_mcp-roundtrip", "fixture-cipher-text")
            .putString("headers_mcp-roundtrip", "fixture-cipher-headers")
            .commit()

        val output = ByteArrayOutputStream()
        val exported = EtaBackupRepository.export(context, output)
        assertEquals(1, exported.mcpServerCount)
        val raw = output.toString(Charsets.UTF_8.name())
        assertTrue(raw.contains("\"mcpServers\""))
        val document = Json.decodeFromString<EtaBackupDocument>(raw)
        val exportedMcp = requireNotNull(document.mcpServers)
        assertEquals("mcp-roundtrip", exportedMcp.single().id)
        assertEquals(toolsJson, exportedMcp.single().toolsJson)
        assertEquals("fixture-cipher-text", document.mcpSecrets?.get("bearer_mcp-roundtrip"))
        assertEquals(EtaBackupDocument.SCHEMA_VERSION, document.schemaVersion)

        // 模拟损坏后重建的空库 + 空凭据：这是用户遇到「恢复备份后 MCP 被清空」的现场。
        dao.delete("mcp-roundtrip")
        context.getSharedPreferences("eta_mcp_secrets", Context.MODE_PRIVATE).edit().clear().commit()

        val imported = EtaBackupRepository.import(context, ByteArrayInputStream(output.toByteArray()))
        assertEquals(1, imported.mcpServerCount)
        val restored = dao.servers().single()
        assertEquals("mcp-roundtrip", restored.id)
        assertEquals("fixture-mcp", restored.name)
        assertEquals("https://example.invalid/mcp", restored.url)
        assertEquals(toolsJson, restored.toolsJson)
        assertEquals("[\"chat\"]", restored.enabledToolNamesJson)
        assertEquals(11L, restored.createdAt)
        assertEquals(2, restored.sortOrder)
        val prefs = context.getSharedPreferences("eta_mcp_secrets", Context.MODE_PRIVATE)
        assertEquals("fixture-cipher-text", prefs.getString("bearer_mcp-roundtrip", null))
        assertEquals("fixture-cipher-headers", prefs.getString("headers_mcp-roundtrip", null))
    }

    @Test
    fun legacyBackupWithoutMcpFieldsKeepsExistingMcpServers() = runBlocking {
        val dao = EtaDatabase.get(context).mcpServerDao()
        dao.insert(
            McpServerEntity(
                id = "keep-existing",
                name = "existing",
                url = "https://example.invalid/existing",
                enabled = true,
                protocolMode = "auto",
                authorizationType = "none",
                toolsJson = "[]",
                enabledToolNamesJson = "[]",
                createdAt = 1L,
                sortOrder = 0,
                lastRefreshedAt = null,
                lastProtocolVersion = null,
                toolsExpireAt = null,
                toolsTruncationReason = null,
            ),
        )
        val legacy = EtaBackupDocument(exportedAt = 0, schemaVersion = 4)
        EtaBackupRepository.import(
            context,
            ByteArrayInputStream(Json.encodeToString(legacy).toByteArray()),
        )
        assertTrue(dao.serverRows().any { it.id == "keep-existing" })
    }
}
