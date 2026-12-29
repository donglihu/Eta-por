package io.github.mangi.eta.agent.runtime

import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import android.annotation.SuppressLint
import android.app.Service
import android.app.ActivityOptions
import android.app.PendingIntent
import io.github.mangi.eta.ui.MainActivity
import android.os.Build
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.window.OnBackInvokedDispatcher
import android.window.OnBackInvokedCallback
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.itos.coui.effect.LocalCouiContourGlowEnabled
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.mcp.server.McpExternalSession
import io.github.mangi.eta.agent.media.AgentImageCodec
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.agent.overlay.AgentGestureOverlayLayer
import io.github.mangi.eta.agent.overlay.AgentHapticFeedback
import io.github.mangi.eta.agent.overlay.AgentOverlayCapsule
import io.github.mangi.eta.agent.overlay.AgentOverlayClearance
import io.github.mangi.eta.agent.overlay.AgentOverlayGlow
import io.github.mangi.eta.agent.overlay.AgentOverlayPhase
import io.github.mangi.eta.agent.overlay.AgentOverlayState
import io.github.mangi.eta.agent.overlay.AgentOverlayStatus
import io.github.mangi.eta.agent.overlay.AgentOverlayVisibilityPolicy
import io.github.mangi.eta.agent.overlay.AgentResultCard
import io.github.mangi.eta.agent.overlay.ScreenCornerRadii
import io.github.mangi.eta.agent.overlay.applyEvent
import io.github.mangi.eta.agent.display.VirtualScreenSession
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplaySnapshot
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.ModuleConfig
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.data.repository.AppearanceSettingsRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.ui.app.AgentAppTheme
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled

/**
 * 模块进程内的通用 Agent Runtime。
 *
 * Hook 入口只发送请求和接收结果；模型调用、工具执行、运行状态浮窗都在本服务中完成。
 */
