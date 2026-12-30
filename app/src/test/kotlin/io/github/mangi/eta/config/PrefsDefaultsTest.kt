package io.github.mangi.eta.config

import io.github.mangi.eta.agent.virtualdisplay.CanvasRoutingPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PrefsDefaultsTest {
    @Test
    fun defaultsMatchRecommendedInitialSettings() {
        assertEquals(
            mapOf(
                Prefs.Keys.POWER_KEY_TAKEOVER to false,
                Prefs.Keys.ASSISTANT_AUTO_CONFIG to false,
                Prefs.Keys.HOTWORD_SELF_HEAL to false,
                Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH to true,
                Prefs.Keys.DOUBLE_FINGER_CIRCLE_TO_SEARCH to false,
                Prefs.Keys.LOCKSCREEN_VOICE_COMMAND to false,
                Prefs.Keys.SCREEN_ON_VOICE_COMMAND to false,
                Prefs.Keys.AGENT_CUSTOM_MODEL to true,
                Prefs.Keys.AGENT_REQUIRE_PREFIX to false,
                Prefs.Keys.AGENT_BORROW_BREENO to false,
                Prefs.Keys.VIVO_CUSTOM_MODEL to true,
                Prefs.Keys.VIVO_REQUIRE_PREFIX to true,
                Prefs.Keys.AGENT_TERMINAL_TOOLS to true,
                Prefs.Keys.AGENT_BROWSER_TOOLS to true,
                Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS to true,
                Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS to true,
                Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS to true,
                Prefs.Keys.AGENT_THINKING_ENABLED to true,
                Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED to true,
                Prefs.Keys.AGENT_SUBAGENT_ENABLED to true,
                Prefs.Keys.AGENT_MIND_ENABLED to true,
                Prefs.Keys.AGENT_MIND_MULTI_SOURCE_ENABLED to true,
                Prefs.Keys.AGENT_MIND_PROACTIVE_NOTIFICATIONS_ENABLED to true,
                // 虚拟屏后端开关：默认 false（与 Prefs.Keys.BOOLEAN_DEFAULTS 同源，规格 §5）。
                // 默认关是刻意的：坐标工具尚未消费 activeDisplayId，后台画布对用户不可见、对模型点不着，
                // 只有用户在设置页显式开启后才走虚拟屏（第三轮复审必修 1）。
                Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED to false,
                // 运行时探针同样默认关：它是调试向能力，需用户在工具页显式开启。
                Prefs.Keys.AGENT_RUNTIME_INSPECTOR_ENABLED to false,
                // 计划批准默认关：保持交清单即执行，开启后每轮需确认（不破坏现有用户）。
                Prefs.Keys.AGENT_PLAN_APPROVAL_REQUIRED to false,
            Prefs.Keys.OVERLAY_FLUID_DOWNGRADE to false,
            ),
            Prefs.Keys.BOOLEAN_DEFAULTS,
        )
        assertFalse(
            Prefs.Keys.BOOLEAN_DEFAULTS.containsKey(Prefs.Keys.POWER_KEY_ASSISTANT_TARGET),
        )
    }

    @Test
    fun defaultVirtualDisplayFlagKeepsLaunchOnMainScreen() {
        // 默认安装（用户没动开关）时 launch_app 必须留在主屏：开关默认 false，路由层直接判 virtual_disabled。
        val defaultEnabled = Prefs.Keys.BOOLEAN_DEFAULTS[Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED]
        assertEquals(false, defaultEnabled)
        val defaultPlan = CanvasRoutingPolicy.decideLaunchPlan(
            virtualDisplayEnabled = defaultEnabled == true,
            backendAvailable = true,
            requested = CanvasRoutingPolicy.RequestedDisplay.AUTO,
            targetPackage = "com.tencent.mm",
            foregroundPackageOnMainDisplay = "com.miui.home",
            ownPackage = "io.github.mangi.eta",
        )
        assertEquals(CanvasRoutingPolicy.CanvasTarget.MAIN_DISPLAY, defaultPlan.target)
        assertEquals("virtual_disabled", defaultPlan.reason)

        // 用户显式打开开关且后端可用，才轮到后台画布（本任务不改变 decideLaunchPlan 语义，只改默认值）。
        val enabledPlan = CanvasRoutingPolicy.decideLaunchPlan(
            virtualDisplayEnabled = true,
            backendAvailable = true,
            requested = CanvasRoutingPolicy.RequestedDisplay.AUTO,
            targetPackage = "com.tencent.mm",
            foregroundPackageOnMainDisplay = "com.miui.home",
            ownPackage = "io.github.mangi.eta",
        )
        assertEquals(CanvasRoutingPolicy.CanvasTarget.VIRTUAL_DISPLAY, enabledPlan.target)
        assertEquals("auto_virtual", enabledPlan.reason)
    }

    @Test
    fun autoCompactionThresholdSnapsToCurrentChoices() {
        // 档位改版后旧值必须吸附到最近的合法档位，不能让 UI 下拉选不中、也不能静默变成关闭。
        assertEquals(listOf(0, 20, 30, 40, 50, 80, 90), Prefs.Keys.AUTO_COMPACTION_TRIGGER_PERCENT_CHOICES)
        assertEquals(80, Prefs.Keys.AUTO_COMPACTION_TRIGGER_PERCENT_DEFAULT)
        assertEquals(90, Prefs.Keys.AUTO_COMPACTION_TRIGGER_PERCENT_MAX)
        assertEquals(0, Prefs.normalizeAutoCompactionPercent(0))
        assertEquals(0, Prefs.normalizeAutoCompactionPercent(-5))
        assertEquals(20, Prefs.normalizeAutoCompactionPercent(5))
        assertEquals(20, Prefs.normalizeAutoCompactionPercent(20))
        assertEquals(20, Prefs.normalizeAutoCompactionPercent(25))
        assertEquals(40, Prefs.normalizeAutoCompactionPercent(40))
        // 旧档位 60/70/85/95 吸附到新档位，不落到 0。
        assertEquals(50, Prefs.normalizeAutoCompactionPercent(60))
        assertEquals(80, Prefs.normalizeAutoCompactionPercent(70))
        assertEquals(80, Prefs.normalizeAutoCompactionPercent(85))
        assertEquals(90, Prefs.normalizeAutoCompactionPercent(95))
        assertEquals(90, Prefs.normalizeAutoCompactionPercent(100))
    }

    @Test
    fun localAgentKeysMatchRuntimeOwnedSettings() {
        assertEquals(
            setOf(
                Prefs.Keys.AGENT_TERMINAL_TOOLS,
                Prefs.Keys.AGENT_BROWSER_TOOLS,
                Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS,
                Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS,
                Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS,
                Prefs.Keys.AGENT_THINKING_ENABLED,
                Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED,
                Prefs.Keys.AGENT_SUBAGENT_ENABLED,
                Prefs.Keys.AGENT_MIND_ENABLED,
                Prefs.Keys.AGENT_MIND_MULTI_SOURCE_ENABLED,
                Prefs.Keys.AGENT_MIND_PROACTIVE_NOTIFICATIONS_ENABLED,
                // 该键必须留在 LOCAL_AGENT_KEYS：设置页写本地、reconcile 推送到 RemotePreferences，
                // hook 侧 Prefs.isEnabled 才读得到（见 Prefs.isEnabled 的 localAgent ?: remote 分支）。
                Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED,
                Prefs.Keys.AGENT_RUNTIME_INSPECTOR_ENABLED,
                Prefs.Keys.AGENT_PLAN_APPROVAL_REQUIRED,
            Prefs.Keys.OVERLAY_FLUID_DOWNGRADE,
            ),
            Prefs.Keys.LOCAL_AGENT_KEYS,
        )
    }
}
