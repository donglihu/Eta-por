package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.testsupport.EtaRobolectricTestRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(EtaRobolectricTestRunner::class)
@Config(sdk = [36])
class McpServerConfigJsonTest {
    @Test
    fun parsesClaudeStyleConfigWithBasicAuthorizationHeader() {
        val raw = """
            {
              "mcpServers": {
                "daidai-panel": {
                  "url": "https://mcp.example.com/api/v1/mcp",
                  "headers": { "Authorization": "Basic YXBwOgpzZWNyZXQ=" }
                }
              }
            }
        """.trimIndent()

        val result = McpServerConfigJson.parse(raw)
        assertTrue(result is McpServerConfigParseResult.Success)
        val entries = (result as McpServerConfigParseResult.Success).entries
        assertEquals(1, entries.size)
        val entry = entries.first()
        assertEquals("daidai-panel", entry.name)
        assertEquals("https://mcp.example.com/api/v1/mcp", entry.url)
        assertEquals("Basic YXBwOgpzZWNyZXQ=", entry.headers["Authorization"])
        assertEquals(null, entry.bearerToken)
        assertTrue(entry.enabled)
    }

    @Test
    fun bearerAuthorizationBecomesDedicatedToken() {
        val raw = """{ "mcpServers": { "gh": { "url": "https://api.example.com/mcp", "headers": { "Authorization": "Bearer abc123" } } } }"""

        val entry = (McpServerConfigJson.parse(raw) as McpServerConfigParseResult.Success).entries.single()
        assertEquals("abc123", entry.bearerToken)
        assertEquals(emptyMap<String, String>(), entry.headers)
        assertEquals(
            io.github.mangi.eta.data.model.McpAuthorizationType.BEARER,
            entry.authorizationType,
        )
    }

    @Test
    fun stdioEntriesAreSkippedWithReason() {
        val raw = """
            { "mcpServers": {
                "local": { "command": "npx", "args": ["-y", "some-mcp"] },
                "remote": { "url": "https://api.example.com/mcp" }
            } }
        """.trimIndent()

        val result = McpServerConfigJson.parse(raw) as McpServerConfigParseResult.Success
        assertEquals(listOf("remote"), result.entries.map { it.name })
        assertEquals(1, result.skipped.size)
        assertEquals("local", result.skipped.single().name)
    }

    @Test
    fun reservedHeadersAreDroppedInsteadOfBreakingTheHandshake() {
        val raw = """
            { "mcpServers": { "x": {
                "url": "https://api.example.com/mcp",
                "headers": { "Accept": "text/event-stream", "Mcp-Session-Id": "1", "X-Api-Key": "k" }
            } } }
        """.trimIndent()

        val entry = (McpServerConfigJson.parse(raw) as McpServerConfigParseResult.Success).entries.single()
        assertEquals(mapOf("X-Api-Key" to "k"), entry.headers)
    }

    @Test
    fun headerLinesRoundTripAndRejectReservedNames() {
        val rendered = McpServerConfigJson.renderHeaderLines(mapOf("X-Api-Key" to "k", "Authorization" to "Basic x"))
        assertEquals("Authorization: Basic x\nX-Api-Key: k", rendered)
        assertEquals(
            mapOf("Authorization" to "Basic x", "X-Api-Key" to "k"),
            McpServerConfigJson.parseHeaderLines(rendered),
        )
        val failure = runCatching { McpServerConfigJson.parseHeaderLines("Mcp-Name: n") }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun brokenJsonReturnsFailureInsteadOfThrowing() {
        val result = McpServerConfigJson.parse("{ not json")
        assertTrue(result is McpServerConfigParseResult.Failure)
    }
}
