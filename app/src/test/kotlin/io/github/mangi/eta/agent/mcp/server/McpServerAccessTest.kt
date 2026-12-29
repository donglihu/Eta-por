package io.github.mangi.eta.agent.mcp.server

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class McpServerAccessTest {
    private val token = "eta_test_token"

    private val loopback = InetAddress.getByName("127.0.0.1")

    private fun request(
        headers: Map<String, String> = mapOf("host" to "127.0.0.1:8790"),
        remote: InetAddress = loopback,
    ) = McpHttpRequest(
        method = "POST",
        target = "/mcp",
        headers = headers,
        body = ByteArray(0),
        remoteAddress = remote,
    )

    private fun denied(decision: McpServerAccess.Decision): McpServerAccess.Decision.Denied =
        decision as McpServerAccess.Decision.Denied

    private fun allowed(decision: McpServerAccess.Decision): Boolean =
        decision is McpServerAccess.Decision.Allowed

    @Test
    fun defaultRequiresBearerToken() {
        val access = McpServerAccess({ token }, { false })
        assertEquals(401, denied(access.check(request())).status)
        assertEquals(
            401,
            denied(access.check(request(mapOf("host" to "127.0.0.1:8790", "authorization" to "Bearer wrong")))).status,
        )
        assertTrue(allowed(access.check(request(mapOf("host" to "127.0.0.1:8790", "authorization" to "Bearer $token")))))
        val unavailable = McpServerAccess({ null }, { false })
        assertEquals(503, denied(unavailable.check(request())).status)
    }

    @Test
    fun disabledTokenAcceptsMissingAndArbitraryAuthorization() {
        val access = McpServerAccess({ null }, { false }, requireToken = { false })
        assertTrue(allowed(access.check(request())))
        assertTrue(allowed(access.check(request(mapOf("host" to "127.0.0.1:8790", "authorization" to "Bearer stale")))))
        assertTrue(allowed(access.check(request(mapOf("host" to "127.0.0.1:8790", "authorization" to "Bearer $token")))))
    }

    @Test
    fun disabledTokenKeepsOriginHostAndRemoteChecks() {
        val access = McpServerAccess({ token }, { false }, requireToken = { false })
        assertEquals(
            403,
            denied(access.check(request(mapOf("host" to "127.0.0.1:8790", "origin" to "https://evil.example")))).status,
        )
        assertEquals(403, denied(access.check(request(mapOf("host" to "attacker.example:8790")))).status)
        val lanPeer = InetAddress.getByAddress(byteArrayOf(100, 64, 0, 1))
        assertEquals(403, denied(access.check(request(remote = lanPeer))).status)
        val lanEnabled = McpServerAccess({ token }, { true }, requireToken = { false })
        assertEquals(403, denied(lanEnabled.check(request(remote = InetAddress.getByName("8.8.8.8")))).status)
    }

    @Test
    fun rateLimitWindowSurvivesTokenToggle() {
        var now = 0L
        var requireToken = true
        val access = McpServerAccess({ token }, { false }, requireToken = { requireToken }, clock = { now })
        val bad = request(mapOf("host" to "127.0.0.1:8790", "authorization" to "Bearer nope"))
        repeat(10) { access.check(bad) }
        assertEquals(429, denied(access.check(bad)).status)

        requireToken = false
        assertEquals(429, denied(access.check(bad)).status)
        now += 61_000
        assertTrue(allowed(access.check(bad)))
    }

}
