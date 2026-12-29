package io.github.mangi.eta.agent.mcp.server

import android.content.Context
import android.os.SystemClock
import android.view.Display
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityKeeper
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.GuiControlCoordinator
import io.github.mangi.eta.agent.runtime.GuiControlStatus
import io.github.mangi.eta.agent.tool.AgentLocalTools
import io.github.mangi.eta.agent.tool.AgentToolRequirements
import io.github.mangi.eta.agent.tool.ToolExecutionDecision
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.eta.core.AndroidAgentLogger
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.json.JSONObject

/**
 * 外部 MCP 客户端共享的一份工具执行上下文。MCP 2026-07-28 无会话，
 * observation_id、终端 session_id 等句柄都作为普通参数往返，因此一份长生命周期的 [AgentLocalTools] 即可承载。
 * 调用逐个串行，避免外部并发请求同时操作屏幕或终端会话。
 */
internal class McpExternalSession(
    context: Context,
    allowRoot: () -> Boolean,
    onGuiStatus: (GuiControlStatus) -> Unit,
) : AutoCloseable {
    private val runId: String = "mcp-external-${UUID.randomUUID()}"
    private val appContext = context.applicationContext
    private val controller = AgentRunController()
    private val guiRun = GuiControlCoordinator.shared.openRun(runId, controller, onGuiStatus)
    private val lock = ReentrantLock(true)
    @Volatile private var lastGuiAtMs = 0L
    @Volatile private var usedVirtualDisplay = false
    private val rootAvailable = { allowRoot() && RootAccess.isGranted }
    private val tools = AgentLocalTools(
        context = appContext,
        logger = AndroidAgentLogger,
        browserRunId = runId,
        memoryToolsEnabled = { false },
        memoryWritable = false,
        guiControl = guiRun,
        rootAvailable = rootAvailable,
        beforeToolExecution = ::beforeToolExecution,
    )

    init {
        // 供胶囊停止键按 GUI 操作权持有者 runId 找到本会话（见 companion）。
        activeSession = this
    }

    fun execute(name: String, arguments: JSONObject): AgentModelClient.ToolResult = lock.withLock {
        val call = AgentModelClient.ToolCall(id = "mcp-${UUID.randomUUID()}", name = name, argumentsJson = arguments.toString())
        try {
            tools.execute(call)
        } finally {
            if (AgentToolRequirements.requiresGuiControl(name)) {
                lastGuiAtMs = SystemClock.elapsedRealtime()
                if (VirtualDisplayController.currentDisplayId() != Display.DEFAULT_DISPLAY) usedVirtualDisplay = true
            }
        }
    }

    /**
     * 外部 Agent 常常忘记 release_gui；空闲超时后代为释放，避免锁住 Eta 自己的对话。
     * 外部会话没有"运行结束"时机，因此同时回收本会话用过的后台虚拟屏，对齐 Eta 运行结束时的清理。
     */
    fun releaseGuiIfIdle(idleMs: Long) {
        if (SystemClock.elapsedRealtime() - lastGuiAtMs < idleMs) return
        releaseGuiBetweenCalls()
    }

    /**
     * 胶囊停止键的安全释放入口：外部会话持有画布时，用户点停止释放操作权
     * 并回收虚拟屏，走与空闲回收完全相同的链路（release_gui 工具 +
     * [releaseVirtualDisplayIfUnowned]）。
     *
     * 刻意不做「取消」：[controller] 是会话级长生命周期对象，cancel() 置位后
     * 永不复位，[close] 还会关掉 tools/guiRun——两者都会把整个 MCP 会话毒死
     * 到服务重启为止，不是「停下当前这一步」的语义。在途单次工具调用持有
     * [lock]，tryLock 失败即放弃（不阻塞胶囊所在的主线程、也不强行打断
     * 正在执行的手势/命令）；停止只在两次调用之间生效，外部客户端之后仍可
     * 重新 acquire_gui——这是释放，不是封禁。
     *
     * 在后台线程执行：release_gui 与虚拟屏回收可能走 shell，不能堵主线程。
     * @return 是否已受理（持有者确为本会话）；受理不等于已释放完成。
     */
    private fun releaseGuiForCapsuleStop(): Boolean {
        if (GuiControlCoordinator.shared.state.value.ownerRunId != runId) return false
        Thread({ releaseGuiBetweenCalls() }, "eta-mcp-capsule-stop").apply {
            isDaemon = true
            start()
        }
        return true
    }

    /** 仅当没有工具调用在途时释放操作权并回收虚拟屏；调用在途时直接放弃。 */
    private fun releaseGuiBetweenCalls() {
        val ownsGui = GuiControlCoordinator.shared.state.value.ownerRunId == runId
        if (!ownsGui && !usedVirtualDisplay) return
        if (!lock.tryLock(0, TimeUnit.MILLISECONDS)) return
        try {
            if (ownsGui) {
                tools.execute(AgentModelClient.ToolCall(id = "mcp-idle-release", name = "release_gui", argumentsJson = "{}"))
            }
            releaseVirtualDisplayIfUnowned()
        } catch (_: RuntimeException) {
        } finally {
            lock.unlock()
        }
    }

    // shortcut: 检查与回收之间 Eta 自身运行可能恰好取得操作权，届时它会收到 DISPLAY_UNAVAILABLE 并重新启动应用；需要严格互斥时改为在协调器锁内回收。
    private fun releaseVirtualDisplayIfUnowned() {
        val gui = GuiControlCoordinator.shared
        val state = gui.state.value
        if (!usedVirtualDisplay || state.ownerRunId != null || state.userPaused) return
        usedVirtualDisplay = false
        // 之后有 Eta 自身运行接手过手机时，虚拟屏可能仍在其阶段间使用，交由它结束时回收
        if (gui.lastOwnerRunId != runId) return
        VirtualDisplayController.release(appContext, rootAvailable)
    }

    override fun close() {
        if (activeSession === this) activeSession = null
        controller.cancel()
        tools.close()
        guiRun.close()
        runCatching { releaseVirtualDisplayIfUnowned() }
    }

    companion object {
        /**
         * 当前 MCP 外部会话（至多一个，由 EtaMcpServerHost 持有）。
         * 胶囊停止键只能拿到 GUI 操作权持有者的 runId，靠这里反查会话实例；
         * runId 不匹配一律不受理，避免停错会话。
         */
        @Volatile
        private var activeSession: McpExternalSession? = null

        /** 胶囊停止：[ownerRunId] 确为当前外部会话时受理释放，见实例方法说明。 */
        fun releaseGuiForCapsuleStop(ownerRunId: String): Boolean {
            val session = activeSession ?: return false
            if (session.runId != ownerRunId) return false
            return session.releaseGuiForCapsuleStop()
        }
    }

    private fun beforeToolExecution(toolName: String): ToolExecutionDecision {
        // 确认通知在 SystemUI 中无法保护；等待确认期间冻结屏幕工具，防止外部 Agent 自己下拉通知点"允许"
        if (AgentToolRequirements.requiresGuiControl(toolName) && McpServerConfirmation.hasPending()) {
            return ToolExecutionDecision.Reject("CONFIRMATION_PENDING", "手机主人正在确认一项敏感调用，确认结束前屏幕工具暂不可用；稍后重试")
        }
        if (!AgentToolRequirements.requiresAccessibility(toolName)) return ToolExecutionDecision.Allow
        val accessibility = AgentAccessibilityKeeper.ensureEnabledForGuiOperation(appContext)
        return if (accessibility.available) {
            ToolExecutionDecision.Allow
        } else {
            ToolExecutionDecision.Reject(accessibility.code, accessibility.message)
        }
    }
}