internal class AgentRuntimeService : Service(), LifecycleOwner, SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    private val mainHandler = Handler(Looper.getMainLooper())
    private val resultIo = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "agent-result-io") }

    init {
        activeInstance = this
    }
    private lateinit var islandBridge: AgentRuntimeIslandBridge

    /** 进行中的会话，按 runId 索引；同一时刻最多 [MAX_CONCURRENT_RUNS] 个。 */
    private val sessions = linkedMapOf<String, AgentRuntimeSession>()

    private fun sessionFor(runId: String): AgentRuntimeSession? = sessions[runId]

    private data class RunningSessionInfo(val runId: String, val conversationId: String, val title: String)

    /** 运行中会话的展示信息：胶囊展开后点一条就能跳回对应会话。 */
    private val runningSessionInfo = linkedMapOf<String, RunningSessionInfo>()



    /**
     * 按当前 sessions 清理「在跑什么」的展示索引。
     *
     * 本地适配：上游把运行清单投影在 RuntimeRunRegistry 里，本地保留 runningSessionInfo
     * 作为结束通知标题与会话跳转的来源；浮窗状态 AgentOverlayState 与上游一致，不携带会话清单。
     */
    private fun syncRunningSessions() {
        runningSessionInfo.keys.retainAll(sessions.keys.toSet())
    }

    /**
     * 任务收尾：按上游口径判定是否改显半屏结果卡片（复制／完成／打开画面）。
     *
     * 上游：本 run 执行过前台 GUI 工具、且未被「Eta 前台让位」抑制时才弹卡；
     * 否则撤掉胶囊与边缘光直接收尾。
     */
    private fun enterFinalState(
        finalState: AgentOverlayState,
        handoffSource: String? = null,
        hasExecutedForegroundTool: Boolean = false,
        allowResultCard: Boolean = true,
    ) {
        // 常亮重算必须早于下面的并发早退：A 结束、B 仍在跑但已暂停时，
        // 若跳过重算，屏幕唤醒锁会一直持有到下一次任意触发。
        updateKeepScreenOn()
        // 并发时还有别的会话在跑：这一次收尾不该投影到胶囊（会把它改写成别人的终态），
        // 也不撤窗、不盖卡（会遮住正在展示的那个会话）。上游有 GUI 锁天然互斥，本地没有。
        if (runningSessionCount() > 0) return
        state.value = finalState

        // 上游用「本次收尾 run 自己的」handoff.source 与 per-run 标志判定，
        // 而不是当前展示的会话：收尾时该会话已被 retireSession 摘掉。
        // allowResultCard=false 用于停止/失败路径：上游只有 postTerminalOverlay 会弹卡。
        if (allowResultCard && AgentOverlayVisibilityPolicy.shouldShowResultCard(
                hasExecutedForegroundTool = hasExecutedForegroundTool,
                handoffSource = handoffSource,
                etaUiInForeground = MainActivity.isInForeground,
            )
        ) {
            // 撤掉胶囊和边缘光，改显半屏结果卡片。
            capsuleExpanded.value = false
            removeAmbientWindows()
            if (windowManager == null && (AgentAccessibilityService.current() != null || Settings.canDrawOverlays(this))) {
                windowManager = overlayContext().getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            }
            windowManager?.let(::showResultCard) ?: dismissAndStop()
            mainHandler.removeCallbacksAndMessages(hideToken)
        } else {
            dismissAndStop()
        }
    }

    /**
     * 本地适配：上游用 `displayedRun`（GuiControl 所有者）决定窗口投影哪一次运行。
     *
     * 取「虚拟屏绑定的那个 run」对应的会话；没有虚拟屏绑定（纯普通会话）时，
     * 才回落到第一个活跃会话——窗口投影只是展示，不承载用户输入投递，
     * 回落不会造成串台。真正需要精确目标的投递路径（胶囊插话、通知卡插入）
     * 一律走 [controlRunId] 或显式 conversationKey，不用这里的回落值。
     */
    private fun displayedSession(): AgentRuntimeSession? {
        val bound = VirtualScreenSession.state.value.activeRunId
            ?.let { runId -> sessions[runId] }
            ?.takeIf { session -> !session.isTerminal }
        return bound ?: sessions.values.firstOrNull { session -> !session.isTerminal }
    }

    /** 这次 run 的 handoff 来源：与上游 `run.request.handoff.source` 同义。 */
    private fun sessionHandoffSource(session: AgentRuntimeSession?): String? =
        session?.handoffSource

    /**
     * 收尾：撤掉浮窗，没有任务在跑时归还虚拟屏并退出服务。
     *
     * 与上游同序：先 removeOverlayWindows()（否则 stopSelf 不销毁仍被绑定的服务，
     * 胶囊/结果卡会以透明窗口形式继续盖在屏幕上吃触摸），再 release 虚拟屏，最后 stopSelf。
     * 并发中不能把别人的 run 一起带走，因此保留本地的前置判断。
     */
    private fun dismissAndStop() {
        // 并发保护：还有别的会话在跑时不能撤窗——本地是 sessions 并发模型，
        // 撤窗会把正在展示的另一个会话的胶囊与边缘光一起拆掉（上游有 GUI 锁，不存在此场景）。
        if (runningSessionCount() > 0 || hasFreshPendingStart()) return
        // stopSelf 不会销毁仍被客户端绑定的服务；窗口关闭后不再保留完整请求与结果历史。
        // 必须放在并发早退之后：早退时窗口还在，补充/续接上下文不能提前清掉。
        lastCompletedRunContext = null
        removeOverlayWindows()
        if (VirtualDisplayController.snapshots.value.active && !guiOwnedOutsideRuntime()) {
            runCatching { VirtualDisplayController.release(this) }
        }
        stopSelf()
    }

    /**
     * 手机操作权在本服务之外的运行手中（Eta MCP 服务的外部会话）时，虚拟屏归它使用，不能随本服务回收。
     * 本服务自身仍不参与操作权排队：暂停/继续语义保持原样，只借用协调器的所有者信息。
     */
    private fun guiOwnedOutsideRuntime(): Boolean =
        GuiControlCoordinator.shared.state.value.ownerRunId?.let { owner -> sessions[owner] == null } == true

    /** 仍在运行的会话数（含正在收尾的）。 */
    private fun runningSessionCount(): Int = sessions.values.count { session -> !session.isTerminal }
    private var startRequestGeneration = 0L
    /** 并发准备槽位：每个 run 各占一个，后来的请求不会把前一个顶掉。 */
    private val pendingStartRequests = linkedMapOf<String, PendingStartRequest>()

    /**
     * 是否有仍在有效期内、正在准备的启动请求。
     *
     * 不能直接用 `isNotEmpty()`：准备线程里有 `runBlocking` 读配置与图片物化，
     * 一旦挂死条目会永久驻留，把收尾路径全部卡住（结果卡点不掉、虚拟屏不归还、服务不停）。
     */
    private fun hasFreshPendingStart(): Boolean {
        val now = System.currentTimeMillis()
        return pendingStartRequests.values.any { pending -> now - pending.createdAt < PENDING_START_TTL_MS }
    }

    /**
     * 回收准备超时的启动请求：关闭请求体并向客户端回一个明确的失败结果。
     *
     * 准备线程若在 `beforePublish` 之外挂死，条目会永久留在表里；不回收会让对应会话
     * 永远拿不到结果，也会让 [hasFreshPendingStart] 之外的清理失去依据。
     * 返回真正回收的条数。
     */
    private fun pruneStalePendingStarts(): Int {
        val now = System.currentTimeMillis()
        val stale = pendingStartRequests.values
            .filter { pending -> now - pending.createdAt >= PENDING_START_TTL_MS }
        if (stale.isEmpty()) return 0
        stale.forEach { pending ->
            val runId = pending.incoming.request.runId
            if (pendingStartRequests[runId] === pending) pendingStartRequests.remove(runId)
            runCatching { pending.incoming.close() }
            sendResultTo(
                pending.replyTo,
                AgentRuntimeWire.RunResult(
                    runId = runId,
                    ok = false,
                    content = "",
                    error = "启动准备超时，已放弃本次任务",
                ),
            )
        }
        return stale.size
    }

    private data class PendingStartRequest(
        val generation: Long,
        val incoming: AgentRuntimeWire.IncomingRunRequest,
        val replyTo: Messenger?,
        /** 入表时刻：准备线程若挂死，超过 [PENDING_START_TTL_MS] 就不再算"还在准备"。 */
        val createdAt: Long = System.currentTimeMillis(),
    )


    /**
     * 浮层与执行通知共用同一份运行状态；写入只发生在主线程。
     */
    private val state = object {
        private val holder = mutableStateOf(AgentOverlayState.Initial)
        var value: AgentOverlayState
            get() = holder.value
            set(next) {
                holder.value = next
                // 通知卡的三个动作都按「主运行」投递：没有 runId 时只留停止键，
                // 有 runId 才能把暂停/继续与插入挂到具体那一次运行上。
                // 「主运行」优先取虚拟屏绑定的那个 run：通知卡的「插入」按钮按
                // primaryConversationKey 投递，取错就会把插入发到别的会话（串台）。
                // 没有虚拟屏绑定时才回落到第一个活跃会话（普通并发场景没有更强的判据）。
                val primary = (VirtualScreenSession.state.value.activeRunId
                    ?.let { runId -> sessions[runId] }
                    ?.takeIf { session -> !session.isTerminal })
                    ?: sessions.entries.firstOrNull { (_, session) -> !session.isTerminal }?.value
                AgentExecutionService.updateRunStatus(
                    this@AgentRuntimeService,
                    next.status.takeIf { runningSessionCount() > 0 },
                    activeRunCount = runningSessionCount(),
                    primaryRunId = primary?.runId,
                    // 「插入」按钮要按对话投递：本地 supplement 通道认的是 conversationKey。
                    primaryConversationKey = primary?.conversationKey,
                    isPaused = primary != null && RunControl.state.value.isPaused(primary.runId),
                )
                // 上游口径：状态推进只更新通知与窗口内容；窗口显隐由会话开始/结束与
                // Eta 前后台切换单独驱动（applyGuiControlState / handleEtaUiVisibilityChanged），
                // 不在这里反复 addView/removeView，否则每个流式事件都会重挂一次窗口。

            }
    }

    // ── 上游浮窗栈字段（与上游 AgentRuntimeService 同名同义） ─────────────────────
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var destroyed = false
    private var screenWakeLock: PowerManager.WakeLock? = null

    /** 常亮开关的进程内快照（本地读 DataStore 的 virtualScreenKeepScreenOn，界面切换时同步写入）。 */
    @Volatile private var keepScreenOnSettingEnabled = true

    private var windowManager: WindowManager? = null
    private var glowView: ComposeView? = null
    private var capsuleView: ComposeView? = null
    private var resultCardView: ComposeView? = null
    private var glowParams: WindowManager.LayoutParams? = null
    private var capsuleParams: WindowManager.LayoutParams? = null
    private var resultCardParams: WindowManager.LayoutParams? = null
    private var resultCardBack: Pair<OnBackInvokedDispatcher, OnBackInvokedCallback>? = null

    /** 窗口只投影当前手机控制者；各会话的状态保留在自己的记录中。 */
    private val virtualDisplayState = mutableStateOf(VirtualDisplaySnapshot.Inactive)
    private val capsuleExpanded = mutableStateOf(false)
    private val capsuleSupplementFocusable = mutableStateOf(false)
    /** Agent 手势穿过胶囊时为 true：窗口不可触摸，胶囊淡出让路。 */
    private val capsuleYielded = mutableStateOf(false)
    private val restoreCapsule = Runnable { setCapsuleYielded(false) }
    private val clearanceHost = object : AgentOverlayClearance.Host {
        override fun capsuleTouchBounds(): Rect? {
            val view = capsuleView?.takeIf { it.isAttachedToWindow } ?: return null
            val location = IntArray(2).also(view::getLocationOnScreen)
            val slop = dpToPx(CAPSULE_CLEARANCE_SLOP_DP)
            return Rect(
                location[0] - slop,
                location[1] - slop,
                location[0] + view.width + slop,
                location[1] + view.height + slop,
            )
        }

        override fun yieldCapsule() = setCapsuleYielded(true)

        override fun scheduleCapsuleRestore(delayMs: Long) {
            mainHandler.removeCallbacks(restoreCapsule)
            mainHandler.postDelayed(restoreCapsule, delayMs)
        }

        override fun cancelRestore() = mainHandler.removeCallbacks(restoreCapsule)
    }

    /**
     * 胶囊按钮作用的 run，按 [CapsuleTargetResolver] 四参纯函数的判据解析：
     * 虚拟屏绑定 > GUI 操作权持有者 > 唯一活候选；拿不准返回 null，
     * 调用方（暂停/停止/插话）走各自的「无目标」分支，绝不猜别的会话的 run。
     *
     * 集成收尾把候选从「RunControl 里绑了会话的 run」换成本服务自己的全集：
     * sessions 中未终态的 run + pending（准备中）+ queued（等内存排队）run，
     * [cancelRun] 对三者都有精确撤销路径，胶囊停止因此也能命中还没建 session 的 run。
     * isLive 同步覆盖三者，否则解析器会把 pending/queued 候选当已终结过滤掉。
     *
     * 首选候选（解析器第一参）适配：无 GUI 操作权持有者时传 [displayedSession]
     * 的 runId——胶囊窗口投影的正是它，多并发时停止/暂停/插话精确打在用户
     * 看到的那个会话上，不再因「多个活候选」解析为 null 而点停止没反应。
     * 两种情况不传 displayed，避免越过更强的判据：
     * - 有操作权持有者：画布归持有者（可能是 MCP 外部会话），第一参只传
     *   虚拟屏绑定，让解析器按持有者裁决，外部持有时返回 null 不串台；
     * - 虚拟屏绑定的 run 还在 pending/queued（无 session，displayedSession
     *   代表不了它）：第一参传该绑定 run 本身。
     */
    private fun controlRunId(): String? {
        val virtualScreenRunId = VirtualScreenSession.state.value.activeRunId
        val guiOwnerRunId = GuiControlCoordinator.shared.state.value.ownerRunId
        fun isLive(runId: String): Boolean =
            sessions[runId]?.isTerminal == false ||
                pendingStartRequests.containsKey(runId) ||
                queuedRuns.any { item -> item.request.runId == runId }
        val preferredRunId = when {
            !guiOwnerRunId.isNullOrBlank() -> virtualScreenRunId
            virtualScreenRunId != null && sessions[virtualScreenRunId] == null &&
                isLive(virtualScreenRunId) -> virtualScreenRunId
            else -> displayedSession()?.runId ?: virtualScreenRunId
        }
        return CapsuleTargetResolver.resolve(
            virtualScreenRunId = preferredRunId,
            guiOwnerRunId = guiOwnerRunId,
            boundRunIds = sessions.values
                .filter { session -> !session.isTerminal }
                .map { session -> session.runId } +
                pendingStartRequests.keys +
                queuedRuns.map { item -> item.request.runId },
            isLive = { runId -> isLive(runId) },
        )
    }

    /** 结果卡片"回到 Eta"：打开本次任务的会话（上游 openEtaFromResult 的本地等价实现）。 */
    private fun openEtaFromResult() {
        val conversationId = resultConversationId
        val archive = resultArchive
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .apply {
                when {
                    conversationId != null -> {
                        action = MainActivity.ACTION_OPEN_CONVERSATION_ID
                        putExtra(MainActivity.EXTRA_CONVERSATION_ID, conversationId)
                    }
                    archive != null -> {
                        action = MainActivity.ACTION_OPEN_ARCHIVED_CONVERSATION
                        putExtra(MainActivity.EXTRA_HANDOFF_SOURCE, archive.first)
                        putExtra(MainActivity.EXTRA_CONVERSATION_KEY, archive.second)
                    }
                }
            }
        val options = ActivityOptions.makeBasic().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                pendingIntentBackgroundActivityStartMode = if (Build.VERSION.SDK_INT >= 36) {
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE
                } else {
                    @Suppress("DEPRECATION")
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                }
            }
        }
        val launched = runCatching {
            PendingIntent.getActivity(
                this, RESULT_OPEN_REQUEST_CODE, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ).send(this, 0, null, null, null, null, options.toBundle())
        }
        if (launched.isFailure) {
            AndroidAgentLogger.warn("Agent runtime result open failed: type=${launched.exceptionOrNull()?.safeLogType()}")
            return
        }
        dismissResult()
    }

    /** 结果卡片关闭后收尾：没人接手虚拟屏就归还，然后按剩余会话决定是否停服务。 */
    private fun dismissResult() {
        if (runningSessionCount() == 0 && !hasFreshPendingStart() && VirtualDisplayController.snapshots.value.active) {
            // 上轮任务的虚拟屏没人接手（用户没点「打开画面」）：必须归还，
            // 否则快照一直 active，新会话的胶囊会凭空带着上一任务的画布。
            thread(name = "eta-vd-result-release", isDaemon = true) {
                runCatching { VirtualDisplayController.release(this@AgentRuntimeService) }
            }
        }
        dismissAndStop()
    }

    /**
     * 结果卡片"回到 Eta"打开的会话：App 内发起的 run 带会话 ID；系统助手等外部入口
     * 带来源与会话键，由界面导入归档后打开。两者都没有时只回到首页。
     */
    private var resultConversationId: String? = null
    private var resultArchive: Pair<String, String>? = null
    private val supplementsLock = Any()

    /**
     * 运行中补充消息按 run 隔离。
     *
     * 以前是 service 级单例：启动第二个会话的 run 会把第一个 run 的补充清单清空，
     * 而 `withActiveSupplements()` 又会把这份全局清单挂到任意 run 的请求快照上——
     * 多会话并行时 A 会话插的话被写进 B 会话的历史，就是这条链路串的台。
     */
    private val supplementsByRun = mutableMapOf<String, MutableList<AgentUiHandoffPayload.Supplement>>()
    private val supplementIndexByRun = mutableMapOf<String, Int>()
    @Volatile
    private var lastCompletedRunContext: CompletedRunContext? = null
    private val hideToken = Any()

    override fun onCreate() {
        super.onCreate()
        islandBridge = AgentRuntimeIslandBridge(this, AndroidAgentLogger, ::cancelRun)
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        AgentOverlayClearance.attach(clearanceHost)
        // 常亮开关来自灵屏设置页的 virtualScreenKeepScreenOn：进程内维护一份快照，
        // 状态推进时不再逐次读 DataStore（上游读的是 Prefs 键，语义相同）。
        serviceScope.launch {
            SettingsDataStore.settingsFlow().collect { settings ->
                keepScreenOnSettingEnabled = settings.virtualScreenKeepScreenOn
                updateKeepScreenOn()
            }
        }
        serviceScope.launch {
            VirtualDisplayController.snapshots.collect { snapshot ->
                val wasActive = virtualDisplayState.value.active
                val previousDisplayId = virtualDisplayState.value.displayId
                virtualDisplayState.value = snapshot
                // 画布从无到有、或换了一块屏（新会话重新建屏）：胶囊必须回到收起态。
                // 早前只在「画布消失」时复位，新会话进来会沿用上一轮的展开态——
                // 窗口按画廊尺寸创建、胶囊里直接铺满整幅画面，微缩镜就再也看不到了。
                if (snapshot.active && (!wasActive || snapshot.displayId != previousDisplayId)) {
                    capsuleExpanded.value = false
                    VirtualDisplayController.setStageExpanded(false)
                    updateCapsuleWindowBounds(expanding = false)
                }
                if (wasActive != snapshot.active) {
                    if (!snapshot.active) VirtualDisplayController.setStageExpanded(false)
                    updateCapsuleWindowBounds()
                    syncCapsuleWindow()
                    syncActiveRunOverlayVisibility()
                    // 岛面同步：激活撤岛（只留胶囊栈）、释放后把普通会话的岛推回去。
                    islandBridge.onVirtualDisplayChanged(snapshot.active)
                    updateKeepScreenOn()
                }
            }
        }
        // 入口服务 bind 时本体可能还没创建完，厂商助手紧接着发来的消息先在
        // 共享 Messenger 队列里等着；本体就绪后按序补投（见 companion）。
        mainHandler.post { drainPendingMessengerMessages() }
    }

    override fun onBind(intent: Intent): IBinder? {
        // 本体 exported=false，这里只剩本应用（含入口服务的内部绑定）能到达；
        // 未同意就直接拒绝绑定，绕过界面也起不来。
        if (!consentAllowsRuntime()) {
            AndroidAgentLogger.info("[consent] 未同意测试协议，拒绝绑定运行时服务")
            return null
        }
        if (intent.action != AgentRuntimeWire.ACTION_BIND) return null
        return sharedMessenger.binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 本体 exported=false（H1）：能走到这里的只有本应用 startService 与
        // 本应用创建的通知 PendingIntent（暂停/恢复/停止/插入、设置刷新、
        // SupplementActivity、胶囊/仪表盘/浮窗）。厂商助手不走 startService，
        // 只走入口服务的 Messenger 白名单通道。
        if (!consentAllowsRuntime()) {
            AndroidAgentLogger.info("[consent] 未同意测试协议，运行时服务自停")
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_PAUSE_RUNS -> requestPause(null)
            ACTION_RESUME_RUNS -> requestResume(null)
            ACTION_STOP_RUNS -> sessions.keys.toList().forEach { runId -> cancelRun(runId) }
            ACTION_PAUSE_RUN -> requestPause(intent.getStringExtra(EXTRA_RUN_ID))
            ACTION_RESUME_RUN -> requestResume(intent.getStringExtra(EXTRA_RUN_ID))
            ACTION_STOP_RUN -> cancelRun(intent.getStringExtra(EXTRA_RUN_ID).orEmpty())
            ACTION_REFRESH_FLUID -> {
                RunProgressNotifier.refreshFluidPolicy(this, fluidPinned())
                // 灵动岛桥跟随「流体云通知降级」开关：降级立即撤岛，恢复则重推当前会话。
                islandBridge.onFluidPolicyChanged()
            }
            ACTION_SUPPLEMENT_RUN -> requestSupplement(
                intent.getStringExtra(EXTRA_SUPPLEMENT_TEXT).orEmpty(),
                intent.getStringExtra(EXTRA_SUPPLEMENT_CONVERSATION_ID).orEmpty(),
                // 通知/弹层如果能给到 runId 就按它精确投递，避免并发时投进别的会话。
                intent.getStringExtra(EXTRA_RUN_ID).orEmpty(),
            )
            else -> {
                val keepAlive = intent?.action == ACTION_KEEP_ALIVE && sessions.isNotEmpty()
                // 并发保护：还有会话在跑就别停自己，否则会把并行中的任务一起取消。
                if (!keepAlive && runningSessionCount() == 0) stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (runningSessionCount() > 0) {
            AndroidAgentLogger.debug {
                "Agent runtime client unbound while run is active; detached run continues"
            }
        }
        return false
    }

    override fun onDestroy() {
        // 须在取消本服务的运行之前判断，取消后注册表里查不到自己的运行
        val keepVirtualDisplay = guiOwnedOutsideRuntime()
        // 返回桌面/组件销毁不主动取消运行中会话：执行线程在进程内存里继续跑完并发布终态，
        // 若进程被系统回收，checkpoint 现场由 recoverRuntimeRuns 对账恢复为 interrupted。
        // 只有用户显式停止才走 cancelRun（MSG_CANCEL 路径）。
        // 经验复盘由自己的执行引用持有；文字任务关闭入口服务后仍可完成。
        startRequestGeneration++
        pendingStartRequests.values.toList().forEach { pending ->
            pending.incoming.close()
            sendRequestIngestedTo(pending.replyTo, pending.incoming.request.runId)
            sendResultTo(
                pending.replyTo,
                AgentRuntimeWire.RunResult(
                    runId = pending.incoming.request.runId,
                    ok = false,
                    content = "",
                    error = "Agent Runtime 服务已停止",
                ),
            )
        }
        pendingStartRequests.clear()
        // 只在销毁时把在途会话的缓冲增量强制落盘，保证恢复能看到最新现场；不 cancel、不清空
        // sessions，执行线程仍能继续投递事件与收尾（onDestroy 后 Handler/Looper 仍存活）。
        runCatching { AgentRunCheckpointRecorder.sealAllActive() }
            .onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("runtime_destroy_seal_failed") {
                    "Agent runtime destroy checkpoint seal failed: type=${throwable.safeLogType()}"
                }
            }
        islandBridge.close()
        removeOverlayWindows()
        runCatching {
            if (VirtualDisplayController.snapshots.value.active && !keepVirtualDisplay) {
                VirtualDisplayController.release(this)
            }
        }
        // 暂停只由本服务发起，而操作权协调器是进程级的：遗留的暂停会让外部 MCP 会话的屏幕操作一直等待
        runCatching { GuiControlCoordinator.shared.resumeForUser() }
        destroyed = true
        if (activeInstance === this) activeInstance = null
        AgentOverlayClearance.detach(clearanceHost)
        runCatching { serviceScope.cancel() }
        setKeepScreenOn(false)
        resultIo.shutdownNow()
        // 不移除 mainHandler 回调：onDestroy 后执行线程的事件投递与收尾回调仍需执行，
        // 若全量移除会丢掉尚未执行的 postTerminalOverlay，导致会话卡在 sessions 里。
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }

    /**
     * Messenger 入口：由 companion 的共享 Messenger 转交（入口服务 bind 时
     * 本体可能尚未创建，消息先排队、本体就绪后补投，见 [sharedMessenger]）。
     * 发送方白名单校验在这里，入口服务本身不做消息级放行。
     */
    private fun handleIncomingMessage(msg: Message) {
        if (!isMessageSenderAllowed(msg)) {
            if (msg.what == AgentRuntimeWire.MSG_START_RUN) {
                AgentRuntimeWire.closeImageDescriptors(msg.data)
            } else if (msg.what == AgentRuntimeWire.MSG_STEER) {
                AgentWireText.close(msg.data)
            }
            return
        }
        when (msg.what) {
            AgentRuntimeWire.MSG_START_RUN -> {
                val data = msg.data
                if (data == null) {
                    finishWithFailure("Agent Runtime 请求缺少消息体", msg.replyTo)
                    return
                }
                val incoming = runCatching {
                    AgentRuntimeWire.incomingRunRequestFromBundle(data)
                }.getOrElse { throwable ->
                    AndroidAgentLogger.warnThrottled("runtime_invalid_start_request") {
                        "Agent runtime rejected invalid start request: type=${throwable.safeLogType()}"
                    }
                    finishWithFailure("Agent Runtime 请求格式无效", msg.replyTo)
                    return
                }
                val request = incoming.request
                if (request.runId.isBlank() || (request.operation != AgentRuntimeWire.OP_COMPACT && request.prompt.isBlank() && incoming.images.isEmpty() && !incoming.hasDeferredPrompt)) {
                    incoming.close()
                    finishWithFailure("Agent Runtime 请求缺少 runId 或用户输入", msg.replyTo)
                    return
                }
                ingestRunRequest(incoming, msg.replyTo, msg.sendingUid == android.os.Process.myUid())
            }

            AgentRuntimeWire.MSG_CANCEL -> {
                val runId = msg.data?.let(AgentRuntimeWire::runIdFromBundle).orEmpty()
                if (runId.isNotBlank()) cancelRun(runId)
            }

            AgentRuntimeWire.MSG_PAUSE -> requestPause(
                msg.data?.let(AgentRuntimeWire::runIdFromBundle)?.takeIf { it.isNotBlank() },
            )
            AgentRuntimeWire.MSG_RESUME -> requestResume(
                msg.data?.let(AgentRuntimeWire::runIdFromBundle)?.takeIf { it.isNotBlank() },
            )
            AgentRuntimeWire.MSG_STEER -> {
                val data = msg.data
                val runId = data?.let { AgentRuntimeWire.runIdFromBundle(it) }.orEmpty()
                if (runId.isNotBlank()) {
                    steerRun(data, msg.replyTo)
                } else {
                    // 旧格式：浮层按 conversationId 定位的 fire-and-forget steering。
                    val text = data?.getString(AgentRuntimeWire.KEY_PROMPT).orEmpty().trim()
                    val conversationId = data?.getString(AgentRuntimeWire.KEY_CONVERSATION_ID).orEmpty()
                    if (text.isNotBlank()) requestSupplement(text, conversationId)
                }
            }

            AgentRuntimeWire.MSG_ACK_RESULT -> {
                val runId = AgentRuntimeWire.runIdFromBundle(msg.data ?: return)
                dispatchResultIo { AgentRuntimeResultStore.remove(this@AgentRuntimeService, runId) }
            }

            AgentRuntimeWire.MSG_READ_CONTEXT_RESULT -> {
                val runId = AgentRuntimeWire.runIdFromBundle(msg.data ?: return)
                val owner = msg.data.getString("context_owner").orEmpty()
                val replyTo = msg.replyTo
                dispatchResultIo {
                    val target = AgentRuntimeResultStore.readOwned(this@AgentRuntimeService, runId, owner)
                    sendResultNow(replyTo, target?.result ?: AgentRuntimeWire.RunResult(
                        runId, false, "", "完整运行结果不可用", contextSnapshotRef = runId,
                    ))
                }
            }

            AgentRuntimeWire.MSG_DRAIN_RESULTS -> {
                sendDrainedResults(msg.replyTo, msg.data?.getBoolean("complete_result_refs") == true)
            }

            AgentRuntimeWire.MSG_QUERY_ACTIVE_RUN -> {
                sendActiveRun(msg.replyTo)
            }

            AgentRuntimeWire.MSG_ATTACH_RUN -> {
                attachRun(
                    runId = AgentRuntimeWire.runIdFromBundle(msg.data ?: return),
                    replyTo = msg.replyTo,
                )
            }
        }
    }

    private fun ingestRunRequest(
        incoming: AgentRuntimeWire.IncomingRunRequest,
        replyTo: Messenger?,
        isEtaProcess: Boolean,
    ) {
        val generation = ++startRequestGeneration
        val pending = PendingStartRequest(generation, incoming, replyTo)
        pendingStartRequests[incoming.request.runId] = pending
        // 同样把巡检挂上：准备线程若挂死，这条 pending 只能靠巡检按 TTL 回收。
        mainHandler.removeCallbacks(memoryQueueDrain)
        mainHandler.postDelayed(memoryQueueDrain, MEMORY_QUEUE_INTERVAL_MS)
        thread(name = "agent-runtime-image-ingest") {
            val prepared = runCatching {
                val request = AgentRuntimeRequestConfigResolver.constrainPresentation(
                    AgentRuntimeImageTransfer.materialize(incoming), isEtaProcess,
                )
                if (!AgentRuntimeRequestConfigResolver.requiresRuntimeConfig(request)) {
                    request
                } else {
                    val runtimeConfig = runBlocking {
                        if (AgentRuntimeRequestConfigResolver.usesDefaultRuntimeConfig(request)) {
                            RuntimeConfigRepository.currentRuntimeConfig()
                        } else {
                            RuntimeConfigRepository.oauthRuntimeConfigFor(
                                providerId = request.config.providerId,
                                authMode = request.config.authMode,
                                modelName = request.config.model,
                            )
                        }
                    } ?: throw RuntimeConfigUnavailableException()
                    AgentRuntimeRequestConfigResolver.applyRuntimeConfig(request, runtimeConfig)
                }
            }
            mainHandler.post {
                if (pendingStartRequests[incoming.request.runId] !== pending) return@post
                pendingStartRequests.remove(incoming.request.runId)
                sendRequestIngestedTo(replyTo, incoming.request.runId)
                prepared.fold(
                    onSuccess = { request ->
                        val permissions = AgentRuntimePolicy.permissions(
                            Prefs.localAgentPreferences()
                        )
                        startRun(
                            request.copy(
                                config = AgentRuntimePolicy.constrain(request.config, permissions),
                            ),
                            replyTo,
                        )
                    },
                    onFailure = { throwable ->
                        AndroidAgentLogger.warnThrottled("runtime_request_prepare_failed") {
                            "Agent runtime request preparation failed: type=${throwable.safeLogType()}"
                        }
                        finishWithFailure(
                            when (throwable) {
                                is AgentRuntimeImageTransfer.ImageTransferException ->
                                    throwable.message ?: "Agent Runtime 无法读取图片"
                                is RuntimeConfigUnavailableException ->
                                    "请先在 Eta 中配置可用的模型"
                                else -> "Agent Runtime 无法准备请求"
                            },
                            replyTo,
                        )
                    },
                )
            }
        }
    }

    private data class QueuedRun(
        val request: AgentRuntimeWire.RunRequest,
        val replyTo: Messenger?,
        val queuedAt: Long,
    )

    private val queuedRuns = java.util.ArrayDeque<QueuedRun>()

    private val memoryQueueDrain = object : Runnable {
        override fun run() {
            drainQueuedRuns()
            // 顺路回收准备超时的启动请求（见 pruneStalePendingStarts）。
            val pruned = pruneStalePendingStarts()
            if (queuedRuns.isNotEmpty() || pruned > 0) mainHandler.postDelayed(this, MEMORY_QUEUE_INTERVAL_MS)
        }
    }

    /** 内存回落后放行排队会话：只放到并发上限，且不越过 95% 闸门。 */
    private fun drainQueuedRuns() {
        val now = System.currentTimeMillis()
        while (queuedRuns.isNotEmpty()) {
            val head = queuedRuns.peekFirst()
            if (now - head.queuedAt > MEMORY_QUEUE_TTL_MS) {
                queuedRuns.pollFirst()
                io.github.mangi.eta.core.EtaTrace.log(
                    "run.queue.timeout",
                    "runId=${head.request.runId} 排队超时已放弃",
                )
                sendResultTo(
                    head.replyTo,
                    AgentRuntimeWire.RunResult(
                        runId = head.request.runId,
                        ok = false,
                        content = "",
                        error = "内存长期紧张，这条会话排队超时已放弃。",
                    ),
                )
                continue
            }
            val memoryTier = AgentMemoryGate.tier(this)
            // 95 档只限流：有空位就放行；96 档起连排队也停止放行，只保留正在跑的任务。
            if (memoryTier >= AgentMemoryGate.TIER_LOCKDOWN) {
                io.github.mangi.eta.core.EtaTrace.log(
                    "run.queue.hold",
                    "${AgentMemoryGate.describe(this)} 继续等待",
                )
                break
            }
            if (runningSessionCount() >= AgentMemoryGate.sessionLimit()) break
            queuedRuns.pollFirst()
            io.github.mangi.eta.core.EtaTrace.log("run.queue.release", "runId=${head.request.runId}")
            startRun(head.request, head.replyTo)
        }
    }

    private fun enqueueRun(request: AgentRuntimeWire.RunRequest, replyTo: Messenger?): Boolean {
        if (queuedRuns.size >= MEMORY_QUEUE_MAX) return false
        queuedRuns.addLast(QueuedRun(request, replyTo, System.currentTimeMillis()))
        io.github.mangi.eta.core.EtaTrace.log(
            "run.queue",
            "runId=${request.runId} 入队/位置=${queuedRuns.size} " +
                AgentMemoryGate.describe(this),
        )
        mainHandler.removeCallbacks(memoryQueueDrain)
        mainHandler.postDelayed(memoryQueueDrain, MEMORY_QUEUE_INTERVAL_MS)
        return true
    }

    private fun startRun(
        request: AgentRuntimeWire.RunRequest,
        replyTo: Messenger? = null,
    ) {
        // 定时任务入口（handoff 来源 scheduled_task）按「无前台」处理：
        // 允许绑定服务兜底，并在任务显式关掉运行通知且设备具备后台豁免时跳过 FGS。
        val automated = request.handoff?.source == AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE
        val reviewGeneration = AgentExperienceReview.foregroundStarted()
        val memoryMb = AgentMemoryGate.availableMb(this)
        val memoryTier = AgentMemoryGate.tier(this)
        if (memoryTier >= AgentMemoryGate.TIER_LOCKDOWN) {
            val frozen = memoryTier == AgentMemoryGate.TIER_FREEZE
            // 97%：冻结 Agent，先把在途会话的缓冲增量强制落盘，再停止接收新请求。
            val sealed = if (frozen) AgentRunCheckpointRecorder.sealAllActive() else 0
            io.github.mangi.eta.core.EtaTrace.log(
                "run.gate",
                "runId=${request.runId} 拒收 ${AgentMemoryGate.describe(this)} 存档=$sealed",
            )
            sendResultTo(
                replyTo,
                AgentRuntimeWire.RunResult(
                    runId = request.runId,
                    ok = false,
                    content = "",
                    error = if (frozen) {
                        "剩余内存仅 ${memoryMb}MB（已达冻结线），Eta 已冻结并保存全部会话现场；" +
                            "释放内存后再试。"
                    } else {
                        "剩余内存仅 ${memoryMb}MB，Eta 暂停接收新指令，仅保留正在执行的任务。"
                    },
                ),
            )
            return
        }
        if (memoryTier == AgentMemoryGate.TIER_QUEUE) {
            if (enqueueRun(request, replyTo)) return
            io.github.mangi.eta.core.EtaTrace.log(
                "run.gate",
                "runId=${request.runId} 排队已满 ${queuedRuns.size}/$MEMORY_QUEUE_MAX",
            )
            sendResultTo(
                replyTo,
                AgentRuntimeWire.RunResult(
                    runId = request.runId,
                    ok = false,
                    content = "",
                    error = "内存紧张（剩余 ${memoryMb}MB），排队也满了，请稍后再试。",
                ),
            )
            return
        }
        // 顺序固定：先内存三档闸门，再弹性会话上限。上限在这两个节点才重算。
        // sessionLimit() 的上限（AgentMemoryGate.MAX_SESSION_LIMIT = 6）与
        // MAX_CONCURRENT_RUNS 同源，coerceAtMost 实际是 no-op——留着只会让人误以为是
        // 双保险（2026-11-26 审核）。真正生效的是内存档位，这里直接用它算出的值。
        val sessionLimit = AgentMemoryGate.sessionLimit()
        if (runningSessionCount() >= sessionLimit) {
            if (enqueueRun(request, replyTo)) return
            io.github.mangi.eta.core.EtaTrace.log(
                "run.gate",
                "runId=${request.runId} 并发排队已满 ${queuedRuns.size}/$MEMORY_QUEUE_MAX " +
                    AgentMemoryGate.describe(this),
            )
            sendResultTo(
                replyTo,
                AgentRuntimeWire.RunResult(
                    runId = request.runId,
                    ok = false,
                    content = "",
                    error = "当前剩余内存 ${memoryMb}MB，最多同时 ${sessionLimit} 个会话，" +
                        "排队也满了，请稍后再试。",
                ),
            )
            return
        }
        val silentBackgroundRun = isSilentBackgroundRun(request)
        val session = AgentRuntimeSession(
            runId = request.runId,
            operation = request.operation,
            conversationKey = request.effectiveModelSessionId,
            // 标题与 conversationKey 取同一来源（agent_ui handoff），避免两处判定漂移：
            // 会话 key 认的那条 handoff，才是标题该信任的那条。
            conversationTitle = request.handoff
                ?.takeIf { it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
                ?.let { AgentUiHandoffPayload.from(it.payload).title }
                .orEmpty(),
            handoffSource = request.handoff?.source,
            silentBackground = silentBackgroundRun,
            eventSink = { event ->
                // 灵屏已下线：不再有按会话的虚拟 UI 路由，事件一律按主屏口径外发。
                val virtualScreen = false
                RunProgressNotifier.note(request.runId, event)
                islandBridge.update(request.runId, event, virtualScreen)
                sendEventTo(replyTo, event, virtualScreen)
            },
            resultSink = { result ->
                islandBridge.finish(result)
                sendResultTo(replyTo, result)
            },
        )
        // Root 入口保留原有绑定服务生命周期；新增 FGS 不能成为厂商后台入口的新前置权限。
        // 定时任务显式关闭运行进度通知且设备具备后台豁免（前台/已授权 Root/电池无限制）时，
        // 连 FGS 都不拉，实现运行时 0 通知；否则照常取得前台执行资格。
        val isMindPulseRun = request.handoff?.source == AgentRuntimeWire.ETA_MIND_PULSE_HANDOFF_SOURCE
        val skipForegroundLease = isMindPulseRun ||
            (silentBackgroundRun &&
                io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner.canRunSilentlyWithoutForegroundService(this))
        val allowBoundFallback = RootAccess.isGranted || automated
        if (!skipForegroundLease) {
        val executionHeld = AgentExecutionService.acquire(
            this, "run:${request.runId}", allowBoundFallback = allowBoundFallback,
        ) { session.controller.cancel() }
        if (!executionHeld && !allowBoundFallback) {
            session.complete(AgentRuntimeWire.RunResult(
                runId = request.runId, ok = false, content = "",
                error = "无法启动后台执行服务，请返回 Eta 后重试",
            )) {}
            return
        }
        }
        sessions[request.runId] = session
        RunProgressNotifier.noteConcurrency(runningSessionCount())
        RunProgressNotifier.start(this)
        RunProgressNotifier.noteSessionLimit(sessionLimit, MAX_CONCURRENT_RUNS)
        if (sessionLimit < MAX_CONCURRENT_RUNS) {
            // 上限被内存压低时留一条：事后能看出「为什么只能同时跑这么少」。
            io.github.mangi.eta.core.EtaTrace.log(
                "run.gate",
                "内存闸门 剩余=${AgentMemoryGate.availableMb()}MB 并发上限=$sessionLimit/" +
                    "$MAX_CONCURRENT_RUNS",
            )
        }
        io.github.mangi.eta.core.EtaTrace.log(
            "run.start",
            "runId=${request.runId} 并发=${runningSessionCount()}/$sessionLimit " +
                " operation=${request.operation} 自动=${automated}",
        )
        val handoffPayload = request.handoff?.payload?.let { raw -> AgentUiHandoffPayload.from(raw) }
        runningSessionInfo[request.runId] = RunningSessionInfo(
            runId = request.runId,
            conversationId = handoffPayload?.conversationId.orEmpty(),
            title = handoffPayload?.title.orEmpty(),
        )
        // 进度通知记住这次会话，流体云／通知被点开时直接落回那次会话。
        RunProgressNotifier.noteConversation(
            request.runId,
            handoffPayload?.conversationId.orEmpty(),
            handoffPayload?.title.orEmpty(),
        )
        RunControl.bindRun(request.runId, handoffPayload?.conversationId.orEmpty())
        // 通知卡标题位：定时任务用任务名，普通对话用本轮提问摘要；内部操作没有用户任务可展示。
        AgentExecutionService.updateTaskTitle(executionTaskTitle(request))
        syncRunningSessions()
        islandBridge.start(request)
        lastCompletedRunContext = null
        runCatching {
            startService(Intent(this, AgentRuntimeService::class.java).setAction(ACTION_KEEP_ALIVE))
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_keep_alive_start_failed") {
                "Agent runtime keep-alive start failed: type=${throwable.safeLogType()}"
            }
        }
        mainHandler.removeCallbacksAndMessages(hideToken)
        state.value = AgentOverlayState.Initial
        syncRunningSessions()
        updateKeepScreenOn()
        resultConversationId = request.handoff
            ?.takeIf { it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
            ?.let { AgentUiHandoffPayload.from(it.payload).conversationId }
            ?.takeIf(String::isNotBlank)
        resultArchive = request.handoff
            ?.takeIf { it.source != AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
            ?.let { handoff ->
                AgentExternalArchivePayload.from(handoff.payload)
                    ?.conversationKey
                    ?.takeIf(String::isNotBlank)
                    ?.let { key -> handoff.source to key }
            }
        synchronized(supplementsLock) {
            val seeded = mutableListOf<AgentUiHandoffPayload.Supplement>()
            var nextIndex = 1
            if (request.handoff?.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) {
                val payload = AgentUiHandoffPayload.from(request.handoff.payload)
                seeded += payload.supplements
                nextIndex = payload.lastSupplementIndex + 1
            }
            supplementsByRun[request.runId] = seeded
            supplementIndexByRun[request.runId] = nextIndex
        }

        thread(name = "agent-runtime") {
            try {
                executeRun(session, request, reviewGeneration)
            } finally {
                synchronized(supplementsLock) {
                    // 只清自己这一份：并发 run 的补充清单不能被别人带着消失。
                    supplementsByRun.remove(request.runId)
                    supplementIndexByRun.remove(request.runId)
                }
                AgentExecutionService.updateRunStatus(this, null)
                AgentExecutionService.release("run:${request.runId}")
            }
        }
    }

    private fun executeRun(
        session: AgentRuntimeSession,
        request: AgentRuntimeWire.RunRequest,
        reviewGeneration: Long,
    ) {
        val outcome = AgentRuntimeRunExecutor(
            context = this,
            reviewGeneration = reviewGeneration,
            currentPermissions = ::currentRuntimePermissions,
            snapshotRequest = { it.withActiveSupplements() },
            onAcceptedEvent = { event, entrySurfaceGuard ->
                handleAcceptedRunEvent(session, event, entrySurfaceGuard)
            },
            persistArtifacts = ::persistRunArtifacts,
        ).execute(session, request)
        AgentPerfTrace.trace(
            "perf.run.executor_returned",
            "runId=${request.runId.take(12)} should_update_host=${outcome.shouldUpdateHost}",
        )
        if (!outcome.shouldUpdateHost) {
            // 结果没抢到提交点（会话在收尾前已被 cancel 并发布过自己的终态）：这里不能再推
            // 第二个结果，但 Service 侧登记必须注销，否则会话永远留在 sessions 里，
            // 进度卡与并发槽位跟着一起挂住。会话已被同 runId 的新实例替换时不碰它。
            mainHandler.post {
                if (sessionFor(session.runId) === session) retireSession(session)
            }
            return
        }
        postTerminalOverlay(
            session = session,
            result = outcome.result,
            entrySurfaceGuard = outcome.entrySurfaceGuard,
            completedContext = outcome.response?.let { completedResponse ->
                outcome.completedRequest?.let { completedRequest ->
                    CompletedRunContext(
                        request = completedRequest,
                        response = completedResponse,
                    )
                }
            },
        )
    }

    private fun handleAcceptedRunEvent(
        session: AgentRuntimeSession,
        event: AgentEvent,
        entrySurfaceGuard: EntrySurfaceGuard?,
    ) {
        if (sessionFor(session.runId) !== session) return
        val revealsOperation = AgentOverlayVisibilityPolicy.shouldRevealFor(event)
        val dismissesEntrySurface = AgentOverlayVisibilityPolicy.shouldDismissEntrySurfaceFor(event)
        // 灵屏已下线：前台光效与入口窗口不再按虚拟屏路由分流，口径回到主屏。
        val revealsForegroundOperation = revealsOperation
        val requiresEntrySurfaceDismissal = dismissesEntrySurface
        val entrySurfaceReady = if (requiresEntrySurfaceDismissal && entrySurfaceGuard != null) {
            runCatching { entrySurfaceGuard.dismissOnce() }.getOrDefault(false)
        } else {
            true
        }
        mainHandler.post {
            if (sessionFor(session.runId) !== session) return@post
            // 已终态/已被替换的会话，其迟到事件不许再记账，否则会替别的 run 置位。
            if (session.isTerminal) return@post
            // 边沿值必须先于置位捕获，否则首个前台工具事件已把标志置 true，震动边沿恒为 false。
            // 记账按 run 隔离（对齐上游 Run.hasExecutedForegroundTool），并发会话互不干扰。
            val firstForegroundUse = !session.hasExecutedForegroundTool
            if (
                AgentOverlayVisibilityPolicy.shouldRecordForegroundExecution(
                    event,
                    entrySurfaceReady,
                )
            ) {
                session.hasExecutedForegroundTool = true
            }
            runCatching {
                state.value = state.value.applyEvent(event)
                syncRunningSessions()
                // 上游口径：本会话是被展示的那个、且刚命中前台 GUI 操作时才同步窗口显隐
                // （本地没有 GUI 锁，用"前台操作工具事件"作为 ownsGui 的等价边沿）。
                if (displayedSession()?.runId == session.runId && revealsOperation) {
                    syncActiveRunOverlayVisibility()
                }
                if (revealsOperation && entrySurfaceReady) {
                    // 上游口径：只在本次 run 首次命中前台工具时震一次（hasExecutedForegroundTool
                    // false→true 的边沿），不要每个 tap/swipe 都连续震动。
                    if (firstForegroundUse) {
                        AgentHapticFeedback.perform(this, AgentHapticFeedback.Type.RUN_STARTED)
                    }
                }
            }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("runtime_overlay_event_failed") {
                    "Agent runtime overlay event failed: type=${throwable.safeLogType()}"
                }
            }
        }
    }

    private fun persistRunArtifacts(
        request: AgentRuntimeWire.RunRequest,
        result: AgentRuntimeWire.RunResult,
        events: List<AgentEvent>,
    ) {
        // outbox 是终态与在途 checkpoint 之间的提交点；失败时保留 checkpoint 供下次恢复。
        persistCompletedRun(request, result)
        runCatching { persistArchivedRun(request, result, events) }
            .onFailure { throwable ->
                AndroidAgentLogger.error(
                    "Agent runtime archive persistence failed: type=${throwable.safeLogType()}"
                )
            }
    }

    /** 进展卡片与并发记账的收尾：撤这一张卡，按剩余会话数决定整体停通知。主线程调用。 */
    private fun retireSession(session: AgentRuntimeSession) {
        // 按实例条件删除：同 runId 若已被新实例替换，绝不能误摘活会话。只有当前
        // sessions[runId] 仍指向这个收尾实例才移除，否则收尾属于已被接管的旧会话。
        if (sessions[session.runId] === session) sessions.remove(session.runId)
        RunControl.clearRun(session.runId, "runtime.finished")
        if (sessions.isEmpty()) {
            RunProgressNotifier.stop(this, pinned = fluidPinned())
        } else {
            // 多卡：只撤这一个会话的卡片，其余会话的卡继续挂着。
            RunProgressNotifier.removeRun(session.runId, pinned = fluidPinned())
            RunProgressNotifier.noteConcurrency(runningSessionCount())
        }
    }

    private fun postTerminalOverlay(
        session: AgentRuntimeSession,
        result: AgentRuntimeWire.RunResult,
        entrySurfaceGuard: EntrySurfaceGuard?,
        completedContext: CompletedRunContext? = null,
    ) {
        mainHandler.post {
            // 收尾与「撤进度通知」必须无条件执行：会话被替换或重复收尾时若直接 return，
            // 通知会一直挂在通知栏（实测 start 12 次只 stop 1 次）。
            val needsOverlay = sessionFor(session.runId) === session
            // 结束通知的标题按「会话自带快照 → 卡片 → 运行表」三级回落：
            // 点停止时终态由 cancelRun 当场发布，它已经撤卡（removeRun）并摘掉 runningSessionInfo，
            // 而这一段是事后排进主线程的，进来时卡片和运行表通常都已经空了。
            // 所以主来源必须是派发时随会话带走的 conversationTitle；
            // 卡片（按 runId 反查）与 runningSessionInfo 只在「未撤卡」的完成路径和系统入口上兜底。
            val finishedConversationTitle = RunFinishTitle.resolve(
                sessionTitle = session.conversationTitle,
                cardTitle = RunProgressNotifier.titleOf(session.runId),
                liveTitle = runningSessionInfo[session.runId]?.title.orEmpty(),
            )
            lastCompletedRunContext = completedContext
            retireSession(session)
            // 完成通知必须无条件发：needsOverlay 为假（会话被接管过 / 被替换）时提前 return，
            // 之前它排在那句 return 后面，等于永远不发——实测通知渠道压根没被创建过。
            io.github.mangi.eta.core.EtaTrace.log(
                "completion.route",
                "ok=" + result.ok + " runId=" + session.runId,
            )
            // 所有对话跑完都发结束通知：以前只有灵屏路由的 run 才有，
            // 普通对话切走后用户不知道结果。ID 与会话绑定，并发不会互相覆盖。
            TaskCompletionNotifier.show(
                context = this,
                ok = result.ok,
                detail = if (result.ok) result.content.trim() else result.error.orEmpty(),
                stopped = !result.ok && result.error == "已停止",
                conversationId = session.conversationKey,
                conversationTitle = finishedConversationTitle,
                runId = session.runId,
            )
            if (!needsOverlay) return@post
            io.github.mangi.eta.core.EtaTrace.log(
                "run.end",
                "runId=${session.runId} 剩余并发=${runningSessionCount()}/" +
                    "${AgentMemoryGate.sessionLimit()}",
            )
            syncRunningSessions()
            runCatching {
                if (result.ok) {
                    enterFinalState(
                        state.value.copy(
                            phase = AgentOverlayPhase.FINISHED,
                            status = AgentOverlayStatus.ResultReady,
                            detailText = result.content.trim().ifBlank { state.value.detailText },
                        ),
                        handoffSource = session.handoffSource,
                        hasExecutedForegroundTool = session.hasExecutedForegroundTool,
                    )
                } else {
                    enterFinalState(
                        AgentOverlayState(
                            phase = AgentOverlayPhase.FAILED,
                            status = if (result.error == "已停止") {
                                AgentOverlayStatus.Stopped
                            } else {
                                AgentOverlayStatus.RunFailed
                            },
                            detailText = result.error.orEmpty(),
                        ),
                        handoffSource = session.handoffSource,
                        hasExecutedForegroundTool = session.hasExecutedForegroundTool,
                    )
                }
            }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("runtime_terminal_overlay_failed") {
                    "Agent runtime terminal overlay failed: type=${throwable.safeLogType()}"
                }
            }
        }
    }

    private fun sendEventTo(
        target: Messenger?,
        event: AgentEvent,
        virtualScreen: Boolean? = null,
    ) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_EVENT)
            msg.data = AgentRuntimeWire.eventToBundle(event, virtualScreen)
            target?.send(msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_event_delivery_failed") {
                "Agent runtime event delivery failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun dispatchResultIo(block: () -> Unit) {
        try {
            resultIo.execute {
                try { block() } catch (failure: Exception) {
                    AndroidAgentLogger.warnThrottled("runtime_result_io_failed") {
                        "Agent runtime result I/O failed: type=${failure.safeLogType()}"
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            AndroidAgentLogger.info("Agent runtime result delivery deferred after service stop")
        }
    }

    private fun sendResultTo(target: Messenger?, result: AgentRuntimeWire.RunResult) {
        dispatchResultIo { sendResultNow(target, result) }
    }

    private fun sendResultNow(
        target: Messenger?,
        result: AgentRuntimeWire.RunResult,
    ) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_RESULT)
            msg.data = AgentRuntimeWire.toBundle(result, cacheDir)
            AgentWireText.send(target, msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_result_delivery_failed") {
                "Agent runtime result delivery failed: type=${throwable.safeLogType()}"
            }
            // 不把传输失败伪装成已交付终态；引用使新客户端保留 outbox，等待完整恢复。
            val fallback = AgentRuntimeWire.RunResult(result.runId, false, "",
                "完整结果传输失败，已保存的历史未删除。请重新打开会话恢复。",
                contextSnapshotRef = result.runId, operation = result.operation)
            try {
                target?.send(Message.obtain(null, AgentRuntimeWire.MSG_RESULT).apply {
                    data = AgentRuntimeWire.toBundle(fallback)
                })
            } catch (deliveryFailure: Exception) {
                AndroidAgentLogger.warnThrottled("runtime_result_failure_notice_undelivered") {
                    "Agent runtime result notice undelivered: type=${deliveryFailure.safeLogType()}"
                }
            }
        }
    }

    private fun sendRequestIngestedTo(
        target: Messenger?,
        runId: String,
    ) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_REQUEST_INGESTED)
            msg.data = AgentRuntimeWire.ackBundle(runId)
            target?.send(msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_ingest_ack_failed") {
                "Agent runtime ingest acknowledgement failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun sendDrainedResults(replyTo: Messenger?, referencesOnly: Boolean) {
        dispatchResultIo { sendDrainedResultsNow(replyTo, referencesOnly) }
    }

    private fun sendDrainedResultsNow(replyTo: Messenger?, referencesOnly: Boolean) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_DRAIN_RESULTS_RESPONSE)
            msg.data = AgentRuntimeWire.completedRunsToBundle(
                if (referencesOnly) AgentRuntimeResultStore.pendingPage(this) else AgentRuntimeResultStore.list(this).take(8)
            )
            replyTo?.send(msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_drain_results_failed") {
                "Agent runtime drain results failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun sendActiveRun(replyTo: Messenger?) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_QUERY_ACTIVE_RUN_RESPONSE)
            // 多开：把所有在跑的会话都报给 UI。以前只报第一个，其余会被判成"中断"并清掉现场。
            val activeRunIds = sessions.values
                .filter { session -> !session.isTerminal }
                .map { session -> session.runId }
            msg.data = AgentRuntimeWire.activeRunBundle(activeRunIds)
            replyTo?.send(msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_active_run_delivery_failed") {
                "Agent runtime active run delivery failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun attachRun(runId: String, replyTo: Messenger?) {
        val session = sessionFor(runId)
        val attached = replyTo != null &&
            runId.isNotBlank() &&
            session?.runId == runId &&
            session.attach(
                eventSink = { event -> sendEventTo(replyTo, event) },
                resultSink = { result -> sendResultTo(replyTo, result) },
                onReplayComplete = { sendAttachRunResponse(runId, replyTo, attached = true) },
            )
        if (!attached) sendAttachRunResponse(runId, replyTo, attached = false)
    }

    private fun sendAttachRunResponse(runId: String, replyTo: Messenger?, attached: Boolean) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_ATTACH_RUN_RESPONSE)
            msg.data = AgentRuntimeWire.attachRunResponseBundle(runId, attached)
            replyTo?.send(msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_attach_run_delivery_failed") {
                "Agent runtime attach response failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun persistCompletedRun(
        request: AgentRuntimeWire.RunRequest,
        result: AgentRuntimeWire.RunResult
    ) {
        val handoff = request.handoff ?: return
        AgentRuntimeResultStore.add(
            this,
            AgentRuntimeWire.CompletedRun(
                handoff = handoff,
                result = result,
                createdAt = System.currentTimeMillis()
            )
        )
    }

    private fun persistArchivedRun(
        request: AgentRuntimeWire.RunRequest,
        result: AgentRuntimeWire.RunResult,
        events: List<AgentEvent>
    ) {
        val handoff = request.handoff ?: return
        val archivePayload = AgentExternalArchivePayload.from(handoff.payload) ?: return
        if (!archivePayload.hasArchivableOutput(result.content, result.transcript)) return
        val userImagePreviews = if (
            handoff.source == AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE
        ) {
            request.images
                .asSequence()
                .take(MAX_ARCHIVED_USER_IMAGE_PREVIEWS)
                .mapNotNull { image ->
                    AgentImageCodec.previewFromReference(this, image)?.reference
                }
                .toList()
        } else {
            emptyList()
        }
        AgentRunArchiveStore.add(
            this,
            AgentRunArchiveStore.ArchivedRun(
                handoff = handoff,
                events = events,
                result = result,
                createdAt = System.currentTimeMillis(),
                userImagePreviews = userImagePreviews,
            )
        )
    }

    private fun finishWithFailure(
        message: String,
        replyTo: Messenger? = null,
    ) {
        sendResultTo(
            replyTo,
            AgentRuntimeWire.RunResult(runId = "", ok = false, content = "", error = message),
        )
        if (sessions.isNotEmpty()) return
        enterFinalState(
            AgentOverlayState(
                phase = AgentOverlayPhase.FAILED,
                status = AgentOverlayStatus.RunFailed,
                detailText = message
            ),
            allowResultCard = false,
        )
    }

    private fun cancelRun(runId: String) {
        if (runId.isBlank()) return
        io.github.mangi.eta.core.EtaTrace.log("run.cancel", "runId=$runId")
        pendingStartRequests.remove(runId)?.let { pending ->
            pending.incoming.close()
            sendRequestIngestedTo(pending.replyTo, runId)
            sendResultTo(
                pending.replyTo,
                AgentRuntimeWire.RunResult(
                    runId = runId,
                    ok = false,
                    content = "",
                    error = "已停止",
                ),
            )
            RunControl.clearRun(runId, "runtime.cancel.pending")
            return
        }
        // 等内存的排队 run 还没有 session：以前这里直接 return，用户点停止完全没反应，
        // 只能等它排上并启动后才被取消（内存紧张时可能几分钟）。
        val queued = queuedRuns.firstOrNull { item -> item.request.runId == runId }
        if (queued != null && queuedRuns.removeIf { item -> item.request.runId == runId }) {
            io.github.mangi.eta.core.EtaTrace.log("run.queue.cancel", "runId=$runId 排队中已撤销")
            sendResultTo(
                queued.replyTo,
                AgentRuntimeWire.RunResult(runId = runId, ok = false, content = "", error = "已停止"),
            )
            RunControl.clearRun(runId, "runtime.cancel.queued")
            return
        }
        val session = sessionFor(runId) ?: return
        if (runId != session.runId) {
            AndroidAgentLogger.debug { "Agent runtime ignored stale cancel request" }
            return
        }
        if (!session.isTerminal) {
            // 用户点停止必须立刻有终态：这里以前只置 controller 的取消位，终态要等执行线程
            // 跑到下一个检查点后由循环收尾回传。执行线程若卡在长阻塞工具上（terminal 命令、
            // 无障碍/子智能体等待），界面就一直显示「运行中」，体感就是点了没反应很久。
            // session.cancel() 在锁内把状态置 TERMINAL 并把结果推给订阅者；执行线程稍后收尾时
            // 会看到「已终态」，只补落盘、不会再推第二个结果，也不会把会话投影回运行中。
            val published = session.cancel("已停止")
            if (!published) {
                // 已经进入提交阶段：提交方马上要发布它自己的结果，这里只打断在途请求，
                // 不抢提交胜者，避免「客户端收到已停止、outbox 却留下成功结果」的分裂状态。
                // 撤卡与终态同样不能在这里做：那会让用户看到「已停止」闪一下随即变已完成，
                // 这两件事交给提交方自己的 postTerminalOverlay
                //（前台工具标志按 run 记账，取消路径不碰它，提交方仍能按真实边沿判定结果卡）。
                session.controller.cancel()
                // 提交方若卡死（beforePublish 死锁 / 执行线程丢失），界面会永远停在「停止中」。
                // 长超时兜底：超过窗口仍未终态时强制接管，发布「已停止」并撤卡，避免 UI 卡死。
                scheduleCancelTimeoutFallback(runId, session)
            }
            // 控制位与终态发布无关，两个分支都要清，否则 RunControl 会留着这个 run 的会话归属记录。
            RunControl.clearRun(runId, "runtime.cancel")
            if (published) {
                // 只有「终态由这里发出」时才由这里撤卡：published == false 时终态属于提交方。
                RunProgressNotifier.removeRun(runId, pinned = fluidPinned())
                // 必须在 syncRunningSessions 之前摘掉展示信息：syncRunningSessions 只
                // retainAll(sessions.keys)、不按 isTerminal 过滤，而刚停掉的 run 此刻仍在 sessions 里
                // （isTerminal=true）。不摘就会以 running=true 的幽灵条目留在胶囊会话清单上，
                // 执行线程卡在不可打断工具上时这条一直挂着。
                runningSessionInfo.remove(runId)
                syncRunningSessions()
                if (runningSessionCount() == 0) {
                    // 只剩它自己：胶囊也不用再停在「停止中」等执行线程回来。
                    enterFinalState(
                        AgentOverlayState(
                            phase = AgentOverlayPhase.FAILED,
                            status = AgentOverlayStatus.Stopped,
                            detailText = "已停止",
                        ),
                        allowResultCard = false,
                    )
                } else {
                    // 还有别的会话在跑：只把自己标成停止中，别把别人的卡片一起带走。
                    state.value = state.value.copy(status = AgentOverlayStatus.Stopping)
                }
            }
        }
    }

    /**
     * 提交阶段（COMMITTING）超时兜底：用户点停止时 session 已进入提交窗口，
     * 正常情况下提交方很快发布终态并撤卡。若提交方卡死（beforePublish 死锁、
     * 执行线程丢失、进程异常），界面会永远停在「停止中」。这里安排一个长超时，
     * 超时后仍未终态则强制接管：取消并发布「已停止」、撤卡、同步运行表。
     */
    private fun scheduleCancelTimeoutFallback(runId: String, session: AgentRuntimeSession) {
        mainHandler.postDelayed({
            if (sessionFor(runId) !== session || session.isTerminal) return@postDelayed
            io.github.mangi.eta.core.EtaTrace.log(
                "run.cancel.timeout",
                "runId=$runId 提交窗口超时，强制接管终态",
            )
            val forced = session.forceTerminal("已停止")
            if (!forced) return@postDelayed
            RunControl.clearRun(runId, "runtime.cancel.timeout")
            RunProgressNotifier.removeRun(runId, pinned = fluidPinned())
            runningSessionInfo.remove(runId)
            syncRunningSessions()
            if (runningSessionCount() == 0) {
                enterFinalState(
                    AgentOverlayState(
                        phase = AgentOverlayPhase.FAILED,
                        status = AgentOverlayStatus.Stopped,
                        detailText = "已停止",
                    )
                )
            } else {
                state.value = state.value.copy(status = AgentOverlayStatus.Stopping)
            }
        }, CANCEL_COMMITTING_TIMEOUT_MS)
    }

    private fun requestPause(runId: String?) {
        val targets = pauseTargets(runId) ?: return
        targets.forEach { session ->
            session.controller.pause()
            RunControl.setPaused(session.runId, true, "runtime.pause")
        }
        RunProgressNotifier.refresh()
        refreshOverlayPhase()
        publishExecutionNotification()
        updateKeepScreenOn()
    }

    private fun requestResume(runId: String?) {
        val targets = pauseTargets(runId) ?: return
        targets.forEach { session ->
            session.controller.resume()
            RunControl.setPaused(session.runId, false, "runtime.resume")
        }
        RunProgressNotifier.refresh()
        refreshOverlayPhase()
        publishExecutionNotification()
        updateKeepScreenOn()
    }

    /**
     * 把「主运行 + 暂停态」同步给执行通知卡。
     *
     * 暂停只改按钮文案与正文，标题和计数都不变；不同步这一步时通知不会重建，
     * 按钮会一直停在「暂停」（看起来像点了没生效）。暂停/恢复后必须走一遍。
     */
    private fun publishExecutionNotification() {
        val primary = sessions.entries.firstOrNull { (_, session) -> !session.isTerminal }?.value
        AgentExecutionService.updateRunStatus(
            this,
            state.value.status.takeIf { runningSessionCount() > 0 },
            activeRunCount = runningSessionCount(),
            primaryRunId = primary?.runId,
            primaryConversationKey = primary?.conversationKey,
            isPaused = primary != null && RunControl.state.value.isPaused(primary.runId),
        )
    }

    /** runId 为空 = 全部；指定了但已结束 = 什么都不做，别误伤别的会话。 */
    private fun pauseTargets(runId: String?): List<AgentRuntimeSession>? {
        if (runId.isNullOrBlank()) return sessions.values.filter { !it.isTerminal }.ifEmpty { null }
        val session = sessions[runId] ?: return null
        if (session.isTerminal) return null
        return listOf(session)
    }

    /**
     * 胶囊是聚合视图：在跑的会话全部暂停才显示暂停态，
     * 只有部分暂停时保持运行态，避免「别的会话在跑、胶囊却说暂停」。
     */
    private fun refreshOverlayPhase() {
        val running = runningSessionCount()
        val paused = RunControl.state.value.pausedRuns.count { sessions.containsKey(it) }
        val wasPaused = state.value.phase == AgentOverlayPhase.PAUSED
        val nowRunning = running > 0 && paused < running
        state.value = state.value.copy(
            phase = if (nowRunning) AgentOverlayPhase.RUNNING else AgentOverlayPhase.PAUSED,
            // 上游口径：PAUSED→恢复显示「继续中」而不是跳回「思考中」。
            status = when {
                paused > 0 -> AgentOverlayStatus.Paused
                nowRunning && wasPaused -> AgentOverlayStatus.Continuing
                else -> AgentOverlayStatus.Reasoning
            },
        )
    }

    /** 某个 run 属于哪个会话；插话靠它做精确匹配。 */
    /**
     * 某次运行属于哪条对话。
     *
     * 必须优先读会话自己带走的 conversationKey（= request.effectiveModelSessionId），
     * 因为胶囊、插入按钮等入口传下来的就是这个值。
     *
     * 早前这里只读 runningSessionInfo[runId].conversationId，那是 handoff payload 里的
     * conversationId：系统入口 / 子智能体 / 无 handoff 的运行根本没有这个字段，取到空串，
     * 于是「同会话」判定恒不成立，插话就落到 singleOrNull() 兜底，投进了另一条正在跑的会话。
     * 两个字段不同源是串台的根因，这里统一到会话自己的 key。
     */
    private fun conversationIdOfRun(runId: String): String =
        sessions[runId]?.conversationKey?.takeIf { it.isNotBlank() }
            ?: runningSessionInfo[runId]?.conversationId.orEmpty()

    /** 「上一次跑完的运行」属于哪个会话；续跑前也要核对，否则会拿别的会话的上下文续跑。 */
    private fun conversationIdOfCompletedRun(completed: CompletedRunContext?): String =
        completed?.request?.handoff
            ?.takeIf { handoff -> handoff.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
            ?.let { handoff -> AgentUiHandoffPayload.from(handoff.payload).conversationId }
            .orEmpty()

    private fun steerRun(data: Bundle?, replyTo: Messenger?) {
        if (data == null) {
            sendSteerResponse("", replyTo, accepted = false)
            return
        }
        var runId = ""
        val text = try {
            runId = AgentRuntimeWire.runIdFromBundle(data)
            AgentRuntimeWire.steerTextFromBundle(data).trim()
        } catch (throwable: Throwable) {
            AndroidAgentLogger.warnThrottled("runtime_invalid_steer_request") {
                "Agent runtime rejected invalid steer request: type=${throwable.safeLogType()}"
            }
            ""
        } finally {
            AgentWireText.close(data)
        }
        val session = runId.takeIf(String::isNotBlank)?.let(sessions::get)
        val event = if (session != null && text.isNotBlank()) {
            session.steer(text) { recordSupplementEvent(session.runId, text) }
        } else {
            null
        }
        if (event != null) {
            AndroidAgentLogger.info(
                "Agent runtime supplement received: index=${event.index}, chars=${event.text.length}"
            )
            state.value = state.value.applyEvent(event)
            sendSteerResponse(runId, replyTo, accepted = true, supplementIndex = event.index)
        } else {
            sendSteerResponse(runId, replyTo, accepted = false)
        }
    }

    private fun sendSteerResponse(
        runId: String,
        replyTo: Messenger?,
        accepted: Boolean,
        supplementIndex: Int = 0,
    ) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_STEER_RESPONSE)
            msg.data = AgentRuntimeWire.steerResponseBundle(runId, accepted, supplementIndex)
            replyTo?.send(msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_steer_response_delivery_failed") {
                "Agent runtime steer response failed: type=${throwable.safeLogType()}"
            }
        }
    }

    /**
     * 投递插话。
     *
     * @param runId 精确目标：胶囊 / 通知都持有当前展示那一次运行的 runId，
     *   按它投是唯一没有歧义的方式。有 runId 时绝不再按会话或「唯一候选」猜。
     * @param conversationId 只有 runId 缺失（旧调用方）时才用来定位。
     */
    private fun requestSupplement(
        text: String,
        conversationId: String = "",
        runId: String = "",
    ) {
        val supplementText = text.trim()
        if (supplementText.isBlank()) return
        val activeSessions = sessions.values.filter { session -> !session.isTerminal }
        val target = if (runId.isNotBlank()) {
            // 按 runId 精确命中：并发时不会投错会话。运行已结束时返回 null，
            // 下面会走「同会话续跑」，同样带着这个 runId 的会话标识。
            activeSessions.firstOrNull { session -> session.runId == runId }
        } else if (conversationId.isNotBlank()) {
            // 只投给同会话的 run；以前取「最后一个未结束的 run」，本机在跑长任务时
            // 别的会话发的内容会被吸进来（串回复），所以必须有会话标识才算匹配。
            activeSessions.lastOrNull { session -> conversationIdOfRun(session.runId) == conversationId }
        } else {
            // 调用方没给会话标识：不投。
            // 早前这里是 singleOrNull() 兜底，一旦并发里只剩另一条会话在跑，
            // 这句插话就会投进那条会话（用户看到的「插话串台」）。宁可拒绝并留日志，
            // 也不猜目标。
            null
        }
        if (target != null) {
            val event = target.steer(supplementText) {
                recordSupplementEvent(target.runId, supplementText)
            }
            if (event != null) {
                AndroidAgentLogger.info(
                    "Agent runtime supplement received: index=${event.index}, chars=${event.text.length}"
                )
                state.value = state.value.applyEvent(event)
                return
            }
            if (!target.isTerminal) {
                state.value = state.value.copy(
                    status = AgentOverlayStatus.Finishing,
                )
                return
            }
        }

        val completed = lastCompletedRunContext
        // 续跑必须能证明「这句插话属于上一次运行」：会话 id 匹配，或 runId
        // 精确命中上一次运行。两者都缺失/不匹配时拒绝——早先 conversationId
        // 为空时不拒绝，任意调用方都能拿任意文本续跑上一次 UI 对话（H1）。
        // 合法调用方都带标识：通知插入带 conversationId+runId，胶囊带 runId。
        val continuationTargeted = completed != null && (
            (conversationId.isNotBlank() &&
                conversationIdOfCompletedRun(completed) == conversationId) ||
                (runId.isNotBlank() && completed.request.runId == runId)
            )
        if (!continuationTargeted) {
            io.github.mangi.eta.core.EtaTrace.log(
                "run.steer.reject",
                "插话无同会话运行 会话=$conversationId 在跑=${activeSessions.size}",
            )
            return
        }
        if (completed == null) return
        if (completed.request.operation != AgentRuntimeWire.OP_CHAT ||
            completed.request.handoff?.source != AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) {
            state.value = state.value.copy(status = AgentOverlayStatus.ContinuationUnavailable)
            return
        }
        val continuationRequest = AgentContinuationBuilder.build(
            request = completed.request,
            response = completed.response,
            supplement = supplementText,
        )
        startRun(continuationRequest)
    }

    /** 补充消息按 run 编号：索引与清单都跟着各自的 run 走，跨会话并行时互不覆盖。 */
    private fun recordSupplementEvent(runId: String, text: String): AgentEvent.UserSupplementReceived {
        val supplement = synchronized(supplementsLock) {
            val nextIndex = supplementIndexByRun[runId] ?: 1
            supplementIndexByRun[runId] = nextIndex + 1
            AgentUiHandoffPayload.Supplement(
                index = nextIndex,
                text = text,
                createdAt = System.currentTimeMillis(),
            ).also { supplementsByRun.getOrPut(runId) { mutableListOf() } += it }
        }
        return AgentEvent.UserSupplementReceived(
            index = supplement.index,
            text = supplement.text,
        )
    }

    private fun fluidPinned(): Boolean = runCatching {
        runBlocking { SettingsDataStore.settings() }.overlayFluidPinned
    }.getOrDefault(false)

    private fun finishedNoticeState(finalState: AgentOverlayState): AgentOverlayState {
        val failed = finalState.phase == AgentOverlayPhase.FAILED
        return finalState.copy(
            thought = if (failed) "任务失败，点开查看" else "已完成，点开查看结果",
        )
    }

    private fun showOverlay() {
        if (glowView != null) return
        // TYPE_ACCESSIBILITY_OVERLAY 免 SYSTEM_ALERT_WINDOW 权限；仅回退态（无障碍未启用）才需检查
        if (AgentAccessibilityService.current() == null && !Settings.canDrawOverlays(this)) return
        val wm = overlayContext().getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        windowManager = wm

        // ── 氛围光窗口：全屏触摸穿透，彩虹光圈（后台虚拟屏运行时隐藏流光，仅承载全屏破壁动画） ─
        val glow = createOverlayComposeView {
            Box(modifier = Modifier.fillMaxSize()) {
                AgentOverlayGlow(
                    state = state.value,
                    corners = screenCornerRadii(),
                    virtualDisplay = virtualDisplayState.value,
                    // 只有「被展示的会话真的在物理主屏上操作」才画流光：
                    // 虚拟屏任务结束、画布释放后 phase 仍可能是 RUNNING，
                    // 只按 phase 判定会让新任务一返回后台四周就冒出光效（实测复现）。
                    foregroundOperationActive = displayedSession()
                        ?.let { session -> !session.isTerminal && session.hasExecutedForegroundTool } == true &&
                        !virtualDisplayState.value.active,
                )
                // 常驻全屏手势动效舞台：与流光共用同一全屏窗口，0 次额外 addView，下一帧即现。
                AgentGestureOverlayLayer()
            }
        }
        val glowLp = glowLayoutParams()
        runCatching { wm.addView(glow, glowLp) }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_glow_add_view_failed") {
                "Agent runtime glow addView failed: type=${throwable.safeLogType()}"
            }
        }
        glowView = glow
        glowParams = glowLp

        showCapsuleWindow(wm)
    }

    /**
     * 状态胶囊窗口：状态栏下方居中，收起时一句状态（含微缩镜），点击展开控制与画廊视窗。
     *
     * 胶囊只跟随虚拟屏（用户 2026-12-04 口径）：画布激活才建窗；普通会话的后台状态
     * 全部交给灵动岛，不再叠加胶囊，避免「普通会话也冒胶囊」与灵动岛双出口并存。
     * 虚拟屏激活／释放的增减窗由 [syncCapsuleWindow] 统一驱动。
     */
    private fun showCapsuleWindow(wm: WindowManager) {
        if (!virtualDisplayState.value.active || capsuleView != null) return
        val capsule = createOverlayComposeView {
            AgentOverlayCapsule(
                state = state.value,
                expanded = capsuleExpanded.value,
                yielded = capsuleYielded.value,
                onToggleExpanded = ::toggleCapsule,
                onCollapsedSettled = ::onCapsuleCollapsedSettled,
                // 控制目标不在建窗时一次性捕获：胶囊窗口跨 run 存活（画布释放才撤窗），
                // 早前这里建窗时捕获 controlRunId，虚拟屏换绑新 run 后暂停/停止/插话
                // 仍打在旧 run 上；目标为空时停止还会走 requestStop() 取消「第一个
                // 未终态会话」，把别的会话一起停掉。改为每个动作在点击时刻解析目标，
                // 拿不到目标就什么都不做，绝不回落到「全部/第一个会话」。
                onPause = {
                    VirtualDisplayController.setUserControlling(false)
                    controlRunId()?.let { requestPause(it) }
                },
                onResume = {
                    VirtualDisplayController.setUserControlling(false)
                    // 早前传 null：requestResume(null) 会恢复全部会话，
                    // 多会话并发时别的会话被一起唤醒。只恢复虚拟屏绑定的那一次。
                    controlRunId()?.let { requestResume(it) }
                },
                onStop = {
                    // 只停胶囊当前解析出的目标 run；没有目标就什么都不停，
                    // 不再用 requestStop() 猜「第一个未终态会话」。
                    val target = controlRunId()
                    if (target != null) {
                        cancelRun(target)
                    } else {
                        // 画布被 MCP 外部会话持有时 controlRunId 恒为 null
                        // （解析器不许拿本进程的 run 顶替）。停止键改走外部会话
                        // 自己的安全释放入口：仅在两次工具调用之间释放操作权并
                        // 回收虚拟屏，在途单次调用不强行打断（无安全取消点），
                        // 也不终结 MCP 会话本身。暂停/插话不走这条路。
                        GuiControlCoordinator.shared.state.value.ownerRunId
                            ?.takeIf { owner ->
                                sessions[owner] == null &&
                                    !pendingStartRequests.containsKey(owner) &&
                                    queuedRuns.none { item -> item.request.runId == owner }
                            }
                            ?.let { owner -> McpExternalSession.releaseGuiForCapsuleStop(owner) }
                    }
                },
                onSupplementModeChange = ::setCapsuleInputMode,
                onDrag = ::dragCapsule,
                onDragEnd = ::finishCapsuleDrag,
                edgeCollapsed = capsuleEdgeCollapsed.value,
                onSupplement = { text ->
                    // 胶囊插话按 runId 精确投递：胶囊展示的就是这一块虚拟屏的运行，
                    // 用会话 id 反查在多会话并发时会落错（串台），runId 不会。
                    // 目标同样在点击时刻解析，不用建窗时捕获的旧值。
                    val target = controlRunId()
                    if (target != null) {
                        requestSupplement(
                            text,
                            conversationId = conversationIdOfRun(target),
                            runId = target,
                        )
                    }
                },
                virtualDisplay = virtualDisplayState.value,
                onTakeOverVirtualDisplay = {
                    VirtualDisplayController.setUserControlling(true)
                    controlRunId()?.let { requestPause(it) }
                },
                onResumeVirtualDisplay = {
                    VirtualDisplayController.setUserControlling(false)
                    controlRunId()?.let { requestResume(it) }
                },
                onFullscreenVirtualDisplay = ::requestFullscreenVirtualDisplay,
                onTapVirtualCanvas = { nx, ny, longPress ->
                    VirtualDisplayController.dispatchUserTapOnCanvas(nx, ny, longPress)
                },
                onSwipeVirtualCanvas = { sx, sy, ex, ey, durationMs ->
                    VirtualDisplayController.dispatchUserSwipeOnCanvas(sx, sy, ex, ey, durationMs)
                },
            )
        }
        val capsuleLp = capsuleLayoutParams()
        capsule.keepScreenOn = keepScreenOnState.value
        runCatching { wm.addView(capsule, capsuleLp) }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_capsule_add_view_failed") {
                "Agent runtime capsule addView failed: type=${throwable.safeLogType()}"
            }
            return
        }
        capsuleView = capsule
        capsuleParams = capsuleLp
    }

    /**
     * 胶囊栈随虚拟屏增减窗：画布激活补建（若还没建）、画布释放撤掉。
     * 在虚拟屏快照变化与前台切换时都会调用；glow 不在这里管，语义保持不变。
     */
    private fun syncCapsuleWindow() {
        if (destroyed) return
        if (virtualDisplayState.value.active) {
            if (capsuleView == null) {
                val wm = windowManager ?: return
                showCapsuleWindow(wm)
            }
        } else if (capsuleView != null) {
            removeCapsuleWindow()
        }
    }

    /** 只撤胶囊窗口并复位其交互态；glow 与结果卡不动。 */
    private fun removeCapsuleWindow() {
        mainHandler.removeCallbacks(restoreCapsule)
        capsuleYielded.value = false
        capsuleExpanded.value = false
        capsuleSupplementFocusable.value = false
        capsuleEdgeCollapsed.value = false
        capsuleDragAccX = 0f
        capsuleDragAccY = 0f
        capsuleView?.keepScreenOn = false
        capsuleView?.let { view -> runCatching { windowManager?.removeView(view) } }
        capsuleView = null
        capsuleParams = null
    }

    /**
     * 让路时同步切换触摸穿透：标志位立刻生效保证手势不被截走，视觉过渡交给胶囊内的动画。
     * 恢复时先淡入再收回触摸，两者顺序无关紧要，因为恢复发生在手势结束之后。
     */
    private fun setCapsuleYielded(yielded: Boolean) {
        if (!yielded) mainHandler.removeCallbacks(restoreCapsule)
        capsuleYielded.value = yielded
        val wm = windowManager ?: return
        val capsule = capsuleView ?: return
        val lp = capsuleParams ?: return
        val nextFlags = if (yielded) {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        if (lp.flags == nextFlags) return
        lp.flags = nextFlags
        runCatching { wm.updateViewLayout(capsule, lp) }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_capsule_clearance_failed") {
                "Agent runtime capsule clearance update failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun toggleCapsule() {
        // 贴边小窗被点击：先把胶囊恢复成完整尺寸再谈展开，否则展开的是一块 44dp 的窄条。
        if (capsuleEdgeCollapsed.value) {
            restoreCapsuleFromEdge()
        }
        val expand = !capsuleExpanded.value
        VirtualDisplayController.setStageExpanded(expand && virtualDisplayState.value.active)
        // 先把窗口扩到展开档再开始动画；收起由胶囊在动画结束后回调 onCollapsedSettled 缩窗。
        if (expand) updateCapsuleWindowBounds(expanding = true)
        capsuleExpanded.value = expand
    }

    private fun onCapsuleCollapsedSettled() {
        if (!capsuleExpanded.value) {
            VirtualDisplayController.setStageExpanded(false)
            updateCapsuleWindowBounds(expanding = false)
        }
    }

    private fun updateCapsuleWindowBounds(expanding: Boolean = capsuleExpanded.value) {
        val vdActive = virtualDisplayState.value.active
        val focusable = capsuleSupplementFocusable.value
        // 贴边小窗态：尺寸由 finishCapsuleDrag 决定，这里不许改写。
        // 否则画布激活/收起回调、补充输入切换都会把 44dp 的窄条突然撑回完整胶囊，
        // 而 capsuleEdgeCollapsed 仍是 true，状态与窗口对不上。
        if (capsuleEdgeCollapsed.value && !expanding && !focusable) {
            setCapsuleWindowSize(CAPSULE_EDGE_MICRO_WIDTH_DP, CAPSULE_EDGE_MICRO_HEIGHT_DP)
            return
        }
        val widthDp = if (vdActive && expanding && !focusable) {
            CAPSULE_STAGE_WINDOW_WIDTH_DP
        } else if (vdActive) {
            CAPSULE_MICRO_WINDOW_WIDTH_DP
        } else {
            CAPSULE_WINDOW_WIDTH_DP
        }
        val heightDp = when {
            focusable -> CAPSULE_SUPPLEMENT_HEIGHT_DP
            expanding && vdActive -> CAPSULE_STAGE_HEIGHT_DP
            expanding -> CAPSULE_CONTROLS_HEIGHT_DP
            else -> CAPSULE_COLLAPSED_HEIGHT_DP
        }
        setCapsuleWindowSize(widthDp, heightDp)
    }

    private fun setCapsuleWindowSize(widthDp: Int, heightDp: Int) {
        val wm = windowManager ?: return
        val capsule = capsuleView ?: return
        val lp = capsuleParams ?: return
        val width = dpToPx(widthDp)
        val height = dpToPx(heightDp)
        if (lp.width == width && lp.height == height) return
        lp.width = width
        lp.height = height
        // gravity 是 TOP|START，x 是左边界：宽度变了以后必须重新夹紧，
        // 否则从 290dp 展开到 324dp 时右侧会有 34dp 被切到屏幕外。
        val screenWidth = (overlayContext().getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
            ?.currentWindowMetrics?.bounds?.width() ?: 0
        if (screenWidth > 0) {
            lp.x = lp.x.coerceIn(0, (screenWidth - width).coerceAtLeast(0))
        }
        runCatching { wm.updateViewLayout(capsule, lp) }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_capsule_resize_failed") {
                "Agent runtime capsule resize failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun requestFullscreenVirtualDisplay() {
        capsuleExpanded.value = false
        VirtualDisplayController.setStageExpanded(false)
        thread(name = "eta-vd-fullscreen-handoff", isDaemon = true) {
            VirtualDisplayController.handoffToMainDisplay(this@AgentRuntimeService)
        }
    }

    private fun showResultCard(wm: WindowManager) {
        if (resultCardView != null) return
        val card = createOverlayComposeView {
            AgentResultCard(
                state = state.value,
                onClose = { dismissResult() },
                onOpenEta = { openEtaFromResult() },
                hasVirtualDisplayApp = virtualDisplayState.value.active &&
                    virtualDisplayState.value.packageName.isNotBlank(),
                onOpenVirtualApp = {
                    thread(name = "eta-vd-result-handoff", isDaemon = true) {
                        VirtualDisplayController.handoffToMainDisplay(this@AgentRuntimeService)
                        mainHandler.post { dismissResult() }
                    }
                },
            )
        }
        val lp = resultCardLayoutParams()
        runCatching { wm.addView(card, lp) }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_result_card_add_view_failed") {
                "Agent runtime result card addView failed: type=${throwable.safeLogType()}"
            }
            return
        }
        resultCardView = card
        resultCardParams = lp
        registerResultCardBack(card)
        card.requestFocus()
    }

    /**
     * 结果卡片是任务结束后的停留界面，系统返回应先关闭它，而不是退回底下的应用。
     * 窗口需可获焦才能收到返回；卡片外仍是 FLAG_NOT_TOUCH_MODAL，触摸照常穿透到下层。
     */



    private fun registerResultCardBack(view: View) {
        unregisterResultCardBack()
        val dispatcher = view.findOnBackInvokedDispatcher() ?: run {
            AndroidAgentLogger.warn("Agent runtime result card back dispatcher unavailable")
            return
        }
        val callback = OnBackInvokedCallback { dismissResult() }
        dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback)
        resultCardBack = dispatcher to callback
    }

    private fun unregisterResultCardBack() {
        val (dispatcher, callback) = resultCardBack ?: return
        resultCardBack = null
        runCatching { dispatcher.unregisterOnBackInvokedCallback(callback) }
    }

    private fun createOverlayComposeView(content: @Composable () -> Unit): ComposeView =
        ComposeView(overlayContext()).apply {
            setViewTreeLifecycleOwner(this@AgentRuntimeService)
            setViewTreeSavedStateRegistryOwner(this@AgentRuntimeService)
            setContent {
                val appearance by AppearanceSettingsRepository.settingsFlow()
                    .collectAsState(initial = AppearanceSettings())
                AgentAppTheme(
                    appearance = appearance,
                    applyInterfaceScale = false,
                ) {
                    // 部分 ROM 会给 TYPE_ACCESSIBILITY_OVERLAY 分配软件 Canvas；Miuix 与 COUI 的
                    // RuntimeShader 只检查系统版本，因此系统浮层统一使用无 RuntimeShader 的圆角回退。
                    CompositionLocalProvider(
                        LocalSquircleEnabled provides false,
                        LocalCouiContourGlowEnabled provides false,
                    ) {
                        content()
                    }
                }
            }
        }

    /**
     * 胶囊窗口使用固定宽度与分档高度，动画只在窗口内进行。
     * WRAP_CONTENT 会让每一帧的尺寸变化都触发 WindowManager 重新布局整个窗口，这是卡顿的来源；
     * 但窗口内透明区域同样会吞掉触摸（包括 Agent 自己注入的点击），所以高度只在需要时扩大：
     * 展开前先扩到目标档，收起动画结束后再缩回，见 [setCapsuleWindowHeight]。
     */
    /**
     * 拖动累积量：窗口坐标只能是整数像素，慢速拖动时单帧位移不足 1px，
     * `toInt()` 截断成 0 会让胶囊完全不动（上游 53e921d3 修的就是这个）。
     */
    private var capsuleDragAccX = 0f
    private var capsuleDragAccY = 0f

    /** 贴边小窗态：拖到左右边缘后收成小窗，点一下恢复胶囊。 */
    private val capsuleEdgeCollapsed = mutableStateOf(false)

    /** 拖动胶囊：实时更新窗口坐标，位置持久化由 [finishCapsuleDrag] 统一写。 */
    private fun dragCapsule(dx: Float, dy: Float) {
        val view = capsuleView?.takeIf { it.isAttachedToWindow } ?: return
        val params = capsuleParams ?: return
        capsuleDragAccX += dx
        capsuleDragAccY += dy
        val stepX = capsuleDragAccX.toInt()
        val stepY = capsuleDragAccY.toInt()
        if (stepX == 0 && stepY == 0) return
        capsuleDragAccX -= stepX
        capsuleDragAccY -= stepY
        val metrics = (overlayContext().getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
            ?.currentWindowMetrics ?: return
        val bounds = metrics.bounds
        params.x = (params.x + stepX).coerceIn(0, (bounds.width() - view.width).coerceAtLeast(0))
        params.y = (params.y + stepY).coerceIn(0, (bounds.height() - view.height).coerceAtLeast(0))
        runCatching { windowManager?.updateViewLayout(view, params) }
    }

    /**
     * 松手：贴到左右边缘就收成小窗（只留一个窄条），否则保持胶囊原样。
     *
     * 贴边判定用「窗口中心离哪条边更近」，而不是「x==0」：手指松手时窗口通常还差几像素，
     * 严格等于 0 几乎永远不成立，用户会以为吸附坏了。
     */
    private fun finishCapsuleDrag() {
        val view = capsuleView?.takeIf { it.isAttachedToWindow } ?: return
        val params = capsuleParams ?: return
        capsuleDragAccX = 0f
        capsuleDragAccY = 0f
        val metrics = (overlayContext().getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
            ?.currentWindowMetrics ?: return
        val bounds = metrics.bounds
        // 按「窗口边距」判定，不用屏宽比例：
        // 胶囊自身宽 272dp，拖到最左时窗口中心离左边仍有半个胶囊（约 136dp），
        // 用屏宽百分比当阈值永远命不中，贴边看起来就是坏的。
        val snapPx = dpToPx(CAPSULE_EDGE_SNAP_DP)
        val snapLeft = params.x <= snapPx
        val snapRight = params.x >= (bounds.width() - params.width - snapPx).coerceAtLeast(0)
        if (snapLeft || snapRight) {
            // 贴边：收成小窗，横向贴住对应边缘，纵向保持用户放手的高度。
            capsuleEdgeCollapsed.value = true
            val microWidth = dpToPx(CAPSULE_EDGE_MICRO_WIDTH_DP)
            params.width = microWidth
            params.height = dpToPx(CAPSULE_EDGE_MICRO_HEIGHT_DP)
            params.x = if (snapLeft) 0 else (bounds.width() - microWidth).coerceAtLeast(0)
            params.y = params.y.coerceIn(0, (bounds.height() - params.height).coerceAtLeast(0))
            runCatching { windowManager?.updateViewLayout(view, params) }
        } else {
            capsuleEdgeCollapsed.value = false
        }
        // 持久化「逻辑位置」，不是小窗的 x：
        // 小窗宽只有 44dp，右侧贴边时 x≈屏宽-44dp；下次建窗用的是完整胶囊宽（272dp），
        // 直接套用这个 x 会让胶囊大半截在屏幕外，用户再也点不到。
        val logicalX = if (capsuleEdgeCollapsed.value) {
            val fullWidth = dpToPx(
                if (virtualDisplayState.value.active) CAPSULE_MICRO_WINDOW_WIDTH_DP else CAPSULE_WINDOW_WIDTH_DP,
            )
            if (snapLeft) 0 else (bounds.width() - fullWidth).coerceAtLeast(0)
        } else {
            params.x
        }
        Prefs.localAgentPreferences()?.edit()
            ?.putInt(Prefs.Keys.AGENT_CAPSULE_X, logicalX)
            ?.putInt(Prefs.Keys.AGENT_CAPSULE_Y, params.y)
            ?.putBoolean(Prefs.Keys.AGENT_CAPSULE_EDGE, capsuleEdgeCollapsed.value)
            ?.apply()
    }

    /** 贴边小窗被点击：恢复胶囊原尺寸与位置，再按展开态走。 */
    private fun restoreCapsuleFromEdge() {
        if (!capsuleEdgeCollapsed.value) return
        capsuleEdgeCollapsed.value = false
        val view = capsuleView?.takeIf { it.isAttachedToWindow }
        val params = capsuleParams
        if (view != null && params != null) {
            val metrics = (overlayContext().getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
                ?.currentWindowMetrics
            val bounds = metrics?.bounds
            val width = dpToPx(
                if (virtualDisplayState.value.active) CAPSULE_MICRO_WINDOW_WIDTH_DP else CAPSULE_WINDOW_WIDTH_DP,
            )
            params.width = width
            params.height = dpToPx(CAPSULE_COLLAPSED_HEIGHT_DP)
            if (bounds != null) {
                // 恢复时把窗口摆回「贴住原侧边、但完整露出」，避免一半在屏幕外。
                params.x = params.x.coerceIn(0, (bounds.width() - width).coerceAtLeast(0))
            }
            runCatching { windowManager?.updateViewLayout(view, params) }
        }
        Prefs.localAgentPreferences()?.edit()
            ?.putBoolean(Prefs.Keys.AGENT_CAPSULE_EDGE, false)
            ?.apply()
    }

    private fun capsuleLayoutParams(): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            dpToPx(if (virtualDisplayState.value.active) CAPSULE_MICRO_WINDOW_WIDTH_DP else CAPSULE_WINDOW_WIDTH_DP),
            dpToPx(CAPSULE_COLLAPSED_HEIGHT_DP),
            overlayType(),
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            // 可自由拖动：gravity 必须是 TOP|START，CENTER_HORIZONTAL 会让 x 相对中心计算，
            // 拖动写入的绝对坐标就落不到用户放手的位置（上游 21922a96 同一改法）。
            gravity = Gravity.TOP or Gravity.START
            val capsulePrefs = Prefs.localAgentPreferences()
            val savedX = capsulePrefs?.getInt(Prefs.Keys.AGENT_CAPSULE_X, -1) ?: -1
            val savedY = capsulePrefs?.getInt(Prefs.Keys.AGENT_CAPSULE_Y, -1) ?: -1
            val metrics = (overlayContext().getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
                ?.currentWindowMetrics
            val screenWidth = metrics?.bounds?.width() ?: 0
            // savedX 是绝对像素，必须夹在合法区间：否则换分辨率、转屏或旧版本存下的
            // 贴边小窗坐标会让胶囊一半在屏幕外。
            val maxX = (screenWidth - width).coerceAtLeast(0)
            x = if (savedX >= 0) savedX.coerceIn(0, maxX) else ((screenWidth - width) / 2).coerceAtLeast(0)
            y = if (savedY >= 0) savedY else statusBarHeightPx()
            windowAnimations = 0
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        }

    private fun statusBarHeightPx(): Int {
        val metrics = (overlayContext().getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
            ?.currentWindowMetrics ?: return dpToPx(28)
        return metrics.windowInsets
            .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars() or android.view.WindowInsets.Type.displayCutout())
            .top
            .takeIf { it > 0 } ?: dpToPx(28)
    }

    private fun resultCardLayoutParams(): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            resultCardWindowHeightPx(),
            overlayType(),
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            // 半屏底部居中，窗口外触摸穿透
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            x = 0
            y = 0
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }

    private fun overlayType(): Int =
        // 无障碍服务可用时用 TYPE_ACCESSIBILITY_OVERLAY（免 SYSTEM_ALERT_WINDOW 权限，且截图
        // filterValidWindows 可过滤）；需用无障碍服务 context 创建，否则 BadTokenException
        if (AgentAccessibilityService.current() != null)
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        else
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    private fun overlayContext(): Context =
        AgentAccessibilityService.current() ?: this

    @Suppress("DEPRECATION")
    private fun glowLayoutParams(): WindowManager.LayoutParams {
        // 真实屏幕高度（含状态栏 + 导航栏），MATCH_PARENT 在部分设备不含系统栏
        val realHeight = runCatching {
            val point = android.graphics.Point()
            @Suppress("DEPRECATION")
            windowManager?.defaultDisplay?.getRealSize(point)
            point.y
        }.getOrDefault(WindowManager.LayoutParams.MATCH_PARENT)
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            realHeight,
            overlayType(),
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            // 全屏覆盖（含状态栏/导航栏），触摸穿透不拦截页面操作；
            // TYPE_ACCESSIBILITY_OVERLAY 让 takeScreenshotOfWindow 过滤掉，对 Agent 透明
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            // 非应用窗口默认按系统栏与挖孔收缩窗口框，光带画出的圆角就会整体下移，和物理屏幕角错位。
            // 显式不避让任何 inset，窗口原点才与屏幕原点重合，Display 上报的圆角半径才对得上。
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    /**
     * 屏幕四角的物理圆角半径。光效窗口覆盖整屏，直接取 Display 上报的值；
     * 部分 ROM 不上报时用 0，兜底按常见大圆角机型估一个保守值，宁可略小也不让光带越出屏幕。
     */
    private fun screenCornerRadii(): ScreenCornerRadii {
        val display = (overlayContext().getSystemService(Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager)
            ?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
        val fallback = dpToPx(FALLBACK_SCREEN_CORNER_DP).toFloat()
        fun radius(position: Int): Float =
            display?.getRoundedCorner(position)?.radius?.takeIf { it > 0 }?.toFloat() ?: fallback
        return ScreenCornerRadii(
            topLeft = radius(android.view.RoundedCorner.POSITION_TOP_LEFT),
            topRight = radius(android.view.RoundedCorner.POSITION_TOP_RIGHT),
            bottomRight = radius(android.view.RoundedCorner.POSITION_BOTTOM_RIGHT),
            bottomLeft = radius(android.view.RoundedCorner.POSITION_BOTTOM_LEFT),
        )
    }

    private fun setCapsuleInputMode(focusable: Boolean) {
        capsuleSupplementFocusable.value = focusable
        updateCapsuleWindowBounds()
        val wm = windowManager ?: return
        val capsule = capsuleView ?: return
        val lp = capsuleParams ?: return
        val nextFlags = if (focusable) {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        if (lp.flags == nextFlags) return
        lp.flags = nextFlags
        runCatching { wm.updateViewLayout(capsule, lp) }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_capsule_focus_update_failed") {
                "Agent runtime capsule focus update failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun resultCardWindowHeightPx(): Int =
        (resources.displayMetrics.heightPixels * RESULT_CARD_HEIGHT_RATIO).toInt()

    private fun dpToPx(dp: Int): Int =
        (dp * resources.displayMetrics.density).toInt()

    private fun removeAmbientWindows() {
        mainHandler.removeCallbacks(restoreCapsule)
        capsuleYielded.value = false
        // 撤窗即收起：窗口重建时按收起态算尺寸，不继承上一轮的展开档。
        capsuleExpanded.value = false
        capsuleSupplementFocusable.value = false
        // 贴边小窗态也一起复位：新会话的胶囊必须从完整尺寸出现，不能沿用上一轮的窄条。
        capsuleEdgeCollapsed.value = false
        capsuleDragAccX = 0f
        capsuleDragAccY = 0f
        capsuleView?.keepScreenOn = false
        capsuleView?.let { view -> runCatching { windowManager?.removeView(view) } }
        glowView?.let { view -> runCatching { windowManager?.removeView(view) } }
        capsuleView = null
        glowView = null
        capsuleParams = null
        glowParams = null
    }

    private fun removeOverlayWindows() {
        mainHandler.removeCallbacksAndMessages(hideToken)
        mainHandler.removeCallbacks(restoreCapsule)
        capsuleYielded.value = false
        // 同 removeAmbientWindows：撤窗时把展开态与补充输入态一起复位。
        capsuleExpanded.value = false
        capsuleSupplementFocusable.value = false
        capsuleEdgeCollapsed.value = false
        capsuleDragAccX = 0f
        capsuleDragAccY = 0f
        capsuleView?.keepScreenOn = false
        unregisterResultCardBack()
        resultCardView?.let { view -> runCatching { windowManager?.removeView(view) } }
        capsuleView?.let { view -> runCatching { windowManager?.removeView(view) } }
        glowView?.let { view -> runCatching { windowManager?.removeView(view) } }
        resultCardView = null
        capsuleView = null
        glowView = null
        resultCardParams = null
        capsuleParams = null
        glowParams = null
        windowManager = null
    }

    private fun ensureOverlayVisible() {
        showOverlay()
    }

    /**
     * 上游 syncActiveRunOverlayVisibility 的本地等价：按「当前展示的会话」决定浮窗是否让位。
     *
     * 本地适配点：上游入参是 RuntimeRunRegistry.Run，本地用 [displayedSession] 取当前会话，
     * handoff 来源语义相同（[sessionHandoffSource]）。
     */
    private fun syncActiveRunOverlayVisibility() {
        val session = displayedSession()
        if (session == null) {
            removeAmbientWindows()
            return
        }
        // 胶囊只随虚拟屏：普通会话让胶囊撤场，后台状态由灵动岛承载。
        if (!virtualDisplayState.value.active) removeCapsuleWindow()
        if (AgentOverlayVisibilityPolicy.shouldSuppressOverlayInEtaUi(
                handoffSource = sessionHandoffSource(session),
                etaUiInForeground = MainActivity.isInForeground,
                virtualDisplayActive = virtualDisplayState.value.active,
            )
        ) {
            removeAmbientWindows()
        } else {
            ensureOverlayVisible()
        }
    }

    /** Eta 前后台切换（上游 handleEtaUiVisibilityChanged）：让位／恢复胶囊与边缘光。 */
    private fun handleEtaUiVisibilityChanged() {
        if (destroyed) return
        updateKeepScreenOn()
        val session = displayedSession() ?: return
        // 胶囊只随虚拟屏：普通会话在前台切换时也把胶囊撤掉，交给灵动岛。
        if (!virtualDisplayState.value.active) removeCapsuleWindow()
        val suppress = AgentOverlayVisibilityPolicy.shouldSuppressOverlayInEtaUi(
            handoffSource = sessionHandoffSource(session),
            etaUiInForeground = MainActivity.isInForeground,
            virtualDisplayActive = virtualDisplayState.value.active,
        )
        if (resultCardView != null) {
            if (suppress) dismissResult()
            return
        }
        if (suppress) {
            removeAmbientWindows()
        } else {
            ensureOverlayVisible()
        }
    }

    /**
     * 常亮：上游以「是否有活跃 run 且开关开启」判定；本地开关读 DataStore 的
     * virtualScreenKeepScreenOn（本地灵屏设置页的同一开关，上游读 Prefs 键）。
     */
    private fun updateKeepScreenOn() {
        val enabled = !destroyed && keepScreenOnSettingEnabled &&
            sessions.values.any { session ->
                !session.isTerminal &&
                    !session.controller.isCancelled &&
                    !RunControl.state.value.isPaused(session.runId) &&
                    !session.silentBackground
            }
        setKeepScreenOn(enabled)
    }

    @SuppressLint("WakelockTimeout")
    private fun setKeepScreenOn(enabled: Boolean) {
        keepScreenOnState.value = enabled
        capsuleView?.keepScreenOn = enabled
        if (enabled) {
            val wakeLock = screenWakeLock ?: runCatching {
                @Suppress("DEPRECATION")
                getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, WAKE_LOCK_TAG)
                    ?.apply { setReferenceCounted(false) }
            }.getOrNull()?.also { screenWakeLock = it }
            if (wakeLock != null && !wakeLock.isHeld) {
                runCatching { wakeLock.acquire() }
            }
        } else {
            screenWakeLock?.let { wakeLock ->
                if (wakeLock.isHeld) runCatching { wakeLock.release() }
            }
        }
    }

    /**
     * 通知卡标题位用的任务摘要：定时任务取任务名，普通对话取本轮提问。
     *
     * 压缩、重写回复等内部操作没有用户可见的任务，返回空串让标题退回通用文案，
     * 否则通知会把内部指令当成用户任务挂在锁屏上。
     */
    private fun executionTaskTitle(request: AgentRuntimeWire.RunRequest): String {
        val scheduledName = scheduledRunContext(request)?.taskName?.let(::executionTaskSummary).orEmpty()
        if (scheduledName.isNotEmpty()) return scheduledName
        // 上游 v4.0.2：普通运行改展示模型名，不再把用户提问摘要挂到通知与锁屏上。
        return executionModelLabel(request.config.modelDisplayName, request.config.model)
    }

    /**
     * 本次 run 是否是「关掉了运行通知」的定时任务。
     *
     * 只有 handoff 来源是 scheduled_task、且运行上下文里 showRunningNotification=false 才算；
     * 解析不出来时按「不静默」处理：宁可多一条通知，也不要让用户看不到正在跑的任务。
     */
    private fun isSilentBackgroundRun(request: AgentRuntimeWire.RunRequest): Boolean =
        request.handoff?.source == AgentRuntimeWire.ETA_MIND_PULSE_HANDOFF_SOURCE ||
            isSilentScheduledRun(request)

    private fun isSilentScheduledRun(request: AgentRuntimeWire.RunRequest): Boolean =
        scheduledRunContext(request)?.showRunningNotification == false

    /** 从 handoff 解析定时任务运行上下文；不是定时任务或载荷不可解析时返回 null。 */
    private fun scheduledRunContext(
        request: AgentRuntimeWire.RunRequest,
    ): io.github.mangi.eta.agent.scheduler.ScheduledTaskRunContext? {
        val handoff = request.handoff ?: return null
        if (handoff.source != AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE) return null
        return AgentExternalArchivePayload.from(handoff.payload)
            ?.adapterPayload
            ?.let(io.github.mangi.eta.agent.scheduler.ScheduledTaskRunContext::fromAdapterPayload)
    }

    private fun isMessageSenderAllowed(msg: Message): Boolean {
        val uid = msg.sendingUid
        if (uid == Process.myUid()) return true
        val packages = runCatching {
            packageManager.getPackagesForUid(uid)
        }.getOrNull().orEmpty()
        return packages.any { it in ModuleConfig.AGENT_RUNTIME_ENTRY_PACKAGES }
    }

    private fun isNightMode(): Boolean {
        val mode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mode == Configuration.UI_MODE_NIGHT_YES
    }

    private fun currentRuntimePermissions(): AgentRuntimePolicy.Permissions =
        AgentRuntimePolicy.permissions(
            Prefs.localAgentPreferences()
        )

    private fun AgentRuntimeWire.RunRequest.withActiveSupplements(): AgentRuntimeWire.RunRequest {
        val handoff = handoff ?: return this
        if (handoff.source != AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) return this
        // 只取自己这个 run 的补充：全局清单会把别的会话的插话挂进来（串台根因之一）。
        val supplements = synchronized(supplementsLock) {
            supplementsByRun[runId]?.toList().orEmpty()
        }
        if (supplements.isEmpty()) return this
        val payload = AgentUiHandoffPayload.from(handoff.payload).copy(
            supplements = supplements,
        )
        return copy(
            handoff = handoff.copy(payload = payload.toJson())
        )
    }

    internal companion object {
        @Volatile
        private var activeInstance: AgentRuntimeService? = null

        /**
         * 同意守门只对测试包生效。
         *
         * 正式包没有测试协议这回事，若这里不加 BETA_BUILD 判断，
         * 正式用户的服务会因为「从未同意过测试协议」而被拒，表现为「Agent Runtime 服务绑定失败」。
         * 入口服务与本体共用同一判定，避免两处口径漂移。
         */
        internal fun consentAllowsRuntime(): Boolean =
            !io.github.mangi.eta.BuildConfig.BETA_BUILD ||
                io.github.mangi.eta.data.repository.TestConsentRepository.isAccepted()

        /**
         * 本体共享的 Messenger：入口服务（[AgentRuntimeEntryService]）bind 时
         * 转交它，消息最终落到当前本体实例的 [handleIncomingMessage]。
         *
         * 为什么放 companion 而不是实例字段：入口服务 bind 的那一刻本体可能
         * 还没创建完（入口靠内部 bindService 触发本体创建，创建是异步的），
         * 厂商助手拿到 Messenger 后会立刻发 MSG_START_RUN。共享 Handler 先把
         * 无实例时的消息排队，本体 onCreate 后按序补投；有实例时直接转交，
         * 语义与拆分前「绑本体拿 Messenger」一致。队列有上限与过期时间，
         * 客户端解绑后攥着旧 Messenger 发的消息不会无限堆积、也不会在很久
         * 之后本体下次创建时被当成新请求执行。
         */
        internal val sharedMessenger: Messenger by lazy {
            Messenger(
                Handler(Looper.getMainLooper()) { msg ->
                    dispatchMessengerMessage(msg)
                    true
                },
            )
        }

        private const val PENDING_MESSENGER_QUEUE_MAX = 16
        private const val PENDING_MESSENGER_TTL_MS = 30_000L
        private val pendingMessengerMessages = java.util.ArrayDeque<Pair<Message, Long>>()

        private fun dispatchMessengerMessage(msg: Message) {
            val instance = activeInstance?.takeIf { !it.destroyed }
            if (instance != null) {
                instance.handleIncomingMessage(msg)
                return
            }
            // 本体尚未创建（入口 bind 触发的创建还在路上）：复制一份排队，
            // 原消息会被 Handler 回收。Message.obtain 保留 replyTo/sendingUid
            // 与 data，补投时白名单校验口径不变。
            synchronized(pendingMessengerMessages) {
                if (pendingMessengerMessages.size >= PENDING_MESSENGER_QUEUE_MAX) {
                    AndroidAgentLogger.warn("Agent runtime messenger queue full; dropping message what=${msg.what}")
                    closeMessengerMessage(msg)
                    return
                }
                pendingMessengerMessages.addLast(
                    Message.obtain(msg) to SystemClock.elapsedRealtime(),
                )
            }
        }

        /** 本体 onCreate 后补投排队消息；过期消息丢弃并关闭其文件描述符。 */
        private fun drainPendingMessengerMessages() {
            val now = SystemClock.elapsedRealtime()
            val ready = synchronized(pendingMessengerMessages) {
                val drained = pendingMessengerMessages.toList()
                pendingMessengerMessages.clear()
                drained
            }
            val instance = activeInstance?.takeIf { !it.destroyed }
            ready.forEach { (msg, queuedAt) ->
                if (instance == null || now - queuedAt > PENDING_MESSENGER_TTL_MS) {
                    AndroidAgentLogger.warn(
                        "Agent runtime dropping stale queued messenger message what=${msg.what}",
                    )
                    closeMessengerMessage(msg)
                } else {
                    instance.handleIncomingMessage(msg)
                }
                msg.recycle()
            }
        }

        private fun closeMessengerMessage(msg: Message) {
            when (msg.what) {
                AgentRuntimeWire.MSG_START_RUN -> AgentRuntimeWire.closeImageDescriptors(msg.data)
                AgentRuntimeWire.MSG_STEER -> AgentWireText.close(msg.data)
            }
        }

        /** 有活跃任务且开启常亮开关时为 true；同步投影到浮窗并持有屏幕唤醒锁。 */
        private val keepScreenOnState = MutableStateFlow(false)

        /** 胶囊窗口是否挂在屏上（供进度通知让位，避免通知与浮窗两条并挂）。 */
        internal fun isCapsulePresenting(): Boolean = activeInstance?.capsuleView != null

        /** 是否有活跃会话在驱动浮窗（旧灵屏浮窗据此让位）。 */
        internal fun isCapsuleActive(): Boolean =
            activeInstance?.let { instance -> instance.runningSessionCount() > 0 } == true

        /** Eta 前后台切换时由界面回调，转投主线程处理让位／恢复。 */
        internal fun onEtaUiVisibilityChanged() {
            val instance = activeInstance ?: return
            instance.mainHandler.post { instance.handleEtaUiVisibilityChanged() }
        }


        /** 会话并发的硬上限；实际并发由 AgentMemoryGate.sessionLimit() 按剩余内存决定。 */
        const val MAX_CONCURRENT_RUNS = 6
        /** 排队最长保留时间；超时说明内存一直紧，直接放弃，不让会话永远挂着。 */
        private const val MEMORY_QUEUE_TTL_MS = 5 * 60 * 1000L
        /** 排队巡检间隔。 */
        private const val MEMORY_QUEUE_INTERVAL_MS = 5_000L
        /** 排队上限，避免内存紧张时请求无限堆积。 */
        private const val MEMORY_QUEUE_MAX = 8

        /**
         * 取消进入提交窗口（COMMITTING）后的超时兜底时长：提交方正常应在毫秒级完成
         * beforePublish 并发布终态；超过 30s 仍无终态视为提交方卡死，强制接管发布「已停止」。
         */
        private const val CANCEL_COMMITTING_TIMEOUT_MS = 30_000L

        const val ACTION_KEEP_ALIVE = "io.github.mangi.eta.agent.runtime.KEEP_ALIVE"
        /** 胶囊展开列表里最多保留几条会话（运行中 + 最近完成）。 */
        const val SESSION_LIST_LIMIT = 3

        const val ACTION_PIN_CAPSULE = "io.github.mangi.eta.agent.runtime.PIN_CAPSULE"
        const val ACTION_UNPIN_CAPSULE = "io.github.mangi.eta.agent.runtime.UNPIN_CAPSULE"
        const val ACTION_CLEAR_READ = "io.github.mangi.eta.agent.runtime.CLEAR_READ"
        /** 单条会话已读：进过哪个会话就减哪个，立刻生效。 */
        const val ACTION_MARK_READ = "io.github.mangi.eta.agent.runtime.MARK_READ"
        /** 流体云卡片上的暂停／继续／停止动作，走 startService 直接落到本服务。 */
        const val ACTION_PAUSE_RUNS = "io.github.mangi.eta.agent.runtime.PAUSE_RUNS"
        const val ACTION_RESUME_RUNS = "io.github.mangi.eta.agent.runtime.RESUME_RUNS"
        const val ACTION_STOP_RUNS = "io.github.mangi.eta.agent.runtime.STOP_RUNS"
        /** 按会话的暂停／恢复／停止：流体云每张卡片与仪表盘都带 runId，互不牵连。 */
        const val ACTION_PAUSE_RUN = "io.github.mangi.eta.agent.runtime.PAUSE_RUN"
        const val ACTION_RESUME_RUN = "io.github.mangi.eta.agent.runtime.RESUME_RUN"
        const val ACTION_STOP_RUN = "io.github.mangi.eta.agent.runtime.STOP_RUN"
        const val EXTRA_RUN_ID = "io.github.mangi.eta.agent.runtime.EXTRA_RUN_ID"
        const val ACTION_SUPPLEMENT_RUN = "io.github.mangi.eta.agent.runtime.SUPPLEMENT_RUN"
        const val EXTRA_SUPPLEMENT_TEXT = "io.github.mangi.eta.agent.runtime.EXTRA_SUPPLEMENT_TEXT"
        const val EXTRA_SUPPLEMENT_CONVERSATION_ID = "io.github.mangi.eta.agent.runtime.EXTRA_SUPPLEMENT_CONVERSATION_ID"
        /** 设置里切换「流体云常驻」后立即刷新空闲条目。 */
        const val ACTION_REFRESH_FLUID = "io.github.mangi.eta.agent.runtime.REFRESH_FLUID"
        const val EXTRA_MARK_READ_CONVERSATION_ID = "io.github.mangi.eta.agent.runtime.MARK_READ_CONVERSATION_ID"
        const val HIDE_DELAY_MS = 2_500L
        const val RESULT_REVIEW_DELAY_MS = 120_000L
        private const val RESULT_OPEN_REQUEST_CODE = 1108
        private const val WAKE_LOCK_TAG = "Eta:AgentRun"
        /** 启动准备的最长有效期；超时后不再阻止收尾（准备线程挂死时的兜底）。 */
        private const val PENDING_START_TTL_MS = 60_000L
        private const val RESULT_CARD_HEIGHT_RATIO = 0.5f
        private const val CAPSULE_WINDOW_WIDTH_DP = 272
        private const val CAPSULE_MICRO_WINDOW_WIDTH_DP = 290
        private const val CAPSULE_STAGE_WINDOW_WIDTH_DP = 324
        private const val CAPSULE_COLLAPSED_HEIGHT_DP = 68
        private const val CAPSULE_CONTROLS_HEIGHT_DP = 124
        private const val CAPSULE_STAGE_HEIGHT_DP = 524
        private const val CAPSULE_SUPPLEMENT_HEIGHT_DP = 260
        /** 注入点击只是一个点，目标控件常贴着胶囊边缘，判定范围向外多留一点。 */
        private const val CAPSULE_CLEARANCE_SLOP_DP = 8
        private const val FALLBACK_SCREEN_CORNER_DP = 28

        /** 贴边吸附容差（dp）：窗口左/右边距小于它就算贴到那条边。 */
        private const val CAPSULE_EDGE_SNAP_DP = 24

        /** 贴边小窗的尺寸（dp）：只留一个能看见、能点到的窄条。 */
        private const val CAPSULE_EDGE_MICRO_WIDTH_DP = 44
        private const val CAPSULE_EDGE_MICRO_HEIGHT_DP = 68

        /** 最近打开过的对话：内部最多记 5 条，面板上最多显示 3 条（多的折叠）。 */
        /** 胶囊允许贴到屏幕边缘（0 = 不留白），展开面板的留白另有处理。 */
        /** 「最新回复」栏最多列几条。 */
        /** 展开面板基础高度：顶栏 + 操作按钮。 */
        /** 每条会话占的高度（紧凑，但整行都能点）。 */
        /** 展开面板高度上限：约占屏幕 1/3，别把屏幕占满。 */
        /** 注入点击只是一个点，目标控件常贴着胶囊边缘，判定范围向外多留一点。 */
        const val MAX_ARCHIVED_USER_IMAGE_PREVIEWS = 4
    }

    private data class CompletedRunContext(
        val request: AgentRuntimeWire.RunRequest,
        val response: AgentModelClient.ModelResponse.Text,
    )

    private class RuntimeConfigUnavailableException : IllegalStateException()
}
