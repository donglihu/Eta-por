package io.github.mangi.eta.config

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrefsRuntimeSecretScrubTest {
    @Test
    fun scrubRemovesLegacyApiKeyAndHeadersButKeepsProjection() {
        val values = mutableMapOf<String, Any?>(
            Prefs.Keys.AGENT_RUNTIME_CONFIG_JSON to
                """{"providerId":"p1","model":"m1","apiKey":"fixture-legacy-key",""" +
                """"customHeaders":[{"name":"Authorization","value":"Bearer fixture"}]}""",
        )

        assertTrue(Prefs.scrubRemoteRuntimeSecrets(mapPreferences(values)))

        val scrubbed = JSONObject(values.getValue(Prefs.Keys.AGENT_RUNTIME_CONFIG_JSON) as String)
        assertEquals("p1", scrubbed.getString("providerId"))
        assertEquals("m1", scrubbed.getString("model"))
        assertEquals("", scrubbed.getString("apiKey"))
        assertEquals(0, scrubbed.getJSONArray("customHeaders").length())
        assertFalse(scrubbed.toString().contains("fixture-legacy-key"))
    }

    @Test
    fun scrubIsNoOpForCleanOrMissingProjection() {
        val clean = mutableMapOf<String, Any?>(
            Prefs.Keys.AGENT_RUNTIME_CONFIG_JSON to
                """{"providerId":"p1","apiKey":"","customHeaders":[]}""",
        )
        assertFalse(Prefs.scrubRemoteRuntimeSecrets(mapPreferences(clean)))
        assertFalse(Prefs.scrubRemoteRuntimeSecrets(mapPreferences(mutableMapOf())))
    }

    @Test
    fun scrubDropsUnparseableLegacyValue() {
        val values = mutableMapOf<String, Any?>(
            Prefs.Keys.AGENT_RUNTIME_CONFIG_JSON to "not-json-fixture-legacy-key",
        )
        assertTrue(Prefs.scrubRemoteRuntimeSecrets(mapPreferences(values)))
        assertFalse(values.containsKey(Prefs.Keys.AGENT_RUNTIME_CONFIG_JSON))
    }

    private fun mapPreferences(values: MutableMap<String, Any?>): SharedPreferences =
        Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { proxy, method, arguments ->
            when (method.name) {
                "getString" -> values[arguments?.get(0) as String] as String?
                    ?: arguments[1] as String?
                "contains" -> values.containsKey(arguments?.get(0) as String)
                "edit" -> mapEditor(values)
                "equals" -> proxy === arguments?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "MapSharedPreferences"
                else -> error("Unexpected SharedPreferences method: ${method.name}")
            }
        } as SharedPreferences

    private fun mapEditor(values: MutableMap<String, Any?>): SharedPreferences.Editor {
        lateinit var editor: SharedPreferences.Editor
        editor = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { _, method, arguments ->
            when (method.name) {
                "putString" -> {
                    values[arguments?.get(0) as String] = arguments[1] as String?
                    editor
                }
                "remove" -> {
                    values.remove(arguments?.get(0) as String)
                    editor
                }
                "commit" -> true
                "apply" -> null
                else -> error("Unexpected Editor method: ${method.name}")
            }
        } as SharedPreferences.Editor
        return editor
    }
}
