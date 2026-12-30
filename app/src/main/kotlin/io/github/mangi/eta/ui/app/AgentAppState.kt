package io.github.mangi.eta.ui.app

import io.github.mangi.eta.agent.model.AgentContextSnapshot

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.text.format.DateFormat
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.AgentFileReferenceGateway
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.media.AgentChatImageStore
import io.github.mangi.eta.agent.media.AgentImageCodec
import io.github.mangi.eta.agent.model.AgentSkillCommandPromptCodec
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.agent.model.AgentFileReference
import io.github.mangi.eta.agent.model.AgentFileReferenceKind
import io.github.mangi.eta.agent.model.ConversationTitleGenerator
import io.github.mangi.eta.agent.model.ConversationTitlePolicy
import io.github.mangi.eta.agent.model.AgentFileReferencePolicy
import io.github.mangi.eta.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.eta.agent.mind.MindPulseCoordinator
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.agent.model.ModelTestDetail
import io.github.mangi.eta.agent.model.ModelTestResult
import io.github.mangi.eta.agent.model.ModelTestRunner
import io.github.mangi.eta.agent.model.ModelTestState
import io.github.mangi.eta.agent.model.withModelTestState
import io.github.mangi.eta.agent.roleplay.RoleplayBinding
import io.github.mangi.eta.agent.roleplay.CharacterMacros
import io.github.mangi.eta.agent.roleplay.CharacterCardCodec
import io.github.mangi.eta.agent.roleplay.RoleplayMessageLink
import io.github.mangi.eta.agent.roleplay.RoleplayMessageState
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.repository.CharacterRepository
import io.github.mangi.eta.agent.runtime.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentExecutionService
import io.github.mangi.eta.agent.runtime.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.AgentRunArchiveStore
import io.github.mangi.eta.agent.runtime.AgentRunCheckpointStore
import io.github.mangi.eta.agent.runtime.AgentRuntimeClient
import io.github.mangi.eta.agent.runtime.AgentRuntimeWire
import io.github.mangi.eta.agent.runtime.AgentUiHandoffPayload
import io.github.mangi.eta.agent.runtime.RunControl
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.db.ConversationCategoryEntity
import io.github.mangi.eta.data.db.MindProactiveDispatchEntity
import io.github.mangi.eta.data.mind.MindMarkdownStructuredCodec
import io.github.mangi.eta.data.mind.MindSettings
import io.github.mangi.eta.data.mind.MindVaultRepository
import io.github.mangi.eta.data.mind.MindVolume
import io.github.mangi.eta.data.mind.PendingActionProposal
import io.github.mangi.eta.data.mind.ProactiveDispatchStatus
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.ProviderSetting
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.model.enabledModel
import io.github.mangi.eta.data.repository.BackupSecretInclusion
import io.github.mangi.eta.data.repository.EtaBackupCrypto
import io.github.mangi.eta.data.repository.EtaBackupRepository
import io.github.mangi.eta.data.repository.EtaFullBackupArchive
import io.github.mangi.eta.data.repository.EtaFullBackupSummary
import io.github.mangi.eta.data.repository.EtaBackupSummary
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.ui.app.AgentCommands
import io.github.mangi.eta.ui.model.AgentChatHomeUiState
import io.github.mangi.eta.ui.model.MindBriefReaderUi
import io.github.mangi.eta.ui.model.MindBriefSummaryUi
import io.github.mangi.eta.ui.model.ProactiveConversationLeadUi
import io.github.mangi.eta.ui.model.ProactiveDispatchUi
import io.github.mangi.eta.ui.model.ProactiveHomeCallbacks
import io.github.mangi.eta.ui.model.ProactivePendingActionUi
import io.github.mangi.eta.ui.model.QuietDeskFocusOverviewUi
import io.github.mangi.eta.ui.model.AGENT_RUN_MODE_GOAL
import io.github.mangi.eta.ui.model.AGENT_RUN_MODE_NORMAL
import io.github.mangi.eta.ui.model.AGENT_RUN_MODE_PLAN
import io.github.mangi.eta.ui.model.AgentChatMessageUi
import io.github.mangi.eta.ui.model.MessageReferenceUi
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.AgentModelPickerProjector
import io.github.mangi.eta.ui.model.AgentModelPickerUiState
import io.github.mangi.eta.ui.model.AgentModelOptionUi
import io.github.mangi.eta.ui.model.AgentCommand
import io.github.mangi.eta.ui.model.AgentCommandInput
import io.github.mangi.eta.ui.model.AgentCommandKind
import io.github.mangi.eta.ui.model.AgentPaletteEntry
import io.github.mangi.eta.ui.model.AgentPalettePayload
import io.github.mangi.eta.ui.model.CommandPaletteUi
import io.github.mangi.eta.ui.model.CommandResultUi
import io.github.mangi.eta.ui.model.commandPaletteEntries
import io.github.mangi.eta.ui.model.CommandConfirmUi
import io.github.mangi.eta.ui.model.ConversationModeUi
import io.github.mangi.eta.ui.model.ConversationNavEntry
import io.github.mangi.eta.ui.model.ConversationPaneUiState
import io.github.mangi.eta.ui.model.ConversationSummaryUi
import io.github.mangi.eta.ui.model.PlanStepUi
import io.github.mangi.eta.ui.model.PlanStepsCodec
import io.github.mangi.eta.ui.model.MessageEditUiState
import io.github.mangi.eta.ui.model.PendingFileReferenceUi
import io.github.mangi.eta.ui.model.SkillReferenceUi
import io.github.mangi.eta.ui.model.SkillReferenceKind
import io.github.mangi.eta.ui.model.PendingImageUi
import io.github.mangi.eta.ui.model.QueuedMessageUi
import io.github.mangi.eta.ui.model.SystemNoticeCode
import io.github.mangi.eta.ui.model.SystemNoticeMessageUi
import io.github.mangi.eta.ui.model.ThinkingMessageUi
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolSummaryMessageUi
import io.github.mangi.eta.ui.model.UserMessageUi
import io.github.mangi.eta.ui.model.contentMatches
import io.github.mangi.eta.ui.model.SearchJumpUiState
import io.github.mangi.eta.ui.model.SkillItemUi
import io.github.mangi.eta.ui.model.ResumableRunUiState
import io.github.mangi.eta.ui.model.firstMatchMessageId
import io.github.mangi.eta.ui.model.navEntries
import io.github.mangi.eta.ui.model.parseAgentCommand
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

