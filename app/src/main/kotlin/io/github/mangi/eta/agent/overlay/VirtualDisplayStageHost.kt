package io.github.mangi.eta.agent.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.view.Display
import android.view.Gravity
import android.view.RoundedCorner
import android.view.View
import android.view.WindowManager
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplaySnapshot
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.model.Settings
import io.github.mangi.eta.ui.app.AgentAppTheme
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 上游虚拟屏卡片（StageCard）的进程级宿主。
 *
 * 为什么自管 WindowManager（规格 §4 方案 a，而不是方案 b）：
 * - 本地 `agent/overlay/` 没有 `AgentOverlayCapsule` / `AgentOverlayContent`，`AgentRuntimeService`
 *   的悬浮胶囊已整体移除，复用它的骨架等于先把一套删掉的浮层重建出来；
 * - 灵屏浮窗 `VirtualScreenFloatWindow` 是 2000+ 行纯 View 自绘窗口，塞 Compose 卡片进去必须动
 *   它的尺寸、触摸与生命周期逻辑，违反「禁止修改现有灵屏行为」；
 * - 所以这里只做最小宿主：一个 `TYPE_APPLICATION_OVERLAY` + `FLAG_NOT_FOCUSABLE` 的窗口，
 *   负责把 [VirtualDisplayMicroLens] / [VirtualDisplayStageSection] / [VirtualDisplayMaterializeOverlay]
 *   挂到屏上，别的事一概不做。
 *
 * 生命周期：`EtaApp.onCreate()`（主进程）调 [init]，进程存活期间常驻；快照转 inactive 时自动收窗，
 * 并把虚拟屏资源交回 [VirtualDisplayController.release]。
 *
 * 异步纪律：本类是进程级单例，没有 Composable 作用域（禁 `rememberCoroutineScope`），也不能挂
 * 在 `AgentAppState.uiScope` 上——那个作用域随 Activity 销毁取消，屏还在跑时把它一起带走就没人
 * 回收虚拟屏了。因此持有自己的 `SupervisorJob` 作用域，[release] 时取消订阅。
 */
internal object VirtualDisplayStageHost : LifecycleOwner, SavedStateRegistryOwner {

    /** 收起态微缩镜尺寸（与卡片内 18x32.dp 对齐）。 */
    private const val LENS_WIDTH_DP = 18
    private const val LENS_HEIGHT_DP = 32

    /** 展开态画廊视窗宽度；高度交给内容（卡片内部固定 336.dp 画布 + 页脚）。 */
    private const val EXPANDED_WIDTH_DP = 220

    /** 浮层放在状态栏下方、屏幕右侧，避开顶部胶囊与手势条。 */
    private const val WINDOW_MARGIN_X_DP = 12
    private const val WINDOW_MARGIN_Y_DP = 96

    // 每次 init() 都重建一套：release() 会把上一套推到 DESTROYED，而 LifecycleRegistry
    // 不允许从 DESTROYED 再发 ON_CREATE（会抛 IllegalStateException），所以这里不能是只建一次的 val。
    private var lifecycleRegistry = LifecycleRegistry(this)
    private var savedStateRegistryController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    /** 进程级作用域：只承载快照订阅与破壁移交。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var appContext: Context? = null
    private var windowManager: WindowManager? = null
    private var windowView: ComposeView? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var snapshotJob: Job? = null

    private var lastSnapshot: VirtualDisplaySnapshot = VirtualDisplaySnapshot.Inactive
    private var overlayDeniedLogged = false

    /**
     * 展开态由宿主保存：它同时决定窗口尺寸与 [VirtualDisplayController.setStageExpanded]
     * 的出帧频率，两处必须同源，否则会出现「窗口很大但画面 3fps」的错位。
     */
    private val expandedState = mutableStateOf(false)
    val stageExpanded: Boolean get() = expandedState.value

