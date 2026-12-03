package io.github.mangi.eta.agent.overlay

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.itos.coui.effect.LocalCouiContourGlowEnabled
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplaySnapshot
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.repository.AppearanceSettingsRepository
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.app.AgentAppTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled

/**
 * 上游 mariusarva/Eta 的浮窗栈宿主：边缘光窗口 + 状态胶囊窗口 + 任务结果卡片窗口。
 * 从上游 AgentRuntimeService 的窗口承载段整套移植；本地运行时服务只提供 [Delegate]，
 * 不再依赖上游的 RuntimeRunRegistry / GuiControlCoordinator。
 */
internal interface AgentCapsuleDelegate {
    /** 胶囊按钮作用的运行；本地并发模型下取最旧一个活跃 run。 */
    fun controlRunId(): String?

    fun onPause(runId: String?)

    fun onResume()

    fun onStop(runId: String?)

    fun onSupplement(text: String)

    fun onOpenEta()

    /** 结果卡片关闭（完成/返回/超时）。 */
    fun onResultDismissed()

    fun hasActiveRuns(): Boolean

    /** Eta 聊天页是否在前台：前台且虚拟屏未激活时不叠加浮窗，避免遮住对话流。 */
    fun etaUiInForeground(): Boolean
}

internal object AgentCapsuleWindowHost {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var owner: Any? = null
    private var delegate: AgentCapsuleDelegate? = null
    private var windowManager: WindowManager? = null

    private var glowView: ComposeView? = null
    private var capsuleView: ComposeView? = null
    private var resultCardView: ComposeView? = null
    private var glowParams: WindowManager.LayoutParams? = null
    private var capsuleParams: WindowManager.LayoutParams? = null
    private var resultCardParams: WindowManager.LayoutParams? = null
    private var resultCardBack: Pair<OnBackInvokedDispatcher, OnBackInvokedCallback>? = null

    /** 窗口只投影当前状态；由运行时服务在主线程推送。 */
    private val state = mutableStateOf(AgentOverlayState.Initial)
    private val virtualDisplayState = mutableStateOf(VirtualDisplaySnapshot.Inactive)
    private val capsuleExpanded = mutableStateOf(false)
    private val capsuleSupplementFocusable = mutableStateOf(false)

    /** 仅当 Agent 正在驱动物理主屏（前台 GUI 工具执行中）时为 true：边缘光只跟随主屏操作，普通回复不亮。 */
    private val mainScreenOperating = mutableStateOf(false)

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

    private var snapshotsStarted = false

    /** 上游同款常亮三件套：屏幕常亮唤醒锁，只在胶囊挂屏且设置开启时持有。 */
    private var screenWakeLock: android.os.PowerManager.WakeLock? = null
    private var keepScreenOnEnabled = false

    private fun lifecycleOwner(): LifecycleOwner = owner as LifecycleOwner

    private fun savedStateOwner(): SavedStateRegistryOwner = owner as SavedStateRegistryOwner

    private fun hostContext(): Context = owner as Context

    private fun startSnapshotCollection() {
        if (snapshotsStarted) return
        snapshotsStarted = true
        scope.launch {
            io.github.mangi.eta.data.repository.AppearanceSettingsRepository.settingsFlow().collect { }
        }
        scope.launch {
            io.github.mangi.eta.data.datastore.SettingsDataStore.settingsFlow().collect { settings ->
                keepScreenOnEnabled = settings.virtualScreenKeepScreenOn
                updateKeepScreenOn()
            }
        }
        scope.launch {
            VirtualDisplayController.snapshots.collect { snapshot ->
                val wasActive = virtualDisplayState.value.active
                virtualDisplayState.value = snapshot
                if (wasActive != snapshot.active) {
                    if (!snapshot.active) VirtualDisplayController.setStageExpanded(false)
                    updateCapsuleWindowBounds()
                    syncAmbientVisibility()
                }
            }
        }
    }

    /** 运行开始或状态推进时调用：保证胶囊与边缘光随状态出现/消失。 */
    fun onRunStateChanged(owner: Any, delegate: AgentCapsuleDelegate, next: AgentOverlayState) {
        this.owner = owner
        this.delegate = delegate
        startSnapshotCollection()
        AgentOverlayClearance.attach(clearanceHost)
        state.value = next
        syncAmbientVisibility()
    }

    /** 主屏 GUI 工具开始/结束：由运行时服务在主线程推送，驱动边缘光显隐。 */
    fun setMainScreenOperating(active: Boolean) {
        if (mainScreenOperating.value == active) return
        mainScreenOperating.value = active
    }

    /** 旧灵屏浮窗让位判断：运行时胶囊栈在管任务时不再叠加旧窗口。 */
    fun suppressesLegacyFloatWindow(): Boolean = delegate?.hasActiveRuns() == true

