package io.github.mangi.eta.agent.runtime

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.overlay.AgentOverlayStatus
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.ui.MainActivity
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/** 只在用户任务存活期间持有前台执行生命周期；进程被系统停止后不重放任务。 */
internal class AgentExecutionService : Service() {
    private val stopQueue = ExecutionStopQueue { failure ->
        AndroidAgentLogger.warn("Execution task stop failed: type=${failure.safeLogType()}")
    }

    /**
     * 暂停/继续的投递线程。
     *
     * 必须离开主线程：onStartCommand 跑在主线程，而 AgentRuntimeClient 底层的
     * AgentRuntimeConnection.acquire 有主线程断言，直接调用会抛 IllegalStateException
     * 并被 withRuntimeMessenger 静默吞掉 —— 暂停指令根本没送到运行进程，
     * 表现为「点了暂停但运行没停」（随后运行跑完，看起来像被中断）。
     */
    private val pauseDispatch = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "eta-execution-pause").apply { isDaemon = true }
    }
    private val owner = ownerSequence.incrementAndGet()
    private var foregroundActive = false
    @Volatile private var startRejected = false

    /**
     * 通知里的 PendingIntent 缓存。
     *
     * 每次状态刷新都重新 `Intent(...)` + `PendingIntent.getService` 会多一遍 Intent 序列化分配；
     * 2026-11-22 的崩溃栈点正落在 `PendingIntent.getService → Intent.prepareToLeaveProcess`。
     * 这里只在「动作变了」时重建，`stop` 动作恒定只建一次。
     */
    private var stopPendingIntent: PendingIntent? = null
    private var openPendingIntent: PendingIntent? = null
    private var openPendingAction: String? = null

    /** 暂停/继续按钮的缓存：文案（暂停/继续）与目标 runId 任一变化就重建。 */
    private var pausePendingIntent: PendingIntent? = null
    private var pausePendingKey: String? = null

    /** 大图标只画一次：状态每次变化都重建通知，重绘位图是纯浪费。 */
    private var cachedLargeIcon: Icon? = null

    /**
     * 系统「锁屏显示敏感内容」默认允许，VISIBILITY_PRIVATE 只在用户主动关闭时才生效；
     * 任务原文可能很私密，因此息屏或锁定期间主动改发脱敏内容。
     * 息屏时键盘锁可能延迟上锁，故 SCREEN_OFF 即视为锁定，直到 USER_PRESENT 或亮屏且未上锁。
     */
    private var lockScreenRedacted = false
    private val lockStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> updateLockScreenRedaction(true)
                Intent.ACTION_USER_PRESENT -> updateLockScreenRedaction(false)
                Intent.ACTION_SCREEN_ON -> updateLockScreenRedaction(isKeyguardLocked())
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        leases.attachOwner(owner)
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.execution_channel), NotificationManager.IMPORTANCE_LOW),
        )
        lockScreenRedacted = !getSystemService(PowerManager::class.java).isInteractive || isKeyguardLocked()
        // 只关心本机息屏/解锁事件：非导出注册，避免被其它应用伪造广播触发展开任务原文。
        ContextCompat.registerReceiver(
            this,
            lockStateReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ensureForeground()
    }

    private fun isKeyguardLocked(): Boolean = getSystemService(KeyguardManager::class.java).isKeyguardLocked

    /** 锁屏脱敏态变化时立即重发通知：解锁后要马上换回含任务原文的卡片。 */
    private fun updateLockScreenRedaction(redacted: Boolean) {
        if (lockScreenRedacted == redacted) return
        lockScreenRedacted = redacted
        if (foregroundActive) refreshNotification()
    }

    private fun ensureForeground() {
        if (foregroundActive || startRejected) return
        leases.attachOwner(owner)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification())
            }
            foregroundActive = true
        } catch (failure: Throwable) {
            // 捕获 Throwable 而非仅 RuntimeException：OOM（OutOfMemoryError）在通知构建/
            // startForeground 时也会抛，若只捕 RuntimeException 会让前台执行服务直接崩溃。
            // 降级为拒绝启动前台，并收回本次已登记的任务，避免半启动状态泄漏。
            // ThreadDeath（线程 stop 信号）不可恢复，必须重新抛出交给 VM 处理。
            if (failure is ThreadDeath) throw failure
            startRejected = true
            AndroidAgentLogger.warn("Execution service foreground failed: type=${failure.safeLogType()}")
            stopTasks(startFailed = true)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopTasks()
        } else if (intent?.action == ACTION_TOGGLE_PAUSE) {
            val targetRunId = intent.getStringExtra(EXTRA_TOGGLE_RUN_ID).orEmpty()
            val pausedNow = runPaused
            if (targetRunId.isNotBlank()) {
                pauseDispatch.execute {
                    runCatching {
                        val client = AgentRuntimeClient(this, AndroidAgentLogger)
                        if (pausedNow) client.resumeRun(targetRunId) else client.pauseRun(targetRunId)
                    }.onFailure { throwable ->
                        AndroidAgentLogger.warn(
                            "Execution pause dispatch failed: type=${throwable.safeLogType()}",
                        )
                    }
                }
                // 乐观翻转本地暂停态再刷新：真正状态会由 RuntimeService 回写，
                // 但这里先翻一次，避免点完按钮后通知还停在旧文案上（看起来像点了没反应）。
                runPaused = !pausedNow
                pausePendingIntent = null
                pausePendingKey = null
            }
            refreshNotification()
        } else {
            ensureForeground()
            refreshNotification()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (instance === this) instance = null
        runCatching { unregisterReceiver(lockStateReceiver) }
        runCatching { pauseDispatch.shutdownNow() }
        // 销毁时同样收回本服务拥有的任务。回收在独立有界工作线程上完成，不阻塞 Main。
        stopQueue.close(leases.drainOwner(owner))
        super.onDestroy()
    }

    private fun stopTasks(startFailed: Boolean = false) {
        val callbacks = leases.drain(startFailed)
        stopQueue.submit(callbacks) {
            mainHandler.post { if (instance === this) refreshNotification() }
        }
    }

    private fun refreshNotification() {
        if (leases.closeOwnerIfIdle(owner)) {
            foregroundActive = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            try {
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
            } catch (failure: Throwable) {
                // 堆接近上限时连通知都构建不出来（11-22 栈点就在 notification() 里）。
                // 这一次刷新降级跳过，让 run 继续跑并把真实错误留给 run 级日志，
                // 而不是把主线程打死、连失败现场都留不下。ThreadDeath 必须原样抛出。
                if (failure is ThreadDeath) throw failure
                AndroidAgentLogger.warnThrottled("execution_notification_refresh_failed") {
                    "Execution notification refresh failed: type=${failure.safeLogType()}"
                }
            }
        }
    }

    /**
     * 打开入口的 PendingIntent：只在目标动作变化时重建。
     *
     * 这个 Intent 里**不放任何 extras**：需要让界面知道上下文时只传 id 或文件路径，
     * 由接收方从存储读（大 payload 走 Intent/Bundle 会在序列化时再复制一份，
     * 正是 11-22 崩在 `Intent.prepareToLeaveProcess` 的那类开销）。
     */
    private fun openPendingIntent(linuxBusy: Boolean): PendingIntent? {
        val action = if (linuxBusy) MainActivity.ACTION_OPEN_LINUX_ENVIRONMENT else null
        openPendingIntent?.let { cached -> if (openPendingAction == action) return cached }
        val intent = Intent(this, MainActivity::class.java).setAction(action)
        val created = try {
            PendingIntent.getActivity(
                this, if (action == null) 0 else 2, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        } catch (failure: RuntimeException) {
            AndroidAgentLogger.warnThrottled("execution_pending_intent_open_failed") {
                "Execution notification open PendingIntent failed: type=${failure.safeLogType()}"
            }
            null
        }
        openPendingIntent = created
        openPendingAction = action
        return created
    }

    /** 后台命令专用的「直达终端」入口：只在只剩后台命令时使用。 */
    private fun terminalPendingIntent(): PendingIntent? = try {
        PendingIntent.getActivity(
            this,
            4,
            Intent(this, MainActivity::class.java)
                .setAction(MainActivity.ACTION_OPEN_TERMINAL)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    } catch (failure: RuntimeException) {
        AndroidAgentLogger.warnThrottled("execution_pending_intent_terminal_failed") {
            "Execution notification terminal PendingIntent failed: type=${failure.safeLogType()}"
        }
        null
    }

    /** 停止动作恒定，只建一次；分配失败时下一次刷新重试。 */
    private fun stopPendingIntent(): PendingIntent? {
        stopPendingIntent?.let { return it }
        val created = try {
            PendingIntent.getService(
                this, 1, Intent(this, AgentExecutionService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        } catch (failure: RuntimeException) {
            AndroidAgentLogger.warnThrottled("execution_pending_intent_stop_failed") {
                "Execution notification stop PendingIntent failed: type=${failure.safeLogType()}"
            }
            null
        }
        stopPendingIntent = created
        return created
    }

    /**
     * 暂停/继续动作：与 App 内运行键同一套控制通道（MSG_PAUSE / MSG_RESUME）。
     *
     * 文案与目标 runId 一起进 key：暂停态翻转后必须重建，否则按钮会一直停在「暂停」，
     * 看起来像点了没生效。
     */
    private fun pausePendingIntent(runId: String): PendingIntent? {
        val label = if (runPaused) "继续" else "暂停"
        val key = "$runId|$label"
        pausePendingIntent?.let { cached -> if (pausePendingKey == key) return cached }
        val created = try {
            PendingIntent.getService(
                this, 3,
                Intent(this, AgentExecutionService::class.java)
                    .setAction(ACTION_TOGGLE_PAUSE)
                    .putExtra(EXTRA_TOGGLE_RUN_ID, runId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        } catch (failure: RuntimeException) {
            AndroidAgentLogger.warnThrottled("execution_pending_intent_pause_failed") {
                "Execution notification pause PendingIntent failed: type=${failure.safeLogType()}"
            }
            null
        }
        pausePendingIntent = created
        pausePendingKey = key
        return created
    }

    /**
     * 「插入」：拉起轻量输入弹层，提交后走 supplement 通道。
     *
     * 本地 supplement 通道按**对话**投递（AgentRuntimeService.EXTRA_SUPPLEMENT_CONVERSATION_ID），
     * 不是按 runId：漏了这个 extra，弹层提交时找不到目标会话，表现为「插入完什么都没发生」。
     * 与上游同名按钮语义一致，只是键名随本地通道。
     */
    private fun insertPendingIntent(runId: String?, conversationKey: String?): PendingIntent? = try {
        PendingIntent.getActivity(
            this, 4,
            Intent(this, SupplementActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .apply {
                    if (!conversationKey.isNullOrBlank()) {
                        putExtra(AgentRuntimeService.EXTRA_SUPPLEMENT_CONVERSATION_ID, conversationKey)
                    }
                    // runId 是精确目标：并发时按它投递，不会插进另一条会话。
                    if (!runId.isNullOrBlank()) {
                        putExtra(AgentRuntimeService.EXTRA_RUN_ID, runId)
                    }
                }
                .putExtra(SupplementActivity.EXTRA_TITLE, getString(R.string.execution_title)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    } catch (failure: RuntimeException) {
        AndroidAgentLogger.warnThrottled("execution_pending_intent_insert_failed") {
            "Execution notification insert PendingIntent failed: type=${failure.safeLogType()}"
        }
        null
    }

    private fun notification(): Notification {
        val status = runStatus
        // 正在装 Linux 工具时，点击通知直接落到 Linux 工具环境页，而不是停在首页。
        val open = openPendingIntent(linuxBusy = io.github.mangi.eta.agent.terminal.LinuxInstallRunner.busy)
        val stop = stopPendingIntent()
        val taskCount = if (activeRunCount > 0) activeRunCount else leases.count()
        // 只剩后台命令时把「在跑什么」写清楚并让点按直达终端：否则用户只看到一条泛化计数，
        // 既不知道是哪条命令，也不方便停下来（Root 失效时这条通知还会清不掉）。
        val backgroundOnly = status == null && backgroundCommandLabels.isNotEmpty()
        val content = executionContent(status, taskCount)
        val tap = if (backgroundOnly) terminalPendingIntent() ?: open else open

        // 提升态走标准模板，不设置 Style：标题写任务、正文写当前动作、胶囊写状态。
        // 只有标题的卡片在 AOSP 模板 ROM 上会让图标压住按钮，因此正文永不为空。
        val publicBuilder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(0xFF4285F4.toInt())
            .setContentTitle(content.publicTitle)
            .setContentText(content.publicText)
            .setOngoing(true)
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(0xFF4285F4.toInt())
            .setContentTitle(if (lockScreenRedacted) content.publicTitle else content.title)
            .setContentText(if (lockScreenRedacted) content.publicText else content.text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        tap?.let { builder.setContentIntent(it) }

        // Android 通知最多渲染 3 个 action，超出的直接不显示。
        // 有 run 时三个位置分给 暂停/继续、插入、停止；「打开」交给 contentIntent。
        if (backgroundOnly) {
            tap?.let { view ->
                builder.addAction(0, getString(R.string.execution_action_open_terminal), view)
            }
        }
        val runId = primaryRunId
        if (runId != null) {
            pausePendingIntent(runId)?.let { pause ->
                builder.addAction(0, if (runPaused) "继续" else "暂停", pause)
            }
            insertPendingIntent(runId, primaryConversationKey)?.let { insert ->
                builder.addAction(0, "插入", insert)
            }
        }
        stop?.let { stopIntent ->
            builder.addAction(0, getString(R.string.execution_stop), stopIntent)
        }
        // Agent run 期间把运行总卡片提升为 Live Update：状态栏胶囊、锁屏与流体云都读这张卡。
        // 要不要提升由 [SystemLiveUpdatePolicy] 按「这次是普通消息还是虚拟屏消息」判定：
        // 只有普通消息才顶到灵动岛；有虚拟屏在跑时进度已由自绘胶囊的微缩镜表达。
        val promoteToLiveUpdate = SystemLiveUpdatePolicy.allowsPromotion(
            virtualDisplayActive = io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayController
                .snapshots.value.active,
            activeRunCount = activeRunCount,
        )
        val chipText = content.chipText
        if (promoteToLiveUpdate && chipText != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            if (FluidNotificationPolicy.allowsFluid()) {
                // 标准模板 + 短状态文本即可申请提升，空 BigTextStyle 不再需要（它会把卡片
                // 变成纯文本模板，在 AOSP 系 ROM 上与图标/按钮布局冲突）。
                builder.setShortCriticalText(chipText).setRequestPromotedOngoing(true)
                // 大图标是部分 ROM 选择「图标+标题+正文+action 行」模板的依据，
                // 缺了它卡片退化成紧凑单行，ROM 不渲染 action 行。
                launcherLargeIcon()?.let(builder::setLargeIcon)
            }
        }
        // publicVersion 只放脱敏内容：锁屏上不出现任务原文，也不带暂停/停止按钮。
        return builder.setPublicVersion(publicBuilder.build()).build()
    }

    /**
     * 通知展示内容：标题写任务、正文写当前动作。
     *
     * 只剩后台命令时正文改写成命令摘要（通用复数文案不适合「在跑什么」），
     * 锁屏用的 publicText 保持通用文案，不泄露命令内容。
     */
    private fun executionContent(
        status: AgentOverlayStatus?,
        taskCount: Int,
    ): ExecutionNotificationContent {
        val base = ExecutionNotificationContent.of(resources, status, taskCount, currentTaskTitle)
        if (status != null || backgroundCommandLabels.isEmpty()) return base
        val count = backgroundCommandLabels.size
        val summary = resources.getQuantityString(R.plurals.execution_background_summary, count, count)
        return base.copy(
            text = summary + " · " + backgroundCommandLabels.take(2).joinToString("、"),
            publicText = summary,
        )
    }

    /**
     * 通知大图标：把自适应图标前景按桌面视口构图铺满一张位图（与上游同实现）。
     *
     * 不能直接 `setLargeIcon(foreground)`：AdaptiveIcon 前景画布 108dp，中间 72dp 才是桌面视口，
     * 直接塞进去会被系统裁掉一圈。这里按「画布外扩 1/4 边距」重绘，与桌面图标构图一致。
     */
    private fun launcherLargeIcon(): Icon? {
        if (!ExecutionNotificationPolicy.isLargeIconEnabled()) return null
        cachedLargeIcon?.let { return it }
        val foreground = getDrawable(R.drawable.ic_launcher_foreground) ?: return null
        val sizePx = (resources.displayMetrics.density * LARGE_ICON_DP).roundToInt().coerceIn(96, 192)
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val inset = sizePx / 4
        foreground.setBounds(-inset, -inset, sizePx + inset, sizePx + inset)
        foreground.draw(canvas)
        return Icon.createWithBitmap(bitmap).also { cachedLargeIcon = it }
    }

    companion object {
        private const val CHANNEL = "eta_execution"
        private const val NOTIFICATION_ID = 1107
        /** 大图标边长（dp）：换算后夹在 96~192px，够 Live Update 卡片显示又不至于爆内存。 */
        private const val LARGE_ICON_DP = 72f
        private const val ACTION_STOP = "io.github.mangi.eta.action.STOP_USER_EXECUTION"
        private const val ACTION_TOGGLE_PAUSE = "io.github.mangi.eta.action.TOGGLE_RUN_PAUSE"
        private const val EXTRA_TOGGLE_RUN_ID = "io.github.mangi.eta.extra.TOGGLE_RUN_ID"
        private val leases = ExecutionLeaseRegistry()
        private val ownerSequence = AtomicLong()
        private val mainHandler = Handler(Looper.getMainLooper())
        @Volatile private var instance: AgentExecutionService? = null
        private var runStatus: AgentOverlayStatus? = null
        private var publishedStatusText: String? = null
        private var activeRunCount = 0

        /** 当前主运行的任务摘要（标题位）：定时任务用任务名，普通对话用本轮提问摘要。 */
        private var currentTaskTitle: String = ""

        /** 当前主运行的 runId 与暂停态：通知上的暂停/插入按钮都按它投递。 */
        private var primaryRunId: String? = null
        /** 主运行所属对话：本地 supplement 通道按对话投递，「插入」按钮要用它。 */
        private var primaryConversationKey: String? = null
        private var runPaused = false
        /** 运行中的后台命令说明（无说明时用命令本身），仅在没有 Agent run 时展示。 */
        private var backgroundCommandLabels: List<String> = emptyList()

        /**
         * 后台命令集合变化时刷新通知；重复集合不重发，避免每秒 monitor 把通知刷到限流。
         */
        fun updateBackgroundCommands(labels: List<String>) {
            mainHandler.post {
                if (labels == backgroundCommandLabels) return@post
                backgroundCommandLabels = labels
                instance?.takeIf { it.foregroundActive }?.refreshNotification()
            }
        }

        /**
         * 主运行的任务摘要（通知标题位）。
         *
         * 与状态分开更新：状态每秒都在变，任务名在 run 生命周期里恒定；
         * 传空串表示这条 run 没有可展示的用户任务（压缩、重写等内部操作），标题退回通用文案。
         */
        fun updateTaskTitle(taskTitle: String) {
            mainHandler.post {
                if (taskTitle == currentTaskTitle) return@post
                currentTaskTitle = taskTitle
                instance?.takeIf { it.foregroundActive }?.refreshNotification()
            }
        }

        /**
         * Agent run 的当前状态，供通知与状态栏胶囊展示；null 表示没有 Agent run 在跑。
         *
         * 只在离散展示字段变化时刷新通知，避免流式事件把通知更新频率推到系统限流。
         * runId 与暂停态必须参与签名：暂停只改按钮文案，标题和计数都不变，
         * 漏掉它时通知不会重建，暂停键会一直停在「暂停」而看起来像没生效。
         */
        fun updateRunStatus(
            context: Context,
            status: AgentOverlayStatus?,
            activeRunCount: Int = 0,
            primaryRunId: String? = null,
            primaryConversationKey: String? = null,
            isPaused: Boolean = false,
        ) {
            mainHandler.post {
                runStatus = status
                this.activeRunCount = activeRunCount
                this.primaryRunId = primaryRunId
                this.primaryConversationKey = primaryConversationKey
                this.runPaused = isPaused
                val content = ExecutionNotificationContent.of(
                    resources = context.resources,
                    status = status,
                    taskCount = if (activeRunCount > 0) activeRunCount else leases.count(),
                    taskTitle = currentTaskTitle,
                )
                val signature = "$content|$status|$primaryRunId|$primaryConversationKey|$isPaused|$currentTaskTitle"
                if (signature == publishedStatusText) return@post
                publishedStatusText = signature
                instance?.takeIf { it.foregroundActive }?.refreshNotification()
            }
        }

        /** 必须从有效的用户入口取得引用，再创建会话或子进程；失败时调用方不启动任务。 */
        fun acquire(
            context: Context,
            id: String,
            allowBoundFallback: Boolean = false,
            onStop: () -> Unit,
        ): Boolean {
            if (instance?.startRejected == true) return false
            if (!leases.acquire(id, allowBoundFallback, onStop)) return true
            return try {
                context.applicationContext.startForegroundService(Intent(context, AgentExecutionService::class.java))
                true
            } catch (failure: RuntimeException) {
                leases.release(id)
                AndroidAgentLogger.warn("Execution service start rejected: type=${failure.safeLogType()}")
                false
            }
        }

        fun release(id: String) {
            leases.release(id)
            mainHandler.post { instance?.refreshNotification() }
        }
    }
}
