package io.github.mangi.eta.agent.mcp.server

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import io.github.mangi.eta.testsupport.EtaRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(EtaRobolectricTestRunner::class)
@Config(sdk = [36])
class McpServerHostSettingsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun requireTokenDefaultsTrueAndPersistsWithLanInvariant() {
        val prefs = context.getSharedPreferences("eta_mcp_server", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        McpServerHostSettingsRepository.update(context) { McpServerHostSettings() }
        assertTrue(McpServerHostSettingsRepository.settings.value.requireToken)

        val next = McpServerHostSettingsRepository.update(context) { it.copy(requireToken = false, lanEnabled = true) }
        assertEquals(false, next.requireToken)
        assertEquals(false, next.lanEnabled)
        assertEquals(false, prefs.getBoolean("require_token", true))
        assertEquals(false, prefs.getBoolean("lan_enabled", true))
    }
}
