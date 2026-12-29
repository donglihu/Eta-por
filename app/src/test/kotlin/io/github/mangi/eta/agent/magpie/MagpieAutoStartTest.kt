package io.github.mangi.eta.agent.magpie

import android.content.SharedPreferences
import io.github.mangi.eta.config.Prefs
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MagpieAutoStartTest {
    @Test
    fun decideAutoStartStartsOnlyWhenEnabledInstalledAndStopped() {
        assertEquals(
            MagpieAutoStartDecision.START,
            MagpieGatewayHost.decideAutoStart(
                enabled = true,
                installed = true,
                runState = MagpieRunState.STOPPED,
            ),
        )
    }

    @Test
    fun decideAutoStartSkipsWhenSwitchOff() {
        assertEquals(
            MagpieAutoStartDecision.SKIP_DISABLED,
            MagpieGatewayHost.decideAutoStart(
                enabled = false,
                installed = true,
                runState = MagpieRunState.STOPPED,
            ),
        )
        // 开关关时不关心安装与运行态，一律跳过。
        assertEquals(
            MagpieAutoStartDecision.SKIP_DISABLED,
            MagpieGatewayHost.decideAutoStart(
                enabled = false,
                installed = false,
                runState = MagpieRunState.RUNNING_MANAGED,
            ),
        )
    }

    @Test
    fun decideAutoStartSkipsWhenNotInstalled() {
        assertEquals(
            MagpieAutoStartDecision.SKIP_NOT_INSTALLED,
            MagpieGatewayHost.decideAutoStart(
                enabled = true,
                installed = false,
                runState = MagpieRunState.STOPPED,
            ),
        )
    }

    @Test
    fun decideAutoStartSkipsWhenAlreadyRunningOrStarting() {
        listOf(
            MagpieRunState.RUNNING_MANAGED,
            MagpieRunState.RUNNING_EXTERNAL,
            MagpieRunState.STARTING,
        ).forEach { runState ->
            assertEquals(
                MagpieAutoStartDecision.SKIP_ALREADY_RUNNING,
                MagpieGatewayHost.decideAutoStart(
                    enabled = true,
                    installed = true,
                    runState = runState,
                ),
            )
        }
    }

    @Test
    fun autoStartSwitchDefaultsOffAndPersists() {
        val values = mutableMapOf<String, Any?>()
        val preferences = mapPreferences(values)

        // 从未写过：默认关；配置不可用时同样按关处理。
        assertFalse(Prefs.magpieAutoStartWithEta(preferences))
        assertFalse(Prefs.magpieAutoStartWithEta(null))

        assertTrue(Prefs.putMagpieAutoStartWithEta(preferences, true))
        assertTrue(Prefs.magpieAutoStartWithEta(preferences))
        assertEquals(true, values[Prefs.Keys.MAGPIE_AUTO_START_WITH_ETA])

        assertTrue(Prefs.putMagpieAutoStartWithEta(preferences, false))
        assertFalse(Prefs.magpieAutoStartWithEta(preferences))
    }

    private fun mapPreferences(values: MutableMap<String, Any?>): SharedPreferences =
        Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { proxy, method, arguments ->
            when (method.name) {
                "getBoolean" -> values[arguments?.get(0) as String] as Boolean?
                    ?: arguments[1] as Boolean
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
                "putBoolean" -> {
                    values[arguments?.get(0) as String] = arguments[1] as Boolean
                    editor
                }
                "remove" -> {
                    values.remove(arguments?.get(0) as String)
                    editor
                }
                "commit" -> true
                "apply" -> Unit
                "equals" -> editor === arguments?.firstOrNull()
                "hashCode" -> System.identityHashCode(editor)
                "toString" -> "MapSharedPreferencesEditor"
                else -> error("Unexpected SharedPreferences.Editor method: ${method.name}")
            }
        } as SharedPreferences.Editor
        return editor
    }
}