    /** 胶囊窗口当前是否挂在屏上（Eta 前台让位期间为 false）：通知横幅据此让位，避免双胶囊。 */
    fun isPresenting(): Boolean = capsuleView != null

    /** 胶囊拖动：把头部手势增量落到窗口坐标；首次拖动从居中重力切到绝对坐标。 */
    fun onCapsuleDragBy(dx: Float, dy: Float) {
        val capsule = capsuleView ?: return
        val lp = capsuleParams ?: return
        val wm = windowManager ?: return
        val metrics = hostContext().resources.displayMetrics
        if ((lp.gravity and Gravity.HORIZONTAL_GRAVITY_MASK) == Gravity.CENTER_HORIZONTAL) {
            lp.gravity = Gravity.TOP or Gravity.START
            lp.x = (metrics.widthPixels - lp.width) / 2
        }
        val topInset = statusBarHeightPx()
        lp.x = (lp.x + dx.toInt()).coerceIn(0, (metrics.widthPixels - lp.width).coerceAtLeast(0))
        lp.y = (lp.y + dy.toInt()).coerceIn(topInset, (metrics.heightPixels - lp.height).coerceAtLeast(topInset))
        runCatching { wm.updateViewLayout(capsule, lp) }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_capsule_drag_failed") {
                "Agent runtime capsule drag update failed: type=${throwable.safeLogType()}"
            }
        }
    }

    /**
     * Eta 前后台切换即时响应（上游 onEtaUiVisibilityChanged）：让位/恢复胶囊与边缘光。
     */
    fun onEtaUiVisibilityChanged() {
        mainHandler.post { syncAmbientVisibility() }
    }

    private fun updateKeepScreenOn() {
        val enabled = keepScreenOnEnabled && capsuleView != null
        setKeepScreenOn(enabled)
    }

    @Suppress("DEPRECATION")
    private fun setKeepScreenOn(enabled: Boolean) {
        capsuleView?.keepScreenOn = enabled
        if (enabled) {
            if (screenWakeLock == null) {
                val powerManager = hostContext().getSystemService(android.content.Context.POWER_SERVICE)
                    as? android.os.PowerManager
                screenWakeLock = powerManager?.newWakeLock(
                    android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
                    "Eta:AgentCapsuleScreen",
                )?.apply { setReferenceCounted(false) }
            }
            val wakeLock = screenWakeLock
            if (wakeLock != null && !wakeLock.isHeld) {
                runCatching { wakeLock.acquire() }
            }
        } else {
            screenWakeLock?.let { wakeLock ->
                if (wakeLock.isHeld) runCatching { wakeLock.release() }
            }
        }
    }

    private fun suppressed(): Boolean =
        AgentOverlayVisibilityPolicy.shouldSuppressOverlayInEtaUi(
            handoffSource = null,
            etaUiInForeground = delegate?.etaUiInForeground() == true,
            virtualDisplayActive = virtualDisplayState.value.active,
        )

    private fun syncAmbientVisibility() {
        if (resultCardView != null) return
        // 老大口径：非虚拟屏调用不挂胶囊浮窗栈，运行状态只走通知；虚拟屏激活时才出现胶囊。
        if (suppressed() || delegate?.hasActiveRuns() != true || !virtualDisplayState.value.active) {
            removeAmbientWindows()
        } else {
            ensureOverlayVisible()
        }
    }

    /**
     * 任务终态：撤掉胶囊和边缘光，改显半屏结果卡片；无交互时由卡片自身延时退场并回调关闭。
     */
    fun showResultCard(
        owner: Any,
        delegate: AgentCapsuleDelegate,
        finalState: AgentOverlayState,
        hasVirtualDisplayApp: Boolean,
        onOpenVirtualApp: (() -> Unit)?,
    ) {
        this.owner = owner
        this.delegate = delegate
        startSnapshotCollection()
        state.value = finalState
        capsuleExpanded.value = false
        removeAmbientWindows()
        if (windowManager == null && (AgentAccessibilityService.current() != null || Settings.canDrawOverlays(hostContext()))) {
            windowManager = overlayContext().getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        }
        val wm = windowManager ?: return
        if (resultCardView != null) return
        val card = createOverlayComposeView {
            AgentResultCard(
                state = state.value,
                onClose = {
                    val d = delegate
                    removeResultCard()
                    d.onResultDismissed()
                },
                onOpenEta = {
                    delegate.onOpenEta()
                    removeResultCard()
                    delegate.onResultDismissed()
                },
                hasVirtualDisplayApp = hasVirtualDisplayApp,
                onOpenVirtualApp = onOpenVirtualApp?.let { action ->
                    {
                        action()
                        removeResultCard()
                        delegate.onResultDismissed()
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

    /** 服务销毁/全部会话结束时调用：撤掉全部浮窗并停掉内部协程任务。 */
    fun removeAll() {
        mainHandler.removeCallbacks(restoreCapsule)
        capsuleYielded.value = false
        AgentOverlayClearance.detach(clearanceHost)
        unregisterResultCardBack()
        val wm = windowManager
        resultCardView?.let { view -> runCatching { wm?.removeView(view) } }
        capsuleView?.let { view -> runCatching { wm?.removeView(view) } }
        glowView?.let { view -> runCatching { wm?.removeView(view) } }
        resultCardView = null
        capsuleView = null
        glowView = null
        resultCardParams = null
        capsuleParams = null
        glowParams = null
        windowManager = null
        state.value = AgentOverlayState.Initial
        virtualDisplayState.value = VirtualDisplaySnapshot.Inactive
        mainScreenOperating.value = false
        keepScreenOnEnabled = false
        setKeepScreenOn(false)
        delegate = null
        owner = null
    }

    // ── 胶囊与边缘光窗口（上游 showOverlay 原样移植） ──────────────────────────

    private fun ensureOverlayVisible() {
        showOverlay()
    }

    private fun showOverlay() {
        if (capsuleView != null) return
        // TYPE_ACCESSIBILITY_OVERLAY 免 SYSTEM_ALERT_WINDOW 权限；仅回退态（无障碍未启用）才需检查
        if (AgentAccessibilityService.current() == null && !Settings.canDrawOverlays(hostContext())) return
        val wm = overlayContext().getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        windowManager = wm

        // ── 氛围光窗口：全屏触摸穿透，彩虹光圈（后台虚拟屏运行时隐藏流光，仅承载全屏破壁动画） ──
        val glow = createOverlayComposeView {
            // 边缘光只跟随主屏操作：普通回复/思考不亮；后台虚拟屏运行时上游口径本就隐藏流光。
            if (mainScreenOperating.value && !virtualDisplayState.value.active) {
                AgentOverlayGlow(
                    state = state.value,
                    corners = screenCornerRadii(),
                    virtualDisplay = virtualDisplayState.value,
                )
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

        // ── 状态胶囊窗口：状态栏下方居中，收起时一句状态（含微缩镜），点击展开控制与画廊视窗 ──
        val capsule = createOverlayComposeView {
            val controlRunId = delegate?.controlRunId()
            AgentOverlayCapsule(
                state = state.value,
                expanded = capsuleExpanded.value,
                yielded = capsuleYielded.value,
                onToggleExpanded = ::toggleCapsule,
                onCollapsedSettled = ::onCapsuleCollapsedSettled,
                onPause = {
                    VirtualDisplayController.setUserControlling(false)
                    delegate?.onPause(controlRunId)
                },
                onResume = {
                    VirtualDisplayController.setUserControlling(false)
                    delegate?.onResume()
                },
                onStop = { delegate?.onStop(controlRunId) },
                onSupplementModeChange = ::setCapsuleInputMode,
                onSupplement = { delegate?.onSupplement(it) },
                virtualDisplay = virtualDisplayState.value,
                onTakeOverVirtualDisplay = {
                    VirtualDisplayController.setUserControlling(true)
                    delegate?.onPause(controlRunId)
                },
                onResumeVirtualDisplay = {
                    VirtualDisplayController.setUserControlling(false)
                    delegate?.onResume()
                },
                onFullscreenVirtualDisplay = ::requestFullscreenVirtualDisplay,
                onTapVirtualCanvas = { nx, ny, longPress ->
                    VirtualDisplayController.dispatchUserTapOnCanvas(nx, ny, longPress)
                },
                onSwipeVirtualCanvas = { sx, sy, ex, ey, durationMs ->
                    VirtualDisplayController.dispatchUserSwipeOnCanvas(sx, sy, ex, ey, durationMs)
                },
                onDragBy = ::onCapsuleDragBy,
            )
        }
        val capsuleLp = capsuleLayoutParams()
        runCatching { wm.addView(capsule, capsuleLp) }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_capsule_add_view_failed") {
                "Agent runtime capsule addView failed: type=${throwable.safeLogType()}"
            }
            return
        }
        capsuleView = capsule
        capsuleParams = capsuleLp
        updateKeepScreenOn()
    }

    /**
     * 让路时同步切换触摸穿透：标志位立刻生效保证手势不被截走，视觉过渡交给胶囊内的动画。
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
        val capsule = capsuleView ?: return
        val vdActive = virtualDisplayState.value.active
        val focusable = capsuleSupplementFocusable.value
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
        setCapsuleWindowSize(capsule, widthDp, heightDp)
    }

    private fun setCapsuleWindowSize(capsule: View, widthDp: Int, heightDp: Int) {
        val wm = windowManager ?: return
        val lp = capsuleParams ?: return
        val width = dpToPx(widthDp)
        val height = dpToPx(heightDp)
        if (lp.width == width && lp.height == height) return
        lp.width = width
        lp.height = height
        runCatching { wm.updateViewLayout(capsule, lp) }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_capsule_resize_failed") {
                "Agent runtime capsule resize failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun requestFullscreenVirtualDisplay() {
        capsuleExpanded.value = false
        VirtualDisplayController.setStageExpanded(false)
        Thread {
            runCatching { VirtualDisplayController.handoffToMainDisplay(hostContext()) }
                .onFailure { throwable ->
                    AndroidAgentLogger.warnThrottled("runtime_vd_fullscreen_failed") {
                        "Agent runtime vd fullscreen handoff failed: type=${throwable.safeLogType()}"
                    }
                }
        }.apply { isDaemon = true }.start()
    }

    private fun removeAmbientWindows() {
        mainHandler.removeCallbacks(restoreCapsule)
        capsuleYielded.value = false
        capsuleView?.let { view -> runCatching { windowManager?.removeView(view) } }
        glowView?.let { view -> runCatching { windowManager?.removeView(view) } }
        capsuleView = null
        glowView = null
        capsuleParams = null
        glowParams = null
        setKeepScreenOn(false)
        if (resultCardView == null && delegate?.hasActiveRuns() != true) {
            windowManager = null
        }
    }

    private fun removeResultCard() {
        unregisterResultCardBack()
        resultCardView?.let { view -> runCatching { windowManager?.removeView(view) } }
        resultCardView = null
        resultCardParams = null
        if (delegate?.hasActiveRuns() != true) removeAll()
    }

    /**
     * 结果卡片是任务结束后的停留界面，系统返回应先关闭它，而不是退回底下的应用。
     */
    private fun registerResultCardBack(view: View) {
        unregisterResultCardBack()
        val dispatcher = view.findOnBackInvokedDispatcher() ?: return
        val callback = OnBackInvokedCallback { delegate?.onResultDismissed() }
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
            setViewTreeLifecycleOwner(lifecycleOwner())
            setViewTreeSavedStateRegistryOwner(savedStateOwner())
            setContent {
                val appearance by AppearanceSettingsRepository.settingsFlow()
                    .collectAsState(initial = io.github.mangi.eta.data.model.AppearanceSettings())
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
     */
    private fun capsuleLayoutParams(): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            dpToPx(if (virtualDisplayState.value.active) CAPSULE_MICRO_WINDOW_WIDTH_DP else CAPSULE_WINDOW_WIDTH_DP),
            dpToPx(CAPSULE_COLLAPSED_HEIGHT_DP),
            overlayType(),
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // 贴在状态栏下方居中：远离多数应用的主要点击区，也和系统胶囊、流体云的位置习惯一致。
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = statusBarHeightPx()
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
            PixelFormat.TRANSLUCENT,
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
        if (AgentAccessibilityService.current() != null) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }

    private fun overlayContext(): Context =
        AgentAccessibilityService.current() ?: hostContext()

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
            PixelFormat.TRANSLUCENT,
        ).apply {
            // 全屏覆盖（含状态栏/导航栏），触摸穿透不拦截页面操作
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            // 非应用窗口默认按系统栏与挖孔收缩窗口框，光带画出的圆角就会整体下移，和物理屏幕角错位。
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    /**
     * 屏幕四角的物理圆角半径。部分 ROM 不上报时用 0，兜底按常见大圆角机型估一个保守值。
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
        val capsule = capsuleView ?: return
        updateCapsuleWindowBounds()
        val wm = windowManager ?: return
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
        (hostContext().resources.displayMetrics.heightPixels * RESULT_CARD_HEIGHT_RATIO).toInt()

    private fun dpToPx(dp: Int): Int =
        (dp * hostContext().resources.displayMetrics.density).toInt()

    /** 「回到 Eta」：打开会话（上游 openEtaFromResult 的本地等价实现）。 */
    fun openEtaConversation(context: Context, conversationId: String?) {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (!conversationId.isNullOrBlank()) {
            intent.action = MainActivity.ACTION_OPEN_CONVERSATION_ID
            intent.putExtra(MainActivity.EXTRA_CONVERSATION_ID, conversationId)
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
        runCatching {
            PendingIntent.getActivity(
                context, RESULT_OPEN_REQUEST_CODE, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ).send(context, 0, null, null, null, null, options.toBundle())
        }.onFailure { throwable ->
            AndroidAgentLogger.warn("Agent runtime result open failed: type=${throwable.safeLogType()}")
        }
    }

    private const val RESULT_OPEN_REQUEST_CODE = 1108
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
    private const val RESULT_CARD_HEIGHT_RATIO = 0.5f
}