    /** 进程启动时调用一次；重复调用无副作用。无浮层权限时静默退出，不弹窗打断用户。 */
    fun init(context: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { init(context) }
            return
        }
        if (appContext != null) return
        val app = context.applicationContext
        appContext = app
        windowManager = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        // ComposeView 需要 ViewTreeLifecycleOwner / ViewTreeSavedStateRegistryOwner，
        // 缺任何一个都会在 attach 阶段抛异常（本地 2026102702 已在 Application 级浮窗上踩过，
        // 当时整个进程闪退），所以这里自建等价的两个 owner，配方与 AgentRuntimeService 一致。
        // 每次 init 重建：release() 已把上一套推到 DESTROYED，重用会在 ON_CREATE 上抛
        // IllegalStateException；重建后「release → init」序列可正常再起。
        lifecycleRegistry = LifecycleRegistry(this)
        savedStateRegistryController = SavedStateRegistryController.create(this)
        savedStateRegistryController.performAttach()
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        snapshotJob = scope.launch {
            VirtualDisplayController.snapshots.collect { snapshot -> applySnapshot(snapshot) }
        }
        AndroidAgentLogger.info("VirtualDisplayStageHost initialized")
    }

    /** 收窗并交还虚拟屏；进程级终态，之后不再订阅快照。 */
    fun release() {
        snapshotJob?.cancel()
        snapshotJob = null
        removeWindow()
        expandedState.value = false
        VirtualDisplayController.setStageExpanded(false)
        appContext?.let { context -> VirtualDisplayController.release(context) }
        appContext = null
        windowParams = null
        if (lifecycleRegistry.currentState != Lifecycle.State.DESTROYED) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        }
        AndroidAgentLogger.info("VirtualDisplayStageHost released")
    }

    /** 微缩镜点击进入画廊视窗；同时把出帧频率抬到实时档。 */
    fun setExpanded(expanded: Boolean) {
        if (expandedState.value == expanded) return
        expandedState.value = expanded
        VirtualDisplayController.setStageExpanded(expanded)
        updateWindowLayout(lastSnapshot)
    }

    /** 破壁移交：把虚拟屏里的任务迁回物理主屏。会阻塞 260ms 等过渡动画，必须离开主线程。 */
    fun requestHandoff() {
        val context = appContext ?: return
        if (!lastSnapshot.active) return
        // 走 setExpanded(false) 而不是直接改 expandedState：这样「出帧频率降档」与「窗口尺寸回落」
        // 是同一次调用，不会留下「窗口已收回、预览仍在实时档」的错位。
        // 已经是收起态时 setExpanded 会提前 return，所以这里显式兜一次降档。
        if (stageExpanded) setExpanded(false) else VirtualDisplayController.setStageExpanded(false)
        scope.launch(Dispatchers.IO) {
            val moved = VirtualDisplayController.handoffToMainDisplay(context)
            AndroidAgentLogger.info("Virtual display handoff to main display: moved=$moved")
        }
    }

    private fun applySnapshot(snapshot: VirtualDisplaySnapshot) {
        val context = appContext ?: return
        val wasActive = lastSnapshot.active
        lastSnapshot = snapshot
        if (!snapshot.active) {
            // 规格 §4.2：失效时必须收起展开态，否则高频预览会一直挂着。
            expandedState.value = false
            VirtualDisplayController.setStageExpanded(false)
            removeWindow()
            if (wasActive) {
                // 会话结束（Agent 收工 / 用户结束 / 破壁移交完成）：把虚显、ImageReader 与
                // Root 桥真正还回去。只在 active→inactive 的跳变做一次，避免每次空快照都重入。
                AndroidAgentLogger.info("Virtual display inactive: releasing stage host resources")
                VirtualDisplayController.release(context)
            }
            return
        }
        if (!AndroidSettings.canDrawOverlays(context)) {
            if (!overlayDeniedLogged) {
                overlayDeniedLogged = true
                AndroidAgentLogger.warn("VirtualDisplayStageHost skipped: overlay permission not granted")
            }
            removeWindow()
            return
        }
        overlayDeniedLogged = false
        ensureWindow(context)
        updateWindowLayout(snapshot)
    }

    private fun ensureWindow(context: Context) {
        if (windowView != null) return
        val manager = windowManager ?: return
        val view = ComposeView(context).apply {
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            setViewTreeLifecycleOwner(this@VirtualDisplayStageHost)
            setViewTreeSavedStateRegistryOwner(this@VirtualDisplayStageHost)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val settings by SettingsDataStore.settingsFlow().collectAsState(initial = Settings())
                // 卡片的圆角、配色与文字样式全部取自 MiuixTheme，裸 ComposeView 会直接崩。
                AgentAppTheme(appearance = settings.appearance, applyInterfaceScale = false) {
                    StageHostContent()
                }
            }
        }
        val params = buildParams(context, lastSnapshot)
        try {
            manager.addView(view, params)
        } catch (exception: Exception) {
            AndroidAgentLogger.warn(
                "VirtualDisplayStageHost addView failed: type=${exception.safeLogType()}"
            )
            return
        }
        windowView = view
        windowParams = params
    }

    private fun updateWindowLayout(snapshot: VirtualDisplaySnapshot) {
        val context = appContext ?: return
        val view = windowView ?: return
        val manager = windowManager ?: return
        val current = windowParams ?: return
        val target = buildParams(context, snapshot)
        if (current.width == target.width &&
            current.height == target.height &&
            current.flags == target.flags
        ) {
            return
        }
        windowParams = target
        try {
            manager.updateViewLayout(view, target)
        } catch (exception: Exception) {
            AndroidAgentLogger.warn(
                "VirtualDisplayStageHost updateViewLayout failed: type=${exception.safeLogType()}"
            )
        }
    }

    private fun removeWindow() {
        val view = windowView ?: return
        val manager = windowManager
        windowView = null
        windowParams = null
        if (manager == null) return
        try {
            manager.removeView(view)
        } catch (exception: Exception) {
            AndroidAgentLogger.warn(
                "VirtualDisplayStageHost removeView failed: type=${exception.safeLogType()}"
            )
        }
    }

    private fun buildParams(
        context: Context,
        snapshot: VirtualDisplaySnapshot,
    ): WindowManager.LayoutParams {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).roundToInt()
        val materializing = snapshot.materializingToMain
        val expanded = expandedState.value && !materializing
        val width = when {
            materializing -> WindowManager.LayoutParams.MATCH_PARENT
            expanded -> dp(EXPANDED_WIDTH_DP)
            else -> dp(LENS_WIDTH_DP)
        }
        val height = when {
            materializing -> WindowManager.LayoutParams.MATCH_PARENT
            expanded -> WindowManager.LayoutParams.WRAP_CONTENT
            else -> dp(LENS_HEIGHT_DP)
        }
        val flags = if (materializing) {
            // 破壁过渡层只是 260ms 的全屏放大动画，输入必须穿透，不能吃掉用户手指。
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        }
        return WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(WINDOW_MARGIN_X_DP)
            y = dp(WINDOW_MARGIN_Y_DP)
        }
    }

    @Composable
    private fun StageHostContent() {
        val snapshot by VirtualDisplayController.snapshots.collectAsState()
        val accent = MiuixTheme.colorScheme.primary
        if (!snapshot.active) return
        if (snapshot.materializingToMain) {
            VirtualDisplayMaterializeOverlay(
                snapshot = snapshot,
                corners = screenCornerRadii(LocalContext.current),
            )
            return
        }
        if (stageExpanded) {
            VirtualDisplayStageSection(
                snapshot = snapshot,
                accent = accent,
                isPaused = false,
                onTakeOver = { VirtualDisplayController.setUserControlling(true) },
                onResumeAuto = { VirtualDisplayController.setUserControlling(false) },
                onFullscreen = { requestHandoff() },
                onTapCanvas = { x, y, longPress ->
                    VirtualDisplayController.dispatchUserTapOnCanvas(x, y, longPress)
                },
                onSwipeCanvas = { startX, startY, endX, endY, durationMs ->
                    VirtualDisplayController.dispatchUserSwipeOnCanvas(
                        startX,
                        startY,
                        endX,
                        endY,
                        durationMs,
                    )
                },
            )
            return
        }
        VirtualDisplayMicroLens(
            snapshot = snapshot,
            accent = accent,
            modifier = Modifier.clickable { setExpanded(true) },
        )
    }

    /**
     * 物理屏圆角半径（像素），给破壁过渡层用。
     *
     * Display 只按圆弧上报一个半径，四角在主流机型上一致；取不到时按 24dp 兜底，
     * 宁可用略小的圆角，也不要让过渡层在角上露出直角。
     */
    private fun screenCornerRadii(context: Context): ScreenCornerRadii {
        val display = context.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
        val reported = display?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0
        val fallback = (24 * context.resources.displayMetrics.density).roundToInt()
        val radius = (if (reported > 0) reported else fallback).toFloat()
        return ScreenCornerRadii(
            topLeft = radius,
            topRight = radius,
            bottomRight = radius,
            bottomLeft = radius,
        )
    }
}
