package io.github.mangi.eta

import android.app.Application
import android.content.ComponentCallbacks2
import android.os.Handler
import android.os.Looper
import io.github.mangi.eta.agent.browser.BrowserSessionRegistry
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.display.VscrDiag
import io.github.mangi.eta.agent.terminal.TerminalRuntime
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.CrashRecorder
import io.github.mangi.eta.agent.automation.AutoBackupAlarm
import io.github.mangi.eta.data.repository.AutoBackupRunner
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.repository.AgentMemoryRepository
import io.github.mangi.eta.data.repository.AppearanceSettingsRepository
import io.github.mangi.eta.agent.github.GitHubAccountManager
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.data.repository.LinuxEnvironmentSettingsRepository
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.ui.app.PredictiveBackController
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * 模块 UI 进程的 Application。
 *
 * 在进程启动时注册 [XposedServiceHelper] 监听器，框架会通过 XposedProvider 推送 binder，
 * 随后 UI 即可拿到 [XposedService] 写入 RemotePreferences，跨进程同步到各 hook 进程。
 *
 * UI 侧通过 [XposedService] 写入 RemotePreferences。
 */
class EtaApp : Application(), XposedServiceHelper.OnServiceListener {

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    interface ServiceStateListener {
        fun onServiceStateChanged(service: XposedService?)
    }

