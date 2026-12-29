package io.github.mangi.eta.agent.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Agent 工具路径的 endpoint 安全策略（M4 收口）：纯 JVM，不碰 Android。 */
class McpEndpointPolicyTest {

    private fun allowed(raw: String): McpEndpointPolicy.Result.Allowed {
        val result = McpEndpointPolicy.evaluate(raw)
        assertTrue("应放行：$raw，实际：$result", result is McpEndpointPolicy.Result.Allowed)
        return result as McpEndpointPolicy.Result.Allowed
    }

    private fun rejected(raw: String): String {
        val result = McpEndpointPolicy.evaluate(raw)
        assertTrue("应拒绝：$raw，实际：$result", result is McpEndpointPolicy.Result.Rejected)
        return (result as McpEndpointPolicy.Result.Rejected).reason
    }

    @Test
    fun publicHttpsAllowedPublicHttpRejected() {
        assertEquals(
            McpEndpointPolicy.HostClass.PUBLIC,
            allowed("https://mcp.example.com/mcp").hostClass,
        )
        assertTrue(rejected("http://mcp.example.com/mcp").contains("https"))
        assertTrue(rejected("http://8.8.8.8:8080/mcp").contains("https"))
    }

    @Test
    fun loopbackHttpAllowedWithoutWarning() {
        listOf(
            "http://127.0.0.1:8080/mcp",
            "http://localhost:3000/mcp",
            "http://[::1]:8080/mcp",
        ).forEach { raw ->
            val result = allowed(raw)
            assertEquals(McpEndpointPolicy.HostClass.LOOPBACK, result.hostClass)
            assertTrue(result.warnings.isEmpty())
        }
    }

    @Test
    fun privateHttpAllowedWithCleartextWarning() {
        listOf(
            "http://192.168.1.10:8080/mcp",
            "http://10.0.0.5/mcp",
            "http://172.16.0.9/mcp",
            // Tailscale CGNAT 与 MagicDNS
            "http://100.88.77.1:18933/mcp",
            "http://mi8.tail1234.ts.net:8080/mcp",
            "http://nas.local:8080/mcp",
            "http://nas:8080/mcp",
            "http://[fd00::1]:8080/mcp",
        ).forEach { raw ->
            val result = allowed(raw)
            assertEquals(raw, McpEndpointPolicy.HostClass.PRIVATE, result.hostClass)
            assertEquals(listOf(McpEndpointPolicy.CLEARTEXT_WARNING), result.warnings)
        }
        // 私有网段 https 不警告
        assertTrue(allowed("https://192.168.1.10/mcp").warnings.isEmpty())
    }

    @Test
    fun metadataAndLinkLocalRejectedEvenOverHttps() {
        listOf(
            "http://169.254.169.254/latest/meta-data/",
            "https://169.254.169.254/mcp",
            "http://169.254.170.2/mcp",
            "http://metadata.google.internal/computeMetadata/v1/",
            "http://[fd00:ec2::254]/mcp",
            "http://[fe80::1]:8080/mcp",
            "http://0.0.0.0:8080/mcp",
            "http://[::]:8080/mcp",
            "http://224.0.0.1/mcp",
            // IPv4-mapped 形式不能绕过元数据拒绝表
            "http://[::ffff:169.254.169.254]/mcp",
        ).forEach { raw -> rejected(raw) }
    }

    @Test
    fun credentialsInUrlAndFragmentRejected() {
        assertTrue(rejected("https://user:pass@mcp.example.com/mcp").contains("账号密码"))
        assertTrue(rejected("https://mcp.example.com/mcp#frag").contains("fragment"))
        rejected("not-a-url")
        rejected("")
        rejected("ftp://mcp.example.com/mcp")
    }

    @Test
    fun redactForDisplayStripsQuery() {
        assertEquals(
            "https://mcp.example.com/mcp?***",
            McpEndpointPolicy.redactForDisplay("https://mcp.example.com/mcp?api_key=secret123"),
        )
        assertEquals(
            "http://192.168.1.10:8080/mcp",
            McpEndpointPolicy.redactForDisplay("http://192.168.1.10:8080/mcp"),
        )
    }
}