internal class AgentAppState(
    context: Context,
    private val scope: CoroutineScope,
    initialConversations: AgentConversationStore.Snapshot = AgentConversationStore.load(context),
) {
    private val appContext = context.applicationContext

    /**
     * UI 派生状态（文件浏览器树状态机、内置编辑器等）统一复用的协程域。
     * 暴露只读视图而不是直接共享可变内部：任何 UI 侧异步都必须走这里，
     * 禁止 Composable 里 rememberCoroutineScope（纪律同 aicode 移植方案）。
     */
    val uiScope: CoroutineScope get() = scope
    private val conversationRuns = ConversationRunRegistry()
    private val runMessageProjector = AgentRunMessageProjector()
    private val runEventCoalescer = AgentRunEventCoalescer()
    private val runEventFlushJobs = mutableMapOf<String, Job>()
    private var currentRunId: String? = null
    private var currentRunJob: Job? = null

    /** 同时运行的会话上限，与 Runtime 侧保持一致。 */
    private val maxConcurrentRuns = 3

    /** 进行中的 run 记在 [conversationRuns] 里，用它当并发计数。 */
    private fun hasRunCapacity(): Boolean = conversationRuns.size < maxConcurrentRuns
    /**
     * 会话补载失败的日志出口。
     *
     * 纯 JVM 单测里 android.jar 是 stub，任何 `android.util.Log` 都抛 `RuntimeException("Stub!")`，
     * 日志必须可替换（与 [io.github.mangi.eta.data.db.EtaDatabase.quarantineLogSink] 同一模式），
     * 否则「失败必须可见」这条契约只能在被 arm64 静默跳过的 Robolectric 里验证。
     */
    @androidx.annotation.VisibleForTesting
    internal var conversationLoadLogSink: ((String) -> Unit)? = null

    /** 最近一次请求被裁掉的轮次/条数：只用于顶栏提示，界面与数据库都不删。 */
    var historyTrimNotice by mutableStateOf<Pair<Int, Int>?>(null)
        private set

    /**
     * 斜杠命令表：内置命令 + 已启用技能展开出的技能命令。
     *
     * 界面层在技能开关变化时回填，保证「面板里看到的命令」与「能被解析执行的命令」是同一份。
     */
    var agentCommands by mutableStateOf(AgentCommands.builtIns)
        private set

    fun updateSkillCatalog(skills: List<SkillItemUi>) {
        agentCommands = AgentCommands.withSkills(skills)
    }

    /** 命令面板的主动展开（/help、/skills、/model）；null 表示只按输入前缀显示。 */
    var commandPalette by mutableStateOf<CommandPaletteUi?>(null)
        private set
    private val persistenceLock = Any()
    private var persistenceJob: Job? = null
    // 导入期间暂停保存：旧状态的增量保存会删除刚导入的会话；导入成功后整体重载，失败时数据库已回滚。
    private var persistencePaused = false
    private val runtimeRecoveryInProgress = AtomicBoolean(false)
    /** 导入备份期间串行化会话加载，避免与保存/重载交叉。 */
    private val conversationLoadMutex = Mutex()

    /** 图片暂存串行锁：多选一次会连发多个 attachImage，避免并发争抢同一目录 IO。 */
    private val imageAttachMutex = Mutex()

    @Volatile
    private var conversationPersistence = AgentConversationPersistence(initialConversations)
    /** 新建会话待落库的分类（会话在首次发送时才真正生成）。 */
    private var pendingConversationCategory: String? = null
    private var currentReasoningCapabilities: ModelReasoningCapabilities? = null
    private var currentDraftReasoningCustomized = false
    private var localPrefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    /**
     * 正在由本类写「默认启用思考」/默认档位。
     *
     * 会话框选档会回写全局偏好，设置页改开关也会回灌当前会话；护栏用来挡掉自己写出去的回调，
     * 避免两边互相当成「用户改动」来回覆盖。
     */
    private var publishingReasoningPreference = false
    private var providers: List<ProviderSetting> = emptyList()
    private var defaultModelId: String? = null
    private var defaultProviderId: String? = null
    private var fileAttachmentOwnerVersion = 0L

    private var selectedConversationId: String? = initialConversations.selectedConversationId
    private var conversationsById: Map<String, AgentChatHomeUiState> = initialConversations.conversationsById

    /**
     * 只加载了元数据的会话（#006 内存修复）：启动不再把全库历史读进堆，
     * 用户切过去时由 [ensureConversationLoaded] 按需补载。
     */
    private var partiallyLoadedConversationIds: MutableSet<String> =
        initialConversations.partiallyLoadedConversationIds.toMutableSet()

    /** 会话列表预览：占位会话没有 messages，用它兜住摘要。 */
    private var conversationPreviews: Map<String, String> = initialConversations.previews

    /** 每个会话各自的补载任务；发送前要等目标会话落地，避免用空 history 请求模型。 */
    private val conversationLoadJobs = mutableMapOf<String, Job>()

    /** 最近打开过的会话 id（最新在前）：侧栏顶部那一栏用，存进设置，重启后还在。 */
    /** 内部最多记 8 条，侧栏只显示 3 条，多的折叠。 */
    private val recentOpenedLimit = 8

    /**
     * 「最近打开」的会话 id。
     *
     * 早先在构造函数里 `runBlocking { SettingsDataStore.settings() }` 读 DataStore，
     * 首次读取要整文件解析，直接卡在主线程（2026-11-26 审核）。
     * 现在构造时置空、异步补读；补读完成前侧栏「最近打开」少几条，不影响其它功能，
     * 写回也改成投递到 scope，不再 runBlocking 阻塞主线程。
     * 真正的异步补读放在 [conversationPaneState] 声明之后（见 init 块），
     * 否则会读到尚未初始化的属性。
     */
    private var recentOpenedIds: List<String> = emptyList()

    /**
     * 构造之后是否已经发生过一次本地写入（[noteRecentOpened]）。
     *
     * 补读是异步的：用户在补读完成前点了会话，本地已经记了新的一条，这时再用磁盘值
     * 整体覆盖就会把刚点的那条抹掉。有本地写入时改为「磁盘值并入内存值」而不是覆盖。
     */
    private var recentOpenedTouched = false

    private suspend fun loadRecentOpenedIds(): List<String> = runCatching {
        SettingsDataStore.settings().recentOpenedConversationIds
    }.getOrDefault("")
        .split(',')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .take(recentOpenedLimit)

    private fun persistRecentOpened(ids: List<String>) {
        scope.launch {
            runCatching {
                SettingsDataStore.updateSettings {
                    it.copy(recentOpenedConversationIds = ids.joinToString(","))
                }
            }
        }
    }

    private fun noteRecentOpened(conversationId: String) {
        recentOpenedTouched = true
        val updated = (listOf(conversationId) + recentOpenedIds.filterNot { it == conversationId })
            .take(recentOpenedLimit)
        recentOpenedIds = updated
        conversationPaneState = conversationPaneState.copy(recentOpenedIds = updated)
        persistRecentOpened(updated)
    }

    private var conversationTitles: Map<String, String> = initialConversations.titles
    private val titleGenerator = ConversationTitleGenerator()
    private val pendingAutoTitleFallbacks = mutableMapOf<String, String>()
    private val autoGeneratedTitleIds = mutableSetOf<String>()
    private val manuallyRenamedConversationIds = mutableSetOf<String>()
    private val titleGenerationJobs = mutableMapOf<String, Job>()
    private var conversationUpdatedAt: Map<String, Long> = initialConversations.updatedAt
    private var conversationPinned: Map<String, Boolean> = initialConversations.pinned

    /** 用户自建的会话分类；数据库为唯一真源。 */
    var conversationCategories by mutableStateOf(initialConversations.categories)
        private set

    /** 会话归属分类（id → categoryId）。 */
    var conversationCategoryIds by mutableStateOf(initialConversations.categoryIds)
        private set

    var homeState by mutableStateOf(
        selectedConversationId?.let(conversationsById::get) ?: emptyChatState(defaultReasoningEffort(null).enablesReasoning)
    )
        private set

    var modelPickerState by mutableStateOf(AgentModelPickerUiState())
        private set

    /**
     * 每个模型各自的测速状态（key = AgentModelOptionUi.id）。
     *
     * miniAI 把结果直接回写在模型行上，因此这里按模型分桶：不同模型可以同时测速，
     * 每个结果留在对应行上直到用户重测或换掉模型列表。
     */
    var modelTestStates by mutableStateOf<Map<String, ModelTestState>>(emptyMap())
        private set

    /** 点红色感叹号要看的失败详情；null 表示没有弹层。 */
    var modelTestDetail by mutableStateOf<ModelTestDetail?>(null)
        private set

    var conversationPaneState by mutableStateOf(
        ConversationPaneUiState(
            conversations = emptyList(),
            selectedConversationId = selectedConversationId,
            searchQuery = "",
        )
    )
        private set

    /**
     * Git 面板状态机与仓库层（aicode git 功能移植，2026-11-28）。
     * 惰性构造：引擎首条命令才创建 supervisor，不拖慢应用启动；
     * 异步统一走 uiScope，UI 层禁止再自建协程作用域。
     */
    val gitPanelState: io.github.mangi.eta.ui.git.GitPanelState by lazy {
        io.github.mangi.eta.ui.git.GitPanelState(
            context = appContext,
            repository = io.github.mangi.eta.agent.git.EtaGitRepository(
                io.github.mangi.eta.agent.git.EtaGitEngine(appContext),
            ),
            scope = uiScope,
            logger = AndroidAgentLogger,
        )
    }

    /**
     * 执行侧真源的镜像。按「当前会话的 run 是否暂停」派生：
     * 并发时别的会话暂停不会让这个会话的按钮变成播放图标。
     */
    private var runControlState by mutableStateOf(RunControl.state.value)

    val runPaused: Boolean
        get() = runControlState.pausedForConversation(selectedConversationId)

    /** 当前会话对应的 runId；输入框的暂停／恢复／停止都按它定位。 */
    private fun runIdForSelectedConversation(): String? =
        conversationRuns.runIdOf(selectedConversationId)

    private var latestUnreadProactiveDispatches: List<ProactiveDispatchUi> = emptyList()
    private var latestFocusOverview: QuietDeskFocusOverviewUi = QuietDeskFocusOverviewUi()
    private var mindDispatchesById: Map<String, MindProactiveDispatchEntity> = emptyMap()
    private var mindDispatchesByConversationId: Map<String, MindProactiveDispatchEntity> = emptyMap()
    private var locallyDismissedDispatchIds: Set<String> = emptySet()
    private var busyPendingActionDispatchIds: Set<String> = emptySet()
    private var pendingActionResultMessages: Map<String, String> = emptyMap()
    private val proactiveHomeCallbacks = ProactiveHomeCallbacks(
        onOpenDispatch = ::openProactiveDispatch,
        onDismissDispatch = ::dismissProactiveDispatch,
        onMuteDispatchTopic = ::muteProactiveDispatchTopic,
        onApprovePendingAction = ::approveProactivePendingAction,
        onRejectPendingAction = ::rejectProactivePendingAction,
        onLoadBrief = ::loadProactiveBrief,
        onExportBriefToWorkspace = ::exportProactiveBriefToWorkspace,
    )
    private val onOpenProactiveDispatchFromPane: (ProactiveDispatchUi) -> Unit = { item ->
        openProactiveDispatch(item.id)
    }
    private val onDismissProactiveDispatchFromPane: (String) -> Unit = { dispatchId ->
        dismissProactiveDispatch(dispatchId)
    }

    init {
        observeMindProactiveState()
        RunControl.observe { state -> runControlState = state }
        refreshConversationSummaries()
        observeRuntimeSelection()
        observeDefaultReasoningPreferences()
        runtimeRecoveryInProgress.set(true)
        scope.launch(Dispatchers.IO) {
            // 「最近打开」异步补读：必须放在 conversationPaneState 初始化之后，
            // 也必须在主线程之外（datastore 首次读要解析整个文件）。
            val loaded = loadRecentOpenedIds()
            if (loaded.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    // 补读期间用户已经点过会话：内存值更新，磁盘值只能并入，不能整体覆盖。
                    val merged = if (recentOpenedTouched) {
                        (recentOpenedIds + loaded.filterNot { it in recentOpenedIds })
                            .take(recentOpenedLimit)
                    } else {
                        loaded
                    }
                    recentOpenedIds = merged
                    conversationPaneState = conversationPaneState.copy(recentOpenedIds = merged)
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            try {
                recoverRuntimeRuns()
                importArchivedExternalRuns()
            } finally {
                runtimeRecoveryInProgress.set(false)
            }
        }
    }

    private fun observeRuntimeSelection() {
        scope.launch(Dispatchers.IO) {
            combine(
                RuntimeConfigRepository.selectedProviderIdFlow(),
                RuntimeConfigRepository.selectedModelIdFlow(),
                ProviderRepository.providersFlow(),
            ) { providerId, modelId, providers ->
                Triple(providerId, modelId, providers)
            }
                .distinctUntilChanged()
                .collectLatest { (providerId, modelId, providers) ->
                    withContext(Dispatchers.Main) {
                        this@AgentAppState.providers = providers
                        defaultProviderId = providerId
                        defaultModelId = modelId
                        refreshConversationModel()
                    }
                }
        }
    }

    /**
     * 选择器、思考强度与上下文窗口统一投影自当前会话的有效模型：
     * 会话绑定的模型仍可用时用它，否则用默认模型。回落只影响显示与发送，不改写会话绑定，
     * 模型重新启用后会话自动回到原模型；真正发送后才把实际模型写入绑定。
     */
    private fun refreshConversationModel() {
        val bound = providers.enabledModel(homeState.modelId)
        val borrowVendorEnabled = Prefs.remotePreferencesForUi(EtaApp.serviceInstance)
            ?.getBoolean(Prefs.Keys.AGENT_BORROW_BREENO, false) ?: false
        val pickerState = if (bound != null) {
            AgentModelPickerProjector.project(
                providers, bound.provider.id, bound.model.id, borrowVendorEnabled,
            )
        } else {
            AgentModelPickerProjector.project(
                providers, defaultProviderId, defaultModelId, borrowVendorEnabled,
            )
        }
        modelPickerState = pickerState.copy(isChanging = modelPickerState.isChanging)
        val effective = bound ?: providers.enabledModel(pickerState.selectedModel?.id)
        currentReasoningCapabilities = effective?.let { (provider, model) ->
            RuntimeConfigRepository.reasoningCapabilities(provider, model)
        }
        val resolved = if (isUnboundBlankDraft() && !currentDraftReasoningCustomized) {
            val effort = defaultReasoningEffort(currentReasoningCapabilities)
            homeState.copy(
                thinkingEnabled = effort.enablesReasoning,
                reasoningEffort = effort,
                availableReasoningEfforts = reasoningEffortOptions(effort),
                reasoningCapabilities = currentReasoningCapabilities,
            )
        } else {
            homeState.withCurrentReasoningCapabilities()
        }
        val conversationId = selectedConversationId
        if (conversationId == null) homeState = resolved
        else updateConversation(conversationId, resolved, updateTimestamp = false)
    }

    private fun isUnboundBlankDraft(): Boolean =
        selectedConversationId == null && homeState.messages.isEmpty()

    private fun defaultReasoningEffort(
        capabilities: ModelReasoningCapabilities? = currentReasoningCapabilities,
    ): ReasoningEffort {
        if (!agentBooleanForUi(Prefs.Keys.AGENT_THINKING_ENABLED)) {
            // 直接 OFF：normalize(OFF) 在 OFF 不在可选档位里时会回退到 DEFAULT，导致开关关掉后仍默认思考。
            return ReasoningEffort.OFF
        }
        val requested = Prefs.defaultReasoningEffort(Prefs.localAgentPreferences())
        return capabilities?.normalize(requested) ?: requested
    }

    private fun observeDefaultReasoningPreferences() {
        val prefs = Prefs.localAgentPreferences() ?: return
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key != Prefs.Keys.AGENT_THINKING_ENABLED &&
                key != Prefs.Keys.AGENT_DEFAULT_REASONING_EFFORT
            ) {
                return@OnSharedPreferenceChangeListener
            }
            // 自己刚写出去的值：不回灌，否则会跟会话框的选择互相打架。
            if (publishingReasoningPreference) return@OnSharedPreferenceChangeListener
            scope.launch(Dispatchers.Main.immediate) {
                applyReasoningPreferenceToOpenState()
            }
        }
        localPrefsListener = listener
        prefs.registerOnSharedPreferenceChangeListener(listener)
        scope.coroutineContext[Job]?.invokeOnCompletion {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    /**
     * 设置页改「默认启用思考」或默认档位 → 当前打开的会话（草稿或已绑定会话）立即跟随。
     *
     * 两处本来是同一条全局偏好（[Prefs.Keys.AGENT_THINKING_ENABLED] + 默认档位）的两个视图，
     * 任何一侧改动都写同一份偏好，另一侧监听偏好变化后落到自己身上；目标值与现状一致时直接返回，
     * 自身写入引发的回调因此天然收敛。
     */
    private fun applyReasoningPreferenceToOpenState() {
        val thinkingEnabled = agentBooleanForUi(Prefs.Keys.AGENT_THINKING_ENABLED)
        val target = if (thinkingEnabled) {
            defaultReasoningEffort(currentReasoningCapabilities)
        } else {
            ReasoningEffort.OFF
        }
        val options = reasoningEffortOptions(target)
        if (homeState.reasoningEffort == target &&
            homeState.thinkingEnabled == target.enablesReasoning &&
            homeState.availableReasoningEfforts == options
        ) {
            return
        }
        currentDraftReasoningCustomized = true
        updateCurrentConversation(
            homeState.copy(
                thinkingEnabled = target.enablesReasoning,
                reasoningEffort = target,
                availableReasoningEfforts = options,
            ),
        )
        if (selectedConversationId != null) persistConversations()
    }

    /**
     * 会话框选档 → 回写全局偏好，让设置页的开关与默认档位立刻同步。
     *
     * 关掉思考（OFF）只把开关置 false，保留原默认档位，重新打开时还能回到用户上次选的具体档位；
     * 选中的是具体档位（含 Default）时，开关置 true 并把默认档位一并更新。
     */
    private fun publishReasoningPreference(effort: ReasoningEffort) {
        val prefs = Prefs.localAgentPreferences() ?: return
        publishingReasoningPreference = true
        try {
            val editor = prefs.edit()
                .putBoolean(Prefs.Keys.AGENT_THINKING_ENABLED, effort.enablesReasoning)
            if (effort.enablesReasoning) {
                editor.putString(Prefs.Keys.AGENT_DEFAULT_REASONING_EFFORT, effort.wireValue)
            }
            editor.commit()
        } catch (_: Throwable) {
            // 写失败时保持原偏好不变；会话内已按用户点选生效，不回滚界面。
        } finally {
            publishingReasoningPreference = false
        }
    }

    /**
     * 会话框思考菜单的可选项：能力表声明的档位，必要时补上 OFF。
     *
     * 「默认启用思考」关掉、或当前档位已经是 OFF 时，菜单必须能勾到 OFF；
     * 否则能力表一旦把 OFF 剔掉（模型自报强制思考），用户看到的就是 Default 被勾选、怎么点都关不掉。
     */
    private fun reasoningEffortOptions(current: ReasoningEffort): List<ReasoningEffort> {
        val declared = currentReasoningCapabilities?.selectableEfforts.orEmpty()
        if (declared.isEmpty() || ReasoningEffort.OFF in declared) return declared
        val thinkingEnabled = agentBooleanForUi(Prefs.Keys.AGENT_THINKING_ENABLED)
        return if (!thinkingEnabled || current == ReasoningEffort.OFF) {
            listOf(ReasoningEffort.OFF) + declared
        } else {
            declared
        }
    }

    private fun AgentChatHomeUiState.withCurrentReasoningCapabilities(): AgentChatHomeUiState {
        val capabilities = currentReasoningCapabilities
        val thinkingEnabled = agentBooleanForUi(Prefs.Keys.AGENT_THINKING_ENABLED)
        val normalized = when {
            // 模型根本不给思考能力：保持关闭。
            capabilities == null -> ReasoningEffort.OFF
            // 设置页的开关是全局唯一真相：关掉就一律 OFF。
            // （以前只把 DB 里沿用的 DEFAULT 回落成 OFF，显式选过 high/low 的会话会跟设置对不上。）
            !thinkingEnabled -> ReasoningEffort.OFF
            // 开关打开、会话里存的却是 OFF：视为「跟随默认」，回到默认档位，避免两处显示不一致。
            reasoningEffort == ReasoningEffort.OFF -> defaultReasoningEffort(capabilities)
            else -> capabilities.normalize(reasoningEffort)
        }
        return copy(
            thinkingEnabled = normalized.enablesReasoning,
            reasoningEffort = normalized,
            availableReasoningEfforts = reasoningEffortOptions(normalized),
            reasoningCapabilities = capabilities,
        )
    }

    private val AgentChatHomeUiState.effectiveModelId: String?
        get() = providers.enabledModel(modelId)?.model?.id ?: modelPickerState.selectedModel?.id

    fun refreshRuntimeResults() {
        if (!runtimeRecoveryInProgress.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                recoverRuntimeRuns()
                importArchivedExternalRuns()
            } finally {
                runtimeRecoveryInProgress.set(false)
            }
        }
    }

    /**
     * 手动导出（H5）：默认不含任何密钥（可换设备导入、重填 Key）；
     * [encrypted] 时整包信封加密且带密文凭据快照，只能在本机还原。
     * 明文 Key 没有导出路径。
     */
    suspend fun exportBackup(output: OutputStream, encrypted: Boolean): EtaBackupSummary {
        val secrets = if (encrypted) {
            BackupSecretInclusion.ENCRYPTED_SNAPSHOT
        } else {
            BackupSecretInclusion.EXCLUDE
        }
        val stream = if (encrypted) EtaBackupCrypto.encryptingOutputStream(output) else output
        return stream.use { EtaBackupRepository.export(appContext, it, secrets) }
    }

    /** 手动全量导出：与自动备份共用 [EtaFullBackupArchive]，把 Linux 容器一起打进包。 */
    suspend fun exportFullBackup(
        output: OutputStream,
        includeLinux: Boolean,
        encrypted: Boolean,
    ): EtaFullBackupSummary {
        val secrets = if (encrypted) {
            BackupSecretInclusion.ENCRYPTED_SNAPSHOT
        } else {
            BackupSecretInclusion.EXCLUDE
        }
        val stream = if (encrypted) EtaBackupCrypto.encryptingOutputStream(output) else output
        return stream.use {
            EtaFullBackupArchive.export(
                appContext, it, includeLinuxEnvironment = includeLinux, secrets = secrets,
            )
        }
    }

    suspend fun importBackup(input: InputStream): EtaBackupSummary {
        val locallyBusy = withContext(Dispatchers.Main.immediate) {
            conversationRuns.size > 0 || conversationsById.values.any { it.isStreaming }
        }
        if (locallyBusy) {
            throw IllegalStateException("请先停止正在运行的 Agent 任务")
        }

        val activeRunQuery = withContext(Dispatchers.IO) {
            AgentRuntimeClient(appContext, AndroidAgentLogger).queryActiveRun()
        }
        when (val active = activeRunQuery) {
            is AgentRuntimeClient.ActiveRunQuery.Known -> {
                if (active.runId != null) {
                    throw IllegalStateException("请先停止正在运行的 Agent 任务")
                }
            }
            AgentRuntimeClient.ActiveRunQuery.Unavailable -> {
                throw IllegalStateException("无法确认 Agent Runtime 状态，请稍后重试")
            }
        }

        val pendingPersistence = synchronized(persistenceLock) {
            check(!persistencePaused) { "备份正在导入" }
            persistencePaused = true
            persistenceJob
        }
        var imported = false
        var reloaded = false
        try {
            pendingPersistence?.join()
            return conversationLoadMutex.withLock {
                try {
                    val summary = EtaBackupRepository.import(appContext, input, onCommitted = { imported = true })
                    reloadConversationsAfterBackup()
                    reloaded = true
                    summary
                } catch (failure: Throwable) {
                    if (imported && !reloaded) {
                        try {
                            withContext(NonCancellable) { reloadConversationsAfterBackup() }
                            reloaded = true
                        } catch (reloadFailure: Throwable) {
                            failure.addSuppressed(reloadFailure)
                        }
                    }
                    throw failure
                }
            }
        } finally {
            // 导入已提交但重载失败时内存仍是旧状态，继续暂停，避免覆盖导入结果；重启后按库内数据加载。
            if (!imported || reloaded) {
                synchronized(persistenceLock) { persistencePaused = false }
            }
            // 仅提交前失败才回写旧内存；提交后的清理失败或取消仍以导入数据为准。
            if (!imported) withContext(Dispatchers.Main.immediate + NonCancellable) { persistConversations() }
        }
    }

    private suspend fun reloadConversationsAfterBackup() {
        val snapshot = withContext(Dispatchers.IO) {
            AgentConversationStore.load(appContext)
        }
        withContext(Dispatchers.Main.immediate) {
            selectedConversationId = snapshot.selectedConversationId
            conversationsById = snapshot.conversationsById
            partiallyLoadedConversationIds = snapshot.partiallyLoadedConversationIds.toMutableSet()
            conversationPreviews = snapshot.previews
            conversationTitles = snapshot.titles
            conversationUpdatedAt = snapshot.updatedAt
            conversationPinned = snapshot.pinned
            conversationCategories = snapshot.categories
            conversationCategoryIds = snapshot.categoryIds
            conversationPersistence = AgentConversationPersistence(snapshot)
            fileAttachmentOwnerVersion += 1
            currentDraftReasoningCustomized = false
            homeState = selectedConversationId
                ?.let(conversationsById::get)
                ?: emptyChatState(defaultReasoningEffort(null).enablesReasoning)
            refreshConversationModel()
            conversationPaneState = conversationPaneState.copy(
            recentOpenedIds = recentOpenedIds,
                selectedConversationId = selectedConversationId,
                searchQuery = "",
            )
            refreshConversationSummaries()
        }
    }

    /** 用 checkpoint、终态 outbox 与 active session 一次性对账，避免用进程存活推断 run 状态。 */
    private suspend fun recoverRuntimeRuns() {
        val client = AgentRuntimeClient(appContext, AndroidAgentLogger)
        val checkpoints = withContext(Dispatchers.IO) {
            AgentRunCheckpointStore.list(appContext)
        }
        val initialCompletedQuery = client.queryCompletedRuns()
        if (initialCompletedQuery is AgentRuntimeClient.CompletedRunsQuery.Unavailable) {
            AndroidAgentLogger.warnThrottled("agent_ui_drain_results_failed") {
                "Agent UI pending result recovery failed"
            }
        }
        val initialCompletedRuns =
            (initialCompletedQuery as? AgentRuntimeClient.CompletedRunsQuery.Known)
                ?.runs
                .orEmpty()
        val activeRunQuery = client.queryActiveRun()
        val terminalRaceQuery = if (
            activeRunQuery is AgentRuntimeClient.ActiveRunQuery.Known && checkpoints.isNotEmpty()
        ) {
            client.queryCompletedRuns()
        } else {
            initialCompletedQuery
        }
        val terminalRaceCompletedRuns =
            (terminalRaceQuery as? AgentRuntimeClient.CompletedRunsQuery.Known)
                ?.runs
                .orEmpty()
        val completedRuns = (initialCompletedRuns + terminalRaceCompletedRuns)
            .associateBy { completed ->
                completed.result.runId.ifBlank { completed.handoff.id }
            }
            .values
            .toList()
        val activeStateKnown = activeRunQuery is AgentRuntimeClient.ActiveRunQuery.Known
        val terminalStateKnown = terminalRaceQuery is AgentRuntimeClient.CompletedRunsQuery.Known
        val activeRunId = (activeRunQuery as? AgentRuntimeClient.ActiveRunQuery.Known)?.runId
        val activeRunIds =
            (activeRunQuery as? AgentRuntimeClient.ActiveRunQuery.Known)?.runIds.orEmpty()
        val locallyObservedRunId = withContext(Dispatchers.Main) { currentRunId }
        val plan = AgentRunRecoveryCoordinator.plan(
            checkpoints = checkpoints,
            completedRuns = completedRuns,
            activeStateKnown = activeStateKnown,
            terminalStateKnown = terminalStateKnown,
            activeRunId = activeRunId,
            locallyObservedRunId = locallyObservedRunId,
            activeRunIds = activeRunIds,
        )
        val orphanRewrites = if (activeStateKnown && terminalStateKnown) withContext(Dispatchers.Main) {
            val observed = checkpoints.mapTo(mutableSetOf()) { it.runId }.apply {
                addAll(completedRuns.map { it.result.runId })
                activeRunId?.let(::add)
                addAll(activeRunIds)
                currentRunId?.let(::add)
            }
            conversationsById.flatMap { (id, state) ->
                state.roleplayMessages.pendingRewrites.keys.filterNot { it in observed }.map { id to it }
            }
        } else emptyList()
        if (
            plan.completed.isEmpty() &&
            plan.interrupted.isEmpty() &&
            plan.reattach == null && orphanRewrites.isEmpty()
        ) {
            return
        }

        // 轨迹要落到具体会话上：先把这些会话的历史补齐，别往占位状态里写（#006）。
        buildSet {
            plan.completed.forEach { add(AgentUiHandoffPayload.from(it.result.handoff.payload).conversationId) }
            plan.interrupted.forEach { add(AgentUiHandoffPayload.from(it.handoff.payload).conversationId) }
            orphanRewrites.forEach { add(it.first) }
        }.filter(String::isNotBlank).forEach { awaitConversationLoaded(it) }

        val acknowledgeAfterSave = mutableListOf<String>()
        val removeAfterSave = mutableListOf<String>()
        val changed = withContext(Dispatchers.Main) {
            var stateChanged = false
            plan.completed.forEach { recoveryPlan ->
                val completedRun = recoveryPlan.result
                val runId = completedRun.result.runId.ifBlank { completedRun.handoff.id }
                val payload = AgentUiHandoffPayload.from(completedRun.handoff.payload)
                val conversationId = payload.conversationId
                val state = conversationsById[conversationId] ?: return@forEach
                recoveryPlan.checkpoint?.let { checkpoint ->
                    stateChanged = restoreCheckpointTrace(
                        checkpoint = checkpoint,
                        interrupted = false,
                    ) || stateChanged
                }
                val result = completedRun.result
                val recovery = AgentPendingResultRecovery.apply(
                    state = conversationsById[conversationId] ?: state,
                    runId = runId,
                    result = result,
                    promptSupplement = payload.promptSupplement,
                    supplements = payload.supplements,
                )
                if (recovery.alreadyApplied) {
                    acknowledgeAfterSave += runId
                    return@forEach
                }
                updateConversation(conversationId, recovery.state)
                acknowledgeAfterSave += runId
                stateChanged = true
            }

            plan.interrupted.forEach { checkpoint ->
                removeAfterSave += checkpoint.runId
                stateChanged = restoreCheckpointTrace(
                    checkpoint = checkpoint,
                    interrupted = true,
                ) || stateChanged
            }
            orphanRewrites.forEach { (conversationId, runId) ->
                conversationsById[conversationId]?.let { state ->
                    updateConversation(conversationId, RoleplayConversationReducer.applyRewrite(state, runId,
                        AgentRuntimeWire.RunResult(runId, false, "", "重新生成已中断，原回复已保留。",
                            operation = AgentRuntimeWire.OP_REWRITE_REPLY)))
                    stateChanged = true
                }
            }
            if (stateChanged) refreshConversationSummaries()
            stateChanged || acknowledgeAfterSave.isNotEmpty() || removeAfterSave.isNotEmpty()
        }

        if (changed) {
            val saved = withContext(Dispatchers.Main) { persistConversations() }.await()
            if (saved) {
                acknowledgeAfterSave.forEach(client::ackResult)
                removeAfterSave.forEach { runId ->
                    AgentRunCheckpointStore.remove(appContext, runId)
                }
            }
        }

        plan.reattach?.let { checkpoint ->
            withContext(Dispatchers.Main) { startReattachedRun(checkpoint) }
        }
    }

    /** 把安全事件恢复为 UI 轨迹；半截回复不进入模型 history，设备工具也不会重放。 */
    private fun restoreCheckpointTrace(
        checkpoint: AgentRunCheckpointStore.Checkpoint,
        interrupted: Boolean,
    ): Boolean {
        val runId = checkpoint.runId
        if (runId.isBlank()) return false
        val conversationId = AgentUiHandoffPayload
            .from(checkpoint.handoff.payload)
            .conversationId
        val existing = conversationsById[conversationId] ?: return false
        if (AgentRuntimeHistoryReducer.wasApplied(existing, runId)) return false
        if (checkpoint.operation == AgentRuntimeWire.OP_REWRITE_REPLY) {
            val restored = RoleplayConversationReducer.restorePendingRewrite(existing, runId, checkpoint.rewriteTargetMessageId)
            if (interrupted) updateConversation(conversationId, RoleplayConversationReducer.applyRewrite(
                restored, runId, AgentRuntimeWire.RunResult(runId, false, "", "重新生成已中断，原回复已保留。",
                    operation = AgentRuntimeWire.OP_REWRITE_REPLY, rewriteTargetMessageId = checkpoint.rewriteTargetMessageId),
            )) else updateConversation(conversationId, restored)
            return interrupted || restored != existing
        }

        conversationRuns.bind(runId, conversationId)
        updateConversation(conversationId, existing.copy(isStreaming = true, isCompacting = checkpoint.operation == AgentRuntimeWire.OP_COMPACT))
        restoreRunEvents(runId, checkpoint.events, replayEpochMs = checkpoint.updatedAt)
        flushPendingRunDelta(runId)
        updateRunTrace(runId) { messages ->
            val finalizedThinking = runMessageProjector.finalizeThinking(runId, messages)
            val finalizedText = runMessageProjector.finalizeText(runId, finalizedThinking)
            if (interrupted) {
                val interruptedTools = runMessageProjector.interruptRunningTools(
                    reason = appContext.getString(R.string.system_notice_interrupted),
                    messages = runMessageProjector.finishContextCompaction(runId, finalizedText, "上下文压缩已中断"),
                )
                val noticeId = "interrupted-$runId"
                if (interruptedTools.any { it.id == noticeId }) {
                    interruptedTools
                } else {
                    interruptedTools + SystemNoticeMessageUi(
                        id = noticeId,
                        code = SystemNoticeCode.Interrupted,
                    )
                }
            } else {
                runMessageProjector.finalizeRun(runId, finalizedText)
            }
        }
        if (interrupted && (checkpoint.contextSnapshot != null || checkpoint.transcript.isNotEmpty())) {
            applyConversationHistoryResult(runId, checkpoint.transcript, checkpoint.contextSnapshot, true)
        }
        // 只对普通对话回合提供中断续跑：改写回复与上下文压缩没有可接着跑的剩余步骤。
        if (interrupted && checkpoint.operation == AgentRuntimeWire.OP_CHAT) {
            conversationsById[conversationId]?.let { state ->
                updateConversation(
                    conversationId,
                    state.copy(
                        resumableRun = ResumableRunUiState(
                            runId = runId,
                            interruptedAt = checkpoint.updatedAt,
                            summary = io.github.mangi.eta.ui.model.resumableRunSummary(
                                checkpoint.transcript,
                            ),
                        ),
                    ),
                )
            }
        }
        conversationsById[conversationId]?.let { state ->
            updateConversation(conversationId, RoleplayConversationReducer.linkRun(state, runId))
        }
        setConversationStreaming(runId, false)
        runMessageProjector.clearRun(runId)
        conversationRuns.release(runId)
        conversationUpdatedAt = conversationUpdatedAt +
            (conversationId to checkpoint.updatedAt)
        return true
    }

    private fun startReattachedRun(checkpoint: AgentRunCheckpointStore.Checkpoint) {
        val runId = checkpoint.runId
        val conversationId = AgentUiHandoffPayload
            .from(checkpoint.handoff.payload)
            .conversationId
        val existing = conversationsById[conversationId] ?: return
        if (!hasRunCapacity() || AgentRuntimeHistoryReducer.wasApplied(existing, runId)) return

        conversationRuns.bind(runId, conversationId)
        currentRunId = runId
        val restored = if (checkpoint.operation == AgentRuntimeWire.OP_REWRITE_REPLY) {
            RoleplayConversationReducer.restorePendingRewrite(existing, runId, checkpoint.rewriteTargetMessageId)
        } else existing
        updateConversation(conversationId, restored.copy(isStreaming = true, isCompacting = checkpoint.operation == AgentRuntimeWire.OP_COMPACT))
        refreshConversationSummaries()
        currentRunJob = scope.launch(Dispatchers.IO) {
            val client = AgentRuntimeClient(appContext, AndroidAgentLogger)
            val outcome = client.attachRun(
                runId = runId,
                onReplay = { events -> restoreRunEvents(runId, events, replayEpochMs = System.currentTimeMillis()) },
                onEvent = { event -> enqueueRunEvent(runId, event) },
            )
            when (outcome) {
                is AgentRuntimeClient.AttachOutcome.Completed -> withContext(Dispatchers.Main) {
                    applyRunResult(
                        runId = runId,
                        result = outcome.result,
                        acknowledgeRuntimeResult = true,
                    )
                }
                AgentRuntimeClient.AttachOutcome.NotActive -> {
                    withContext(Dispatchers.Main) {
                        // 判据看登记表而不是全局 currentRunId：并发时这里可能已经不是「当前」那个 run。
                        if (conversationRuns.containsRun(runId)) {
                            if (currentRunId == runId) {
                                currentRunId = null
                                currentRunJob = null
                            }
                            setConversationStreaming(runId, false)
                            conversationRuns.release(runId)
                        }
                    }
                    recoverRuntimeRuns()
                }
                AgentRuntimeClient.AttachOutcome.Unavailable -> withContext(Dispatchers.Main) {
                    if (conversationRuns.containsRun(runId)) {
                        if (currentRunId == runId) {
                            currentRunId = null
                            currentRunJob = null
                        }
                        setConversationStreaming(runId, false)
                        conversationRuns.release(runId)
                        refreshConversationSummaries()
                    }
                }
            }
        }
    }

    private suspend fun importArchivedExternalRuns() {
        backfillExternalSourceCategories()
        val archivedRuns = withContext(Dispatchers.IO) {
            AgentRunArchiveStore.list(appContext)
                .filter { AgentExternalArchivePayload.from(it.handoff.payload) != null }
        }
        if (archivedRuns.isEmpty()) return

        withContext(Dispatchers.Main) {
            val importedRunIds = archivedRuns.mapNotNull { archivedRun ->
                importExternalRun(archivedRun)
            }
            refreshConversationSummaries()
            persistConversations {
                importedRunIds.forEach { runId ->
                    AgentRunArchiveStore.remove(appContext, runId)
                }
            }
        }
    }

    suspend fun openAssistantConversation(
        conversationKey: String,
        source: String = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
    ): Boolean = openArchivedConversation(source, conversationKey)

    /** 打开外部入口按 [source] 与 [conversationKey] 归档的会话；先导入尚未入库的归档结果。 */
    suspend fun openArchivedConversation(source: String, conversationKey: String): Boolean {
        if (source.isBlank() || conversationKey.isBlank()) return false
        if (source != AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) importArchivedExternalRuns()
        return withContext(Dispatchers.Main.immediate) {
            val conversationId = if (source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) {
                conversationKey
            } else {
                archiveConversationId(source = source, conversationKey = conversationKey)
            }
            if (conversationsById[conversationId] == null) {
                false
            } else {
                selectConversation(conversationId)
                true
            }
        }
    }

    private fun importExternalRun(archivedRun: AgentRunArchiveStore.ArchivedRun): String? {
        val runId = archivedRun.result.runId.ifBlank { archivedRun.handoff.id }
        if (runId.isBlank()) return null
        val payload = AgentExternalArchivePayload.from(archivedRun.handoff.payload) ?: return null
        val conversationId = archiveConversationId(
            source = archivedRun.handoff.source,
            conversationKey = payload.conversationKey,
        )
        val archivedEffort = payload.reasoningEffort
            ?: payload.thinkingEnabled?.let(ReasoningEffort::fromLegacy)
            ?: defaultReasoningEffort(null)
        val existingState = conversationsById[conversationId] ?: emptyChatState(
            archivedEffort.enablesReasoning
        ).copy(reasoningEffort = archivedEffort)
        val alreadyImported = AgentRuntimeHistoryReducer.wasApplied(existingState, runId) ||
            existingState.messages.any {
                it is AgentMessageUi &&
                    (it.id == "assistant-$runId" || it.id.startsWith("assistant-$runId-")) &&
                    !it.isStreaming
            }
        if (alreadyImported) return runId

        // 小布等外部入口进来的会话自动归到对应分类；用户已经手动归类过的不覆盖。
        if (conversationCategoryIds[conversationId] == null) {
            autoCategoryForSource(archivedRun.handoff.source)?.let { categoryId ->
                conversationCategoryIds = conversationCategoryIds + (conversationId to categoryId)
            }
        }

        if (conversationTitles[conversationId].isNullOrBlank()) {
            conversationTitles = conversationTitles + (conversationId to payload.title)
        }
        conversationRuns.bind(runId, conversationId)
        val isAgentInitiated = payload.agentInitiated && payload.userText.isBlank()
        val baseState = if (isAgentInitiated) {
            existingState
        } else {
            ExternalConversationHistory.appendUser(existingState, runId, payload.userText)
        }
        val proactiveLead = if (payload.agentInitiated || payload.dispatchId != null) {
            buildProactiveLeadFromArchivePayload(payload, existingState.proactiveLead)
        } else {
            existingState.proactiveLead
        }
        updateConversation(
            conversationId,
            baseState.copy(
                input = "",
                isStreaming = true,
                thinkingEnabled = archivedEffort.enablesReasoning,
                reasoningEffort = archivedEffort,
                pendingImages = emptyList(),
                proactiveLead = proactiveLead,
                messages = existingState.messages +
                    (if (isAgentInitiated) emptyList() else listOf(
                        UserMessageUi(
                            id = "user-$runId",
                            content = payload.userText,
                            images = archivedRun.userImagePreviews,
                            createdAt = System.currentTimeMillis(),
                        ),
                    )) +
                    AgentMessageUi(
                        id = "assistant-$runId",
                        content = "",
                        isStreaming = true,
                        renderMarkdown = false,
                        createdAt = System.currentTimeMillis(),
                    ),
            )
        )
        archivedRun.events.forEach { event -> applyRunEvent(runId, event) }
        applyRunResult(runId, archivedRun.result)
        conversationUpdatedAt = conversationUpdatedAt + (conversationId to archivedRun.createdAt)
        return runId
    }

    fun updateThinkingEnabled(enabled: Boolean) {
        updateReasoningEffort(ReasoningEffort.fromLegacy(enabled))
    }

    fun updateReasoningEffort(effort: ReasoningEffort) {
        currentDraftReasoningCustomized = true
        val normalized = when {
            // 用户显式点了 Off：这就是明确意图，不再交给 normalize 回退成 DEFAULT。
            effort == ReasoningEffort.OFF -> ReasoningEffort.OFF
            else -> currentReasoningCapabilities?.normalize(effort) ?: ReasoningEffort.OFF
        }
        // 先落全局偏好，再刷新会话状态：菜单可选档位依赖开关值，顺序反了会多算一版。
        publishReasoningPreference(normalized)
        updateCurrentConversation(
            homeState.copy(
                thinkingEnabled = normalized.enablesReasoning,
                reasoningEffort = normalized,
                availableReasoningEfforts = reasoningEffortOptions(normalized),
                reasoningCapabilities = currentReasoningCapabilities,
            )
        )
        if (selectedConversationId != null) persistConversations()
    }

    /** 会话运行模式循环：0=普通、1=计划、2=目标。 */
    fun updateRunMode(newMode: Int) {
        // 值域保护：三态只有 0/1/2。越界值会让 chip 文案落到 else 分支、面板判定也错位。
        val mode = newMode.coerceIn(AGENT_RUN_MODE_NORMAL, AGENT_RUN_MODE_GOAL)
        if (homeState.runMode == mode) return
        // 从普通切走＝新开一轮，旧计划清单必须清空；PLAN↔GOAL 之间交叉切换是同一轮，
        // 清单继续沿用，不清空。
        // 目标三件套（描述/步骤/验收条件）都不随模式切换清空：它是用户对本会话终点的
        // 设定，重新切回目标时还要用。旧实现在这里清 goalSteps/goalCriteria，
        // 用户手动保存的目标只要模式循环点过普通再回目标，验收条件就没了
        // （真机复现「保存不回显、编辑为空」的一条路径）。
        // 真正要作废旧目标时由用户点面板叉号，或模型在新一轮 update_goal 覆盖。
        // planMode 不再单独存：它由 runMode 派生，这里只改 runMode 一份事实，
        // 运行时读到的 planMode 自然跟着变（之前两份各存一份，这就是切了不生效的根因）。
        if (homeState.runMode == AGENT_RUN_MODE_NORMAL) {
            updateCurrentConversation(
                homeState.copy(
                    runMode = mode,
                    planSteps = emptyList(),
                ),
            )
        } else {
            updateCurrentConversation(homeState.copy(runMode = mode))
        }
        if (selectedConversationId != null) persistConversations()
    }

    /** 兼容保留：会话框开关（二态）也写普通/计划，目标模式由 [updateRunMode] 三态循环走。 */
    fun updatePlanMode(enabled: Boolean) {
        updateRunMode(if (enabled) AGENT_RUN_MODE_PLAN else AGENT_RUN_MODE_NORMAL)
    }

    /** `update_plan` 回传的清单：只在真的变了时改状态，避免每次重组都刷新会话时间戳。 */
    fun updatePlanSteps(steps: List<PlanStepUi>) {
        if (homeState.planSteps == steps) return
        updateCurrentConversation(homeState.copy(planSteps = steps), updateTimestamp = false)
        if (selectedConversationId != null) persistConversations()
    }

    /** 任务清单右上角叉号：清掉本会话的计划清单，消息与 run 状态都不动。 */
    fun clearPlan() {
        if (homeState.planSteps.isEmpty()) return
        updateCurrentConversation(homeState.copy(planSteps = emptyList()), updateTimestamp = false)
        if (selectedConversationId != null) persistConversations()
    }

    /**
     * 用户在目标面板里手改目标：目标描述与验收条件一起写回当前会话。
     *
     * 手改是用户意图，优先级高于模型上一轮 update_goal 的快照：这里直接覆盖，
     * 不写 updateTimestamp——改的是面板内容，不是新消息，别让会话在列表里往上跳。
     */
    fun updateGoal(goalText: String, criteriaLines: List<String>) {
        // 归一/校验/合并验收状态走 applyManualGoalEdit 纯函数（单测锁定）；
        // 无效编辑返回 null 不落库，弹窗侧已把保存按钮锁在「两者齐全」上。
        val edited = io.github.mangi.eta.ui.model.applyManualGoalEdit(
            homeState, goalText, criteriaLines,
        ) ?: return
        if (edited === homeState) return
        val text = edited.goalText
        if (selectedConversationId == null) {
            // 还没发送过的新会话没有会话行：旧实现只改内存 homeState 且不落库，
            // 切走/重启后刚保存的目标就没了。保存目标是明确的持久化意图，
            // 这里直接分配会话 id 落库，标题用目标首段（用户在列表里能认出这条会话）。
            val conversationId = allocateConversationId()
            selectedConversationId = conversationId
            conversationTitles = conversationTitles + (conversationId to text.take(24))
            conversationPaneState = conversationPaneState.copy(
                recentOpenedIds = recentOpenedIds,
                selectedConversationId = conversationId,
            )
        }
        // 直写内存真源再落库：不经 updateConversation 的占位保护分支——
        // 那条分支按 messages 是否为空决定接住哪些字段，手动保存目标时
        // 消息为空，占位会话的旧状态可能把刚保存的目标盖回去（面板占位、
        // 再开编辑为空）。目标三件套以用户刚保存的值为准，消息/历史不动：
        // 已有会话条目时只替换目标字段，新会话则整份写入。
        val conversationId = selectedConversationId
        if (conversationId == null) {
            homeState = edited
        } else {
            val existing = conversationsById[conversationId]
            val merged = if (existing == null) {
                edited
            } else {
                existing.copy(
                    runMode = edited.runMode,
                    goalText = edited.goalText,
                    goalSteps = edited.goalSteps,
                    goalCriteria = edited.goalCriteria,
                )
            }
            conversationsById = conversationsById + (conversationId to merged)
            homeState = merged
            conversationPaneState = conversationPaneState.copy(
                selectedConversationId = conversationId,
            )
        }
        persistConversations()
        refreshConversationSummaries()
    }

    /** 目标面板右上角叉号：清掉目标描述与目标步骤，保留 runMode——面板切回「尚未设定」。 */
    fun clearGoal() {
        if (homeState.goalText.isEmpty() && homeState.goalSteps.isEmpty() && homeState.goalCriteria.isEmpty()) return
        updateCurrentConversation(
            homeState.copy(goalText = "", goalSteps = emptyList(), goalCriteria = emptyList()),
            updateTimestamp = false,
        )
        if (selectedConversationId != null) persistConversations()
    }

    /**
     * 聊天内切换同时改当前会话绑定与默认模型；默认模型供新会话和系统助手入口使用。
     *
     * 运行中也能切：当前 run 在启动时已快照模型，这里改的是会话绑定，从下一轮生效。
     * 以前 isStreaming 直接 return，用户只能干等任务结束才能换模型，表现就是「选不了」。
     */
    fun testModel(model: AgentModelOptionUi) {
        modelTestStates = modelTestStates.withModelTestState(model.id, ModelTestState(running = true))
        val provider = providers.firstOrNull { it.id == model.providerId }
        if (provider == null) {
            modelTestStates = modelTestStates.withModelTestState(
                model.id,
                ModelTestState(
                    running = false,
                    result = ModelTestResult(
                        success = false,
                        latencyMs = 0,
                        message = "未找到模型供应商配置",
                        errorDetail = "providerId=${model.providerId}",
                    ),
                ),
            )
            return
        }
        scope.launch(Dispatchers.IO) {
            val result = ModelTestRunner.run(provider, model.modelId)
            withContext(Dispatchers.Main) {
                modelTestStates = modelTestStates.withModelTestState(
                    model.id,
                    ModelTestState(running = false, result = result),
                )
            }
        }
    }

    /** 点行内红色感叹号：带上模型名打开失败详情，方便一眼看出是哪个模型挂了。 */
    fun showModelTestDetail(model: AgentModelOptionUi) {
        val result = modelTestStates[model.id]?.result ?: return
        modelTestDetail = ModelTestDetail(modelName = model.displayName, result = result)
    }

    fun dismissModelTestDetail() {
        modelTestDetail = null
    }

    /**
     * 召唤/取消专家后同步 UI 状态。
     *
     * 专家本身由 [io.github.mangi.eta.agent.expert.ExpertStore] 落 Prefs，每轮请求开头会重新读，
     * 所以这里只需要递增一个版本号触发重组，让输入栏图标与会话提示立刻反映新专家，
     * 不用等下一轮消息回来。
     */
    fun refreshExpertBinding() {
        expertBindingVersion += 1
    }

    /** 输入栏专家图标的刷新信号；没有实际数据，只用来触发重组。 */
    var expertBindingVersion by mutableStateOf(0)
        private set

    fun selectModel(modelId: String, notifyNextTurn: Boolean = true) {
        if (
            modelPickerState.isChanging ||
            modelPickerState.selectedModel?.id == modelId
        ) {
            return
        }
        val running = homeState.isStreaming
        updateCurrentConversation(homeState.copy(modelId = modelId))
        refreshConversationModel()
        if (selectedConversationId != null) persistConversations()
        if (running && notifyNextTurn) {
            Toast.makeText(
                appContext,
                appContext.getString(
                    R.string.chat_model_switch_next_turn,
                    modelPickerState.selectedModel?.displayName ?: modelId,
                ),
                Toast.LENGTH_SHORT,
            ).show()
        }
        modelPickerState = modelPickerState.copy(isChanging = true)
        scope.launch(Dispatchers.IO) {
            try {
                RuntimeConfigRepository.setSelectedModelId(modelId)
                RuntimeConfigRepository.syncToRemotePreferences(EtaApp.serviceInstance)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(appContext, appContext.getString(R.string.state_ui_model_switching_failed_please_try_again_later_4af439), Toast.LENGTH_SHORT).show()
                }
            } finally {
                withContext(Dispatchers.Main) {
                    modelPickerState = modelPickerState.copy(isChanging = false)
                }
            }
        }
    }

    fun updateSearchQuery(query: String) {
        conversationPaneState = conversationPaneState.copy(
            recentOpenedIds = recentOpenedIds,searchQuery = query)
        refreshConversationSummaries()
    }

    /** 搜索跳转令牌：让同一条命中消息也能被重复定位。 */
    private var searchJumpToken = 0L

    /** 搜索跳转已被界面消费（已滚到命中消息）：立即清空，避免重组时反复跳回。 */
    fun consumeSearchJump() {
        if (homeState.searchJump != null) homeState = homeState.copy(searchJump = null)
    }

    /**
     * 执行内置命令。
     *
     * 返回 true 表示这条输入已经被命令消费，不再走模型；false 交给上层当普通文本处理。
     * 带副作用的命令第一次调用只弹确认卡，确认后用 confirmed = true 再进来一次。
     */
    fun runAgentCommand(command: AgentCommand, args: String, confirmed: Boolean = false): Boolean {
        if (command.requiresConfirmation && !confirmed) {
            val usage = if (args.isBlank()) "/" + command.name else "/" + command.name + " " + args
            homeState = homeState.copy(
                commandConfirm = CommandConfirmUi(
                    title = appContext.getString(R.string.agent_command_confirm_title, usage),
                    detail = command.summary,
                    commandName = command.name,
                    payload = usage,
                ),
            )
            return true
        }
        return when (command.name) {
            AgentCommands.NEW -> {
                createConversation()
                true
            }

            AgentCommands.COMPACT -> {
                compactCurrentContext()
                true
            }

            AgentCommands.MODEL -> {
                resolveModelCommand(args)
                true
            }

            AgentCommands.EFFORT -> {
                resolveEffortCommand(args)
                true
            }

            AgentCommands.STOP -> {
                stopCurrentRun()
                true
            }

            AgentCommands.PAUSE -> {
                pauseCurrentRun()
                true
            }

            AgentCommands.RESUME -> {
                resumeCurrentRun()
                true
            }

            AgentCommands.RENAME -> {
                val name = args.trim()
                val target = selectedConversationId
                if (name.isBlank()) {
                    showCommandResult(
                        CommandResultUi(
                            title = appContext.getString(R.string.agent_command_rename_usage),
                            isError = true,
                        ),
                    )
                } else if (target != null) {
                    renameConversation(target, name)
                    showCommandResult(
                        CommandResultUi(appContext.getString(R.string.agent_command_rename_done, name)),
                    )
                }
                true
            }

            AgentCommands.STATUS -> {
                showCommandResult(statusResult())
                true
            }

            AgentCommands.SKILLS -> {
                openSkillsPalette()
                true
            }

            AgentCommands.HELP -> {
                // /help 不再弹一句话：直接把面板展开成全量清单，可滚动、可点选。
                openHelpPalette()
                true
            }

            else -> if (command.kind == AgentCommandKind.Skill) runSkillCommand(command, args) else false
        }
    }

    /** 命令结果卡：多行、停留到用户手动关掉，不再用一闪而过的 toast。 */
    fun showCommandResult(result: CommandResultUi) {
        updateCurrentConversation(homeState.copy(commandResult = result), updateTimestamp = false)
    }

    fun dismissCommandResult() {
        if (homeState.commandResult == null) return
        updateCurrentConversation(homeState.copy(commandResult = null), updateTimestamp = false)
    }

    /** 面板主动展开时点选条目：模型直接切，命令按既有规则执行或补全。 */
    fun runPaletteEntry(entryKey: String) {
        // 前缀面板的条目没有进 commandPalette，按 key 现查一次。
        val entry = commandPalette?.entries?.firstOrNull { it.key == entryKey }
            ?: entryFromKey(entryKey)
            ?: return
        when (val payload = entry.payload) {
            is AgentPalettePayload.SwitchModel -> {
                commandPalette = null
                val target = modelPickerState.providerGroups
                    .flatMap { it.models }
                    .firstOrNull { it.id == payload.modelId }
                if (modelPickerState.isChanging) {
                    showCommandResult(
                        CommandResultUi(
                            appContext.getString(R.string.agent_command_model_busy),
                            isError = true,
                        ),
                    )
                } else {
                    // 运行中也允许切：只是下一轮生效，命令面板照样给结论。
                    val running = homeState.isStreaming
                    selectModel(payload.modelId, notifyNextTurn = false)
                    showCommandResult(
                        CommandResultUi(
                            if (running) {
                                appContext.getString(
                                    R.string.chat_model_switch_next_turn,
                                    target?.displayName ?: payload.modelId,
                                )
                            } else {
                                appContext.getString(
                                    R.string.agent_command_model_switched,
                                    target?.displayName ?: payload.modelId,
                                )
                            },
                        ),
                    )
                }
            }

            is AgentPalettePayload.Run -> {
                commandPalette = null
                val command = payload.command
                if (command.kind == AgentCommandKind.Skill || command.argHint != null) {
                    // 需要补参数：把 `/名字 ` 写回输入框并聚焦，用户接着补一句就能发。
                    updateCurrentConversation(
                        homeState.copy(
                            input = "/" + command.name + " ",
                            inputSyncVersion = homeState.inputSyncVersion + 1,
                        ),
                        updateTimestamp = false,
                    )
                } else {
                    val consumed = runAgentCommand(command, "", confirmed = true)
                    if (consumed) {
                        updateCurrentConversation(
                            homeState.copy(input = "", inputResetToken = homeState.inputResetToken + 1),
                            updateTimestamp = false,
                        )
                    }
                }
            }
        }
    }

    fun closeCommandPalette() {
        commandPalette = null
    }

    /** 长按面板条目：列表里只显示两行描述，完整说明摊到结果卡里看。 */
    fun showPaletteEntryDetail(entryKey: String) {
        val entry = commandPalette?.entries?.firstOrNull { it.key == entryKey }
            ?: entryFromKey(entryKey)
            ?: return
        showCommandResult(
            CommandResultUi(
                title = entry.title,
                lines = entry.subtitle.split("\n").filter { it.isNotBlank() },
            ),
        )
    }

    /** 按条目 key 现查：`cmd:名字` 查命令表，`model:id` 查模型清单。 */
    private fun entryFromKey(key: String): AgentPaletteEntry? = when {
        key.startsWith("cmd:") -> agentCommands
            .firstOrNull { it.name == key.removePrefix("cmd:") }
            ?.let { command -> commandPaletteEntries(listOf(command)).firstOrNull() }
        key.startsWith("model:") -> modelPalette()?.entries?.firstOrNull { it.key == key }
        else -> null
    }

    private fun openHelpPalette() {
        val builtInSection = appContext.getString(R.string.agent_palette_section_builtin)
        val skillSection = appContext.getString(R.string.agent_palette_section_skills)
        val builtIns = agentCommands.filter { it.kind == AgentCommandKind.BuiltIn }
        val skills = agentCommands.filter { it.kind != AgentCommandKind.BuiltIn }
        val entries = commandPaletteEntries(builtIns).map { it.copy(section = builtInSection) } +
            commandPaletteEntries(skills).map { it.copy(section = skillSection) }
        commandPalette = CommandPaletteUi(
            title = appContext.getString(R.string.agent_palette_help_title),
            entries = entries,
        )
    }

    private fun openSkillsPalette() {
        val skills = agentCommands.filter { it.kind == AgentCommandKind.Skill }
        if (skills.isEmpty()) {
            showCommandResult(
                CommandResultUi(appContext.getString(R.string.agent_command_skills_empty), isError = true),
            )
            commandPalette = null
            return
        }
        commandPalette = CommandPaletteUi(
            title = appContext.getString(R.string.agent_palette_skills_title),
            entries = commandPaletteEntries(skills),
        )
    }

    /** 模型清单；没有可用模型时返回 null，由调用方给结果卡。 */
    private fun modelPalette(): CommandPaletteUi? {
        val selectedId = modelPickerState.selectedModel?.id
        val entries = modelPickerState.providerGroups.flatMap { group ->
            group.models.map { model ->
                AgentPaletteEntry(
                    key = "model:" + model.id,
                    title = model.displayName,
                    subtitle = model.modelId,
                    payload = AgentPalettePayload.SwitchModel(model.id),
                    section = group.providerName,
                    current = model.id == selectedId,
                )
            }
        }
        if (entries.isEmpty()) return null
        return CommandPaletteUi(
            title = appContext.getString(R.string.agent_palette_models_title),
            entries = entries,
        )
    }

    /** 技能调用留痕：消息流里的居中胶囊，不参与模型上下文。 */
    private fun appendCommandNote(text: String) {
        val notice = SystemNoticeMessageUi(
            id = "command-note-" + UUID.randomUUID(),
            code = SystemNoticeCode.CommandNote,
            detail = text,
        )
        updateCurrentConversation(
            homeState.copy(messages = homeState.messages + notice),
            updateTimestamp = false,
        )
    }

    /**
     * 技能命令：把 SKILL.md 正文内联成技能块，带着任务描述发出去。
     *
     * 正文在 IO 线程读取，回到主线程发送；返回 true 表示这条输入已被命令消费。
     * 没带任务描述时只提示一句、不发送，草稿由调用方保留。
     */
    private fun runSkillCommand(command: AgentCommand, args: String): Boolean {
        val skillId = command.skillId ?: return false
        val task = args.trim()
        if (task.isEmpty()) {
            showCommandResult(
                CommandResultUi(
                    title = appContext.getString(R.string.agent_command_skill_need_task, command.name),
                    isError = true,
                ),
            )
            return true
        }
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    // 显式调用不看开关：技能关了也能用，只是不会自动出现在提示词索引里。
                    val entry = SkillRuntime.createIndexService(appContext)
                        .listSkillsForManagement()
                        .firstOrNull { it.id == skillId && it.installed }
                        ?: error("未找到技能：$skillId")
                    val resolved = SkillRuntime.createLoader(appContext)
                        .load(entry, "用户通过斜杠命令调用")
                        ?: error("读取 SKILL.md 失败：${entry.skillFilePath}")
                    val body = resolved.bodyMarkdown.trim()
                    val truncated = body.length > AgentSkillCommandPromptCodec.BodyLimit
                    LoadedSkillCommand(
                        prompt = AgentSkillCommandPromptCodec.format(
                            skillId = entry.id,
                            skillName = entry.name,
                            skillPath = entry.skillFilePath,
                            body = if (truncated) body.take(AgentSkillCommandPromptCodec.BodyLimit) else body,
                            truncated = truncated,
                            request = task,
                        ),
                        skillName = entry.name,
                        enabled = entry.enabled,
                        truncated = truncated,
                    )
                }
            }
            loaded.onSuccess { result ->
                withContext(Dispatchers.Main.immediate) {
                    if (!result.enabled) {
                        appendCommandNote(
                            appContext.getString(R.string.agent_command_skill_disabled_note, result.skillName),
                        )
                    }
                    if (result.truncated) {
                        appendCommandNote(
                            appContext.getString(
                                R.string.agent_command_skill_truncated_note,
                                result.skillName,
                                AgentSkillCommandPromptCodec.BodyLimit,
                            ),
                        )
                    }
                    sendCurrentMessage(result.prompt)
                }
            }.onFailure { throwable ->
                withContext(Dispatchers.Main.immediate) {
                    showCommandResult(
                        CommandResultUi(
                            title = appContext.getString(
                                R.string.agent_command_skill_load_failed,
                                throwable.message ?: skillId,
                            ),
                            isError = true,
                        ),
                    )
                }
            }
        }
        return true
    }

    /** 技能正文加载结果：正文块 + 需要留痕的状态（关着的技能、正文被截断）。 */
    private data class LoadedSkillCommand(
        val prompt: String,
        val skillName: String,
        val enabled: Boolean,
        val truncated: Boolean,
    )

    /** 确认卡上的两个按钮：确认则真正执行，取消只收起卡片。 */
    fun resolveCommandConfirm(accept: Boolean) {
        val confirm = homeState.commandConfirm ?: return
        homeState = homeState.copy(commandConfirm = null)
        if (!accept) return
        val command = confirm.commandName?.let { name ->
            agentCommands.firstOrNull { it.name == name }
        }
        if (command != null) {
            val args = (parseAgentCommand(confirm.payload, agentCommands) as? AgentCommandInput.Run)?.args.orEmpty()
            runAgentCommand(command, args, confirmed = true)
        } else {
            // 未知命令按原文发送：// 转义后重新走一遍，避免再次被当成命令。
            sendCurrentMessage("//" + confirm.payload.removePrefix("/"))
        }
    }

    /** 挂上一条 @ 引用：最多 3 条，重复的直接忽略。 */
    fun attachMessageReference(reference: MessageReferenceUi) {
        val current = homeState.pendingMessageRefs
        if (current.any { it.messageId == reference.messageId }) return
        if (current.size >= MessageReferenceLimit) {
            Toast.makeText(
                appContext,
                appContext.getString(R.string.chat_mention_limit, MessageReferenceLimit),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        updateCurrentConversation(homeState.copy(pendingMessageRefs = current + reference))
    }

    fun removeMessageReference(messageId: String) {
        val current = homeState.pendingMessageRefs
        if (current.none { it.messageId == messageId }) return
        updateCurrentConversation(
            homeState.copy(pendingMessageRefs = current.filterNot { it.messageId == messageId }),
        )
    }

    /** 长按技能栏加入会话引用：异步加载 SKILL.md 正文并预格式化成 <skill_command> 块，发送时直接拼接。 */
    fun attachSkillReference(skillId: String, name: String) {
        val current = homeState.pendingSkillRefs
        if (current.any { it.skillId == skillId }) return
        scope.launch {
            val block = withContext(Dispatchers.IO) {
                runCatching {
                    val entry = SkillRuntime.createIndexService(appContext)
                        .listSkillsForManagement()
                        .firstOrNull { it.id == skillId && it.installed }
                        ?: return@runCatching null
                    val resolved = SkillRuntime.createLoader(appContext)
                        .load(entry, "用户长按技能栏加入会话引用")
                        ?: return@runCatching null
                    val body = resolved.bodyMarkdown.trim()
                    val truncated = body.length > AgentSkillCommandPromptCodec.BodyLimit
                    AgentSkillCommandPromptCodec.format(
                        skillId = entry.id,
                        skillName = entry.name,
                        skillPath = entry.skillFilePath,
                        body = if (truncated) body.take(AgentSkillCommandPromptCodec.BodyLimit) else body,
                        truncated = truncated,
                        request = "",
                    )
                }.getOrNull()
            }
            if (block == null) {
                Toast.makeText(
                    appContext,
                    appContext.getString(R.string.agent_command_skill_load_failed, name),
                    Toast.LENGTH_SHORT,
                ).show()
                return@launch
            }
            val refs = homeState.pendingSkillRefs
            updateCurrentConversation(
                homeState.copy(pendingSkillRefs = refs + SkillReferenceUi(skillId, name, block)),
            )
            Toast.makeText(
                appContext,
                "已把「$name」加入会话引用",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    /** 长按 MCP 服务器加入会话引用：把服务器与可用工具渲染成 <mcp_server> 块，发送时拼在最前。 */
    fun attachMcpReference(serverId: String, name: String) {
        if (homeState.pendingSkillRefs.any { it.skillId == serverId && it.kind == SkillReferenceKind.McpServer }) return
        scope.launch {
            val block = withContext(Dispatchers.IO) {
                runCatching {
                    val server = io.github.mangi.eta.data.repository.McpServerRepository.serverById(serverId)
                        ?: return@runCatching null
                    AgentSkillCommandPromptCodec.formatMcpServerReference(
                        serverId = server.id,
                        serverName = server.name,
                        toolNames = server.activeTools.map { it.name },
                        request = "",
                    )
                }.getOrNull()
            }
            if (block == null) {
                Toast.makeText(appContext, "无法读取 MCP 服务器「$name」", Toast.LENGTH_SHORT).show()
                return@launch
            }
            updateCurrentConversation(
                homeState.copy(
                    pendingSkillRefs = homeState.pendingSkillRefs + SkillReferenceUi(
                        skillId = serverId,
                        name = name,
                        promptBlock = block,
                        kind = SkillReferenceKind.McpServer,
                    ),
                ),
            )
            Toast.makeText(appContext, "已把 MCP「$name」加入会话引用", Toast.LENGTH_SHORT).show()
        }
    }

    fun removeSkillReference(skillId: String) {
        val current = homeState.pendingSkillRefs
        if (current.none { it.skillId == skillId }) return
        updateCurrentConversation(
            homeState.copy(pendingSkillRefs = current.filterNot { it.skillId == skillId }),
        )
    }

    private fun buildMessageReferenceBlock(
        references: List<MessageReferenceUi>,
        messages: List<AgentChatMessageUi>,
    ): String {
        if (references.isEmpty()) return ""
        val builder = StringBuilder()
        references.forEach { reference ->
            val text = messages.firstOrNull { it.id == reference.messageId }?.let { message ->
                when (message) {
                    is UserMessageUi -> message.content
                    is AgentMessageUi -> message.content
                    else -> null
                }
            }?.trim().orEmpty()
            if (text.isEmpty()) return@forEach
            val clipped = if (text.length <= MessageReferenceInlineLimit) {
                text
            } else {
                text.take(MessageReferenceInlineLimit).trimEnd() + "…"
            }
            builder.append("[引用 #").append(reference.sequence)
                .append(if (reference.fromUser) " · 我" else " · Eta")
                .append("]「").append(clipped).append("」\n")
        }
        if (builder.isEmpty()) return ""
        // 被引用内容可能已经被上下文压缩摘掉了，给模型一条回到原文的路。
        builder.append("（引用的原文可能已被摘要，需要更多上下文时可用 conversation_history 按关键词检索）\n")
        return builder.toString()
    }

    private fun resolveModelCommand(args: String) {
        val query = args.trim()
        val models = modelPickerState.providerGroups.flatMap { it.models }
        if (query.isBlank()) {
            // 不带参数：面板列模型，点一条直接切；不再是两秒就消失的名字列表。
            val palette = modelPalette()
            if (palette == null) {
                showCommandResult(
                    CommandResultUi(appContext.getString(R.string.agent_command_model_empty), isError = true),
                )
            } else {
                commandPalette = palette
            }
            return
        }
        val hit = models.firstOrNull { it.id == query }
            ?: models.firstOrNull { it.modelId.equals(query, ignoreCase = true) }
            ?: models.firstOrNull { it.displayName.contains(query, ignoreCase = true) }
        if (hit == null) {
            showCommandResult(
                CommandResultUi(appContext.getString(R.string.agent_command_model_missing, query), isError = true),
            )
        } else {
            commandPalette = null
            selectModel(hit.id)
            showCommandResult(
                CommandResultUi(appContext.getString(R.string.agent_command_model_switched, hit.displayName)),
            )
        }
    }

    private fun resolveEffortCommand(args: String) {
        val value = args.trim().lowercase()
        val current = homeState.reasoningEffort
        if (value.isBlank()) {
            showCommandResult(
                CommandResultUi(
                    title = appContext.getString(R.string.agent_command_effort_title),
                    lines = ReasoningEffort.entries.map { effort ->
                        (if (effort == current) "· " else "  ") + effort.wireValue
                    },
                ),
            )
            return
        }
        val effort = ReasoningEffort.entries.firstOrNull {
            it.wireValue.equals(value, ignoreCase = true) || it.displayName.equals(value, ignoreCase = true)
        }
        if (effort == null) {
            showCommandResult(
                CommandResultUi(appContext.getString(R.string.agent_command_effort_missing, value), isError = true),
            )
        } else {
            updateReasoningEffort(effort)
            showCommandResult(
                CommandResultUi(appContext.getString(R.string.agent_command_effort_set, effort.wireValue)),
            )
        }
    }

    private fun statusResult(): CommandResultUi {
        val model = modelPickerState.selectedModel?.displayName
            ?: appContext.getString(R.string.agent_command_status_no_model)
        val turnCount = homeState.messages.count { it is UserMessageUi }
        return CommandResultUi(
            title = appContext.getString(R.string.agent_command_status_title),
            lines = listOf(
                appContext.getString(R.string.agent_command_status_line_model, model),
                appContext.getString(R.string.agent_command_status_line_effort, homeState.reasoningEffort.wireValue),
                appContext.getString(R.string.agent_command_status_line_messages, turnCount, homeState.messages.size),
            ),
        )
    }

    private fun toastText(text: String) {
        Toast.makeText(appContext, text, Toast.LENGTH_SHORT).show()
    }

    /** 会话导航：跳到当前会话里的指定消息，走的是搜索命中同一条滚动+高亮通道。 */
    fun jumpToMessage(messageId: String) {
        if (homeState.messages.none { message -> message.id == messageId }) return
        searchJumpToken += 1
        homeState = homeState.copy(searchJump = SearchJumpUiState(messageId, searchJumpToken))
    }

    /** 会话导航面板的条目：空查询给目录，有关键词给命中列表；notice 文案在这里注入。 */
    fun conversationNavEntries(query: String): List<ConversationNavEntry> =
        homeState.navEntries(query) { code -> noticeText(code) }

    /** 中断续跑：用一条继续指令重发，接上 checkpoint 恢复出来的半截上下文。 */
    fun resumeInterruptedRun() {
        if (homeState.resumableRun == null) return
        if (homeState.isStreaming) return
        homeState = homeState.copy(resumableRun = null)
        sendCurrentMessage(appContext.getString(R.string.agent_run_resume_prompt))
    }

    /** 忽略中断续跑提示：只清当前会话里的提示条。 */
    fun dismissInterruptedRun() {
        if (homeState.resumableRun == null) return
        homeState = homeState.copy(resumableRun = null)
    }

    /** 统一入口：进任意会话都走这里，按盘上的草稿贴回输入框。
     *  原来只有 selectConversation() 挂着草稿钩子，从别处切走（角色扮演开局、删除后接手、
     *  回调里直接改 id）既不存盘、切回来也没得贴，所以偶尔会看到"文字不见了"。 */
    private fun enterConversation(conversationId: String?) {
        if (conversationId == null) {
            selectedConversationId = null
            return
        }
        conversationsById[conversationId]?.let { cached ->
            val draft = ChatDraftStore.load(appContext, conversationId)
            if (draft != cached.input) {
                conversationsById = conversationsById + (conversationId to cached.copy(input = draft))
            }
        }
        selectedConversationId = conversationId
    }

    fun selectConversation(conversationId: String) {
        if (homeState.messageEdit != null) cancelMessageEdit()
        // 切换前先把当前会话没发出去的输入写回缓存，切回来时文字还在。
        selectedConversationId
            ?.takeIf { it != conversationId }
            ?.let { previous ->
                conversationsById = conversationsById + (previous to homeState)
                // 同时落盘：只靠内存时，会话重载一次草稿就没了。
                ChatDraftStore.save(appContext, previous, homeState.input)
            }
        // 记一笔"最近打开"：侧栏最上面那一栏按这个顺序排。
        noteRecentOpened(conversationId)
        if (conversationsById[conversationId] == null) return
        fileAttachmentOwnerVersion += 1
        enterConversation(conversationId)
        // enterConversation 已把盘上草稿贴回，取更新后的那份当当前状态。
        val state = conversationsById.getValue(conversationId)
        homeState = state
        // 占位会话只带了元数据：切过来时把消息与上下文补进内存。
        ensureConversationLoaded(conversationId)
        // 从搜索结果里点开：定位该会话第一条命中消息；只有标题/预览命中时不做跳转。
        state.firstMatchMessageId(conversationPaneState.searchQuery.trim()) { code -> noticeText(code) }
            ?.let { target ->
                searchJumpToken += 1
                homeState = state.copy(searchJump = SearchJumpUiState(target, searchJumpToken))
            }
        refreshConversationModel()
        if (state.modelId != null && providers.enabledModel(state.modelId) == null) {
            modelPickerState.selectedModel?.let { fallback ->
                Toast.makeText(
                    appContext,
                    appContext.getString(R.string.conversation_model_unavailable, fallback.displayName),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        conversationPaneState = conversationPaneState.copy(
            recentOpenedIds = recentOpenedIds, selectedConversationId = conversationId,
            proactiveDispatches = latestUnreadProactiveDispatches.take(3),
            onOpenProactiveDispatch = onOpenProactiveDispatchFromPane,
            onDismissProactiveDispatch = onDismissProactiveDispatchFromPane,
        )
        homeState = decorateWithProactiveState(conversationId, homeState)
        persistConversations()
    }

    /** 顶栏新建：沿用当前会话所属分类；没有分类就落到未分类。 */
    fun createConversation() {
        createConversationInCategory(selectedConversationId?.let { conversationCategoryIds[it] })
    }

    /**
     * 在指定分类下新建会话。分类归属要等会话真正生成（首次发送）时才写库，
     * 所以这里先记下来，分配新会话 id 时一并落库。
     */
    fun createConversationInCategory(categoryId: String?) {
        // 分类表可能还没加载完（升级后首启、快照重载途中），此时按「分类不存在」丢掉意图，
        // 用户看到的就是「在分类下新建，结果跑到未分类」。这里只做非空校验，存在性在渲染与写库时再判。
        pendingConversationCategory = categoryId?.takeIf { candidate -> candidate.isNotBlank() }
        if (homeState.messageEdit != null) cancelMessageEdit()
        // 新建会话前同样把草稿写回，别把没发出去的字丢了。
        selectedConversationId
            ?.let { previous ->
                conversationsById = conversationsById + (previous to homeState)
                ChatDraftStore.save(appContext, previous, homeState.input)
            }
        fileAttachmentOwnerVersion += 1
        selectedConversationId = null
        homeState = emptyChatState(defaultReasoningEffort(null).enablesReasoning)
        refreshConversationModel()
        conversationPaneState = conversationPaneState.copy(
            recentOpenedIds = recentOpenedIds,
            selectedConversationId = null,
            searchQuery = "",
        )
        refreshConversationSummaries()
    }

    fun startCharacterConversation(binding: RoleplayBinding, greeting: String) {
        createConversation()
        val id = newConversationId()
        val greetingId = "greeting-$id"
        val text = CharacterMacros.expand(
            text = greeting, card = CharacterCardCodec.decodeJson(binding.cardSnapshotJson),
            userName = binding.userName, userDescription = binding.userDescription,
        )
        val transcript = if (text.isBlank()) emptyList() else listOf(
            AgentModelClient.ConversationMessage(role = "assistant", content = text, messageId = greetingId),
        )
        // 角色扮演开局也算一次会话切换：先把当前草稿落盘，再进新会话。
        selectedConversationId?.takeIf { it != id }?.let { previous ->
            conversationsById = conversationsById + (previous to homeState)
            ChatDraftStore.save(appContext, previous, homeState.input)
        }
        ChatDraftStore.save(appContext, id, "")
        selectedConversationId = id
        homeState = emptyChatState(defaultReasoningEffort(null).enablesReasoning).withCurrentReasoningCapabilities().copy(
            roleplay = binding,
            history = transcript,
            journal = transcript,
            messages = if (text.isBlank()) emptyList() else listOf(
                AgentMessageUi(
                    id = greetingId,
                    content = text,
                    characterEditable = true,
                    createdAt = System.currentTimeMillis(),
                ),
            ),
            roleplayMessages = RoleplayMessageState(links = if (text.isBlank()) emptyMap() else mapOf(
                greetingId to RoleplayMessageLink(greetingId),
            )),
        )
        conversationTitles = conversationTitles + (id to binding.characterName)
        updateConversation(id, homeState)
        conversationPaneState = conversationPaneState.copy(
            recentOpenedIds = recentOpenedIds,selectedConversationId = id, searchQuery = "")
        refreshConversationSummaries()
        persistConversations()
    }

    /**
     * 从某条消息分出一条新会话（消息级分叉）。
     *
     * - 新会话复制到这条消息（含）为止的消息序列；消息 id 必须全部重写，因为
     *   `conversation_messages` 的主键是全局唯一的 message.id，直接复用会把原会话的整行
     *   按 REPLACE 挪到新会话里。
     * - 上下文按「整轮」截断：保留这条消息所在轮次结束前的全部历史，保证模型上下文以
     *   assistant 结尾，不会出现连续两条 user。
     * - 原会话原地不动；新会话直接选中，可以接着聊。
     */
    fun forkConversationFromMessage(messageId: String) {
        val sourceId = selectedConversationId ?: return
        if (homeState.isStreaming) {
            Toast.makeText(appContext, "正在生成，等这一轮结束再分叉", Toast.LENGTH_SHORT).show()
            return
        }
        if (homeState.messageEdit != null) cancelMessageEdit()
        val targetIndex = homeState.messages.indexOfFirst { it.id == messageId }
        if (targetIndex < 0) return

        conversationsById = conversationsById + (sourceId to homeState)
        ChatDraftStore.save(appContext, sourceId, homeState.input)

        val forkId = newConversationId()
        val now = System.currentTimeMillis()
        val forkedHistory = forkHistory(homeState, targetIndex)
        val forkState = homeState.copy(
            messages = homeState.messages.take(targetIndex + 1).mapIndexed { index, message ->
                message.reidentify(forkId, index)
            },
            history = forkedHistory,
            journal = forkedHistory,
            input = "",
            pendingImages = emptyList(),
            pendingFileReferences = emptyList(),
            pendingMessageRefs = emptyList(),
            pendingSkillRefs = emptyList(),
            queuedMessages = emptyList(),
            messageEdit = null,
            isStreaming = false,
            searchJump = null,
            resumableRun = null,
            commandConfirm = null,
            commandResult = null,
            // 角色卡的修订链按消息 id 记录；分支重写了 id，一律不带过去（角色设定本身保留）。
            roleplayMessages = RoleplayMessageState(),
            lastModelUsage = null,
        )
        val sourceTitle = conversationTitles[sourceId]?.takeIf(String::isNotBlank) ?: "新对话"
        conversationTitles = conversationTitles + (forkId to "$sourceTitle · 分支")
        conversationUpdatedAt = conversationUpdatedAt + (forkId to now)
        conversationCategoryIds[sourceId]?.let { category ->
            conversationCategoryIds = conversationCategoryIds + (forkId to category)
        }
        fileAttachmentOwnerVersion += 1
        conversationsById = conversationsById + (forkId to forkState)
        selectedConversationId = forkId
        homeState = forkState
        ChatDraftStore.save(appContext, forkId, "")
        noteRecentOpened(forkId)
        conversationPaneState = conversationPaneState.copy(selectedConversationId = forkId)
        refreshConversationModel()
        refreshConversationSummaries()
        // 先让会话行落库，再补分叉归属：UPDATE 早于 INSERT 只会打在 0 行上。
        scope.launch {
            persistConversations().await()
            AgentConversationStore.attachBranch(appContext, forkId, sourceId, messageId)
        }
        Toast.makeText(appContext, "已从这条消息分出新分支", Toast.LENGTH_SHORT).show()
    }

    /**
     * 按「整轮」截断上下文：保留分叉点所在轮次结束前的全部历史。
     * 口径与 [AgentConversationRevisionReducer] 一致，避免留下半轮。
     */
    private fun forkHistory(
        state: AgentChatHomeUiState,
        targetIndex: Int,
    ): List<AgentModelClient.ConversationMessage> {
        val source = state.journal.ifEmpty { state.history }
        if (source.isEmpty()) return emptyList()
        val turns = state.messages.take(targetIndex + 1).count { it is UserMessageUi }
        if (turns <= 0) return emptyList()
        val userIndices = source.indices.filter { source[it].role == "user" }
        val end = userIndices.getOrNull(turns) ?: source.size
        return source.take(end)
    }

    private fun AgentChatMessageUi.reidentify(branchId: String, index: Int): AgentChatMessageUi = when (this) {
        is UserMessageUi -> copy(id = "$branchId-u$index")
        is AgentMessageUi -> copy(
            id = "$branchId-a$index",
            characterEditable = false,
            candidateCount = 1,
            selectedCandidate = 0,
            searchSuggestionsHtml = emptyList(),
        )
        is ThinkingMessageUi -> copy(id = "$branchId-t$index")
        is ToolActivityMessageUi -> copy(id = "$branchId-x$index")
        is ToolSummaryMessageUi -> copy(id = "$branchId-s$index")
        is SystemNoticeMessageUi -> copy(id = "$branchId-n$index")
        else -> this
    }

    fun selectReplyCandidate(messageId: String, index: Int) {
        if (homeState.isStreaming || homeState.messageEdit != null) return
        val updated = RoleplayConversationReducer.select(homeState, messageId, index) ?: return
        updateCurrentConversation(updated)
        refreshConversationSummaries()
        persistConversations()
    }

    fun deleteConversation(conversationId: String) {
        val wasSelected = selectedConversationId == conversationId
        forgetLoadedConversation(conversationId)
        titleGenerationJobs.remove(conversationId)?.cancel()
        pendingAutoTitleFallbacks.remove(conversationId)
        autoGeneratedTitleIds.remove(conversationId)
        manuallyRenamedConversationIds.remove(conversationId)
        conversationsById = conversationsById - conversationId
        conversationTitles = conversationTitles - conversationId
        conversationUpdatedAt = conversationUpdatedAt - conversationId
        conversationPinned = conversationPinned - conversationId
        if (wasSelected) {
            fileAttachmentOwnerVersion += 1
            val nextId = conversationsById.keys.firstOrNull()
            if (nextId != null) {
                enterConversation(nextId)
                homeState = conversationsById.getValue(nextId)
            } else {
                selectedConversationId = null
                homeState = emptyChatState(defaultReasoningEffort(null).enablesReasoning)
            }
            refreshConversationModel()
        }
        conversationPaneState = conversationPaneState.copy(
            recentOpenedIds = recentOpenedIds,selectedConversationId = selectedConversationId)
        refreshConversationSummaries()
        persistConversations()
    }

    fun renameConversation(conversationId: String, title: String) {
        val trimmed = title.trim()
        if (trimmed.isBlank()) return
        titleGenerationJobs.remove(conversationId)?.cancel()
        pendingAutoTitleFallbacks.remove(conversationId)
        autoGeneratedTitleIds.remove(conversationId)
        manuallyRenamedConversationIds.add(conversationId)
        conversationTitles = conversationTitles + (conversationId to trimmed)
        conversationUpdatedAt = conversationUpdatedAt + (conversationId to System.currentTimeMillis())
        refreshConversationSummaries()
        persistConversations()
    }

    /** 收藏置顶：最多同时置顶 MAX_PINNED_CONVERSATIONS 条；置顶会话排到列表最前；直写数据库单列，不触发整段会话保存。
     *  返回 false 表示已达上限、本次未写入。 */
    fun setConversationPinned(conversationId: String, pinned: Boolean): Boolean {
        if (conversationPinned[conversationId] == pinned) return true
        if (pinned && conversationPinned.count { it.key != conversationId && it.value } >= MAX_PINNED_CONVERSATIONS) {
            return false
        }
        conversationPinned = conversationPinned + (conversationId to pinned)
        refreshConversationSummaries()
        scope.launch {
            runCatching {
                AgentConversationStore.setPinned(appContext, conversationId, pinned)
            }.onFailure { error ->
                AndroidAgentLogger.warn("Conversation pin persist failed: type=${error.safeLogType()}")
            }
        }
        return true
    }

    /** 新建分类；名字为空或重名时返回 null。 */
    fun createConversationCategory(name: String): String? {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || conversationCategories.any { it.name == trimmed }) return null
        val category = ConversationCategoryEntity(
            id = UUID.randomUUID().toString(),
            name = trimmed,
            sortOrder = (conversationCategories.maxOfOrNull { it.sortOrder } ?: 0) + 1,
            createdAt = System.currentTimeMillis(),
        )
        conversationCategories = conversationCategories + category
        refreshConversationSummaries()
        scope.launch {
            runCatching { AgentConversationStore.saveCategory(appContext, category) }
                .onFailure { error -> AndroidAgentLogger.warn("Conversation category create failed: type=${error.safeLogType()}") }
        }
        return category.id
    }

    /**
     * 外部入口来源对应的自动归属分类：按名字找，找不到就新建一个。
     * 来源不在白名单里时返回 null，会话保持未分类。
     */
    private fun autoCategoryForSource(source: String): String? {
        val name = externalSourceCategoryNames[source] ?: return null
        conversationCategories.firstOrNull { it.name == name }?.let { return it.id }
        return createConversationCategory(name)
    }

    /**
     * 存量补归属：升级前的归档会话 id 是来源哈希，反推不出来源，只能按标题形态认。
     * 只执行一次，之后用户手动改分类不会在下次启动被打回。
     */
    private suspend fun backfillExternalSourceCategories() {
        val prefs = appContext.getSharedPreferences(CATEGORY_BACKFILL_PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(CATEGORY_BACKFILL_KEY, false)) return
        withContext(Dispatchers.Main) {
            val legacyBreenoIds = conversationTitles
                .filterValues { title -> title.isLegacyBreenoTitle() }
                .keys
                .filter { conversationId -> conversationCategoryIds[conversationId] == null }
            if (legacyBreenoIds.isNotEmpty()) {
                autoCategoryForSource(BREENO_HANDOFF_SOURCE)?.let { categoryId ->
                    conversationCategoryIds = conversationCategoryIds +
                        legacyBreenoIds.associateWith { categoryId }
                    refreshConversationSummaries()
                    persistConversations()
                }
            }
            prefs.edit().putBoolean(CATEGORY_BACKFILL_KEY, true).apply()
        }
    }

    /** 重命名分类；名字为空、未变化或与其它分类重名时忽略。 */
    fun renameConversationCategory(categoryId: String, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val target = conversationCategories.firstOrNull { it.id == categoryId } ?: return
        if (target.name == trimmed || conversationCategories.any { it.id != categoryId && it.name == trimmed }) return
        val updated = target.copy(name = trimmed)
        conversationCategories = conversationCategories.map { if (it.id == categoryId) updated else it }
        refreshConversationSummaries()
        scope.launch {
            runCatching { AgentConversationStore.saveCategory(appContext, updated) }
                .onFailure { error -> AndroidAgentLogger.warn("Conversation category rename failed: type=${error.safeLogType()}") }
        }
    }

    fun conversationCategoryOf(conversationId: String): String? = conversationCategoryIds[conversationId]

    /** 会话归属分类；categoryId 为 null 表示移回未分类。 */
    fun setConversationCategory(conversationId: String, categoryId: String?) {
        val normalized = categoryId?.takeIf { candidate -> conversationCategories.any { it.id == candidate } }
        if (conversationCategoryIds[conversationId] == normalized) return
        conversationCategoryIds = if (normalized == null) {
            conversationCategoryIds - conversationId
        } else {
            conversationCategoryIds + (conversationId to normalized)
        }
        refreshConversationSummaries()
        scope.launch {
            runCatching { AgentConversationStore.setCategory(appContext, conversationId, normalized) }
                .onFailure { error -> AndroidAgentLogger.warn("Conversation category assign failed: type=${error.safeLogType()}") }
        }
    }

    /** 删除分类：其下会话回到未分类，会话本身保留。 */
    fun deleteConversationCategory(categoryId: String) {
        if (conversationCategories.none { it.id == categoryId }) return
        conversationCategories = conversationCategories.filterNot { it.id == categoryId }
        conversationCategoryIds = conversationCategoryIds.filterValues { it != categoryId }
        refreshConversationSummaries()
        scope.launch {
            runCatching { AgentConversationStore.removeCategory(appContext, categoryId) }
                .onFailure { error -> AndroidAgentLogger.warn("Conversation category delete failed: type=${error.safeLogType()}") }
        }
    }

    /** 上移或下移分类；delta 为 -1 或 1，越界不动。 */
    fun moveConversationCategory(categoryId: String, delta: Int) {
        val ordered = conversationCategories.sortedWith(compareBy({ it.sortOrder }, { it.createdAt })).toMutableList()
        val index = ordered.indexOfFirst { it.id == categoryId }
        val target = index + delta
        if (index < 0 || target < 0 || target >= ordered.size) return
        ordered.add(target, ordered.removeAt(index))
        conversationCategories = ordered.mapIndexed { position, category -> category.copy(sortOrder = position) }
        refreshConversationSummaries()
        scope.launch {
            runCatching { conversationCategories.forEach { AgentConversationStore.saveCategory(appContext, it) } }
                .onFailure { error -> AndroidAgentLogger.warn("Conversation category reorder failed: type=${error.safeLogType()}") }
        }
    }


    /** 分配新会话 id；若此前指定了分类，就在这里把归属写进库。 */
    private fun allocateConversationId(): String {
        val id = newConversationId()
        // #002：此刻库里还没有这一行，直写 `UPDATE conversations SET category_id` 会打在 0 行上，
        // 随后持久化又把 null 写进去，新会话就掉进未分类。这里只更新内存映射，
        // 归属由 persistConversations 里的保存路径随会话行一起插入。
        pendingConversationCategory?.let { categoryId ->
            conversationCategoryIds = conversationCategoryIds + (id to categoryId)
        }
        pendingConversationCategory = null
        return id
    }

    fun exportConversationMarkdown(conversationId: String): String? {
        val state = conversationsById[conversationId] ?: return null
        val title = conversationTitles[conversationId]?.takeIf { it.isNotBlank() }
            ?: appContext.getString(R.string.conversation_unnamed)
        return ConversationMarkdownExporter.export(
            title = title,
            messages = state.messages,
            labels = ConversationMarkdownExporter.Labels(
                user = appContext.getString(R.string.conversation_export_user),
                assistant = appContext.getString(R.string.conversation_export_assistant),
                thinking = appContext.getString(R.string.conversation_export_thinking),
                toolLineFormat = appContext.getString(R.string.conversation_export_tool_line),
                toolsLineFormat = appContext.getString(R.string.conversation_export_tools_line),
                argumentsFormat = appContext.getString(R.string.conversation_export_tool_arguments),
                resultFormat = appContext.getString(R.string.conversation_export_tool_result),
                imagesFormat = appContext.getString(R.string.conversation_export_images),
                toolStatusRunning = appContext.getString(R.string.tool_status_running),
                toolStatusSuccess = appContext.getString(R.string.tool_status_success),
                toolStatusFailed = appContext.getString(R.string.tool_status_failed),
                toolStatusUnknown = appContext.getString(R.string.tool_status_unknown),
                noticeStopped = noticeText(SystemNoticeCode.Stopped),
                noticeEmptyResult = noticeText(SystemNoticeCode.EmptyResult),
                noticeModelRetry = noticeText(SystemNoticeCode.ModelRetry),
                noticeContextCompaction = noticeText(SystemNoticeCode.ContextCompaction),
                noticeRuntimeFailed = noticeText(SystemNoticeCode.RuntimeFailed),
                noticeInterrupted = noticeText(SystemNoticeCode.Interrupted),
            ),
        )
    }

    private fun noticeText(code: SystemNoticeCode): String = appContext.getString(
        when (code) {
            SystemNoticeCode.Stopped -> R.string.system_notice_stopped
            SystemNoticeCode.EmptyResult -> R.string.system_notice_empty_result
            SystemNoticeCode.ContextCompaction -> R.string.context_compaction
            SystemNoticeCode.ModelRetry -> R.string.system_notice_model_retry
            SystemNoticeCode.RuntimeFailed -> R.string.system_notice_runtime_failed
            SystemNoticeCode.Interrupted -> R.string.system_notice_interrupted
            SystemNoticeCode.CommandNote -> R.string.system_notice_command_note
        },
    )

    fun sendCurrentMessage(submittedText: String? = null) {
        submitOrQueueCurrentMessage(submittedText = submittedText, immediateInterrupt = false)
    }

    fun interruptAndSendCurrentMessage(submittedText: String? = null) {
        submitOrQueueCurrentMessage(submittedText = submittedText, immediateInterrupt = true)
    }

    /** 长按发送：只排队等待，不打断当前运行。 */
    fun queueCurrentMessage(submittedText: String? = null) {
        submitOrQueueCurrentMessage(submittedText = submittedText, immediateInterrupt = false, queueOnly = true)
    }

    /** 队列里点「立即插话」：置队首并打断当前运行，收尾后自动发出。 */
    fun steerQueuedMessage(id: String) {
        val target = homeState.queuedMessages.firstOrNull { it.id == id } ?: return
        if (homeState.isStreaming && !homeState.isCompacting) {
            if (target.pendingImages.isNotEmpty()) {
                val headState = AgentMessageQueueReducer.promoteToQueueHead(homeState, id)
                if (headState !== homeState) {
                    updateCurrentConversation(headState, updateTimestamp = false)
                }
                Toast.makeText(
                    appContext,
                    appContext.getString(R.string.chat_queue_steer_images_deferred),
                    Toast.LENGTH_SHORT,
                ).show()
                return
            }
            val fileReferences = target.pendingFileReferences.map { it.reference }
            if (
                !AgentFileReferencePolicy.canSend(
                    references = fileReferences,
                    terminalToolsEnabled = agentBooleanForUi(Prefs.Keys.AGENT_TERMINAL_TOOLS),
                )
            ) {
                Toast.makeText(
                    appContext,
                    appContext.getString(R.string.state_ui_file_path_reference_requires_opening_the_termina_deca4c),
                    Toast.LENGTH_SHORT,
                ).show()
                return
            }
            val (nextState, promoted) = AgentMessageQueueReducer.promoteToInterrupt(homeState, id)
            if (promoted == null) return
            updateCurrentConversation(nextState, updateTimestamp = false)
            steerToActiveRun(selectedConversationId, promoted)
        } else if (!homeState.isStreaming) {
            val (nextState, promoted) = AgentMessageQueueReducer.promoteToInterrupt(homeState, id)
            if (promoted == null) return
            updateCurrentConversation(nextState, updateTimestamp = false)
            dispatchQueuedMessage(selectedConversationId, promoted)
        }
    }

    /** 把排队消息退回输入框继续编辑（与当前草稿合并）。 */
    fun recallQueuedMessage(id: String, currentDraftText: String) {
        val nextState = AgentMessageQueueReducer.recallToDraft(
            state = homeState,
            currentInputText = currentDraftText,
            id = id,
        ) ?: return
        updateCurrentConversation(nextState, updateTimestamp = false)
    }

    fun removeQueuedMessage(id: String) {
        val nextState = AgentMessageQueueReducer.remove(homeState, id)
        if (nextState !== homeState) {
            updateCurrentConversation(nextState, updateTimestamp = false)
        }
    }

    private fun steerToActiveRun(
        conversationId: String?,
        item: QueuedMessageUi,
    ) {
        val targetConversationId = conversationId ?: return
        fun demoteToQueueHead() {
            val current = conversationsById[targetConversationId] ?: return
            val demoted = AgentMessageQueueReducer.clearInterruptFlag(current, item.id)
            if (demoted !== current) {
                updateConversation(targetConversationId, demoted, updateTimestamp = false)
            }
        }
        // 纵深防御：steering 通道只承载文本。带图片的条目一旦进来就会被受理、随即出队，
        // 图片跟着条目一起消失（用户只看到文字发出）。调用方本应提前拦下，这里再兜一次：
        // 清掉插话标记后留在队首，等本轮收尾按正常队列发出，图片不丢。
        if (item.pendingImages.isNotEmpty()) {
            demoteToQueueHead()
            return
        }
        // 插话必须投给**这个会话自己的** run：以前取全局 currentRunId，多会话并行时
        // 后启动的会话会把它抢走，A 会话插的话被注入 B 会话的运行里，界面表现为串台。
        val activeRunId = conversationRuns.runIdOf(targetConversationId)
        val steerPrompt = AgentFileReferencePromptCodec.format(
            item.content,
            item.pendingFileReferences.map { it.reference },
        ).trim()
        if (activeRunId == null || steerPrompt.isBlank()) {
            demoteToQueueHead()
            return
        }
        scope.launch(Dispatchers.IO) {
            val outcome = AgentRuntimeClient(appContext, AndroidAgentLogger).steerRun(activeRunId, steerPrompt)
            withContext(Dispatchers.Main) {
                val current = conversationsById[targetConversationId] ?: return@withContext
                if (current.queuedMessages.none { it.id == item.id }) return@withContext
                when (outcome) {
                    is AgentRuntimeClient.SteerOutcome.Accepted -> {
                        val updated = AgentMessageQueueReducer.remove(current, item.id)
                        if (updated !== current) {
                            updateConversation(targetConversationId, updated, updateTimestamp = false)
                        }
                        if (outcome.supplementIndex > 0) {
                            insertSupplementMessage(
                                runId = activeRunId,
                                index = outcome.supplementIndex,
                                text = steerPrompt,
                                persist = true,
                            )
                        }
                    }
                    AgentRuntimeClient.SteerOutcome.Rejected,
                    AgentRuntimeClient.SteerOutcome.Unavailable,
                    -> demoteToQueueHead()
                }
            }
        }
    }

    private fun submitOrQueueCurrentMessage(
        submittedText: String?,
        immediateInterrupt: Boolean,
        queueOnly: Boolean = false,
    ) {
        // 会话历史还在补载：等它落地再发，避免用空 history 请求模型。
        val pendingConversationId = selectedConversationId
        if (pendingConversationId != null && pendingConversationId in partiallyLoadedConversationIds) {
            ensureConversationLoaded(pendingConversationId)
            val deferredText = submittedText
            scope.launch {
                conversationLoadJobs[pendingConversationId]?.join()
                withContext(Dispatchers.Main.immediate) {
                    if (selectedConversationId == pendingConversationId) {
                        submitOrQueueCurrentMessage(deferredText, immediateInterrupt, queueOnly)
                    }
                }
            }
            return
        }
        if (homeState.isCompacting) return
        // 用户开始新的输入：命令结果卡让位。
        if (homeState.commandResult != null) {
            updateCurrentConversation(homeState.copy(commandResult = null), updateTimestamp = false)
        }
        // 斜杠命令：本地解析，命中就直接执行，不产生模型请求。
        val rawInput = submittedText ?: homeState.input
        val parsedCommand = parseAgentCommand(rawInput.trim(), agentCommands)
        if (parsedCommand is AgentCommandInput.Run && runAgentCommand(parsedCommand.command, parsedCommand.args)) {
            // 技能命令没带任务描述时保留草稿，用户接着补一句就能直接发。
            val keepDraft = parsedCommand.command.kind == AgentCommandKind.Skill &&
                parsedCommand.args.isBlank()
            if (!keepDraft) {
                updateCurrentConversation(
                    homeState.copy(input = "", inputResetToken = homeState.inputResetToken + 1),
                )
            }
            return
        }
        if (parsedCommand is AgentCommandInput.Unknown) {
            homeState = homeState.copy(
                commandConfirm = CommandConfirmUi(
                    title = appContext.getString(R.string.agent_command_unknown_title, "/" + parsedCommand.name),
                    detail = appContext.getString(R.string.agent_command_unknown_detail),
                    commandName = null,
                    payload = parsedCommand.raw,
                ),
            )
            return
        }
        val typedPrompt = when (parsedCommand) {
            is AgentCommandInput.Text -> parsedCommand.text.trim()
            else -> rawInput.trim()
        }
        // @ 引用：把被引用的历史消息以摘录形式放在正文前面，明确标出是谁说的第几条。
        val referenceBlock = buildMessageReferenceBlock(homeState.pendingMessageRefs, homeState.messages)
        // 技能引用：把长按加入的 SKILL.md 正文块拼在最前。
        val skillBlock = homeState.pendingSkillRefs.joinToString("\n\n") { it.promptBlock }.trim()
        val prompt = listOf(skillBlock, referenceBlock, typedPrompt).filter { it.isNotBlank() }
            .joinToString("\n\n").trim()
        val pendingImages = homeState.pendingImages
        val pendingFileReferences = homeState.pendingFileReferences
        val pendingSkillRefs = homeState.pendingSkillRefs
        if (prompt.isBlank() && pendingImages.isEmpty() && pendingFileReferences.isEmpty() && pendingSkillRefs.isEmpty()) {
            return
        }
        homeState.messageEdit?.takeIf { it.preserveFollowingMessages }?.let { edit ->
            val updated = RoleplayConversationReducer.edit(homeState, edit.targetMessageId, prompt) ?: return
            updateCurrentConversation(updated.copy(
                input = edit.previousInput,
                pendingImages = edit.previousImages,
                pendingFileReferences = edit.previousFileReferences,
                pendingSkillRefs = edit.previousSkillRefs,
                messageEdit = null,
            ))
            refreshConversationSummaries()
            persistConversations()
            return
        }
        val fileReferences = pendingFileReferences.map { it.reference }
        if (
            !AgentFileReferencePolicy.canSend(
                references = fileReferences,
                terminalToolsEnabled = agentBooleanForUi(Prefs.Keys.AGENT_TERMINAL_TOOLS),
            )
        ) {
            Toast.makeText(
                appContext,
                appContext.getString(R.string.state_ui_file_path_reference_requires_opening_the_termina_deca4c),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }

        if (homeState.isStreaming) {
            // 运行内 steering 通道只承载文本（AgentRunController.steer 收的是 String，AgentLoop 也只
            // 把它包成一段补充指令正文），图片无法随插话注入下一轮。所以「运行中带图片发送」必须在
            // 这里就拦下：整条置队首、等当前运行自然收尾后优先发出，走完整的图片管线。
            // 以前只有显式插话分支有这道守卫，运行中直接点发送没有，图片会随队列条目被 steer 取走
            // 后静默丢弃——表现就是插话只发出文字，图片再也不出现。
            if (!queueOnly && pendingImages.isNotEmpty()) {
                val deferred = QueuedMessageUi(
                    id = "queue-${UUID.randomUUID()}",
                    content = prompt,
                    pendingImages = pendingImages,
                    pendingFileReferences = pendingFileReferences,
                    immediateInterrupt = false,
                )
                updateCurrentConversation(
                    state = AgentMessageQueueReducer.enqueueAtHead(homeState, deferred),
                    updateTimestamp = false,
                )
                Toast.makeText(
                    appContext,
                    appContext.getString(R.string.chat_queue_steer_images_deferred),
                    Toast.LENGTH_SHORT,
                ).show()
                return
            }
            if (queueOnly) {
                // 长按发送：只入队，等当前运行自然收尾后发出。
                val queued = QueuedMessageUi(
                    id = "queue-${UUID.randomUUID()}",
                    content = prompt,
                    pendingImages = pendingImages,
                    pendingFileReferences = pendingFileReferences,
                    immediateInterrupt = false,
                )
                updateCurrentConversation(
                    state = AgentMessageQueueReducer.enqueue(homeState, queued),
                    updateTimestamp = false,
                )
            } else if (immediateInterrupt) {
                // 显式插话：优先走运行内 Steer 注入，不打断当前请求或工具批次。
                val queued = QueuedMessageUi(
                    id = "queue-${UUID.randomUUID()}",
                    content = prompt,
                    pendingImages = pendingImages,
                    pendingFileReferences = pendingFileReferences,
                    immediateInterrupt = true,
                )
                updateCurrentConversation(
                    state = AgentMessageQueueReducer.enqueue(homeState, queued),
                    updateTimestamp = false,
                )
                steerToActiveRun(selectedConversationId, queued)
            } else {
                // 运行中直接插话：走 steering 通道，注入下一个 turn，不打断当前请求或工具批次。
                val queued = QueuedMessageUi(
                    id = "queue-${UUID.randomUUID()}",
                    content = prompt,
                    pendingImages = pendingImages,
                    pendingFileReferences = pendingFileReferences,
                    immediateInterrupt = true,
                )
                updateCurrentConversation(
                    state = AgentMessageQueueReducer.enqueue(homeState, queued),
                    updateTimestamp = false,
                )
                steerToActiveRun(selectedConversationId, queued)
            }
            return
        }

        val edit = homeState.messageEdit

        val editBoundary = edit?.let {
            AgentConversationRevisionReducer.boundary(homeState, it.targetMessageId)
        }
        if (edit != null && editBoundary == null) {
            cancelMessageEdit()
            return
        }

        val conversationId = selectedConversationId ?: allocateConversationId().also {
            selectedConversationId = it
            ChatDraftStore.save(appContext, it, "")
        }
        dispatchMessageToConversation(
            conversationId = conversationId,
            state = homeState,
            prompt = prompt,
            pendingImages = pendingImages,
            pendingFileReferences = pendingFileReferences,
            editBoundary = editBoundary,
        )
    }

    private fun dispatchQueuedMessage(
        conversationId: String?,
        item: QueuedMessageUi,
    ) {
        val targetConversationId = conversationId ?: selectedConversationId ?: allocateConversationId().also {
            selectedConversationId = it
        }
        val state = conversationsById[targetConversationId] ?: homeState
        if (state.isStreaming || state.isCompacting) return
        val fileReferences = item.pendingFileReferences.map { it.reference }
        if (
            !AgentFileReferencePolicy.canSend(
                references = fileReferences,
                terminalToolsEnabled = agentBooleanForUi(Prefs.Keys.AGENT_TERMINAL_TOOLS),
            )
        ) {
            Toast.makeText(
                appContext,
                appContext.getString(R.string.state_ui_file_path_reference_requires_opening_the_termina_deca4c),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        dispatchMessageToConversation(
            conversationId = targetConversationId,
            state = state,
            prompt = item.content,
            pendingImages = item.pendingImages,
            pendingFileReferences = item.pendingFileReferences,
            editBoundary = null,
            preserveCurrentDraft = true,
        )
    }

    private fun dispatchMessageToConversation(
        conversationId: String,
        state: AgentChatHomeUiState,
        prompt: String,
        pendingImages: List<PendingImageUi>,
        pendingFileReferences: List<PendingFileReferenceUi>,
        editBoundary: AgentConversationRevisionReducer.Boundary?,
        preserveCurrentDraft: Boolean = false,
    ) {
        val fileReferences = pendingFileReferences.map { it.reference }
        val runtimePrompt = AgentFileReferencePromptCodec.format(prompt, fileReferences)
        val runId = "run-${UUID.randomUUID()}"
        val userMessage = UserMessageUi(
            id = editBoundary?.userMessage?.id ?: "user-$runId",
            content = runtimePrompt,
            images = pendingImages.map { it.dataUrl },
            isEdited = editBoundary != null,
            // 编辑保留原消息时间；新消息按发送时刻落库，卡片末尾据此显示时间戳。
            createdAt = editBoundary?.userMessage?.createdAt ?: System.currentTimeMillis(),
        )
        val history = editBoundary?.historyPrefix ?: state.history
        val messages = if (editBoundary == null) {
            state.messages + userMessage
        } else {
            state.messages.take(editBoundary.userMessageIndex) + userMessage
        }
        val userHistoryMessage = AgentModelClient.buildUserHistoryMessage(
            // 正文只在当轮注入：历史里压成一行标记，避免之后每轮都重复几 k 字符。
            text = AgentFileReferencePromptCodec.compactForHistory(runtimePrompt),
            images = pendingImages.toHistoryImages(),
        ).copy(messageId = userMessage.id)

        val currentTitle = conversationTitles[conversationId]
        val oldAutoTitle = editBoundary
            ?.takeIf { it.userMessageIndex == 0 }
            ?.userMessage
            ?.content
            ?.defaultConversationTitleFromMessage()
        val nextAutoTitle = defaultConversationTitle(prompt, fileReferences)
        val isEditingFirstTurnWithAutoTitle = editBoundary?.userMessageIndex == 0 &&
            state.roleplay == null &&
            conversationId !in manuallyRenamedConversationIds &&
            (currentTitle == oldAutoTitle || currentTitle.isNullOrBlank() || conversationId in autoGeneratedTitleIds)
        val title = if (isEditingFirstTurnWithAutoTitle) {
            nextAutoTitle
        } else {
            currentTitle?.takeIf(String::isNotBlank) ?: nextAutoTitle
        }
        if (isEditingFirstTurnWithAutoTitle) {
            titleGenerationJobs.remove(conversationId)?.cancel()
            autoGeneratedTitleIds.remove(conversationId)
            pendingAutoTitleFallbacks[conversationId] = title
        }

        conversationTitles = conversationTitles + (conversationId to title)
        // 首轮点击发送即触发自动命名：不等回复落盘，先用用户这条消息预判话题。
        // 回复落盘后仍走 maybeGenerateConversationTitle 兜底重试（已命名则不再覆盖）。
        if (editBoundary == null && state.roleplay == null &&
            state.messages.none { it is UserMessageUi }
        ) {
            maybeGenerateConversationTitleOnSend(
                conversationId = conversationId,
                userPrompt = prompt,
                fileReferences = fileReferences,
                modelId = state.effectiveModelId,
            )
        }
        conversationPaneState = conversationPaneState.copy(
            recentOpenedIds = recentOpenedIds,selectedConversationId = conversationId)
        launchConversationRun(
            conversationId = conversationId,
            runId = runId,
            prompt = runtimePrompt,
            images = pendingImages,
            history = history,
            userHistoryMessage = userHistoryMessage,
            messages = messages,
            state = state.copy(
                journal = editBoundary?.journalPrefix ?: state.journal,
                input = "",
                pendingImages = emptyList(),
                pendingFileReferences = emptyList(),
                pendingMessageRefs = emptyList(),
                pendingSkillRefs = emptyList(),
                messageEdit = null,
            ),
            reasoningEffort = state.reasoningEffort,
        )
    }

    fun beginMessageEdit(messageId: String) {
        if (homeState.isStreaming || homeState.messageEdit != null) return
        if (homeState.roleplay != null) {
            if (messageId !in homeState.roleplayMessages.links) return
            val content = when (val message = homeState.messages.firstOrNull { it.id == messageId }) {
                is UserMessageUi -> message.content
                is AgentMessageUi -> message.content
                else -> return
            }
            updateCurrentConversation(homeState.copy(
                input = content, pendingImages = emptyList(), pendingFileReferences = emptyList(),
                messageEdit = MessageEditUiState(messageId, homeState.input, homeState.pendingImages,
                    homeState.pendingFileReferences, hasLaterTurns = false, preserveFollowingMessages = true),
            ))
            return
        }
        val boundary = AgentConversationRevisionReducer.boundary(homeState, messageId) ?: return
        val images = boundary.userMessage.images.mapIndexed { index, dataUrl ->
            PendingImageUi(
                id = "edit-${boundary.userMessage.id}-$index",
                uri = dataUrl,
                dataUrl = dataUrl,
                mimeType = dataUrl.imageMimeType(),
            )
        }
        val parsedPrompt = AgentFileReferencePromptCodec.parse(boundary.userMessage.content)
        val fileReferences = parsedPrompt.references.mapIndexed { index, reference ->
            PendingFileReferenceUi(
                id = "edit-${boundary.userMessage.id}-file-$index",
                reference = reference,
            )
        }
        // 被编辑消息里原本带的技能块要回填到输入条，否则「编辑后重新发送」会把技能悄悄丢掉。
        val editingSkillRefs = AgentSkillCommandPromptCodec.parseReferenceBlocks(parsedPrompt.request)
            .filter { it.kind == AgentSkillCommandPromptCodec.ReferenceBlockKind.Skill }
            .map { block ->
                SkillReferenceUi(
                    skillId = block.id,
                    name = block.name.ifBlank { block.id },
                    promptBlock = block.raw,
                )
            }
        updateCurrentConversation(
            homeState.copy(
                input = parsedPrompt.request,
                pendingImages = images,
                pendingFileReferences = fileReferences,
                pendingSkillRefs = editingSkillRefs,
                messageEdit = MessageEditUiState(
                    targetMessageId = boundary.userMessage.id,
                    previousInput = homeState.input,
                    previousImages = homeState.pendingImages,
                    previousFileReferences = homeState.pendingFileReferences,
                    previousSkillRefs = homeState.pendingSkillRefs,
                    editingSkillRefs = editingSkillRefs,
                    hasLaterTurns = boundary.laterTurnCount > 0,
                ),
            )
        )
        if (boundary.contextWasCompacted) showCompactedRevisionNotice()
    }

    fun cancelMessageEdit() {
        val edit = homeState.messageEdit ?: return
        updateCurrentConversation(
            homeState.copy(
                input = edit.previousInput,
                pendingImages = edit.previousImages,
                pendingFileReferences = edit.previousFileReferences,
                pendingSkillRefs = edit.previousSkillRefs,
                messageEdit = null,
            )
        )
    }

    fun messageRevisionImpact(messageId: String): MessageRevisionImpact? =
        if (homeState.roleplay != null && messageId.startsWith("greeting-")) MessageRevisionImpact(0)
        else AgentConversationRevisionReducer.boundary(homeState, messageId)?.let { boundary ->
            MessageRevisionImpact(laterTurnCount = boundary.laterTurnCount)
        }

    fun deleteMessageTurn(messageId: String) {
        if (homeState.isStreaming || homeState.messageEdit != null) return
        val conversationId = selectedConversationId ?: return
        if (homeState.roleplay != null && messageId.startsWith("greeting-")) {
            val originalId = homeState.roleplayMessages.links[messageId]?.transcriptMessageId ?: return
            val updated = homeState.copy(
                messages = homeState.messages.filterNot { it.id == messageId },
                journal = homeState.journal.filterNot { it.messageId == originalId },
                history = homeState.history.filterNot { it.messageId == originalId || it.contextSummary },
                roleplayMessages = homeState.roleplayMessages.copy(
                    links = homeState.roleplayMessages.links - messageId,
                    revisions = homeState.roleplayMessages.revisions - messageId,
                ),
            )
            updateConversation(conversationId, updated.copy(history = RoleplayConversationReducer.projectJournal(updated)))
            refreshConversationSummaries()
            persistConversations()
            return
        }
        val removed = AgentConversationRevisionReducer.deleteFromTurn(homeState, messageId) ?: return
        val retainedIds = removed.messages.mapTo(mutableSetOf()) { it.id }
        val revised = if (removed.roleplay == null) removed else removed.copy(roleplayMessages = removed.roleplayMessages.copy(
            links = removed.roleplayMessages.links.filterKeys { it in retainedIds },
            revisions = removed.roleplayMessages.revisions.filterKeys { it in retainedIds },
        ))
        if (revised.messages.isEmpty()) {
            forgetLoadedConversation(conversationId)
            conversationsById = conversationsById - conversationId
            conversationTitles = conversationTitles - conversationId
            conversationUpdatedAt = conversationUpdatedAt - conversationId
            conversationPinned = conversationPinned - conversationId
            fileAttachmentOwnerVersion += 1
            selectedConversationId = null
            homeState = emptyChatState(defaultReasoningEffort(null).enablesReasoning)
            refreshConversationModel()
            conversationPaneState = conversationPaneState.copy(
            recentOpenedIds = recentOpenedIds,selectedConversationId = null)
            refreshConversationSummaries()
            persistConversations()
            return
        }
        updateConversation(conversationId, revised)
        refreshConversationSummaries()
        persistConversations()
    }

    fun regenerateMessage(messageId: String) {
        if (homeState.isStreaming || homeState.messageEdit != null) return
        val conversationId = selectedConversationId ?: return
        if (homeState.roleplay != null) {
            // 角色扮演里只有正文条目能走「改写」；停止/报错等系统提示没有正文，
            // 落到普通重发分支，按上一条用户消息的原样重跑一轮（失败通知才能触发重发）。
            val target = homeState.messages.filterIsInstance<AgentMessageUi>().firstOrNull { it.id == messageId }
            if (target != null) {
                val prefix = RoleplayConversationReducer.rewriteHistory(homeState, messageId) ?: return
                val runId = "run-${UUID.randomUUID()}"
                launchConversationRun(
                    conversationId, runId, target.content, emptyList(), prefix, null, homeState.messages,
                    homeState.copy(roleplayMessages = homeState.roleplayMessages.copy(
                        pendingRewrites = homeState.roleplayMessages.pendingRewrites + (runId to messageId),
                    )), homeState.reasoningEffort, operation = AgentRuntimeWire.OP_REWRITE_REPLY,
                    rewriteTargetMessageId = messageId,
                )
                return
            }
        }
        val boundary = AgentConversationRevisionReducer.boundary(homeState, messageId) ?: return
        val images = boundary.userMessage.images.mapIndexed { index, dataUrl ->
            PendingImageUi(
                id = "regenerate-${boundary.userMessage.id}-$index",
                uri = dataUrl,
                dataUrl = dataUrl,
                mimeType = dataUrl.imageMimeType(),
            )
        }
        val runId = "run-${UUID.randomUUID()}"
        val userHistoryMessage = AgentModelClient.buildUserHistoryMessage(
            text = AgentFileReferencePromptCodec.compactForHistory(boundary.userMessage.content),
            images = images.toHistoryImages(),
        ).copy(messageId = boundary.userMessage.id)
        if (boundary.contextWasCompacted) showCompactedRevisionNotice()
        val keptMessages = homeState.messages.take(boundary.userMessageIndex + 1)
        // 角色扮演的链接与修订表只保留裁剪后仍存在的消息，避免重发后残留指向已删除条目的关联。
        val trimmedRoleplay = if (homeState.roleplay == null) {
            homeState.roleplayMessages
        } else {
            val keptIds = keptMessages.mapTo(HashSet()) { it.id }
            homeState.roleplayMessages.copy(
                links = homeState.roleplayMessages.links.filterKeys { it in keptIds },
                revisions = homeState.roleplayMessages.revisions.filterKeys { it in keptIds },
            )
        }
        launchConversationRun(
            conversationId = conversationId,
            runId = runId,
            prompt = boundary.userMessage.content,
            images = images,
            history = boundary.historyPrefix,
            userHistoryMessage = userHistoryMessage,
            messages = keptMessages,
            state = homeState.copy(
                history = boundary.historyPrefix,
                journal = boundary.journalPrefix,
                roleplayMessages = trimmedRoleplay,
            ),
            reasoningEffort = homeState.reasoningEffort,
        )
    }

    fun compactCurrentContext() {
        val conversationId = selectedConversationId ?: return
        if (!hasRunCapacity() || !homeState.canCompactContext || modelPickerState.isChanging) return
        launchConversationRun(
            conversationId = conversationId,
            runId = java.util.UUID.randomUUID().toString(),
            prompt = "", images = emptyList(), history = homeState.history,
            userHistoryMessage = null, messages = homeState.messages, state = homeState,
            reasoningEffort = homeState.reasoningEffort, operation = AgentRuntimeWire.OP_COMPACT,
        )
    }

    private fun launchConversationRun(
        conversationId: String,
        runId: String,
        prompt: String,
        images: List<PendingImageUi>,
        history: List<AgentModelClient.ConversationMessage>,
        userHistoryMessage: AgentModelClient.ConversationMessage?,
        messages: List<AgentChatMessageUi>,
        state: AgentChatHomeUiState,
        reasoningEffort: ReasoningEffort,
        operation: String = AgentRuntimeWire.OP_CHAT,
        rewriteTargetMessageId: String? = null,
    ) {
        conversationRuns.bind(runId, conversationId)
        currentRunId = runId
        // 只读标记在这一刻定死：取本次派发带进来的会话快照，不读可变的 homeState。
        // 这里以前读 homeState.planMode，而这段代码要在落库 await 之后才跑，
        // 那一刻 homeState 可能已经切到别的会话（或正在收排队消息），开关就被读成 false。
        // 重写回复与压缩不是用户新开的一轮，不参与 plan。
        val planModeForRun = state.planMode && operation == AgentRuntimeWire.OP_CHAT
        // 目标模式同理取派发时的快照，且与计划模式互斥。planMode 现在由 runMode 直接派生
        // （get() = runMode == 1），两者不可能同真；保留互斥判断只为兼容旧快照，口径仍以计划优先。
        val goalModeForRun =
            state.runMode == AGENT_RUN_MODE_GOAL && !planModeForRun && operation == AgentRuntimeWire.OP_CHAT
        // 发送即绑定：会话记住本轮实际使用的模型，回落到默认模型时也随之更新。
        val runModelId = state.effectiveModelId

        updateConversation(
            conversationId,
            state.copy(
                modelId = runModelId,
                // 每一轮用户输入都是新的规划轮：上一轮的步骤不跟过来，执行阶段的回写会重新填满它。
                // 以前只在 plan 模式里清，关掉开关后旧清单会一直挂在面板上。
                planSteps = if (operation == AgentRuntimeWire.OP_CHAT) emptyList() else state.planSteps,
                isStreaming = true,
                history = if (operation == AgentRuntimeWire.OP_REWRITE_REPLY) state.history else history + listOfNotNull(userHistoryMessage),
                journal = state.journal.ifEmpty { state.history } + listOfNotNull(userHistoryMessage),
                isCompacting = operation == AgentRuntimeWire.OP_COMPACT,
                messages = messages,
                messageEdit = null,
            )
        )
        refreshConversationSummaries()
        val initialPersistence = persistConversations()

        val preparationJob = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            // write-ahead：用户消息未提交前不把可能产生副作用的 run 交给 Runtime。
            if (!initialPersistence.await()) {
                withContext(Dispatchers.Main) {
                    applyRunResult(
                        runId,
                        AgentRuntimeWire.RunResult(
                            runId = runId,
                            ok = false,
                            content = "",
                            error = appContext.getString(R.string.conversation_persistence_failed),
                        )
                    )
                }
                return@launch
            }
            state.roleplay?.let { binding ->
                try {
                    CharacterRepository.initialize(appContext)
                    CharacterRepository.get(binding.characterId)?.let { profile ->
                        val updatedBinding = binding.copy(
                            cardSnapshotJson = CharacterCardCodec.encodeJson(profile.card),
                            characterName = profile.card.name, avatarPath = profile.avatarPath,
                        )
                        val saved = withContext(Dispatchers.Main) {
                            conversationsById[conversationId]?.let { current ->
                                updateConversation(conversationId, current.copy(roleplay = updatedBinding))
                            }
                            persistConversations()
                        }.await()
                        check(saved) { "无法保存角色会话设定" }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AndroidAgentLogger.warnThrottled("character_run_prepare_failed") {
                        "Character preparation failed: type=${failure.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        applyRunResult(runId, AgentRuntimeWire.RunResult(runId, false, "", "无法读取或保存角色设定，请重试。",
                            operation = operation, rewriteTargetMessageId = rewriteTargetMessageId))
                    }
                    return@launch
                }
            }
            // 思考档位不再由 AGENT_THINKING_ENABLED 硬门控：开关只决定默认档位，对话内已选的档位直接生效。
            val permittedReasoningEffort = reasoningEffort
            val config = RuntimeConfigRepository.runtimeConfigFor(runModelId)?.copy(
                terminalTools = agentBooleanForUi(Prefs.Keys.AGENT_TERMINAL_TOOLS),
                browserTools = agentBooleanForUi(Prefs.Keys.AGENT_BROWSER_TOOLS),
                deviceDirectTools = agentBooleanForUi(Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS),
                deviceSensitiveReadTools =
                    agentBooleanForUi(Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS),
                deviceSensitiveActionTools =
                    agentBooleanForUi(Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS),
                subagentTools = agentBooleanForUi(Prefs.Keys.AGENT_SUBAGENT_ENABLED),
                thinkingEnabled = permittedReasoningEffort.enablesReasoning,
                reasoningEffort = permittedReasoningEffort,
            )
            if (config == null) {
                withContext(Dispatchers.Main) {
                    applyRunResult(
                        runId,
                        AgentRuntimeWire.RunResult(
                            runId = runId,
                            ok = false,
                            content = "",
                            error = appContext.getString(R.string.state_ui_please_configure_the_model_provider_and_model_fi_a36e15),
                        )
                    )
                }
                return@launch
            }
            val modelImages = images.map { p ->
                AgentModelClient.ModelImage(
                    reference = p.uri,
                    mimeType = p.mimeType,
                    bytes = 0,
                    source = "user_attach",
                )
            }
            if (withContext(Dispatchers.Main) { runId in stopRequestedRunIds }) {
                withContext(Dispatchers.Main) {
                    applyRunResult(runId, AgentRuntimeWire.RunResult(runId, false, "", "已停止", operation = operation))
                }
                return@launch
            }
            val outcome = runInterruptible {
                AgentRuntimeClient(appContext, AndroidAgentLogger).run(
                    request = AgentRuntimeWire.RunRequest(
                        operation = operation,
                        rewriteTargetMessageId = rewriteTargetMessageId,
                        runId = runId,
                        prompt = prompt,
                        config = config.copy(supportsSearchSuggestions = true),
                        planMode = planModeForRun,
                        goalMode = goalModeForRun,
                        // 目标闸门要的「本轮开跑前目标是否已经成立」：目标与验收条件都有才算成立。
                        // 只有目标、没有验收条件仍是半成品，闸门继续挡，逼模型补齐（对齐 Nexo）。
                        goalEstablished = state.goalText.isNotBlank() && state.goalCriteria.isNotEmpty(),
                        // 目标原文快照随 run 下发：Runtime 每 run 注入系统段，压缩后不丢。
                        // 只在目标模式填，避免普通/计划 run 白占 Binder 预算。
                        goalText = if (goalModeForRun) state.goalText else "",
                        goalCriteriaJson = if (goalModeForRun) {
                            PlanStepsCodec.encode(state.goalCriteria)
                        } else {
                            ""
                        },
                        goalStepsJson = if (goalModeForRun) {
                            PlanStepsCodec.encode(state.goalSteps)
                        } else {
                            ""
                        },
                        images = modelImages,
                        history = history,
                        handoff = AgentRuntimeWire.EntryHandoff(
                            id = runId,
                            source = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                            payload = io.github.mangi.eta.agent.runtime.AgentUiHandoffPayload(
                                conversationId = conversationId,
                                title = conversationTitles[conversationId].orEmpty(),
                            ).toJson(),
                        ),
                    ),
                    onEvent = { event -> enqueueRunEvent(runId, event) },
                )
            }
            if (outcome is AgentRuntimeClient.RunOutcome.Completed) {
                withContext(Dispatchers.Main) {
                    applyRunResult(runId, outcome.result, acknowledgeRuntimeResult = true)
                }
            }
        }
        currentRunJob = preparationJob
        if (!RootAccess.isGranted) {
            val leaseId = "prepare:$runId"
            val acquired = AgentExecutionService.acquire(appContext, leaseId) {
                scope.launch(Dispatchers.Main.immediate) {
                    stopRun(runId)
                }
            }
            if (!acquired) {
                preparationJob.cancel()
                applyRunResult(runId, AgentRuntimeWire.RunResult(
                    runId = runId,
                    ok = false,
                    content = "",
                    error = appContext.getString(R.string.capability_background_failed),
                ))
                return
            }
            preparationJob.invokeOnCompletion { AgentExecutionService.release(leaseId) }
        }
        preparationJob.start()
    }

    private fun List<PendingImageUi>.toHistoryImages(): List<AgentModelClient.ModelImage> =
        map { image ->
            // 路径引用（落盘后的历史消息回填）必须先物化成 provider 引用：
            // AgentConversationCodec.userMessage 要求 http/data 引用，路径直接进去会抛异常。
            val reference = AgentChatImageStore.toProviderDataUrl(appContext, image.dataUrl)
            AgentModelClient.ModelImage(
                reference = reference,
                mimeType = image.mimeType,
                bytes = reference.length,
                source = image.uri,
            )
        }

    private fun String.imageMimeType(): String =
        takeIf { startsWith("data:") }
            ?.substringAfter("data:")
            ?.substringBefore(';')
            ?.takeIf { it.startsWith("image/") }
            // 落盘后的路径引用按扩展名反推，拿不到就按 JPEG 兜底。
            ?: AgentChatImageStore.mimeForReference(this)

    /**
     * 标题派生统一走 [ConversationTitlePolicy]：先剥掉文件引用块与斜杠命令注入的技能块，
     * 再取首行截断。历史上这里直接对原始 prompt 取首行，`/pua …` 的标题就变成
     * `<skill_command id="pua"` 这种标签残片。
     */
    private fun defaultConversationTitle(
        request: String,
        references: List<AgentFileReference>,
    ): String = ConversationTitlePolicy.fromPrompt(request, references)

    private fun String.defaultConversationTitleFromMessage(): String =
        ConversationTitlePolicy.fromMessage(this)

    private fun showCompactedRevisionNotice() {
        Toast.makeText(
            appContext,
            appContext.getString(R.string.state_ui_the_earlier_context_has_been_compressed_and_will_cf6c86),
            Toast.LENGTH_LONG,
        ).show()
    }

    /**
     * 分享进来的文字：走输入框的注入通道（文本框自己有状态，只改业务 input 显示不出来），
     * 同时同步业务状态，用户改好自己发。
     */
    fun applySharedText(text: String) {
        io.github.mangi.eta.ui.components.AgentInputDrafts.inject(text)
        val current = homeState.input
        val merged = if (current.isBlank()) text else current.trimEnd() + "\n" + text
        updateCurrentConversation(homeState.copy(input = merged))
        io.github.mangi.eta.core.EtaTrace.log("share.apply", "注入输入框 ${text.length} 字")
        Toast.makeText(appContext, "分享的内容已填入输入框，改好就发。", Toast.LENGTH_SHORT).show()
    }

    fun attachImage(uri: String) {
        scope.launch(Dispatchers.IO) {
            // 串行化：多选一次会连发 N 个 attachImage，并发暂存会争抢同一目录的 IO，
            // 且每个都会扫一遍旧附件做清理，选 9 张图就是 9 次全目录扫描 —— 用户体感就是卡住。
            // 加锁后依次处理，首张很快出现缩略图，后面的排队完成，不会互相拖慢。
            imageAttachMutex.withLock {
                try {
                    val staged = AgentImageCodec.stageAttachment(
                        context = appContext,
                        value = uri,
                        source = "user_attach",
                    )
                    val image = when (staged) {
                        is AgentImageCodec.StageResult.Success -> staged.image
                        AgentImageCodec.StageResult.InsufficientStorage -> {
                            io.github.mangi.eta.core.EtaTrace.log(
                                "image.attach",
                                "action=stage_failed reason=insufficient_storage source=user_attach",
                            )
                            withContext(Dispatchers.Main) {
                                Toast.makeText(
                                    appContext,
                                    appContext.getString(R.string.capability_import_insufficient_storage),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                            return@launch
                        }
                        AgentImageCodec.StageResult.InvalidImage -> {
                            io.github.mangi.eta.core.EtaTrace.log(
                                "image.attach",
                                "action=stage_failed reason=invalid_image source=user_attach",
                            )
                            withContext(Dispatchers.Main) {
                                Toast.makeText(
                                    appContext,
                                    appContext.getString(R.string.state_ui_unable_to_read_this_image_please_try_again_or_us_d94978),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                            return@launch
                        }
                    }
                    val preview = AgentImageCodec.previewFromReference(appContext, image)
                    if (preview == null) {
                        deleteStagedAttachmentIfLocal(image.reference)
                        io.github.mangi.eta.core.EtaTrace.log(
                            "image.attach",
                            "action=preview_failed bytes=${image.bytes} size=${image.width}x${image.height}",
                        )
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                appContext,
                                appContext.getString(R.string.state_ui_unable_to_read_this_image_please_try_again_or_us_d94978),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                        return@launch
                    }
                    io.github.mangi.eta.core.EtaTrace.log(
                        "image.attach",
                        "action=staged bytes=${image.bytes} size=${image.width}x${image.height} " +
                            "preview_bytes=${preview.bytes} preview_size=${preview.width}x${preview.height}",
                    )
                    val pending = PendingImageUi(
                        id = "img-${UUID.randomUUID()}",
                        // 后续发送直接对私有暂存文件开只读 fd 零拷贝传输，既脱离 Photo Picker URI 生命周期，
                        // 也不在 UI 堆内存中囤积整张原图的 Base64。
                        uri = image.reference,
                        dataUrl = preview.reference,
                        mimeType = image.mimeType,
                    )
                    withContext(Dispatchers.Main) {
                        updateCurrentConversation(homeState.copy(pendingImages = homeState.pendingImages + pending))
                    }
                } finally {
                    val selectedUri = Uri.parse(uri)
                    if (selectedUri.scheme == ContentResolver.SCHEME_CONTENT) {
                        runCatching {
                            appContext.contentResolver.releasePersistableUriPermission(
                                selectedUri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION,
                            )
                        }
                    }
                }
            }
        }
    }

    /** 暂存回滚：只删私有暂存目录里的文件，URI、远程引用与其它路径原样不动。 */
    private fun deleteStagedAttachmentIfLocal(reference: String) {
        // 用父目录 canonical 比对，而不是恒真的 startsWith("/")：只有暂存目录里的文件才归回滚管。
        val stagingDirectory = runCatching {
            java.io.File(appContext.filesDir, "agent-attachments/images").canonicalFile
        }.getOrNull() ?: return
        val target = runCatching { java.io.File(reference).canonicalFile }.getOrNull() ?: return
        if (target.parentFile != stagingDirectory) return
        runCatching { target.delete() }.onFailure { failure ->
            // 回滚删不掉只留日志：不静默吞掉，但也不能盖掉真正的暂存失败原因。
            io.github.mangi.eta.core.EtaTrace.log(
                "image.attach",
                "action=rollback_delete_failed type=${failure.javaClass.simpleName}",
            )
        }
    }

    fun removePendingImage(id: String) {
        updateCurrentConversation(homeState.copy(pendingImages = homeState.pendingImages.filterNot { it.id == id }))
    }

    fun attachFiles(uris: List<String>) {
        if (uris.isEmpty()) return
        resolveAndAttachFileReferences {
            val gateway = AgentFileReferenceGateway(appContext, AndroidAgentLogger)
            uris.map { uri ->
                gateway.resolveDocumentUri(
                    uri = Uri.parse(uri),
                    expectedKind = AgentFileReferenceKind.File,
                )
            }
        }
    }

    fun attachFolder(uri: String) {
        resolveAndAttachFileReferences {
            val gateway = AgentFileReferenceGateway(appContext, AndroidAgentLogger)
            listOf(
                gateway.resolveDocumentUri(
                    uri = Uri.parse(uri),
                    expectedKind = AgentFileReferenceKind.Directory,
                )
            )
        }
    }

    fun attachFilePath(path: String) {
        resolveAndAttachFileReferences {
            listOf(AgentFileReferenceGateway(AndroidAgentLogger).resolveAbsolutePath(path))
        }
    }

    /**
     * 文件区（右侧工作区面板 / 工作区页面）长按条目 → 加入当前会话引用。
     *
     * 复用 [attachFilePath] 的解析、去重与失败提示；区别只有成功也提示：
     * 长按是隐藏手势，面板又把输入栏推到屏幕外，不给 Toast 就等于没反馈。
     */
    fun attachWorkspaceReference(path: String) {
        resolveAndAttachFileReferences(notifySuccess = true) {
            listOf(AgentFileReferenceGateway(AndroidAgentLogger).resolveAbsolutePath(path))
        }
    }

    fun removePendingFileReference(id: String) {
        updateCurrentConversation(
            homeState.copy(
                pendingFileReferences = homeState.pendingFileReferences.filterNot { it.id == id }
            )
        )
    }

    private fun resolveAndAttachFileReferences(
        notifySuccess: Boolean = false,
        resolver: () -> List<AgentFileReferenceGateway.Resolution>,
    ) {
        val ownerVersion = fileAttachmentOwnerVersion
        scope.launch(Dispatchers.IO) {
            val resolutions = resolver()
            val references = resolutions.mapNotNull { resolution ->
                (resolution as? AgentFileReferenceGateway.Resolution.Success)?.reference
            }
            val failures = resolutions.mapNotNull { resolution ->
                resolution as? AgentFileReferenceGateway.Resolution.Failure
            }
            withContext(Dispatchers.Main) {
                if (ownerVersion != fileAttachmentOwnerVersion) {
                    Toast.makeText(appContext, appContext.getString(R.string.state_ui_conversation_switched_selected_path_not_added_5bf91e), Toast.LENGTH_SHORT).show()
                    return@withContext
                }
                val existingPaths = homeState.pendingFileReferences
                    .mapTo(mutableSetOf()) { it.reference.absolutePath }
                val additions = references
                    .distinctBy { it.absolutePath }
                    .filter { existingPaths.add(it.absolutePath) }
                    .map { reference ->
                        PendingFileReferenceUi(
                            id = "file-${UUID.randomUUID()}",
                            reference = reference,
                        )
                    }
                if (additions.isNotEmpty()) {
                    updateCurrentConversation(
                        homeState.copy(
                            pendingFileReferences = homeState.pendingFileReferences + additions
                        )
                    )
                }
                val message = when {
                    failures.size == 1 && references.isEmpty() -> failures.single().userMessage
                    failures.isNotEmpty() -> appContext.resources.getQuantityString(
                        R.plurals.file_references_added_with_failures,
                        failures.size,
                        additions.size,
                        failures.size,
                    )
                    additions.isEmpty() -> appContext.getString(R.string.state_ui_the_selected_path_has_been_added_42b432)
                    notifySuccess -> if (additions.size == 1) {
                        appContext.getString(
                            R.string.workspace_attach_reference_done,
                            additions.first().reference.displayName,
                        )
                    } else {
                        appContext.resources.getQuantityString(
                            R.plurals.workspace_attach_reference_done_many,
                            additions.size,
                            additions.size,
                        )
                    }
                    else -> null
                }
                if (message != null) {
                    Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private val AgentFileReferenceGateway.Resolution.Failure.userMessage: String
        get() = when (error) {
            AgentFileReferenceGateway.Error.UnsupportedDocumentProvider ->
                appContext.getString(R.string.capability_import_denied)
            AgentFileReferenceGateway.Error.InvalidPath -> appContext.getString(R.string.state_ui_please_enter_a_valid_absolute_path_6afeb4)
            AgentFileReferenceGateway.Error.PathNotFound -> appContext.getString(R.string.state_ui_the_path_does_not_exist_or_is_no_longer_accessib_a9776e)
            AgentFileReferenceGateway.Error.UnsupportedFileType -> appContext.getString(R.string.state_ui_only_supports_normal_files_and_folders_4adea0)
            AgentFileReferenceGateway.Error.TypeMismatch -> appContext.getString(R.string.state_ui_the_selected_project_type_does_not_match_3a5c49)
            AgentFileReferenceGateway.Error.RootUnavailable -> appContext.getString(R.string.state_ui_root_is_not_available_and_the_path_cannot_be_ver_fc4c81)
            AgentFileReferenceGateway.Error.AccessDenied -> appContext.getString(R.string.capability_import_denied)
            AgentFileReferenceGateway.Error.ImportFailed -> appContext.getString(R.string.capability_import_failed)
            AgentFileReferenceGateway.Error.ImportTooLarge -> appContext.getString(
                R.string.capability_import_too_large,
                formatImportLimit(limitBytes),
            )
            AgentFileReferenceGateway.Error.ValidationTimedOut -> appContext.getString(R.string.state_ui_path_verification_timed_out_please_try_again_703687)
        }

    private val stopRequestedRunIds = mutableSetOf<String>()
    private val userStoppedRunIds = mutableSetOf<String>()

    fun stopCurrentRun() {
        // 只停当前会话自己的 run；找不到就什么都不做，绝不退回「最近一次 run」——
        // 那会把别的会话的任务停掉（多会话并行时的串台之一）。
        val runId = runIdForSelectedConversation() ?: return
        stopRun(runId)
    }

    /** 停止指定 run；非当前会话的 run 也能停。 */
    private fun stopRun(runId: String) {
        if (!stopRequestedRunIds.add(runId)) return
        // 用户主动停止必须留痕：applyRunResult 里 explicitlyStoppedByUser = userStoppedRunIds.remove(runId)，
        // 以前这个集合只有声明和 remove、从来没有 add，判据恒 false，
        // 停止后队列补发／摘要分支只能靠错误字符串猜，容易判错。显式标记比字符串比较可靠。
        userStoppedRunIds.add(runId)
        // 乐观回落：停止是用户明确动作，界面必须立刻给反馈。运行时侧已经改成「一收到 MSG_CANCEL
        // 就发布终态」（见 Service.cancelRun），但回执还要走一条 Binder + 主线程，这期间按钮和
        // 骨架继续挂在「运行中」，体感就是点了没反应。这里只改流式标记：消息内容、runId 归属、
        // stopRequestedRunIds 的补发逻辑都不动，真结果回来后 applyRunResult 负责最终对齐。
        // 先把攒着的增量刷掉，避免这次回落吃掉还没上屏的文本。
        flushPendingRunDelta(runId)
        setConversationStreaming(runId, false)
        scope.launch(Dispatchers.IO) {
            AgentRuntimeClient(appContext, AndroidAgentLogger).cancelRun(runId)
        }
    }

    /** 暂停当前会话的运行：只发指令，暂停位由执行侧写进真源，再回灌到按钮。 */
    fun pauseCurrentRun() {
        val runId = runIdForSelectedConversation() ?: return
        scope.launch(Dispatchers.IO) {
            AgentRuntimeClient(appContext, AndroidAgentLogger).pauseRun(runId)
        }
    }

    /** 恢复当前会话已暂停的运行。 */
    fun resumeCurrentRun() {
        val runId = runIdForSelectedConversation()
        // run 已经结束（审批被拦后模型收尾了）：没有可恢复的，
        // 但暂停标记留着会让按钮永远显示「已暂停 · 点继续恢复」，点了也没反应。
        if (runId == null) {
            io.github.mangi.eta.agent.runtime.RunControl.clearAllPaused("ui.resume")
            return
        }
        scope.launch(Dispatchers.IO) {
            AgentRuntimeClient(appContext, AndroidAgentLogger).resumeRun(runId)
            // 服务端可能已经没有这个 run，本地标记照样要清。
            io.github.mangi.eta.agent.runtime.RunControl.setPaused(runId, false, "ui.resume")
        }
    }

    private fun isReplyRewrite(runId: String): Boolean =
        conversationsById[conversationIdForRun(runId)]?.roleplayMessages?.pendingRewrites?.containsKey(runId) == true

    private fun restoreRunEvents(
        runId: String,
        events: List<AgentEvent>,
        replayEpochMs: Long? = null,
    ) {
        if (isReplyRewrite(runId)) return
        // 恢复是完整快照：先清除同一 run 的旧投影，再一次发布，避免历史增量重复追加
        // 或中途的 Running 状态使已结束的思考重新展开、播放动画。
        Snapshot.withMutableSnapshot {
            flushPendingRunDelta(runId)
            updateMessages(runId, updateTimestamp = false) { messages ->
                runMessageProjector.resetForReplay(
                    runId = runId,
                    messages = messages,
                    replaySupplementIndexes = events.filterIsInstance<AgentEvent.UserSupplementReceived>()
                        .mapTo(mutableSetOf()) { it.index },
                )
            }
            events.forEach { event ->
                applyRunEvent(runId, event, persistSupplement = false, replayEpochMs = replayEpochMs)
            }
        }
    }

    private fun enqueueRunEvent(runId: String, event: AgentEvent) {
        if (event is AgentEvent.AssistantBlockDelta) {
            if (event.kind == AgentEvent.AssistantBlockKind.TOOL_CALL || event.delta.isEmpty()) return

            runEventCoalescer.append(runId, event)?.let { ready ->
                applyRunEvent(runId, ready)
            }
            scheduleRunDeltaFlush(runId)
            return
        }

        flushPendingRunDelta(runId)
        applyRunEvent(runId, event)
    }

    private fun scheduleRunDeltaFlush(runId: String) {
        if (runEventFlushJobs[runId]?.isActive == true) return
        runEventFlushJobs[runId] = scope.launch {
            delay(STREAM_UI_UPDATE_INTERVAL_MS)
            runEventFlushJobs.remove(runId)
            flushPendingRunDelta(runId)
        }
    }

    private fun flushPendingRunDelta(runId: String) {
        runEventFlushJobs.remove(runId)?.cancel()
        runEventCoalescer.flush(runId)?.let { event ->
            applyRunEvent(runId, event)
        }
    }

    private fun applyRunEvent(
        runId: String,
        event: AgentEvent,
        persistSupplement: Boolean = true,
        replayEpochMs: Long? = null,
    ) {
        if (isReplyRewrite(runId)) {
            if (event is AgentEvent.RunStarted && runId in stopRequestedRunIds) scope.launch(Dispatchers.IO) {
                AgentRuntimeClient(appContext, AndroidAgentLogger).cancelRun(runId)
            }
            return
        }
        // 请求侧裁剪提示：新一轮开始清空，本次确实裁了才显示。
        when (event) {
            is AgentEvent.RunStarted -> {
                historyTrimNotice = null
            }
            is AgentEvent.HistoryTrimmed -> historyTrimNotice = event.omittedUserRounds to event.omittedMessages
            else -> Unit
        }
        when (event) {
            is AgentEvent.UserSupplementReceived ->
                insertSupplementMessage(runId, event.index, event.text, persist = persistSupplement)
            // 计划清单跟着产出走：只更新状态，不推进会话时间戳（和流式增量同级）。
            // 空清单＝上一轮作废（旧版本运行时兼容信号），照收防止面板挂旧步骤。
            // 运行中插话不再下发空清单（2026-11-20：插话会抹掉用户正在看的执行清单），
            // 旧清单等新一轮 update_plan 自然替换。
            is AgentEvent.PlanUpdated -> conversationIdForRun(runId)?.let { id ->
                val steps = PlanStepsCodec.decode(event.stepsJson)
                val existing = conversationsById[id]
                if (existing != null && existing.planSteps != steps) {
                    updateConversation(id, existing.copy(planSteps = steps), updateTimestamp = false)
                }
            }
            is AgentEvent.GoalUpdated -> conversationIdForRun(runId)?.let { id ->
                // 目标与步骤分开比对：只改步骤时不能把 goal_text 也写一遍（会推进 updatedAt 之外
                // 的语义，也让「目标是否变化」无从判断）。空 goal 视为无效快照，直接丢弃——
                // 运行时侧已拦过一次，这里再兜一层，避免把面板标题写成空串。
                val goalText = event.goal.trim()
                if (goalText.isEmpty()) return@let
                val steps = PlanStepsCodec.decode(event.stepsJson)
                val existing = conversationsById[id] ?: return@let
                // 空 criteriaJson＝本轮没带验收条件（模型漏参数或旧运行时），保留面板现值；
                // 只有显式空数组才是「用户/模型要清空」。
                val criteria = if (event.criteriaJson.isBlank()) {
                    existing.goalCriteria
                } else {
                    PlanStepsCodec.decode(event.criteriaJson)
                }
                // 普通模式下模型自己建了目标（Nexo 的自动升级）：把会话切到目标模式，
                // 用户不必先手动点按钮；已经手动选过计划/目标的会话不在这里被改动。
                val nextRunMode = if (event.escalateToGoal && existing.runMode == AGENT_RUN_MODE_NORMAL) {
                    AGENT_RUN_MODE_GOAL
                } else {
                    existing.runMode
                }
                if (existing.goalText != goalText || existing.goalSteps != steps ||
                    existing.goalCriteria != criteria || existing.runMode != nextRunMode
                ) {
                    updateConversation(
                        id,
                        existing.copy(
                            goalText = goalText,
                            goalSteps = steps,
                            goalCriteria = criteria,
                            runMode = nextRunMode,
                        ),
                        updateTimestamp = false,
                    )
                }
            }
            is AgentEvent.RunStarted -> if (runId in stopRequestedRunIds) scope.launch(Dispatchers.IO) {
                AgentRuntimeClient(appContext, AndroidAgentLogger).cancelRun(runId)
            }
            // 流式增量与 Subagent 过程快照只刷新消息，不推进会话时间戳，也不重算侧栏摘要；其余可见变化两者都更新。
            is AgentEvent.AssistantBlockDelta,
            is AgentEvent.SubagentProgress,
            -> updateMessages(runId, updateTimestamp = false) { messages ->
                runMessageProjector.applyEvent(runId, event, messages, replayEpochMs = replayEpochMs)
            }
            is AgentEvent.UsageReceived -> {
                val usage = event.usage.toUi()
                if (!usage.isEmpty) conversationIdForRun(runId)?.let { id -> conversationsById[id]?.let {
                    updateConversation(id, it.copy(lastModelUsage = usage))
                } }
                updateRunTrace(runId) { messages -> runMessageProjector.applyEvent(runId, event, messages) }
            }
            is AgentEvent.ContextCompaction -> {
                if (event.phase == AgentEvent.ContextCompaction.PHASE_COMPLETED) conversationIdForRun(runId)?.let { id ->
                    conversationsById[id]?.let { current -> updateConversation(id, current.copy(
                        lastModelUsage = current.lastModelUsage?.copy(contextTokens = null),
                    )) }
                }
                updateRunTrace(runId) { messages -> runMessageProjector.applyEvent(runId, event, messages) }
            }
            else -> updateRunTrace(runId) { messages ->
                runMessageProjector.applyEvent(runId, event, messages, replayEpochMs = replayEpochMs)
            }
        }
    }

    private fun applyRunResult(
        runId: String,
        result: AgentRuntimeWire.RunResult,
        acknowledgeRuntimeResult: Boolean = false,
    ) {
        flushPendingRunDelta(runId)
        val completedConversationId = conversationIdForRun(runId)
        val explicitlyStoppedByUser = userStoppedRunIds.remove(runId)
        val rewriting = result.operation == AgentRuntimeWire.OP_REWRITE_REPLY || isReplyRewrite(runId)
        stopRequestedRunIds.remove(runId)
        if (runId == currentRunId) {
            currentRunId = null
            currentRunJob = null
        }
        if (rewriting) {
            val conversationId = conversationIdForRun(runId)
            val existing = conversationsById[conversationId]
            if (conversationId != null && existing != null && result.contextSnapshotRef.isBlank()) {
                updateConversation(conversationId, RoleplayConversationReducer.applyRewrite(existing, runId, result))
            } else setConversationStreaming(runId, false)
            runMessageProjector.clearRun(runId)
            conversationRuns.release(runId)
            refreshConversationSummaries()
            persistConversations(onSaved = if (acknowledgeRuntimeResult && result.contextSnapshotRef.isBlank()) {
                { AgentRuntimeClient(appContext, AndroidAgentLogger).ackResult(runId) }
            } else null)
            return
        }
        updateRunTrace(runId) { messages ->
            runMessageProjector.finishContextCompaction(
                runId = runId,
                messages = runMessageProjector.finalizeRun(runId, messages),
                detail = if (result.ok) {
                    "上下文压缩完成"
                } else {
                    result.error ?: "上下文压缩已停止"
                },
                failed = !result.ok,
            )
        }
        if (result.contextSnapshotRef.isBlank()) {
            applyConversationHistoryResult(runId, result.transcript, result.contextSnapshot, !result.ok || result.contextSnapshot != null)
        }
        when {
            result.operation == AgentRuntimeWire.OP_COMPACT ||
                conversationsById[conversationIdForRun(runId)]?.isCompacting == true -> updateMessages(runId) { messages ->
                    AgentRunMessageProjector.mergeCompactionResultNotice(
                        runId = runId,
                        messages = messages,
                        ok = result.ok,
                        detail = if (result.ok) "上下文压缩完成"
                        else AgentErrorText.toChinese(result.error, "上下文压缩失败"),
                    )
                }
            else -> {
                val notice = when {
                    result.ok && result.content.isNotBlank() -> null
                    result.ok -> SystemNoticeCode.EmptyResult
                    result.error == LEGACY_STOPPED_ERROR || result.error == SYNTHETIC_STATUS_STOPPED ->
                        SystemNoticeCode.Stopped
                    else -> SystemNoticeCode.RuntimeFailed
                }
                updateMessages(runId) { messages ->
                    AgentRunMessageProjector.applyResult(
                        runId, messages, result.content, notice,
                        detail = result.error
                            .takeIf { notice == SystemNoticeCode.RuntimeFailed }
                            ?.let { raw -> AgentErrorText.toChinese(raw) },
                    )
                }
            }
        }
        setConversationStreaming(runId, false)
        conversationIdForRun(runId)?.let { id -> conversationsById[id]?.let {
            updateConversation(id, RoleplayConversationReducer.linkRun(it, runId))
        } }
        runMessageProjector.clearRun(runId)
        conversationRuns.release(runId)
        refreshConversationSummaries()
        persistConversations(
            onSaved = if (acknowledgeRuntimeResult && result.contextSnapshotRef.isBlank()) {
                {
                    AgentRuntimeClient(appContext, AndroidAgentLogger).ackResult(runId)
                }
            } else {
                null
            }
        )
        if (acknowledgeRuntimeResult && result.operation == AgentRuntimeWire.OP_CHAT &&
            result.ok && result.content.isNotBlank()
        ) {
            completedConversationId?.let { maybeGenerateConversationTitle(it, result.content) }
        }
        // 队列派发按「这个会话自己还在不在跑」判定：以前用全局 currentRunId == null，
        // 多会话并行时先跑完的会话会被别的会话卡住，排队消息一直发不出去。
        if (completedConversationId != null) {
            val finishedState = conversationsById[completedConversationId]
            if (finishedState != null && !finishedState.isStreaming && finishedState.queuedMessages.isNotEmpty()) {
                val stoppedByUser = explicitlyStoppedByUser ||
                    (!result.ok && (result.error == LEGACY_STOPPED_ERROR || result.error == SYNTHETIC_STATUS_STOPPED))
                val (afterPopState, nextQueued) = AgentMessageQueueReducer.pollNextToSendAfterRun(
                    state = finishedState,
                    stoppedByUser = stoppedByUser,
                )
                updateConversation(completedConversationId, afterPopState, updateTimestamp = false)
                if (nextQueued != null) {
                    dispatchQueuedMessage(completedConversationId, nextQueued)
                }
            }
        }
    }

    /**
     * 首轮点击发送即触发自动命名：不等助手回复，直接按用户首条消息预判话题。
     *
     * 与 [maybeGenerateConversationTitle] 共用同一套占位判定、手动改名保护与单飞行任务；
     * 该次请求失败或结果被判定无效时，回复落盘后由 [maybeGenerateConversationTitle] 重试。
     */
    private fun maybeGenerateConversationTitleOnSend(
        conversationId: String,
        userPrompt: String,
        fileReferences: List<AgentFileReference>,
        modelId: String?,
    ) {
        if (conversationId in manuallyRenamedConversationIds) return
        if (conversationId in autoGeneratedTitleIds) return
        if (titleGenerationJobs.containsKey(conversationId)) return
        val expectedFallback = pendingAutoTitleFallbacks[conversationId]
            ?: defaultConversationTitle(userPrompt, fileReferences)
        val currentTitle = conversationTitles[conversationId].orEmpty()
        if (currentTitle.isNotBlank() && currentTitle != expectedFallback) return
        // 此刻会话还没进 conversationsById（updateConversation 在 launchConversationRun 里），
        // 所以优先用调用方传入的本轮生效模型，避免标题请求落到默认模型配置上。
        val conversationModelId = modelId ?: conversationsById[conversationId]?.modelId ?: homeState.modelId
        titleGenerationJobs.remove(conversationId)?.cancel()
        val job = scope.launch {
            val generatedTitle = try {
                titleGenerator.generate(
                    userPrompt = userPrompt,
                    conversationModelId = conversationModelId,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                AndroidAgentLogger.warnThrottled("auto_conversation_title_failed") {
                    "Auto conversation title generation failed on send: type=${failure.safeLogType()}"
                }
                null
            }
            if (generatedTitle.isNullOrBlank()) return@launch
            if (conversationId !in conversationsById ||
                conversationId in manuallyRenamedConversationIds
            ) {
                return@launch
            }
            val latestTitle = conversationTitles[conversationId].orEmpty()
            if (latestTitle != expectedFallback && latestTitle.isNotBlank()) return@launch
            pendingAutoTitleFallbacks.remove(conversationId)
            autoGeneratedTitleIds.add(conversationId)
            conversationTitles = conversationTitles + (conversationId to generatedTitle)
            refreshConversationSummaries()
            persistConversations()
        }
        titleGenerationJobs[conversationId] = job
        job.invokeOnCompletion {
            if (titleGenerationJobs[conversationId] === job) {
                titleGenerationJobs.remove(conversationId)
            }
        }
    }

    /**
     * 新会话首轮回复落盘后异步提炼语义标题；仅接管仍为自动派生标题的会话，
     * 手动改名或非首轮会话不覆盖。失败静默保留占位，等待下次 run 结束重试。
     */
    private fun maybeGenerateConversationTitle(
        conversationId: String,
        assistantReply: String,
    ) {
        if (conversationId in manuallyRenamedConversationIds) {
            return
        }
        val state = conversationsById[conversationId] ?: return
        if (state.roleplay != null) return
        val expectedFallback = pendingAutoTitleFallbacks[conversationId] ?: run {
            val users = state.messages.filterIsInstance<UserMessageUi>()
            if (users.size == 1 && conversationId !in autoGeneratedTitleIds) {
                users.first().content.defaultConversationTitleFromMessage()
            } else {
                null
            }
        } ?: return
        val currentTitle = conversationTitles[conversationId].orEmpty()
        if (currentTitle != expectedFallback && currentTitle.isNotBlank()) return
        val firstUserPrompt = state.messages
            .filterIsInstance<UserMessageUi>()
            .firstOrNull()
            ?.content
            .orEmpty()
        val conversationModelId = state.modelId
        titleGenerationJobs.remove(conversationId)?.cancel()
        val job = scope.launch {
            val generatedTitle = try {
                titleGenerator.generate(
                    userPrompt = firstUserPrompt,
                    assistantReply = assistantReply,
                    conversationModelId = conversationModelId,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                AndroidAgentLogger.warnThrottled("auto_conversation_title_failed") {
                    "Auto conversation title generation failed: type=${failure.safeLogType()}"
                }
                null
            }
            if (generatedTitle.isNullOrBlank()) return@launch
            if (conversationId !in conversationsById ||
                conversationId in manuallyRenamedConversationIds
            ) {
                return@launch
            }
            val latestTitle = conversationTitles[conversationId].orEmpty()
            if (latestTitle != expectedFallback && latestTitle.isNotBlank()) return@launch
            pendingAutoTitleFallbacks.remove(conversationId)
            autoGeneratedTitleIds.add(conversationId)
            conversationTitles = conversationTitles + (conversationId to generatedTitle)
            refreshConversationSummaries()
            persistConversations()
        }
        titleGenerationJobs[conversationId] = job
        job.invokeOnCompletion {
            if (titleGenerationJobs[conversationId] === job) {
                titleGenerationJobs.remove(conversationId)
            }
        }
    }

    private fun updateRunTrace(
        runId: String,
        transform: (List<AgentChatMessageUi>) -> List<AgentChatMessageUi>,
    ) {
        if (updateMessages(runId, transform = transform)) refreshConversationSummaries()
    }

    private fun insertSupplementMessage(
        runId: String,
        index: Int,
        text: String,
        persist: Boolean = true,
    ) {
        updateMessages(runId) { messages ->
            val id = AgentPendingResultRecovery.supplementMessageId(runId, index)
            if (messages.any { it.id == id }) {
                messages
            } else {
                messages + UserMessageUi(id = id, content = text)
            }
        }
        refreshConversationSummaries()
        if (persist) persistConversations()
    }

    private fun updateMessages(
        runId: String,
        updateTimestamp: Boolean = true,
        transform: (List<AgentChatMessageUi>) -> List<AgentChatMessageUi>,
    ): Boolean {
        val conversationId = conversationIdForRun(runId) ?: return false
        val state = conversationsById[conversationId] ?: return false
        val messages = transform(state.messages)
        // 投影对无可见变化的事件返回原列表；此时不推进会话时间戳，避免请求开始、轮次开始等事件改变排序。
        if (messages === state.messages) return false
        updateConversation(
            conversationId = conversationId,
            state = state.copy(messages = messages),
            updateTimestamp = updateTimestamp,
        )
        return true
    }

    private fun applyConversationHistoryResult(
        runId: String,
        additions: List<AgentModelClient.ConversationMessage>,
        snapshot: AgentContextSnapshot? = null,
        retainPendingSupplements: Boolean = snapshot != null,
    ) {
        val conversationId = conversationIdForRun(runId) ?: return
        // 归属判定：只有「该会话当前登记的 run」才能把自己的 transcript 并进 history。
        // 点停止后 isStreaming 被乐观置假，用户立刻发下一条就登记了新 run，
        // 旧 run 的迟到结果若照常落入，AgentRuntimeHistoryReducer.apply 会走
        // state.history + additions，把旧 transcript 追加到新 user 消息之后（顺序错乱）。
        // 与 setConversationStreaming 用同一个 gate，两处口径一致。
        val owner = conversationRuns.runIdOf(conversationId)
        if (owner != null && owner != runId) return
        val state = conversationsById[conversationId] ?: return
        val outcome = AgentRuntimeHistoryReducer.apply(state, runId, additions, snapshot, retainPendingSupplements)
        if (!outcome.alreadyApplied) updateConversation(conversationId, outcome.state)
    }

    private fun updateCurrentConversation(
        state: AgentChatHomeUiState,
        updateTimestamp: Boolean = true,
    ) {
        val conversationId = selectedConversationId
        if (conversationId == null) {
            homeState = state
        } else {
            updateConversation(conversationId, state, updateTimestamp = updateTimestamp)
        }
    }

    private fun moveCurrentDraftToNewConversation() {
        val draft = homeState
        selectedConversationId = null
        homeState = emptyChatState(defaultReasoningEffort(null).enablesReasoning).copy(
            input = draft.input,
            thinkingEnabled = draft.reasoningEffort.enablesReasoning,
            reasoningEffort = draft.reasoningEffort,
            availableReasoningEfforts = reasoningEffortOptions(draft.reasoningEffort),
            reasoningCapabilities = currentReasoningCapabilities,
            pendingImages = draft.pendingImages,
            pendingFileReferences = draft.pendingFileReferences,
            modelId = draft.modelId,
        )
        conversationPaneState = conversationPaneState.copy(
            recentOpenedIds = recentOpenedIds,selectedConversationId = null)
    }

    private fun updateConversation(
        conversationId: String,
        state: AgentChatHomeUiState,
        updateTimestamp: Boolean = true,
    ) {
        // 占位会话的消息与上下文不在内存里：真有数据写进来时只接住草稿类瞬时字段，
        // 数据字段沿用占位并从库里补载，避免把空列表当新状态覆盖库内历史（#006）。
        val existing = conversationsById[conversationId]
        val safeState = if (existing != null && conversationId in partiallyLoadedConversationIds && state.messages.isNotEmpty()) {
            ensureConversationLoaded(conversationId)
            existing.copy(
                input = state.input,
                inputResetToken = state.inputResetToken,
                isCompacting = state.isCompacting,
                availableReasoningEfforts = state.availableReasoningEfforts,
                pendingImages = state.pendingImages,
                pendingFileReferences = state.pendingFileReferences,
                queuedMessages = state.queuedMessages,
                messageEdit = state.messageEdit,
                commandConfirm = state.commandConfirm,
                // 占位状态本就带了元数据里的 runMode/计划/目标（buildPlaceholderState），
                // 用户在补载完成前的手改必须接住，否则保存目标会被这层保护静默丢弃。
                runMode = state.runMode,
                planSteps = state.planSteps,
                goalText = state.goalText,
                goalSteps = state.goalSteps,
                goalCriteria = state.goalCriteria,
            )
        } else {
            state
        }
        conversationsById = conversationsById + (conversationId to safeState)
        // 草稿落盘：输入框每次变化/清空都同步，切会话或重启后还能贴回来。
        ChatDraftStore.save(appContext, conversationId, safeState.input)
        if (updateTimestamp) {
            conversationUpdatedAt = conversationUpdatedAt + (conversationId to System.currentTimeMillis())
        }
        if (conversationId == selectedConversationId) {
            homeState = safeState
        }
    }

    private fun setConversationStreaming(runId: String, isStreaming: Boolean) {
        val conversationId = conversationIdForRun(runId) ?: return
        if (!isStreaming) {
            // 归属判定：旧 run 的迟到结果不能把「已经接管这个会话」的新 run 的流式位清掉，
            // 否则按钮从停止变回发送、用户再发就又起第三个 run；取消路径上
            // contextSnapshot 缺失时 AgentRuntimeHistoryReducer.apply 还会走
            // state.history + additions，把旧 transcript 追加到新 user 消息之后（顺序错乱）。
            // 同一时刻只让「该会话当前登记的 run」自己收尾。
            val owner = conversationRuns.runIdOf(conversationId)
            if (owner != null && owner != runId) return
            // 只清自己这一个 run 的控制位：符合 RunControl「写入只发生在执行侧」的契约，
            // 也不再无条件清（旧写法会把新 run 的暂停/归属记录一起抹掉）。
            RunControl.clearRun(runId, "ui.finished")
        }
        val state = conversationsById[conversationId] ?: return
        updateConversation(conversationId, state.copy(isStreaming = isStreaming, isCompacting = state.isCompacting && isStreaming))
    }

    private fun conversationIdForRun(runId: String): String? = conversationRuns.conversationIdOf(runId)

    private fun conversationStateForRun(runId: String): AgentChatHomeUiState {
        val conversationId = conversationIdForRun(runId) ?: return emptyChatState(defaultReasoningEffort(null).enablesReasoning)
        return conversationsById[conversationId] ?: emptyChatState(defaultReasoningEffort(null).enablesReasoning)
    }

    private fun refreshConversationSummaries() {
        val summaries = conversationsById.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, AgentChatHomeUiState>> { conversationPinned[it.key] == true }
                    .thenByDescending { conversationUpdatedAt[it.key] ?: 0L },
            )
            .map { (id, state) ->
                val lastMessage = state.messages.lastOrNull()
                ConversationSummaryUi(
                    id = id,
                    title = conversationTitles[id].orEmpty().ifBlank {
                        appContext.getString(R.string.conversation_unnamed)
                    },
                    preview = when (lastMessage) {
                        is UserMessageUi -> AgentFileReferencePromptCodec
                            .parse(lastMessage.content)
                            .let { parsed ->
                                AgentFileReferencePolicy.titleSource(
                                    request = parsed.request,
                                    references = parsed.references,
                                )
                            }
                        is AgentMessageUi -> lastMessage.content.ifBlank {
                            appContext.getString(R.string.conversation_preview_reasoning)
                        }
                        is SystemNoticeMessageUi -> noticeText(lastMessage.code)
                        is ThinkingMessageUi -> appContext.getString(R.string.conversation_preview_reasoning)
                        is ToolActivityMessageUi -> appContext.getString(
                            R.string.conversation_preview_tool_call,
                            lastMessage.toolName,
                        )
                        else -> conversationPreviews[id]
                            ?: appContext.getString(R.string.conversation_preview_empty)
                    }.take(MAX_PREVIEW_CHARS),
                    timeLabel = if (state.isStreaming) {
                        appContext.getString(R.string.time_now)
                    } else {
                        conversationUpdatedAt[id]?.let { timestamp ->
                            ConversationTimeLabels.label(
                                timestampMillis = timestamp,
                                locale = appContext.resources.configuration.locales[0],
                                use24HourClock = DateFormat.is24HourFormat(appContext),
                                yesterdayLabel = appContext.getString(R.string.time_yesterday),
                                recentLabel = appContext.getString(R.string.time_recent),
                            )
                        } ?: appContext.getString(R.string.time_recent)
                    },
                    updatedAtMillis = conversationUpdatedAt[id] ?: 0L,
                    mode = ConversationModeUi.Chat,
                    characterName = state.roleplay?.characterName,
                    characterAvatarPath = state.roleplay?.avatarPath,
                    isPinned = conversationPinned[id] == true,
                    categoryId = conversationCategoryIds[id],
                    categoryName = conversationCategoryIds[id]?.let { cid -> conversationCategories.firstOrNull { it.id == cid }?.name },
                    isActiveRun = state.isStreaming,
                )
            }
        val query = conversationPaneState.searchQuery.trim()
        conversationPaneState = conversationPaneState.copy(
            recentOpenedIds = recentOpenedIds,
            selectedConversationId = selectedConversationId,
            categories = conversationCategories.sortedWith(compareBy({ it.sortOrder }, { it.createdAt })).map { it.id to it.name },
            conversations = if (query.isBlank()) {
                summaries
            } else {
                contentMatchCache.keys.retainAll(conversationsById.keys)
                summaries.filter { summary ->
                    summary.title.contains(query, ignoreCase = true) ||
                        summary.preview.contains(query, ignoreCase = true) ||
                        conversationContentMatches(summary.id, query)
                }
            },
        )
    }

    // 内容匹配按（查询词, 会话状态引用）缓存：刷新摘要时未变化的会话不重复全文扫描。
    private val contentMatchCache = mutableMapOf<String, ContentMatchCacheEntry>()

    private fun conversationContentMatches(conversationId: String, query: String): Boolean {
        val state = conversationsById[conversationId] ?: return false
        val cached = contentMatchCache[conversationId]
        if (cached != null && cached.query == query && cached.state === state) {
            return cached.matches
        }
        val matches = state.contentMatches(query) { code -> noticeText(code) }
        contentMatchCache[conversationId] = ContentMatchCacheEntry(query, state, matches)
        return matches
    }

    /**
     * #006：启动只把选中会话读进内存，其余会话只放元数据。
     * 用户切过来时在这里按需补载；失败保留占位状态，不阻塞其它操作。
     *
     * 失败必须可见（2026-11-26 审核 P1-4）：旧写法 `runCatching { }.getOrNull()` 把
     * [io.github.mangi.eta.data.db.ChunkedTextDao.restoreTextTail] 抛出的「引用头损坏 /
     * 分块缺失」压成 null，用户点开会话毫无反应、也没有一行日志。现在三态结果分开，
     * 失败既写日志也贴结果卡，占位状态保留以便重试。
     */
    private fun ensureConversationLoaded(conversationId: String) {
        if (conversationId !in partiallyLoadedConversationIds) return
        if (conversationLoadJobs[conversationId]?.isActive == true) return
        val placeholderInput = conversationsById[conversationId]?.input.orEmpty()
        val job = scope.launch {
            try {
                when (val outcome = loadConversationOutcome(conversationId, "ensure") {
                        AgentConversationStore.loadConversation(appContext, conversationId)
                    }) {
                    is ConversationLoadOutcome.Loaded -> withContext(Dispatchers.Main.immediate) {
                        applyLoadedConversation(conversationId, outcome.state, placeholderInput)
                    }
                    is ConversationLoadOutcome.Failed -> withContext(Dispatchers.Main.immediate) {
                        reportConversationLoadFailure(conversationId, outcome)
                    }
                    // 会话行已不存在：占位状态没有东西可补，静默跳过不是吞异常。
                    ConversationLoadOutcome.Missing -> Unit
                }
            } finally {
                withContext(Dispatchers.Main.immediate) { conversationLoadJobs.remove(conversationId) }
            }
        }
        conversationLoadJobs[conversationId] = job
    }

    /**
     * suspend 版本：运行时恢复要在写入前确认目标会话已完整加载。
     *
     * 失败时同样上报（日志 + 结果卡）：这里曾经 `?: return`，恢复轨迹会往占位状态里写，
     * 用户看到的是「历史突然少了一段」而不是任何错误。
     */
    private suspend fun awaitConversationLoaded(conversationId: String) {
        if (conversationId !in partiallyLoadedConversationIds) return
        val placeholderInput = conversationsById[conversationId]?.input.orEmpty()
        when (val outcome = loadConversationOutcome(conversationId, "await") {
                AgentConversationStore.loadConversation(appContext, conversationId)
            }) {
            is ConversationLoadOutcome.Loaded -> withContext(Dispatchers.Main.immediate) {
                applyLoadedConversation(conversationId, outcome.state, placeholderInput)
            }
            is ConversationLoadOutcome.Failed -> withContext(Dispatchers.Main.immediate) {
                reportConversationLoadFailure(conversationId, outcome)
            }
            ConversationLoadOutcome.Missing -> Unit
        }
    }

    /**
     * 补载失败的唯一出口：写诊断日志，并在该会话的结果卡上给出可见错误。
     *
     * 只在用户当前正看着这个会话时弹卡：后台补载（运行时恢复、导入后重载）不抢用户的界面焦点，
     * 但日志一行都不会少。
     */
    private fun reportConversationLoadFailure(
        conversationId: String,
        failure: ConversationLoadOutcome.Failed,
    ) {
        ConversationLoadFailure.emit(failure, conversationLoadLogSink)
        if (conversationId != selectedConversationId) return
        showCommandResult(CommandResultUi(title = failure.userMessage(), isError = true))
    }

    private fun applyLoadedConversation(
        conversationId: String,
        loaded: AgentChatHomeUiState,
        placeholderInput: String,
    ) {
        partiallyLoadedConversationIds -= conversationId
        val placeholder = conversationsById[conversationId]
        // 只有 messages / journal / history 是库里的真值；草稿、待发送图片、排队消息、
        // 编辑态这些都在内存里，补载必须原样留住，否则切会话会丢一次输入。
        val base = if (selectedConversationId == conversationId) homeState else placeholder
        // 合并口径抽到 mergeLoadedConversationState：补载期间用户手改的目标/计划/模式
        // 必须盖过库里读到的旧值，否则刚保存的目标会被补载结果冲掉（编辑为空）。
        val merged = mergeLoadedConversationState(loaded, base, placeholderInput)
        conversationsById = conversationsById + (conversationId to merged)
        conversationPersistence.markLoaded(
            conversationId,
            merged,
            conversationTitles[conversationId].orEmpty(),
            conversationUpdatedAt[conversationId] ?: 0L,
        )
        if (selectedConversationId == conversationId) {
            homeState = merged.copy(inputResetToken = homeState.inputResetToken)
            refreshConversationModel()
        }
        refreshConversationSummaries()
    }

    /** 会话被删：解除占位保护，保存时才会真正删掉这一行。 */
    private fun forgetLoadedConversation(conversationId: String) {
        partiallyLoadedConversationIds -= conversationId
        conversationLoadJobs.remove(conversationId)?.cancel()
        conversationPersistence.markDropped(conversationId)
    }

    private fun persistConversations(onSaved: (() -> Unit)? = null): Deferred<Boolean> {
        val selected = selectedConversationId
        val conversations = conversationsById
        val titles = conversationTitles
        val timestamps = conversationUpdatedAt
        return synchronized(persistenceLock) {
            // 未保存会阻止结果回执和 write-ahead 运行，由导入后的重载或失败后的补写收尾。
            if (persistencePaused) return CompletableDeferred(false)
            val previous = persistenceJob
            val persistence = conversationPersistence
            scope.async(Dispatchers.IO) {
                try {
                    previous?.join()
                    persistence.save(appContext,
                        AgentConversationStore.Snapshot(
                            selectedConversationId = selected,
                            conversationsById = conversations,
                            titles = titles,
                            updatedAt = timestamps,
                            partiallyLoadedConversationIds = partiallyLoadedConversationIds.toSet(),
                        ),
                        // #002：归属跟着会话行一起落库，新会话第一次保存就带上分类。
                        conversationCategoryIds.toMap(),
                    )
                    onSaved?.invoke()
                    true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (throwable: Throwable) {
                    AndroidAgentLogger.error(
                        "Agent conversation persistence failed: type=${throwable.safeLogType()}"
                    )
                    // 这条失败会直接变成用户看到的「无法保存对话」，病因却只存在于 logcat 的几分钟
                    // 缓冲里；按天日志文件才是事后能查的那份记录。
                    io.github.mangi.eta.core.EtaTrace.log(
                        "persist.fail",
                        "write-ahead type=${throwable.safeLogType()}",
                        io.github.mangi.eta.core.AppLogLevel.ERROR,
                    )
                    false
                }
            }.also { persistenceJob = it }
        }
    }

    private fun observeMindProactiveState() {
        scope.launch(Dispatchers.IO) {
            runCatching {
                SettingsDataStore.init(appContext)
                MindPulseCoordinator.initialize(appContext)
            }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("mind_ui_init_failed") {
                    "Mind proactive UI init failed: type=${throwable.safeLogType()}"
                }
            }
            val dao = runCatching { io.github.mangi.eta.data.db.EtaDatabase.get(appContext).mindDao() }.getOrNull() ?: return@launch
            val settingsFlow = runCatching { SettingsDataStore.mindSettingsFlow() }.getOrNull() ?: return@launch
            combine(
                settingsFlow,
                dao.observeUnreadDispatches(limit = 10),
                dao.observeRecentDispatches(limit = 60),
                MindVaultRepository.pulseRunState,
            ) { settings, unreadEntities, recentEntities, _ ->
                projectMindProactiveSnapshot(settings, unreadEntities, recentEntities)
            }.collectLatest { snapshot ->
                withContext(Dispatchers.Main.immediate) {
                    applyMindProactiveSnapshot(snapshot)
                }
            }
        }
    }

    private data class MindProactiveSnapshot(
        val unreadDispatches: List<ProactiveDispatchUi>,
        val focusOverview: QuietDeskFocusOverviewUi,
        val dispatchesById: Map<String, MindProactiveDispatchEntity>,
        val dispatchesByConversationId: Map<String, MindProactiveDispatchEntity>,
    )

    private fun projectMindProactiveSnapshot(
        settings: MindSettings,
        unreadEntities: List<MindProactiveDispatchEntity>,
        recentEntities: List<MindProactiveDispatchEntity>,
    ): MindProactiveSnapshot {
        val byId = LinkedHashMap<String, MindProactiveDispatchEntity>()
        val byConvId = LinkedHashMap<String, MindProactiveDispatchEntity>()
        recentEntities.forEach { entity ->
            byId[entity.id] = entity
            resolveDispatchTargetConversationId(entity)?.let { convId ->
                byConvId.putIfAbsent(convId, entity)
            }
            entity.conversationId?.takeIf { it.isNotBlank() }?.let { convId ->
                byConvId.putIfAbsent(convId, entity)
            }
        }
        if (!settings.enabled) {
            return MindProactiveSnapshot(
                unreadDispatches = emptyList(),
                focusOverview = QuietDeskFocusOverviewUi(),
                dispatchesById = byId,
                dispatchesByConversationId = byConvId,
            )
        }
        val unreadUi = unreadEntities.map { entity ->
            ProactiveDispatchUi(
                id = entity.id,
                topicKey = entity.topicKey,
                title = entity.title,
                preview = entity.preview,
                originSummary = entity.originSummary,
                briefSlug = entity.briefSlug?.takeIf { it.isNotBlank() },
                targetConversationId = resolveDispatchTargetConversationId(entity),
                createdAtMs = entity.createdAt,
            )
        }
        val activeTopics = runCatching {
            val focusSnap = MindVaultRepository.snapshot(appContext, MindVolume.FOCUS)
            val doc = MindMarkdownStructuredCodec.parse(focusSnap.content)
            doc.findSection(MindMarkdownStructuredCodec.FOCUS_SECTION_ACTIVE)
                ?.items
                ?.mapNotNull { item -> item.text.trim().takeIf { it.isNotEmpty() } }
                .orEmpty()
        }.getOrDefault(emptyList())
        val recentBriefs = runCatching {
            MindVaultRepository.listBriefs(appContext, limit = 5).map { brief ->
                MindBriefSummaryUi(
                    slug = brief.slug,
                    title = brief.title,
                    summary = brief.summary,
                    byteSize = brief.byteSize,
                    updatedAtMs = brief.updatedAtMs,
                    topicKey = brief.topicKey,
                )
            }
        }.getOrDefault(emptyList())
        return MindProactiveSnapshot(
            unreadDispatches = unreadUi,
            focusOverview = QuietDeskFocusOverviewUi(
                activeCount = activeTopics.size,
                activeItems = activeTopics.take(8),
                recentBriefs = recentBriefs,
            ),
            dispatchesById = byId,
            dispatchesByConversationId = byConvId,
        )
    }

    private fun applyMindProactiveSnapshot(snapshot: MindProactiveSnapshot) {
        mindDispatchesById = snapshot.dispatchesById
        mindDispatchesByConversationId = snapshot.dispatchesByConversationId
        latestUnreadProactiveDispatches = snapshot.unreadDispatches.filterNot {
            it.id in locallyDismissedDispatchIds
        }
        latestFocusOverview = snapshot.focusOverview
        syncActiveProactiveState()
        conversationPaneState = conversationPaneState.copy(
            proactiveDispatches = latestUnreadProactiveDispatches.take(3),
            onOpenProactiveDispatch = onOpenProactiveDispatchFromPane,
            onDismissProactiveDispatch = onDismissProactiveDispatchFromPane,
        )
    }

    private fun syncActiveProactiveState() {
        val currentId = selectedConversationId
        if (currentId == null) {
            homeState = decorateWithProactiveState(null, homeState)
            return
        }
        val currentState = conversationsById[currentId] ?: homeState
        val decorated = decorateWithProactiveState(currentId, currentState)
        if (decorated != currentState) {
            conversationsById = conversationsById + (currentId to decorated)
        }
        homeState = decorated
    }

    private fun resolveDispatchTargetConversationId(entity: MindProactiveDispatchEntity): String? =
        entity.conversationId?.takeIf { it.isNotBlank() }
            ?: entity.archiveConversationKey?.takeIf { it.isNotBlank() }?.let { key ->
                archiveConversationId(AgentRuntimeWire.ETA_MIND_PULSE_HANDOFF_SOURCE, key)
            }

    private fun decorateWithProactiveState(
        conversationId: String?,
        state: AgentChatHomeUiState,
    ): AgentChatHomeUiState {
        val resolvedLead = resolveProactiveLead(conversationId, state.proactiveLead)
        val quietDesk = latestUnreadProactiveDispatches.take(2)
        val overview = latestFocusOverview
        if (state.proactiveLead == resolvedLead &&
            state.quietDeskDispatches == quietDesk &&
            state.focusOverview == overview &&
            state.proactiveCallbacks === proactiveHomeCallbacks
        ) {
            return state
        }
        return state.copy(
            proactiveLead = resolvedLead,
            quietDeskDispatches = quietDesk,
            focusOverview = overview,
            proactiveCallbacks = proactiveHomeCallbacks,
        )
    }

    private fun resolveProactiveLead(
        conversationId: String?,
        existing: ProactiveConversationLeadUi?,
    ): ProactiveConversationLeadUi? {
        val entity = existing?.dispatchId?.let(mindDispatchesById::get)
            ?: conversationId?.let(mindDispatchesByConversationId::get)
        if (entity == null && existing == null) return null
        val dispatchId = entity?.id ?: existing?.dispatchId
        val dismissed = (dispatchId != null && dispatchId in locallyDismissedDispatchIds) ||
            entity?.status == ProactiveDispatchStatus.DISMISSED.wireValue ||
            existing?.isDismissed == true
        val proposal = entity?.pendingActionJson?.let(PendingActionProposal::decodeOrNull)
        val pendingActionUi = when {
            proposal != null -> ProactivePendingActionUi(
                id = proposal.id,
                title = proposal.title,
                summary = proposal.summary,
                toolName = proposal.toolName,
                evidenceBriefSlug = proposal.evidenceBriefSlug?.takeIf { it.isNotBlank() },
                status = proposal.status,
                isBusy = dispatchId != null && dispatchId in busyPendingActionDispatchIds,
                resultMessage = dispatchId?.let(pendingActionResultMessages::get),
            )
            existing?.pendingAction != null -> existing.pendingAction.copy(
                isBusy = dispatchId != null && dispatchId in busyPendingActionDispatchIds,
                resultMessage = dispatchId?.let(pendingActionResultMessages::get)
                    ?: existing.pendingAction.resultMessage,
            )
            else -> null
        }
        return ProactiveConversationLeadUi(
            dispatchId = dispatchId,
            originSummary = entity?.originSummary?.takeIf { it.isNotBlank() }
                ?: existing?.originSummary.orEmpty(),
            briefSlug = entity?.briefSlug?.takeIf { it.isNotBlank() }
                ?: existing?.briefSlug?.takeIf { it.isNotBlank() },
            isDismissed = dismissed,
            pendingAction = pendingActionUi,
        )
    }

    private fun buildProactiveLeadFromArchivePayload(
        payload: AgentExternalArchivePayload,
        fallback: ProactiveConversationLeadUi?,
    ): ProactiveConversationLeadUi {
        val proposal = PendingActionProposal.decodeOrNull(payload.pendingActionJson)
        return ProactiveConversationLeadUi(
            dispatchId = payload.dispatchId ?: fallback?.dispatchId,
            originSummary = payload.originSummary?.takeIf { it.isNotBlank() }
                ?: fallback?.originSummary.orEmpty(),
            briefSlug = payload.briefSlug?.takeIf { it.isNotBlank() }
                ?: fallback?.briefSlug,
            isDismissed = fallback?.isDismissed == true,
            pendingAction = proposal?.let {
                ProactivePendingActionUi(
                    id = it.id,
                    title = it.title,
                    summary = it.summary,
                    toolName = it.toolName,
                    evidenceBriefSlug = it.evidenceBriefSlug?.takeIf { slug -> slug.isNotBlank() },
                    status = it.status,
                )
            } ?: fallback?.pendingAction,
        )
    }

    private suspend fun materializeOrSyncProactiveConversation(
        entity: MindProactiveDispatchEntity,
        conversationId: String,
    ) {
        withContext(Dispatchers.Main.immediate) {
            mindDispatchesById = mindDispatchesById + (entity.id to entity)
            mindDispatchesByConversationId = mindDispatchesByConversationId + (conversationId to entity)
            val existing = conversationsById[conversationId]
            if (existing == null) {
                val body = entity.preview.ifBlank { entity.title }
                val messageId = "assistant-mind-${entity.id}"
                val transcript = listOf(
                    AgentModelClient.ConversationMessage(
                        role = "assistant",
                        content = body,
                        messageId = messageId,
                    ),
                )
                val created = emptyChatState(defaultReasoningEffort().enablesReasoning)
                    .withCurrentReasoningCapabilities()
                    .copy(
                        messages = listOf(AgentMessageUi(id = messageId, content = body)),
                        history = transcript,
                        journal = transcript,
                    )
                conversationTitles = conversationTitles + (conversationId to entity.title)
                conversationUpdatedAt = conversationUpdatedAt + (conversationId to entity.createdAt)
                updateConversation(conversationId, created, updateTimestamp = false)
                refreshConversationSummaries()
                persistConversations()
            } else {
                updateConversation(conversationId, existing, updateTimestamp = false)
            }
        }
    }

    fun openProactiveDispatch(dispatchId: String) {
        if (dispatchId.isBlank()) return
        scope.launch {
            val entity = withContext(Dispatchers.IO) {
                runCatching { io.github.mangi.eta.data.db.EtaDatabase.get(appContext).mindDao().getDispatch(dispatchId) }.getOrNull()
            } ?: withContext(Dispatchers.Main.immediate) { mindDispatchesById[dispatchId] } ?: return@launch
            importArchivedExternalRuns()
            val conversationId = resolveDispatchTargetConversationId(entity)
                ?: archiveConversationId(AgentRuntimeWire.ETA_MIND_PULSE_HANDOFF_SOURCE, "mind_dispatch:${entity.id}")
            materializeOrSyncProactiveConversation(entity, conversationId)
            ensureConversationLoaded(conversationId)
            withContext(Dispatchers.Main.immediate) {
                selectConversation(conversationId)
            }
            withContext(Dispatchers.IO) {
                runCatching {
                    MindPulseCoordinator.markDispatchOpened(appContext, entity.id, conversationId)
                }
            }
        }
    }

    fun dismissProactiveDispatch(dispatchId: String) {
        if (dispatchId.isBlank()) return
        locallyDismissedDispatchIds = locallyDismissedDispatchIds + dispatchId
        latestUnreadProactiveDispatches = latestUnreadProactiveDispatches.filterNot { it.id == dispatchId }
        conversationPaneState = conversationPaneState.copy(
            proactiveDispatches = latestUnreadProactiveDispatches.take(3),
        )
        syncActiveProactiveState()
        scope.launch(Dispatchers.IO) {
            runCatching {
                MindPulseCoordinator.dismissDispatch(appContext, dispatchId)
            }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("mind_dispatch_dismiss_failed") {
                    "Mind proactive dispatch dismiss failed: type=${throwable.safeLogType()}"
                }
            }
        }
    }

    private fun muteProactiveDispatchTopic(dispatchId: String) {
        if (dispatchId.isBlank()) return
        locallyDismissedDispatchIds = locallyDismissedDispatchIds + dispatchId
        latestUnreadProactiveDispatches = latestUnreadProactiveDispatches.filterNot { it.id == dispatchId }
        conversationPaneState = conversationPaneState.copy(
            proactiveDispatches = latestUnreadProactiveDispatches.take(3),
        )
        syncActiveProactiveState()
        scope.launch(Dispatchers.IO) {
            runCatching {
                MindPulseCoordinator.muteDispatchTopic(appContext, dispatchId)
            }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("mind_dispatch_mute_failed") {
                    "Mind proactive dispatch mute failed: type=${throwable.safeLogType()}"
                }
            }
        }
    }

    private fun approveProactivePendingAction(dispatchId: String) {
        if (dispatchId.isBlank() || dispatchId in busyPendingActionDispatchIds) return
        busyPendingActionDispatchIds = busyPendingActionDispatchIds + dispatchId
        syncActiveProactiveState()
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { MindPulseCoordinator.approvePendingAction(appContext, dispatchId) }
                    .getOrElse { Result.failure(it) }
            }
            val updatedEntity = withContext(Dispatchers.IO) {
                runCatching { io.github.mangi.eta.data.db.EtaDatabase.get(appContext).mindDao().getDispatch(dispatchId) }.getOrNull()
            }
            withContext(Dispatchers.Main.immediate) {
                busyPendingActionDispatchIds = busyPendingActionDispatchIds - dispatchId
                if (updatedEntity != null) {
                    mindDispatchesById = mindDispatchesById + (dispatchId to updatedEntity)
                    resolveDispatchTargetConversationId(updatedEntity)?.let { convId ->
                        mindDispatchesByConversationId = mindDispatchesByConversationId + (convId to updatedEntity)
                    }
                }
                val latestStatus = updatedEntity?.pendingActionJson
                    ?.let(PendingActionProposal::decodeOrNull)
                    ?.status
                val feedback = outcome.fold(
                    onSuccess = { summary ->
                        summary.trim().ifEmpty {
                            appContext.getString(R.string.mind_proactive_pending_executed)
                        }
                    },
                    onFailure = { throwable ->
                        AndroidAgentLogger.warnThrottled("mind_pending_action_approve_failed") {
                            "Mind pending action approve failed: type=${throwable.safeLogType()}"
                        }
                        if (latestStatus == PendingActionProposal.STATUS_EXPIRED) {
                            appContext.getString(R.string.mind_proactive_pending_expired)
                        } else {
                            appContext.getString(R.string.mind_proactive_pending_failed)
                        }
                    },
                )
                pendingActionResultMessages = pendingActionResultMessages + (dispatchId to feedback)
                syncActiveProactiveState()
            }
        }
    }

    private fun rejectProactivePendingAction(dispatchId: String) {
        if (dispatchId.isBlank() || dispatchId in busyPendingActionDispatchIds) return
        busyPendingActionDispatchIds = busyPendingActionDispatchIds + dispatchId
        syncActiveProactiveState()
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { MindPulseCoordinator.rejectPendingAction(appContext, dispatchId) }
                    .onFailure { throwable ->
                        AndroidAgentLogger.warnThrottled("mind_pending_action_reject_failed") {
                            "Mind pending action reject failed: type=${throwable.safeLogType()}"
                        }
                    }
            }
            val updatedEntity = withContext(Dispatchers.IO) {
                runCatching { io.github.mangi.eta.data.db.EtaDatabase.get(appContext).mindDao().getDispatch(dispatchId) }.getOrNull()
            }
            withContext(Dispatchers.Main.immediate) {
                busyPendingActionDispatchIds = busyPendingActionDispatchIds - dispatchId
                if (updatedEntity != null) {
                    mindDispatchesById = mindDispatchesById + (dispatchId to updatedEntity)
                    resolveDispatchTargetConversationId(updatedEntity)?.let { convId ->
                        mindDispatchesByConversationId = mindDispatchesByConversationId + (convId to updatedEntity)
                    }
                }
                syncActiveProactiveState()
            }
        }
    }

    private suspend fun loadProactiveBrief(slug: String): MindBriefReaderUi? = withContext(Dispatchers.IO) {
        runCatching {
            MindVaultRepository.readBrief(appContext, slug)?.let { doc ->
                MindBriefReaderUi(
                    slug = doc.slug,
                    title = doc.title,
                    summary = doc.summary,
                    content = doc.content,
                    updatedAtMs = doc.updatedAtMs,
                )
            }
        }.getOrNull()
    }

    private suspend fun exportProactiveBriefToWorkspace(slug: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            MindVaultRepository.exportBriefToWorkspace(appContext, slug)
            slug
        }.getOrNull()
    }

    private companion object {
        const val MAX_PINNED_CONVERSATIONS = 3
        const val MAX_PREVIEW_CHARS = 48
        const val LEGACY_STOPPED_ERROR = "已停止"
        const val SYNTHETIC_STATUS_STOPPED = "eta_status:stopped"
        // 数据状态以较粗粒度发布，文字显现由独立的帧时钟连续推进。
        const val STREAM_UI_UPDATE_INTERVAL_MS = 80L

        fun emptyChatState(thinkingEnabled: Boolean): AgentChatHomeUiState =
            AgentChatHomeUiState(
                messages = emptyList(),
                history = emptyList(),
                journal = emptyList(),
                input = "",
                isStreaming = false,
                thinkingEnabled = thinkingEnabled,
            )

        fun newConversationId(): String = "conv-${UUID.randomUUID()}"
    }
}

internal data class MessageRevisionImpact(
    val laterTurnCount: Int,
)

private data class ContentMatchCacheEntry(
    val query: String,
    val state: AgentChatHomeUiState,
    val matches: Boolean,
)

private fun archiveConversationId(source: String, conversationKey: String): String =
    AgentExternalArchivePayload.conversationId(source, conversationKey)

/** 小布（Breeno）交付来源标识，与 hook 侧的 handoff.source 保持一致。 */
private const val BREENO_HANDOFF_SOURCE = "breeno"

/** 外部入口来源 → 自动归属的会话分类名；不在此表里的来源保持未分类。 */
private val externalSourceCategoryNames: Map<String, String> = mapOf(
    BREENO_HANDOFF_SOURCE to "小布",
)

/** 存档中的小布会话标题形态（BreenoHooks.archiveTitle 生成），仅用于给升级前的存量会话补归属。 */
private fun String.isLegacyBreenoTitle(): Boolean {
    val trimmed = trim()
    return trimmed.startsWith("小布：") || trimmed == "小布对话"
}

private const val CATEGORY_BACKFILL_PREFS = "eta_conversation_category_backfill"
private const val CATEGORY_BACKFILL_KEY = "external_source_categories_backfilled_v1"

private fun agentBooleanForUi(key: String): Boolean {
    return Prefs.isEnabled(key)
}

/** 单条引用最多内联的字数；超出的部分让模型用 conversation_history 去取。 */
private const val MessageReferenceInlineLimit = 800

/** 一次最多引用几条，避免把上下文塞满。 */
private const val MessageReferenceLimit = 3

private const val ImportLimitMibBytes = 1L * 1024 * 1024
private const val ImportLimitGibBytes = 1L * 1024 * 1024 * 1024

/**
 * 把导入上限的字节数渲染成可直接进文案的可读体积。
 *
 * 上限现在按工作区分区可用空间算（见 [AgentFileReferenceGateway.computeImportLimit]），
 * 所以文案里不能再写死固定体积，只能把本次算出来的上限显示出来，让用户知道是空间不够而不是
 * 有个常数阈值。`limitBytes` 只在超限分支上一定非空，为空时给 0 值占位，不改变文案结构。
 */
private fun formatImportLimit(limitBytes: Long?): String = when {
    limitBytes == null || limitBytes < ImportLimitMibBytes -> "0 MiB"
    limitBytes >= ImportLimitGibBytes ->
        String.format(Locale.US, "%.1f GiB", limitBytes.toDouble() / ImportLimitGibBytes)
    else -> String.format(Locale.US, "%.0f MiB", limitBytes.toDouble() / ImportLimitMibBytes)
}
