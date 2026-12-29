package io.github.mangi.eta.agent.runtime

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import io.github.mangi.eta.core.AndroidAgentLogger

/**
 * 导出的 bind-only 入口服务（H1 拆分）。
 *
 * 背景：[AgentRuntimeService] 原先 exported=true 且无 permission，任意第三方
 * App 用显式 Intent startService 即可触发暂停/恢复/停止，条件满足时还能用
 * SUPPLEMENT_RUN 注入 prompt 续跑 Agent。现在运行时本体改为 exported=false，
 * 控制类 startService 只剩本应用与本应用 PendingIntent 能到达；
 * 厂商助手 Hook 进程（小布/小爱/蓝心，包签名与本应用不同，不能用 signature
 * 权限挡）改绑本入口服务：
 *
 * - 本服务只接受 bind，不处理任何 startService 动作（收到即自停）；
 * - bind 时内部绑定运行时本体（保持「有客户端绑定则本体不销毁」的旧语义，
 *   并触发本体创建），转交本体共享的 Messenger；
 * - 消息级校验不变：[AgentRuntimeService] 仍按 sendingUid 包名白名单
 *   （本应用 + [io.github.mangi.eta.core.ModuleConfig.AGENT_RUNTIME_ENTRY_PACKAGES]）
 *   决定是否处理，任意 App 即使绑上也发不进有效消息。
 */
internal class AgentRuntimeEntryService : Service() {

    private var runtimeBound = false

    private val runtimeConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit

        override fun onServiceDisconnected(name: ComponentName?) = Unit
    }

    override fun onBind(intent: Intent): IBinder? {
        // 未同意就直接拒绝绑定：外部 App 拿不到 Messenger，绕过界面也起不来。
        if (!AgentRuntimeService.consentAllowsRuntime()) {
            AndroidAgentLogger.info("[consent] 未同意测试协议，拒绝绑定运行时入口服务")
            return null
        }
        if (intent.action != AgentRuntimeWire.ACTION_BIND) return null
        if (!runtimeBound) {
            runtimeBound = bindService(
                Intent(this, AgentRuntimeService::class.java)
                    .setAction(AgentRuntimeWire.ACTION_BIND),
                runtimeConnection,
                Context.BIND_AUTO_CREATE,
            )
            if (!runtimeBound) {
                // 本体绑不上就明确失败（客户端收到 onNullBinding），
                // 不要把 Messenger 交出去让消息在队列里静默过期。
                AndroidAgentLogger.warn("Agent runtime entry failed to bind runtime service")
                return null
            }
        }
        return AgentRuntimeService.sharedMessenger.binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 入口服务不接受任何控制动作：暂停/停止/supplement 只走本体
        // （exported=false）或 Messenger 白名单通道。
        stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (runtimeBound) {
            runCatching { unbindService(runtimeConnection) }
            runtimeBound = false
        }
        super.onDestroy()
    }
}
