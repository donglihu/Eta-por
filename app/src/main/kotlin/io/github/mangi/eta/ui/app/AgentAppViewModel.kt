package io.github.mangi.eta.ui.app

import android.app.Application
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.mangi.eta.agent.terminal.DetachedTaskSupervisor
import io.github.mangi.eta.agent.terminal.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.LinuxPackageProfiles
import io.github.mangi.eta.agent.terminal.SharedFolderMounts
import io.github.mangi.eta.agent.terminal.linuxPackageProfileReady
import io.github.mangi.eta.agent.terminal.terminalEnvironment
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.model.StartupConversationMode
import io.github.mangi.eta.data.repository.LinuxEnvironmentSettingsRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * Activity 级状态所有者；配置变更只重建 UI，不替换正在运行的 Agent 会话。
 *
 * 初始会话区分两类场景：
 * - 真冷启动（`SavedStateHandle` 无会话快照）：遵循用户的 [StartupConversationMode] 选项；
 * - 后台进程回收重建（系统带回 `SavedStateHandle`）：优先还原回收前的会话或空白新对话，
 *   避免中途丢现场。
 */
internal class AgentAppViewModel(
    application: Application,
    savedStateHandle: SavedStateHandle,
) : AndroidViewModel(application) {
    val state = AgentAppState(
        context = application,
        scope = viewModelScope,
        initialConversations = AgentConversationStore.load(
            context = application,
            initialSelection = resolveStartupConversationSelection(
                savedSession = savedStateHandle.get<Bundle>(KEY_SESSION_STATE),
                startupMode = resolveStartupConversationMode(),
            ),
        ),
    )
    val skills = AgentSkillsStore(application, viewModelScope)
    val memory = AgentMemoryStore(application, viewModelScope)
    val permissionHealth = PermissionHealthStore(application, viewModelScope)
    private val terminalHost = TerminalSessionHost.get(application)
    val terminalStore = terminalHost.terminal
    val consoleStore = terminalHost.console
    val kimiWebLauncher = KimiWebLauncher(
        context = application,
        daemonSupervisor = DetachedTaskSupervisor(
            logger = AndroidAgentLogger,
            recordsFile = DetachedTaskSupervisor.defaultRecordsFile(application),
            linuxRootfsPathProvider = { environment ->
                environment.linuxDistribution?.let { distribution ->
                    LinuxEnvironmentPaths.rootfsDir(application, distribution).absolutePath
                }
            },
            linuxSharedMountsProvider = { SharedFolderMounts.current() },
        ),
    )

    var kimiWebState by mutableStateOf(KimiWebUiState())
        private set
    private var kimiWebJob: Job? = null

    fun refreshKimiWeb() {
        if (kimiWebJob?.isActive == true) return
        viewModelScope.launch {
            val status = withContext(Dispatchers.IO) {
                val distribution = LinuxEnvironmentSettingsRepository.current(getApplication())
                val rootfs = LinuxEnvironmentPaths.rootfsDir(getApplication(), distribution)
                if (!linuxPackageProfileReady(rootfs, LinuxPackageProfiles.KIMI)) {
                    KimiWebUiState(KimiWebPhase.NOT_INSTALLED)
                } else {
                    val runtime = kimiWebLauncher.status(distribution.terminalEnvironment)
                    // 巡检发现进程已退出不等于启动失败；失败状态只保留主动操作的结果。
                    when {
                        runtime.running -> KimiWebUiState(KimiWebPhase.RUNNING)
                        kimiWebState.phase == KimiWebPhase.FAILED -> kimiWebState
                        else -> KimiWebUiState(KimiWebPhase.READY)
                    }
                }
            }
            if (kimiWebJob?.isActive != true) kimiWebState = status
        }
    }

    fun launchKimiWeb(onFinished: (KimiWebLaunchResult) -> Unit) {
        if (kimiWebJob?.isActive == true) return
        kimiWebState = KimiWebUiState(KimiWebPhase.STARTING)
        kimiWebJob = viewModelScope.launch {
            val distribution = LinuxEnvironmentSettingsRepository.current(getApplication())
            val result = try {
                kimiWebLauncher.launch(distribution.terminalEnvironment)
            } finally {
                if (kimiWebState.phase == KimiWebPhase.STARTING) kimiWebState = KimiWebUiState(KimiWebPhase.READY)
            }
            kimiWebState = when (result) {
                is KimiWebLaunchResult.Opened -> KimiWebUiState(KimiWebPhase.RUNNING)
                is KimiWebLaunchResult.Failed -> KimiWebUiState(KimiWebPhase.FAILED, result.code)
            }
            onFinished(result)
        }
    }

    fun stopKimiWeb() {
        val preparation = kimiWebJob
        preparation?.cancel()
        kimiWebJob = viewModelScope.launch {
            preparation?.join()
            val distribution = LinuxEnvironmentSettingsRepository.current(getApplication())
            val status = kimiWebLauncher.status(distribution.terminalEnvironment)
            val stopped = if (status.taskId == null) status.code == null
                else kimiWebLauncher.stop(distribution.terminalEnvironment)
            kimiWebState = if (stopped) KimiWebUiState(KimiWebPhase.READY)
                else KimiWebUiState(KimiWebPhase.FAILED, status.code ?: "STOP_FAILED")
        }
    }

    init {
        // 只存选中会话 id：系统在后台把进程回收后重建时，用它把现场接回来。
        savedStateHandle.setSavedStateProvider(KEY_SESSION_STATE) {
            Bundle().apply {
                putString(
                    KEY_SELECTED_CONVERSATION_ID,
                    state.conversationPaneState.selectedConversationId,
                )
            }
        }
    }

    companion object {
        internal const val KEY_SESSION_STATE = "eta_conversation_session_state"
        internal const val KEY_SELECTED_CONVERSATION_ID = "selected_conversation_id"

        /** 带 SavedStateHandle 的工厂：默认工厂只支持 (Application) 单参构造。 */
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val application = checkNotNull(this[APPLICATION_KEY])
                AgentAppViewModel(
                    application = application,
                    savedStateHandle = createSavedStateHandle(),
                )
            }
        }
    }
}

/** 启动模式优先读进程内缓存；缓存没灌满时同步读一次盘（与初始快照加载同一条启动路径）。 */
private fun resolveStartupConversationMode(): StartupConversationMode =
    RuntimeConfigRepository.cachedStartupConversationMode()
        ?: runBlocking(Dispatchers.IO) { RuntimeConfigRepository.startupConversationMode() }

/**
 * 决定初始选区：有 SavedStateHandle 快照说明是后台回收重建，按快照还原；
 * 没有快照才是真冷启动，按用户配置进新对话或上次对话。
 */
internal fun resolveStartupConversationSelection(
    savedSession: Bundle?,
    startupMode: StartupConversationMode,
): AgentConversationStore.InitialSelection {
    if (savedSession != null) {
        val restoredId = savedSession
            .getString(AgentAppViewModel.KEY_SELECTED_CONVERSATION_ID)
            ?.takeIf(String::isNotBlank)
        return if (restoredId != null) {
            AgentConversationStore.InitialSelection.Specific(restoredId)
        } else {
            AgentConversationStore.InitialSelection.Blank
        }
    }
    return when (startupMode) {
        StartupConversationMode.NEW_CONVERSATION -> AgentConversationStore.InitialSelection.Blank
        StartupConversationMode.RESUME_LAST -> AgentConversationStore.InitialSelection.Persisted
    }
}
