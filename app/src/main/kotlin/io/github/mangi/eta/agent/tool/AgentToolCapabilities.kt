package io.github.mangi.eta.agent.tool

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.accessibility.AccessibilityProtectionClient
import io.github.mangi.eta.agent.appfunctions.AppFunctionNativeBridge
import io.github.mangi.eta.agent.appfunctions.AppFunctionsTool
import io.github.mangi.eta.agent.device.AgentNotificationHistoryService
import io.github.mangi.eta.agent.device.RootAccessState
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.eta.config.Prefs
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** 每轮冻结的运行条件；不包含用户开关，也不触发授权请求。 */
internal data class AgentToolCapabilities(
    val rootAvailable: Boolean,
    val rootState: RootAccessState? = null,
    val lsposedAvailable: Boolean = false,
    val accessibilityAvailable: Boolean = true,
    val accessibilityRecoveryAvailable: Boolean = false,
    val notificationsAllowed: Boolean = true,
    val usageAllowed: Boolean = true,
    val locationAllowed: Boolean = true,
    val colorOs: Boolean = true,
    val calendarReadable: Boolean = true,
    val calendarWritable: Boolean = true,
    val flashlightAvailable: Boolean = true,
    val hotspotAvailable: Boolean = true,
    val nfcAvailable: Boolean = true,
    val nightLightAvailable: Boolean = true,
    val appFunctionsSdkSupported: Boolean = true,
    val appFunctionsNativeReady: Boolean = false,
    /** `null` 表示测试/未扫描默认态；空列表表示本机实测无支持 AppFunctions 的应用（模型目录隐藏以保零开销）。 */
    val appFunctionProviders: List<String>? = null,
    val vivo: Boolean = false,
    val virtualDisplayAvailable: Boolean = true,
    val virtualScreenEnabled: Boolean = false,
    val virtualScreenFallbackEnabled: Boolean = false,
    val virtualUiTreeAvailable: Boolean = true,
    /** 设置页「应用运行时透视」开关；默认 false（fail-safe），真实运行由 capture 读 Prefs。 */
    val runtimeInspectorEnabled: Boolean = false,
    /**
     * Plan 模式标记：**只用于注入提示词**。
     *
     * 执行边界不在这里：写类工具照常声明、照常可调用，改不改动作由模型的自约束与
     * 既有的危险动作审查闸门（审批卡）决定，不再按工具名做目录级硬过滤。
     */
    val planMode: Boolean = false,
    /**
     * Goal 模式标记（runMode=2）：与 [planMode] 互斥。
     *
     * 只用于目录声明 `update_goal` 与注入目标约束；执行边界仍由审批闸门 + 提示词决定。
     * 计划闸门不看这个位——目标模式不要求先交清单，任何副作用工具照常可调。
     */
    val goalMode: Boolean = false,
    /**
     * 开跑时会话里是否已经有「目标 + 验收条件」。
     *
     * 只给目标闸门用：没有目标就先逼模型 `update_goal`（对齐 Nexo 的 create），
     * 有目标则整轮放行，不再要求重复声明终点。
     */
    val goalEstablished: Boolean = false,
) {
    val appFunctionsAvailable: Boolean
        get() = appFunctionsSdkSupported && (rootAvailable || appFunctionsNativeReady)

    fun unavailableCode(name: String): String? {
        if (name in setOf(
                "get_flashlight",
                "set_flashlight"
            ) && !flashlightAvailable
        ) return "DEVICE_UNSUPPORTED"
        if (name in setOf(
                "get_hotspot",
                "set_hotspot"
            ) && !hotspotAvailable
        ) return "DEVICE_UNSUPPORTED"
        if (name == AppFunctionsTool.TOOL_NAME) {
            if (!appFunctionsSdkSupported) return "DEVICE_UNSUPPORTED"
            if (!rootAvailable && !appFunctionsNativeReady) return "ROOT_REQUIRED"
            if (appFunctionProviders != null && appFunctionProviders.isEmpty()) return "NO_APP_FUNCTION_PROVIDERS"
            return null
        }
        val requirement = AgentToolRequirements.find(name) ?: return "UNKNOWN_TOOL"
        // runtime_inspect 不在目录层按开关隐藏：隐藏后模型只会得到 TOOL_NOT_AVAILABLE
        // 并误判「工具档未开放」。照常声明（仍需 Root），开关关闭时执行侧返回
        // RUNTIME_INSPECTOR_DISABLED 并指引去设置开启（ArtseekRuntimeInspector）。
        if (requirement.rootRequirement == RootRequirement.REQUIRED && !rootAvailable) return "ROOT_REQUIRED"
        if (requirement.lsposedRequirement == LsposedRequirement.REQUIRED && !lsposedAvailable) return "LSPOSED_REQUIRED"
        if (requirement.colorOs && !colorOs && !(vivo && requirement.vivoAlternative)) return "DEVICE_UNSUPPORTED"
        if (requirement.accessibility && !accessibilityAvailable && !accessibilityRecoveryAvailable) {
            return "ACCESSIBILITY_UNAVAILABLE"
        }
        return when (requirement.systemAccess) {
            ToolSystemAccess.CALENDAR_READ -> if (rootAvailable || calendarReadable) null else "CALENDAR_PERMISSION_REQUIRED"
            ToolSystemAccess.CALENDAR_WRITE -> if (rootAvailable || calendarWritable) null else "CALENDAR_PERMISSION_REQUIRED"
            ToolSystemAccess.NONE -> null
            ToolSystemAccess.NOTIFICATIONS -> if (notificationsAllowed ||
                (rootAvailable && (name == "recent_notifications" ||
                        (name == "search_personal_orders" && colorOs)))
            ) null else "NOTIFICATION_ACCESS_REQUIRED"

            ToolSystemAccess.USAGE -> if (usageAllowed) null else "APP_USAGE_ACCESS_REQUIRED"
            ToolSystemAccess.LOCATION -> if (locationAllowed) null else "LOCATION_PERMISSION_REQUIRED"
        }
    }

    fun project(tools: JSONArray): JSONArray {
        // MCP 服务器管理工具与 expert_manage 同口径无条件声明（无能力开关、不需 Root）；
        // 声明统一收在这里追加，避免目录构建处漏挂导致工具对模型不可见。
        // 已声明时不重复追加（目录侧将来显式挂载时这里自动让位）。
        val declared = (0 until tools.length()).mapNotNullTo(mutableSetOf()) { index ->
            tools.optJSONObject(index)?.optJSONObject("function")?.optString("name")
        }
        if (io.github.mangi.eta.agent.mcp.McpServerManageToolCatalog.toolNames.none { it in declared }) {
            io.github.mangi.eta.agent.mcp.McpServerManageToolCatalog.appendTo(tools)
        }
        val rootProjected = AgentToolRequirements.project(tools, rootAvailable)
        return JSONArray().also { visible ->
            for (index in 0 until rootProjected.length()) {
                val tool = rootProjected.getJSONObject(index)
                val name = tool.getJSONObject("function").getString("name")
                if (unavailableCode(name) == null) {
                    if (name in setOf(
                            "get_device_state",
                            "set_device_state"
                        ) && (!nfcAvailable || !nightLightAvailable)
                    ) {
                        val target = tool.getJSONObject("function").getJSONObject("parameters")
                            .getJSONObject("properties").getJSONObject("target")
                        target.put(
                            "enum",
                            JSONArray(SystemStateControls.targets.filterNot { it == "nfc" && !nfcAvailable || it == "night_light" && !nightLightAvailable })
                        )
                    }
                    enrichAppFunctionsDescriptionIfNeeded(tool.getJSONObject("function"), name)
                    visible.put(tool)
                }
            }
        }
    }

    private fun enrichAppFunctionsDescriptionIfNeeded(function: JSONObject, name: String) {
        val providers = appFunctionProviders
        if (name != AppFunctionsTool.TOOL_NAME || providers.isNullOrEmpty()) return
        val preview = buildString {
            providers.take(MAX_DESCRIPTION_APP_FUNCTION_PROVIDERS).forEachIndexed { index, pkg ->
                if (index > 0) append("、")
                append(pkg)
            }
            if (providers.size > MAX_DESCRIPTION_APP_FUNCTION_PROVIDERS) {
                append(" 等 ").append(providers.size).append(" 个应用")
            }
        }
        val base = function.optString("description")
        function.put("description", "$base 已检测应用：$preview。")
    }

    companion object {
        private const val MAX_DESCRIPTION_APP_FUNCTION_PROVIDERS = 8

        fun isVivoDevice(): Boolean = Build.MANUFACTURER.equals("vivo", ignoreCase = true)

        fun isColorOsDevice(): Boolean = Build.MANUFACTURER.lowercase(Locale.ROOT) in
                setOf("oppo", "oneplus", "realme")

        fun capture(context: Context): AgentToolCapabilities {
            val root = RootAccess.state.value
            val settings =
                kotlinx.coroutines.runBlocking { io.github.mangi.eta.data.datastore.SettingsDataStore.settings() }
            return AgentToolCapabilities(
                rootAvailable = root.isGranted,
                rootState = root,
                lsposedAvailable = EtaApp.serviceInstance != null,
                accessibilityAvailable = AgentAccessibilityService.isAvailable(),
                accessibilityRecoveryAvailable = EtaApp.serviceInstance != null &&
                    AccessibilityProtectionClient.isEnabled(context),
                notificationsAllowed = AgentNotificationHistoryService.isEnabled(context),
                usageAllowed = AgentPersonalContextTools.hasUsageAccess(context),
                // 读取最近位置只需要前台定位权限；后台定位不是这个工具的前置条件。
                locationAllowed = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                    context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED,
                colorOs = isColorOsDevice(),
                vivo = isVivoDevice(),
                // 后台虚拟屏后端：Android 14+ 且 Root / LSPosed 至少一条通道（灵屏已下线，不再看灵屏开关）。
                virtualDisplayAvailable = CanvasRoutingPolicy.supportsBackgroundDisplay(Build.VERSION.SDK_INT) &&
                    VirtualDisplayController.isBackendAvailable(root.isGranted, EtaApp.serviceInstance != null),
                // 模型侧契约只认设置页「后台虚拟屏」这一个开关（旧 DataStore 的 virtualScreenEnabled 已下线），
                // 否则开关打开后提示词里的画布契约段永远不注入。
                virtualScreenEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED),
                // 灵屏下线后不存在「主屏回退授权」这一层，固定 false，避免提示词再冒出回退话术。
                virtualScreenFallbackEnabled = false,
                runtimeInspectorEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_RUNTIME_INSPECTOR_ENABLED),
                calendarReadable = io.github.mangi.eta.agent.device.CalendarPermissions.granted(context, false),
                calendarWritable = io.github.mangi.eta.agent.device.CalendarPermissions.granted(context, true),
                flashlightAvailable = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH),
                hotspotAvailable = Build.VERSION.SDK_INT >= 36,
                nfcAvailable = context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC),
                nightLightAvailable = context.resources.getIdentifier("config_nightDisplayAvailable", "bool", "android").let { it != 0 && context.resources.getBoolean(it) },
                appFunctionsSdkSupported = Build.VERSION.SDK_INT >= 36,
                appFunctionsNativeReady = AppFunctionNativeBridge.isNativeReady(context),
                appFunctionProviders = if (Build.VERSION.SDK_INT >= 36) {
                    AppFunctionNativeBridge.listInstalledProviderPackages(context)
                } else {
                    emptyList()
                },
            )
        }
    }
}