    override fun onCreate() {
        super.onCreate()
        // 非 Compose 层（Runtime、Repository、通知）要按当前语言取文案，必须先绑 Application。
        io.github.mangi.eta.core.AppStrings.init(this)
        // 全量包还原：必须在 Room / DataStore 打开之前把暂存内容覆盖回 dataDir，
        // 否则进程会先读到旧库，还原就等于白做。只在主进程执行，hook 进程不碰数据。
        if (Application.getProcessName() == packageName) {
            runCatching {
                io.github.mangi.eta.data.repository.EtaFullBackupArchive.applyPendingRestore(this)
            }
        }
        Prefs.initLocal(this)
        // 前台判定：审批只在用户不在 App 里时才发通知，在场时会话卡已经在他眼前。
        runCatching { io.github.mangi.eta.core.AppForeground.install(this) }
        // 测试版同意状态：任何进程启动都要能读到，且要在可能拉起服务/任务之前。
        io.github.mangi.eta.data.repository.TestConsentRepository.init(this)
        // 请求快照：只记 system 全文与工具描述，写盘在独立线程，失败不影响对话。
        runCatching { io.github.mangi.eta.agent.model.AgentRequestSnapshot.init(this) }
        // 崩溃留证：任何进程一启动就装好，写入失败也不影响原有崩溃流程。
        runCatching { CrashRecorder.install(this) }
        // 自留日志：任何进程启动就落盘，诊断包不再依赖 logcat 的 2 分钟缓冲。
        runCatching { io.github.mangi.eta.core.EtaTrace.init(this) }
        // 应用日志文件：日志页直接读它（最多 3 份，超出自动删旧）。
        runCatching { io.github.mangi.eta.core.AppLogFiles.init(this) }
        if (!AppProcessPolicy.shouldInitializeFullRuntime(Application.getProcessName(), packageName)) {
            return
        }
        applicationScope.launch {
            // 先关 auto_vacuum：平台默认 FULL 每次提交都搬页改写 ptrmap，是三次页级损坏的共同前提。
            runCatching { io.github.mangi.eta.data.db.DatabaseMaintenance.disableAutoVacuumOnce(this@EtaApp) }
            // 文本库体量：升级后第一次起动把超上限的历史字段按写入侧规则保尾截断（只跑一次）。
            runCatching { io.github.mangi.eta.data.db.TextStoreMaintenance.runOnceIfNeeded(this@EtaApp) }
        }
        TerminalRuntime.initialize(this)
        RootAccess.initialize(this)
        applicationScope.launch { TerminalRuntime.backgroundJobs(this@EtaApp).resume() }
        SettingsDataStore.init(this)
        runCatching { VscrDiag.init(this) }
        // 上游虚拟屏卡片（VirtualDisplayStageCard）由胶囊展开后的画廊视窗渲染，
        // 旧的独立 StageHost 已随胶囊栈还原一并删除，避免双窗重复渲染。
        // 待答/待审批卡片：上一次被杀掉时没答完的那条要能捡回来，
        // 否则模型在等、用户回来却什么都看不到。
        runCatching { io.github.mangi.eta.agent.display.dashboard.AgentConfirmGuard.init(this) }
        val predictiveBackEnabled = runBlocking(Dispatchers.IO) {
            AppearanceSettingsRepository.settings().predictiveBackEnabled
        }
        PredictiveBackController.apply(applicationInfo, predictiveBackEnabled)
        AgentMemoryRepository.init(this)
        // 请求快照与自己配置的存储都需要 applicationContext：漏了这一步会让
        // 「请求快照」既不写盘也读不到（界面显示 0 份）。
        io.github.mangi.eta.agent.model.AgentRequestSnapshot.init(this)
        ProviderRepository.init(this)
        McpServerRepository.init(this)
        io.github.mangi.eta.data.repository.ScheduledTaskRepository.init(this)
        GitHubAccountManager.init(this)
        applicationScope.launch(Dispatchers.IO) {
            // 恢复与补排各步骤独立兜底：任何一步抛错只记自己的日志，绝不让同一段
            // runCatching 把后面几步的闹钟补排一起吞掉。诊断包自动导出曾因此断链——
            // 闹钟被系统清掉后，前面某步（DB 恢复、备份补跑、巡检补跑）抛错就轮不到
            // 它重排，结果整周静默且连一条 diag.auto 痕迹都没有。
            suspend fun guard(step: String, block: suspend () -> Unit) {
                runCatching { block() }.onFailure { error ->
                    AndroidAgentLogger.warn("Automation recovery step failed: step=$step type=${error.safeLogType()}")
                }
            }
            guard("scheduledTaskRecover") {
                // 定时任务：上次进程被杀留下的 running 运行记录标失败，重算下次触发点并重排主闹钟。
                // 不做这一步，被杀期间错过的任务会一直停在 running，主闹钟也不会再被排上。
                io.github.mangi.eta.data.repository.ScheduledTaskRepository.reconcileAfterRestartOrClockChange(
                    recomputeAllSchedules = false,
                    rescheduleAlarm = true,
                    context = this@EtaApp,
                )
            }
            guard("autoBackup") {
                // 自动备份：先排下一次唤醒（闹钟可能已被系统清掉），再补一次到期检查。
                AutoBackupAlarm.refresh(this@EtaApp)
                AutoBackupRunner.maybeRun(this@EtaApp)
            }
            guard("diagnosticsPatrol") {
                // 巡检：同一套补排——先重排闹钟（可能已被系统清掉），错过周期再补跑一次。
                // 没有这条钩子，进程被杀或闹钟被清后周期链就断了，只能等开机或手动触发。
                io.github.mangi.eta.core.DiagnosticsPatrolAlarm.refresh(this@EtaApp)
                io.github.mangi.eta.core.DiagnosticsPatrol.maybeRun(this@EtaApp)
            }
            guard("diagnosticsAutoExport") {
                // 诊断包每周自动导出一次，直接落到「诊断包备份」；补排必须独立于上面任何一步的失败。
                io.github.mangi.eta.core.DiagnosticsAutoExport.refresh(this@EtaApp)
            }
            guard("keepalive") {
                // 保活：开关打开就排周期自检（关着则撤掉），重启后由 setPersisted 自己续上。
                io.github.mangi.eta.agent.automation.AgentKeepaliveScheduler.refresh(this@EtaApp)
            }
        }
        XposedServiceHelper.registerListener(this)
        applicationScope.launch {
            LinuxEnvironmentSettingsRepository.initialize(this@EtaApp)
            // Magpie「随 Eta 启动」：开关开且已安装才自动拉起网关。放在 Linux 环境
            // 选择缓存就绪之后、后台协程里执行，不阻塞进程启动；失败只记日志。
            // 只在主进程走到这里（上方 full runtime 门禁），hook 进程不会触发。
            io.github.mangi.eta.agent.magpie.MagpieGatewayHost.autoStartIfEnabled(this@EtaApp)
            runCatching {
                SkillRuntime.createIndexService(this@EtaApp).listInstalledSkills()
            }.onFailure { throwable ->
                AndroidAgentLogger.warn(
                    "Agent skill index prewarm failed: type=${throwable.safeLogType()}"
                )
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            BrowserSessionRegistry.releaseIdlePages()
        }
    }

    override fun onServiceBind(service: XposedService) {
        serviceInstance = service
        Prefs.reconcileVendorAssistantPreferences(service)
        Prefs.reconcileAgentPreferences(service)
        dispatch(service)
    }

    override fun onServiceDied(service: XposedService) {
        // 只有当前持有的 service 死亡时才清空并派发 null；
        // 多 framework 场景下死掉的可能是已被替换的旧实例，无需影响 UI。
        if (serviceInstance === service) {
            serviceInstance = null
            dispatch(null)
        }
    }

    companion object {
        @Volatile
        var serviceInstance: XposedService? = null
            private set

        private val listeners = CopyOnWriteArraySet<ServiceStateListener>()
        private val mainHandler = Handler(Looper.getMainLooper())

        fun addServiceStateListener(listener: ServiceStateListener, notifyImmediately: Boolean) {
            listeners.add(listener)
            if (notifyImmediately) {
                dispatchTo(listener, serviceInstance)
            }
        }

        fun removeServiceStateListener(listener: ServiceStateListener) {
            listeners.remove(listener)
        }

        private fun dispatch(service: XposedService?) {
            listeners.forEach { dispatchTo(it, service) }
        }

        private fun dispatchTo(listener: ServiceStateListener, service: XposedService?) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                listener.onServiceStateChanged(service)
            } else {
                mainHandler.post {
                    if (listeners.contains(listener)) {
                        listener.onServiceStateChanged(service)
                    }
                }
            }
        }
    }
}
