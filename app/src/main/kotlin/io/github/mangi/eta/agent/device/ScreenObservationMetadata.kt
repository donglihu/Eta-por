package io.github.mangi.eta.agent.device

import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService.NodeSnapshotStatus
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService.ObservedWindow
import java.util.Locale
import org.json.JSONObject

/**
 * 屏幕观察元数据：决定无障碍服务不可用时能否用 uiautomator dump 兜底，
 * 并把一次观察的节点树状态归一成 ui_tree_status / ui_tree_note（上游 62e58edd 起的口径）。
 *
 * ShellActionOutcomePolicy 已随 Root Shell 滚动证据链（rootScroll）引入，uiautomator dump 的
 * 终态用 [uiTreeStatus] 的 outcome 参数表达同一状态机；其余展示/审计函数按需对齐上游。
 */
internal object ScreenObservationMetadata {
    fun mayUseUiAutomator(
        requested: Boolean,
        accessibilityConnected: Boolean,
        rootAvailable: Boolean,
        virtualDisplay: Boolean,
    ): Boolean = requested && !accessibilityConnected && rootAvailable && !virtualDisplay

    /**
     * 视觉模型遇到空 UI 树时的自动截图兜底判定（移植上游 43df51960）。
     * 只在调用方显式允许、未请求截图、请求了节点树但节点数为 0、模型支持图片且包名未被排除时成立。
     */
    fun shouldAutoAttachScreenshot(
        includeScreenshotRequested: Boolean,
        includeUiTree: Boolean,
        uiNodeCount: Int,
        supportsImageInput: Boolean,
        isExcludedPackage: Boolean,
        allowAutoFallback: Boolean,
    ): Boolean = allowAutoFallback &&
        !includeScreenshotRequested &&
        includeUiTree &&
        uiNodeCount == 0 &&
        supportsImageInput &&
        !isExcludedPackage

    /**
     * 节点树状态机：本次没请求 → not_requested；无障碍给出终态 → 直接用；
     * 否则按 uiautomator dump 的 outcome 区分 timeout/query_failed 与 available/empty；
     * 两条通道都没有 → service_unavailable（对齐上游 ShellActionOutcomePolicy.classify 口径）。
     */
    fun uiTreeStatus(
        requested: Boolean,
        accessibilityStatus: NodeSnapshotStatus?,
        dumpOutcome: ShellActionOutcomePolicy.Outcome?,
        nodeCount: Int,
    ): String = when {
        !requested -> "not_requested"
        accessibilityStatus != null -> accessibilityStatus.name.lowercase(Locale.ROOT)
        dumpOutcome == ShellActionOutcomePolicy.Outcome.TIMED_OUT -> "timeout"
        dumpOutcome == ShellActionOutcomePolicy.Outcome.FAILED -> "query_failed"
        dumpOutcome == ShellActionOutcomePolicy.Outcome.SUCCEEDED -> if (nodeCount > 0) "available" else "empty"
        else -> "service_unavailable"
    }

    /** focus 块：无障碍选窗优先，其次 uiautomator 的顶层包名，两者皆无 → unavailable。 */
    fun focus(window: ObservedWindow?, uiAutomatorPackageName: String?): JSONObject {
        val packageName = if (window != null) window.packageName else uiAutomatorPackageName
        val observedPackageName = packageName?.takeIf(String::isNotBlank)
        return JSONObject()
            .put("package", observedPackageName.orEmpty())
            .put("component", "")
            .put(
                "source",
                when {
                    window != null -> "accessibility"
                    observedPackageName != null -> "uiautomator"
                    else -> "unavailable"
                },
            )
            .put("window_id", window?.windowId ?: JSONObject.NULL)
            .put("display_id", window?.displayId ?: JSONObject.NULL)
            .put("focused", window?.focused ?: JSONObject.NULL)
            .put("active", window?.active ?: JSONObject.NULL)
    }

    fun uiTreeNote(status: String, screenshotAttached: Boolean): String {
        val description = when (status) {
            "not_requested" -> "本次未请求节点树"
            "available" -> "节点树可用"
            "empty" -> "已读取窗口，但没有可用节点；不能据此判断应用不支持当前显示屏"
            "no_window" -> "目标显示屏未返回可观察窗口"
            "root_unavailable" -> "已找到目标窗口，但暂时无法读取根节点"
            "timeout" -> "节点查询超时"
            "busy" -> "上一次节点查询尚未结束"
            "query_failed" -> "节点查询失败"
            else -> "无障碍服务不可用，当前没有节点读取通道"
        }
        if (status == "not_requested" || status == "available") return description
        return description + if (screenshotAttached) {
            "；可结合本次截图观察界面"
        } else {
            "；可请求截图确认当前界面"
        }
    }
}
