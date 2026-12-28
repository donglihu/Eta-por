package io.github.mangi.eta.ui.app

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.zIndex
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.runtime.AgentRuntimeWire
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.DeviceLocationProvider
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.ui.AppearanceSettingsScreen
import io.github.mangi.eta.ui.SettingsScreen
import io.github.mangi.eta.ui.components.ConversationNavigatorSheet
import io.github.mangi.eta.ui.components.ConversationPaneAnchor
import io.github.mangi.eta.ui.components.rememberConversationPaneState
import io.github.mangi.eta.ui.screens.settings.ConversationTitleSettingsScreen
import io.github.mangi.eta.ui.components.MiuixDialogActions
import io.github.mangi.eta.ui.model.AgentHomeAction
import io.github.mangi.eta.ui.model.AgentMemoryAction
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.AgentSkillsAction
import io.github.mangi.eta.ui.model.AgentSystemEnhanceAction
import io.github.mangi.eta.ui.model.AgentToolsAction
import io.github.mangi.eta.ui.model.ConversationSummaryUi
import io.github.mangi.eta.ui.model.LOCAL_NETWORK_PERMISSION_ITEM_ID
import io.github.mangi.eta.ui.model.PermissionHealthAction
import io.github.mangi.eta.ui.model.roleplayChatUi
import io.github.mangi.eta.ui.navigation.AgentNavigator
import io.github.mangi.eta.ui.navigation.AppRoute
import io.github.mangi.eta.ui.pages.providers.CommunityCatalogProviderScreen
import io.github.mangi.eta.ui.pages.providers.CommunityCatalogScreen
import io.github.mangi.eta.ui.pages.providers.ModelProviderDetailScreen
import io.github.mangi.eta.ui.pages.providers.ProviderModelEditScreen
import io.github.mangi.eta.ui.pages.providers.ModelProviderListScreen
import io.github.mangi.eta.ui.screens.backup.DataBackupScreen
import io.github.mangi.eta.ui.screens.browser.AgentBrowserScreen
import io.github.mangi.eta.ui.screens.characters.CharacterDetailScreen
import io.github.mangi.eta.ui.screens.characters.CharacterEditorScreen
import io.github.mangi.eta.ui.screens.characters.CharacterLibraryScreen
import io.github.mangi.eta.ui.screens.characters.CharacterMemoryScreen
import io.github.mangi.eta.ui.screens.characters.CharacterPersonaScreen
import io.github.mangi.eta.ui.screens.enhance.SystemEnhanceScreen
import io.github.mangi.eta.ui.screens.expert.ExpertCenterScreen
import io.github.mangi.eta.ui.screens.expert.ExpertDetailScreen
import io.github.mangi.eta.ui.screens.home.AgentHomeScreen
import io.github.mangi.eta.ui.screens.mcp.McpServerCallsScreen
import io.github.mangi.eta.ui.screens.mcp.McpServerDetailScreen
import io.github.mangi.eta.ui.screens.github.GitHubAccountScreen
import io.github.mangi.eta.ui.screens.mcp.McpServerHostScreen
import io.github.mangi.eta.ui.screens.mcp.McpServersScreen
import io.github.mangi.eta.ui.screens.memory.AgentMemoryScreen
import io.github.mangi.eta.ui.screens.scheduled.ScheduledTaskDetailScreen
import io.github.mangi.eta.ui.screens.scheduled.ScheduledTaskEditorScreen
import io.github.mangi.eta.ui.screens.scheduled.ScheduledTasksScreen
import io.github.mangi.eta.ui.screens.permissions.PermissionHealthScreen
import io.github.mangi.eta.ui.screens.skills.AgentSkillsScreen
import io.github.mangi.eta.ui.screens.skills.SkillStoreScreen
import io.github.mangi.eta.ui.screens.subagent.SubagentSettingsScreen
import io.github.mangi.eta.ui.screens.terminal.LinuxEnvironmentScreen
import io.github.mangi.eta.ui.screens.terminal.LinuxFilesScreen
import io.github.mangi.eta.ui.screens.terminal.LocalMagpieScreen
import io.github.mangi.eta.ui.screens.terminal.SharedFoldersScreen
import io.github.mangi.eta.ui.screens.terminal.TerminalEntryScreen
import io.github.mangi.eta.ui.git.GitCredentialsScreen
import io.github.mangi.eta.ui.git.GitCredentialState
import io.github.mangi.eta.ui.git.GitDiffScreen
import io.github.mangi.eta.ui.git.GitDiffState
import io.github.mangi.eta.ui.git.GitScreen
import io.github.mangi.eta.ui.screens.terminal.WorkspaceBrowserSheet
import io.github.mangi.eta.ui.screens.terminal.WorkspaceScreen
import io.github.mangi.eta.ui.screens.imagegen.ImageGenGalleryScreen
import io.github.mangi.eta.ui.screens.imagegen.ImageGenSettingsScreen
import io.github.mangi.eta.ui.screens.tools.AgentToolsScreen
import io.github.mangi.eta.ui.screens.tools.WebToolsSettingsScreen
import io.github.mangi.eta.ui.voice.SpeechRecognitionScreen
import io.github.mangi.eta.ui.voice.SpeechSettingsScreen
import io.github.mangi.eta.ui.voice.SpeechSynthesisScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.NavDisplayEffects
import top.yukonga.miuix.kmp.nav.core.rememberNavBackStack
import top.yukonga.miuix.kmp.nav.core.rememberNavSystemCornerRadius
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * Agent App 根组件：持有本地导航栈，并把 Screen actions 交给 [AgentAppState]。
 */
@Composable
fun AgentAppRoot(
    assistantConversationKey: String? = null,
    assistantConversationSource: String = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
    requestedConversationId: String? = null,
    onRequestedConversationOpened: () -> Unit = {},
    requestedArchivedConversation: ArchivedConversationRequest? = null,
    onArchivedConversationOpened: () -> Unit = {},
    /** 通知点进来要直落的定时任务详情；null 表示没有这个请求。 */
    requestedScheduledTaskId: String? = null,
    onScheduledTaskOpened: () -> Unit = {},
    openSpeechSettings: Boolean = false,
    openTerminal: Boolean = false,
    onTerminalOpened: () -> Unit = {},
    openLinuxEnvironment: Boolean = false,
    onLinuxEnvironmentOpened: () -> Unit = {},
    onSpeechSettingsOpened: () -> Unit = {},
    onAssistantConversationOpened: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    // 用户回到 Eta：清掉悬浮胶囊上的「已完成」未读提示。
    LaunchedEffect(Unit) {
        runCatching {
            context.startService(
                android.content.Intent(
                    context,
                    io.github.mangi.eta.agent.runtime.AgentRuntimeService::class.java,
                ).setAction(io.github.mangi.eta.agent.runtime.AgentRuntimeService.ACTION_CLEAR_READ),
            )
        }
    }
    val resources = LocalResources.current
    val uiScope = rememberCoroutineScope()
    val backStack = rememberNavBackStack<AppRoute>(AppRoute.Home)
    val navigator = remember(backStack) { AgentNavigator(backStack) }
    // 返回栈里出现两个同 key 的条目会让 NavDisplay 直接抛 IllegalArgumentException
    // （Duplicate contentKey on the back stack）并崩在主线程；这里对所有来源兜底去重。
    LaunchedEffect(backStack.size) {
        val seen = mutableSetOf<Any>()
        var index = 0
        while (index < backStack.size) {
            if (!seen.add(backStack[index])) backStack.removeAt(index) else index++
        }
    }
    LaunchedEffect(openSpeechSettings) {
        if (openSpeechSettings) {
            navigator.push(AppRoute.SpeechSettings)
            onSpeechSettingsOpened()
        }
    }
    LaunchedEffect(requestedScheduledTaskId) {
        val taskId = requestedScheduledTaskId ?: return@LaunchedEffect
        // 通知点进来：先把列表页压在栈底，返回时落到列表而不是直接退出 App。
        if (backStack.lastOrNull() != AppRoute.ScheduledTasks) backStack.add(AppRoute.ScheduledTasks)
        // pushRoute 是定义在后面的局部函数，这里不能前向引用，直接操作返回栈。
        backStack.add(AppRoute.ScheduledTaskDetail(taskId))
        onScheduledTaskOpened()
    }
    LaunchedEffect(openTerminal) {
        if (openTerminal) {
            if (backStack.lastOrNull() != AppRoute.Terminal) backStack.add(AppRoute.Terminal)
            onTerminalOpened()
        }
    }
    LaunchedEffect(openLinuxEnvironment) {
        if (openLinuxEnvironment) {
            // 从「安装进度」通知点进来时，直接落到 Linux 工具环境页，而不是停在首页。
            if (backStack.lastOrNull() != AppRoute.LinuxEnvironment) backStack.add(AppRoute.LinuxEnvironment)
            onLinuxEnvironmentOpened()
        }
    }
    var navigationResetKey by rememberSaveable { mutableIntStateOf(0) }
    val appViewModel = viewModel<AgentAppViewModel>(factory = AgentAppViewModel.Factory)
    val agentState = appViewModel.state
    val skills = appViewModel.skills
    val memory = appViewModel.memory
    val permissionHealth = appViewModel.permissionHealth
    // 分享进来的内容：界面就绪后回到首页，填进当前会话输入框并附图。
    LaunchedEffect(ShareIntake.version) {
        val payload = ShareIntake.consume() ?: return@LaunchedEffect
        navigator.push(AppRoute.Home)
        payload.text?.let { text -> agentState.applySharedText(text) }
        payload.images.forEach { uri -> agentState.attachImage(uri) }
    }
    val toolsState = remember { buildToolsState(context) }
    val characterStore = viewModel<CharacterLibraryViewModel>().store
    val communityCatalogStore = viewModel<CommunityCatalogViewModel>().store
    val requestExecutionNotifications = rememberExecutionNotificationRequest()
    val requestLocalNetworkPermission = rememberLocalNetworkPermissionRequest(permissionHealth::refreshPermissionHealth)
    val requestBluetoothPermission = rememberBluetoothPermissionRequest(permissionHealth::refreshPermissionHealth)
    val locationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permissionHealth.refreshPermissionHealth()
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                RootAccess.refresh(context)
                appViewModel.refreshKimiWeb()
                permissionHealth.refreshPermissionHealth()
                agentState.refreshRuntimeResults()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 会话列表 / 工作区滑层单源状态机（移植上游 7be2cc5a9）：抽屉、工作区与吸附动画共用一份状态，
    // 取代原来 conversationPaneOpen / workspaceSheetOpen 两个外部布尔值与内部拖拽状态的双向同步。
    val conversationPaneController = rememberConversationPaneState()
    val conversationPaneOpen = conversationPaneController.isOpen
    // 工作区文件面板：顶栏以下的内容左移、面板从右滑入，顶栏那一行保持原样。
    // Git 不再是第四锚点层：顶栏胶囊第四段直接推 AppRoute.Git 全屏页（2026-11-28）。
    val workspaceSheetOpen = conversationPaneController.targetAnchor == ConversationPaneAnchor.Workspace
    var conversationNavigatorOpen by remember { mutableStateOf(false) }
    // 工具与技能面板的数据：改成「打开时主动读一次」，不依赖 Flow 的首次发射，
    // 也不怕读取失败时静默为空——面板每次打开都会重新拉。
    var mcpServers by remember { mutableStateOf<List<io.github.mangi.eta.data.model.McpServerSetting>>(emptyList()) }
    var toolAccessRefresh by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    LaunchedEffect(toolAccessRefresh) {
        runCatching { io.github.mangi.eta.data.repository.McpServerRepository.servers() }
            .onSuccess { mcpServers = it }
        if (appViewModel.skills.skillsState.skills.isEmpty()) {
            appViewModel.skills.refreshSkills()
        }
    }
    val skillItems = appViewModel.skills.skillsState.skills
    // 斜杠命令要能直接调用技能：技能开关一变就把命令表同步给 AgentAppState。
    LaunchedEffect(skillItems) {
        agentState.updateSkillCatalog(skillItems)
    }
    val toolAccess = remember(mcpServers, skillItems) {
        io.github.mangi.eta.ui.model.ToolAccessUiState(
            items = mcpServers.map { server ->
                io.github.mangi.eta.ui.model.ToolToggleItem(
                    id = server.id,
                    title = server.name,
                    subtitle = context.getString(
                        R.string.tool_access_tool_count,
                        server.activeTools.size,
                        server.tools.size,
                    ),
                    enabled = server.enabled,
                    kind = io.github.mangi.eta.ui.model.ToolToggleKind.Mcp,
                )
            } + skillItems.map { skill ->
                io.github.mangi.eta.ui.model.ToolToggleItem(
                    id = skill.id,
                    title = skill.name,
                    subtitle = skill.description.take(60),
                    enabled = skill.enabled,
                    kind = io.github.mangi.eta.ui.model.ToolToggleKind.Skill,
                )
            },
        )
    }
    var conversationRenameTarget by remember { mutableStateOf<ConversationSummaryUi?>(null) }
    var categoryMoveTarget by remember { mutableStateOf<ConversationSummaryUi?>(null) }
    // 工作区里点的 Markdown：路径 to 内容。宿主放在页面层，避免在工作区 sheet 里再套一层弹层。
    var workspaceMarkdown by remember { mutableStateOf<Pair<String, String>?>(null) }
    val workspaceStore = remember { io.github.mangi.eta.ui.app.WorkspaceFileStore(context) }
    // 文件树状态机（自 aicode 移植）：展开集持久化进 SharedPreferences；scope 统一走 agentState.uiScope。
    val workspaceTreeState = remember {
        val prefs = context.getSharedPreferences("workspace_tree_expansion", android.content.Context.MODE_PRIVATE)
        io.github.mangi.eta.ui.screens.files.WorkspaceTreeState(
            store = io.github.mangi.eta.ui.screens.files.WorkspaceFileTreeAccess(workspaceStore),
            scope = agentState.uiScope,
            logger = AndroidAgentLogger,
            expansionLoader = { key -> prefs.getStringSet(key, null)?.toSet() ?: setOf("") },
            expansionSaver = { key, value -> prefs.edit().putStringSet(key, HashSet(value)).apply() },
        )
    }
    val codeEditorState = remember {
        io.github.mangi.eta.ui.screens.files.CodeEditorState(
            context = context,
            store = workspaceStore,
            scope = agentState.uiScope,
            logger = AndroidAgentLogger,
        )
    }
    var conversationDeleteTarget by remember { mutableStateOf<ConversationSummaryUi?>(null) }
    var conversationBatchDeleteTarget by remember { mutableStateOf<List<ConversationSummaryUi>?>(null) }
    var conversationExportTarget by remember { mutableStateOf<ConversationSummaryUi?>(null) }
    var messageDeleteTarget by remember { mutableStateOf<MessageMutationTarget?>(null) }
    var messageRegenerateTarget by remember { mutableStateOf<MessageMutationTarget?>(null) }
    val conversationExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/markdown"),
    ) { uri ->
        val target = conversationExportTarget
        conversationExportTarget = null
        if (uri == null || target == null) return@rememberLauncherForActivityResult
        uiScope.launch {
            try {
                val markdown = agentState.exportConversationMarkdown(target.id)
                    ?: error(resources.getString(R.string.conversation_export_failed))
                val output = context.contentResolver.openOutputStream(uri)
                    ?: error(resources.getString(R.string.conversation_export_failed))
                withContext(Dispatchers.IO) {
                    output.use { it.write(markdown.toByteArray(Charsets.UTF_8)) }
                }
                Toast.makeText(
                    context,
                    resources.getString(R.string.conversation_exported),
                    Toast.LENGTH_SHORT,
                ).show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                Toast.makeText(
                    context,
                    resources.getString(R.string.conversation_export_failed),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
    val focusManager = LocalFocusManager.current

    LaunchedEffect(Unit) {
        RuntimeConfigRepository.ensureDefaults(EtaApp.serviceInstance)
    }

    // 会话列表 / 工作区滑层的统一入口：显隐一律经控制器收敛锚点，调用方不再直接改状态。
    fun closeConversationPane(animate: Boolean = true) {
        uiScope.launch {
            if (animate) conversationPaneController.close()
            else conversationPaneController.snapTo(ConversationPaneAnchor.Closed)
        }
    }

    fun openConversationPane() {
        uiScope.launch { conversationPaneController.open() }
    }

    fun openWorkspaceSheet() {
        uiScope.launch { conversationPaneController.showWorkspace() }
    }

    LaunchedEffect(requestedConversationId) {
        val conversationId = requestedConversationId ?: return@LaunchedEffect
        agentState.selectConversation(conversationId)
        closeConversationPane(animate = false)
        navigator.popToHome()
        onRequestedConversationOpened()
    }

    LaunchedEffect(requestedArchivedConversation) {
        val request = requestedArchivedConversation ?: return@LaunchedEffect
        // 外部入口的结果要先导入归档才有会话；找不到时停在当前界面，不切到无关的会话。
        if (agentState.openArchivedConversation(request.source, request.conversationKey)) {
            closeConversationPane(animate = false)
            navigator.popToHome()
        }
        onArchivedConversationOpened()
    }

    LaunchedEffect(assistantConversationKey, assistantConversationSource) {
        val conversationKey = assistantConversationKey ?: return@LaunchedEffect
        val opened = agentState.openAssistantConversation(conversationKey, assistantConversationSource)
        if (opened) {
            closeConversationPane(animate = false)
            // 接管落到主聊天舞台：与主界面同一页面、同一侧边对话列表，不再开独立对话页。
            navigator.popToHome()
        } else if (assistantConversationSource == "automation") {
            navigator.popToHome()
            navigator.push(AppRoute.ScheduledTasks)
        }
        onAssistantConversationOpened(opened)
    }

    fun pushRoute(route: AppRoute) {
        navigator.push(route)
    }

    fun popRoute() {
        if (navigator.pop()) return
        // 返回栈已到首页：不再 finish 主界面。
        // finish 会销毁整棵 Compose 树，正在跑的会话与界面状态一起消失；改为把任务移到后台，
        // 界面、导航栈、侧栏状态与活跃 run 原样保留，用户从最近任务回来即可继续。
        val activity = context as? Activity ?: return
        if (!activity.moveTaskToBack(true)) {
            AndroidAgentLogger.info("back at root: moveTaskToBack refused, ui stays")
        }
    }

    fun selectConversation(conversationId: String) {
        val onHome = backStack.lastOrNull() == AppRoute.Home
        focusManager.clearFocus()
        agentState.selectConversation(conversationId)
        closeConversationPane(animate = onHome)
        conversationNavigatorOpen = false
    }

    fun createConversation() {
        val onHome = backStack.lastOrNull() == AppRoute.Home
        focusManager.clearFocus()
        agentState.createConversation()
        closeConversationPane(animate = onHome)
        conversationNavigatorOpen = false
    }

    fun createConversationInCategory(categoryId: String?) {
        val onHome = backStack.lastOrNull() == AppRoute.Home
        focusManager.clearFocus()
        agentState.createConversationInCategory(categoryId)
        closeConversationPane(animate = onHome)
        conversationNavigatorOpen = false
    }

    fun openAccessibilitySettings() {
        focusManager.clearFocus()
        // Android's per-service settings action is not exposed in the public SDK.
        val details = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
            .putExtra("android.intent.extra.COMPONENT_NAME", ComponentName(context, AgentAccessibilityService::class.java))
        if (runCatching { context.startActivity(details) }.isFailure) {
            runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
    }

    // 标 @Composable：函数体里要读 WindowInsets（只读源）并挂工作区面板，
    // 都不是普通函数能做的。调用点都在 NavDisplay 的 entry lambda 里，本来就是 Composable 上下文。
    @Composable
    fun RoutedShell(
        route: AppRoute,
        content: @Composable () -> Unit,
    ) {
        AgentAppShell(
            currentRoute = route,
            isCurrentRoute = backStack.lastOrNull() == route,
            navigatorOpen = conversationNavigatorOpen,
            conversationPaneState = agentState.conversationPaneState,
            conversationPaneController = conversationPaneController,
            conversationStatus = {
                io.github.mangi.eta.ui.components.ConversationStatusCapsules(
                    model = agentState.modelPickerState.selectedModel,
                    onOpenWorkspace = { openWorkspaceSheet() },
                    workspaceActive = workspaceSheetOpen,
                    onCloseWorkspace = { closeConversationPane() },
                    // Git 已改为全屏页路由：胶囊第四段推 AppRoute.Git；gitActive 恒为 false，
                    // onCloseGit 仅为胶囊级联收起 API 保留（见 LocalProfileTopBarCapsule KDoc）。
                    gitActive = false,
                    onOpenGit = { pushRoute(AppRoute.Git) },
                    onCloseGit = {},
                )
            },
            workspaceShifted = workspaceSheetOpen,
            workspaceContent = {
                WorkspaceBrowserSheet(
                    visible = true,
                    topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 56.dp,
                    onDismiss = { closeConversationPane() },
                    onOpenMarkdown = { path, text -> workspaceMarkdown = path to text },
                    // 文件区长按 → 文件操作菜单；菜单内保留「加入当前会话引用」。
                    onAttachReference = { absolutePath -> agentState.attachWorkspaceReference(absolutePath) },
                    treeState = workspaceTreeState,
                    onOpenFile = { path -> pushRoute(AppRoute.FileEditor(path)) },
                )
            },
            conversationTrimmed = agentState.historyTrimNotice,
            onBack = { popRoute() },
            onSearchConversations = { query -> agentState.updateSearchQuery(query) },
            onNewConversation = { createConversation() },
            onNewConversationInCategory = { categoryId -> createConversationInCategory(categoryId) },
            onOpenTerminal = { pushRoute(AppRoute.Terminal) },
            onLaunchKimiWeb = {
                requestExecutionNotifications()
                if (appViewModel.kimiWebState.phase != KimiWebPhase.NOT_INSTALLED) {
                    appViewModel.launchKimiWeb { result ->
                        if (result is KimiWebLaunchResult.Failed) {
                            Toast.makeText(
                                context,
                                result.message(context),
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                } else {
                    pushRoute(AppRoute.LinuxEnvironment)
                }
            },
            kimiWebLabel = appViewModel.kimiWebState.menuLabel(context),
            canStopKimiWeb = appViewModel.kimiWebState.canStop,
            onStopKimiWeb = appViewModel::stopKimiWeb,
            onRefreshKimiWeb = appViewModel::refreshKimiWeb,
            onOpenBrowser = { pushRoute(AppRoute.Browser) },
            onSelectConversation = { conversationId -> selectConversation(conversationId) },
            onConversationRename = { conversation ->
                conversationRenameTarget = conversation
            },
            onConversationExport = { conversation ->
                conversationExportTarget = conversation
                conversationExportLauncher.launch(
                    ConversationMarkdownExporter.defaultFileName(
                        title = conversation.title.ifBlank { conversation.preview },
                        fallback = resources.getString(R.string.conversation_export_default_name),
                    ),
                )
            },
            onConversationDelete = { conversation ->
                conversationDeleteTarget = conversation
            },
            onConversationPin = { conversation ->
                if (!agentState.setConversationPinned(conversation.id, !conversation.isPinned)) {
                    Toast.makeText(
                        context,
                        resources.getString(R.string.conversation_pin_limit),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            },
            onBatchDelete = { conversations ->
                conversationBatchDeleteTarget = conversations
            },
            onOpenTools = { pushRoute(AppRoute.Tools) },
            onOpenSkills = { pushRoute(AppRoute.Skills) },
            onOpenCharacters = { pushRoute(AppRoute.Characters) },
            onOpenPermissions = { pushRoute(AppRoute.Permissions) },
            onOpenSettings = { pushRoute(AppRoute.Settings) },
            onOpenRootSettings = { focusManager.clearFocus(); pushRoute(AppRoute.SystemEnhance) },
            onOpenAccessibilitySettings = ::openAccessibilitySettings,
            onOpenModelProviders = { pushRoute(AppRoute.ModelProviders) },
            homeCharacter = if (route is AppRoute.Home) agentState.homeState.roleplayChatUi() else null,
            onOpenCharacter = {
                agentState.homeState.roleplay?.let { pushRoute(AppRoute.CharacterDetail(it.characterId)) }
            },
            onOpenTasks = { pushRoute(AppRoute.ScheduledTasks) },
            onCreateCategory = { name -> agentState.createConversationCategory(name) },
            onRenameCategory = { id, name -> agentState.renameConversationCategory(id, name) },
            onMoveCategory = { id, delta -> agentState.moveConversationCategory(id, delta) },
            onDeleteCategoryConfirmed = { id -> agentState.deleteConversationCategory(id) },
            onMoveToCategory = { conversation ->
                io.github.mangi.eta.core.AndroidAgentLogger.info("Sidebar: open move-to-category for ${conversation.id}")
                categoryMoveTarget = conversation
            },
            onDropConversationToCategory = { conversation, categoryId ->
                agentState.setConversationCategory(conversation.id, categoryId)
            },
        ) { padding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
            ) {
                content()
            }
        }

    }

    val swipeBackDirection = if (LocalLayoutDirection.current == LayoutDirection.Rtl) {
        NavSwipeDirection.RightToLeft
    } else {
        NavSwipeDirection.LeftToRight
    }
    val swipeDismiss = swipeBackDirection.takeIf {
        LocalAppearanceSettings.current.swipeDismissEnabled
    }
    key(navigationResetKey) {
        NavDisplay(
            backStack = backStack,
            onBack = { popRoute() },
            effects = NavDisplayEffects(
                cornerClipRadius = rememberNavSystemCornerRadius(),
            ),
        ) {
            entry<AppRoute.Home>(swipeDismiss = swipeDismiss) {
                RoutedShell(route = AppRoute.Home) {
                    AgentHomeScreen(
                        isPaused = agentState.runPaused,
                        state = agentState.homeState,
                        modelPickerState = agentState.modelPickerState,
                        onOpenModelProviders = { pushRoute(AppRoute.ModelProviders) },
                        onTestModel = agentState::testModel,
                        modelTestStates = agentState.modelTestStates,
                        onShowTestDetail = agentState::showModelTestDetail,
                        modelTestDetail = agentState.modelTestDetail,
                        onDismissTestDetail = agentState::dismissModelTestDetail,
                        onExpertSelectionChanged = { agentState.refreshExpertBinding() },
                        expertRefreshToken = agentState.expertBindingVersion,
                        conversationKey = agentState.conversationPaneState.selectedConversationId,
                        commands = agentState.agentCommands,
                        commandResult = agentState.homeState.commandResult,
                        commandPalette = agentState.commandPalette,
                        onAction = { action ->
                            when (action) {
                                is AgentHomeAction.ReasoningEffortChanged ->
                                    agentState.updateReasoningEffort(action.effort)
                                is AgentHomeAction.PlanModeChanged -> agentState.updatePlanMode(action.enabled)
                                is AgentHomeAction.RunModeChanged -> agentState.updateRunMode(action.runMode)
                                is AgentHomeAction.ClearPlan -> agentState.clearPlan()
                                is AgentHomeAction.ClearGoal -> agentState.clearGoal()

                                is AgentHomeAction.GoalEdited -> agentState.updateGoal(action.goalText, action.criteriaLines)
                                AgentHomeAction.CompactContext -> agentState.compactCurrentContext()
                                is AgentHomeAction.ModelSelected -> agentState.selectModel(action.modelId)
                                is AgentHomeAction.OpenConversation -> agentState.selectConversation(action.conversationKey)
                                is AgentHomeAction.SubmitMessage -> { requestExecutionNotifications(); agentState.sendCurrentMessage(action.text) }
                                is AgentHomeAction.InterruptAndSubmitMessage -> { requestExecutionNotifications(); agentState.interruptAndSendCurrentMessage(action.text) }
                                is AgentHomeAction.QueueMessage -> { requestExecutionNotifications(); agentState.queueCurrentMessage(action.text) }
                                is AgentHomeAction.SteerQueuedMessage -> { requestExecutionNotifications(); agentState.steerQueuedMessage(action.id) }
                                is AgentHomeAction.RecallQueuedMessage -> agentState.recallQueuedMessage(action.id, action.currentDraftText)
                                is AgentHomeAction.RemoveQueuedMessage -> agentState.removeQueuedMessage(action.id)
                                AgentHomeAction.StopRun -> agentState.stopCurrentRun()
                                AgentHomeAction.PauseRun -> agentState.pauseCurrentRun()
                                AgentHomeAction.ResumeRun -> agentState.resumeCurrentRun()
                                is AgentHomeAction.ImageAttached -> agentState.attachImage(action.uri)
                                is AgentHomeAction.RemoveImage -> agentState.removePendingImage(action.id)
                                is AgentHomeAction.FilesAttached -> agentState.attachFiles(action.uris)
                                is AgentHomeAction.FolderAttached -> agentState.attachFolder(action.uri)
                                is AgentHomeAction.FilePathAttached -> agentState.attachFilePath(action.path)
                                is AgentHomeAction.RemoveFileReference ->
                                    agentState.removePendingFileReference(action.id)
                                is AgentHomeAction.EditMessage -> agentState.beginMessageEdit(action.id)
                                AgentHomeAction.CancelMessageEdit -> agentState.cancelMessageEdit()
                                AgentHomeAction.SearchJumpConsumed -> agentState.consumeSearchJump()
                                AgentHomeAction.OpenConversationNavigator -> conversationNavigatorOpen = true
                                is AgentHomeAction.AttachMessageReference ->
                                    agentState.attachMessageReference(action.reference)
                                is AgentHomeAction.RemoveMessageReference ->
                                    agentState.removeMessageReference(action.messageId)
                                is AgentHomeAction.AttachSkillReference ->
                                    agentState.attachSkillReference(action.skillId, action.name)
                                is AgentHomeAction.AttachMcpReference ->
                                    agentState.attachMcpReference(action.serverId, action.name)
                                is AgentHomeAction.RemoveSkillReference ->
                                    agentState.removeSkillReference(action.skillId)
                                is AgentHomeAction.ToggleMcpServer -> uiScope.launch {
                                    runCatching {
                                        val server = io.github.mangi.eta.data.repository.McpServerRepository
                                            .serverById(action.serverId) ?: return@runCatching
                                        io.github.mangi.eta.data.repository.McpServerRepository.update(
                                            server.copy(enabled = action.enabled),
                                        )
                                        toolAccessRefresh += 1
                                    }
                                }
                                is AgentHomeAction.ToggleSkill ->
                                    appViewModel.skills.toggleSkill(action.skillId, action.enabled)
                                AgentHomeAction.ConfirmAgentCommand -> agentState.resolveCommandConfirm(true)
                                AgentHomeAction.DismissAgentCommandConfirm -> agentState.resolveCommandConfirm(false)
                                is AgentHomeAction.PickPaletteEntry -> agentState.runPaletteEntry(action.entryKey)
                                AgentHomeAction.CloseCommandPalette -> agentState.closeCommandPalette()
                                is AgentHomeAction.ShowPaletteEntryDetail -> agentState.showPaletteEntryDetail(action.entryKey)
                                AgentHomeAction.DismissCommandResult -> agentState.dismissCommandResult()
                                AgentHomeAction.ResumeInterruptedRun -> agentState.resumeInterruptedRun()
                                AgentHomeAction.DismissInterruptedRun -> agentState.dismissInterruptedRun()
                                is AgentHomeAction.DeleteMessage -> {
                                    agentState.messageRevisionImpact(action.id)?.let { impact ->
                                        messageDeleteTarget = MessageMutationTarget(action.id, impact.laterTurnCount)
                                    }
                                }
                                is AgentHomeAction.RegenerateMessage -> {
                                    val impact = agentState.messageRevisionImpact(action.id)
                                    // 角色扮演里只有正文条目走就地改写；停止/报错等系统提示要按普通重发走，
                                    // 否则会被改写分支吞掉，点了重试没有任何反应。
                                    val isRoleplayRewrite = agentState.homeState.roleplay != null &&
                                        agentState.homeState.messages.any { it.id == action.id && it is AgentMessageUi }
                                    if (isRoleplayRewrite || impact?.laterTurnCount == 0) {
                                        agentState.regenerateMessage(action.id)
                                    } else if (impact != null) {
                                        messageRegenerateTarget = MessageMutationTarget(action.id, impact.laterTurnCount)
                                    }
                                }
                                is AgentHomeAction.SelectReplyCandidate -> agentState.selectReplyCandidate(action.id, action.index)
                                is AgentHomeAction.ForkMessage -> agentState.forkConversationFromMessage(action.id)
                                AgentHomeAction.OpenTools -> pushRoute(AppRoute.Tools)
                                AgentHomeAction.OpenSkills -> pushRoute(AppRoute.Skills)
                                AgentHomeAction.OpenPermissions -> pushRoute(AppRoute.Permissions)
                                AgentHomeAction.OpenSystemEnhance -> pushRoute(AppRoute.SystemEnhance)
                                AgentHomeAction.OpenSettings -> pushRoute(AppRoute.Settings)
                                AgentHomeAction.OpenBrowser -> pushRoute(AppRoute.Browser)
                                AgentHomeAction.ExpandRunTrace -> Unit
                            }
                        },
                        isDrawerOpen = conversationPaneOpen,
                        toolAccess = toolAccess,
                        onRefreshToolAccess = { toolAccessRefresh += 1 },
                    )
                    ConversationNavigatorSheet(
                        show = conversationNavigatorOpen,
                        messagesKey = agentState.homeState.messages,
                        latestMessageId = agentState.homeState.messages.lastOrNull()?.id,
                        onDismiss = { conversationNavigatorOpen = false },
                        onReference = { messageId ->
                            val messages = agentState.homeState.messages
                            val index = messages.indexOfFirst { it.id == messageId }
                            if (index >= 0) {
                                val content = when (val message = messages[index]) {
                                    is io.github.mangi.eta.ui.model.UserMessageUi -> message.content
                                    is io.github.mangi.eta.ui.model.AgentMessageUi -> message.content
                                    else -> ""
                                }.trim()
                                if (content.isNotEmpty()) {
                                    agentState.attachMessageReference(
                                        io.github.mangi.eta.ui.model.MessageReferenceUi(
                                            messageId = messageId,
                                            sequence = index + 1,
                                            fromUser = messages[index] is io.github.mangi.eta.ui.model.UserMessageUi,
                                            preview = content.replace(Regex("\\s+"), " ").take(60),
                                            searchText = content.take(4_000),
                                        ),
                                    )
                                }
                            }
                            conversationNavigatorOpen = false
                        },
                        onJump = { messageId ->
                            conversationNavigatorOpen = false
                            agentState.jumpToMessage(messageId)
                        },
                        entriesFor = { query -> agentState.conversationNavEntries(query) },
                    )
                }
            }
            entry<AppRoute.Browser>(swipeDismiss = swipeDismiss) {
                RoutedShell(route = AppRoute.Browser) {
                    AgentBrowserScreen()
                }
            }
            entry<AppRoute.Terminal>(swipeDismiss = swipeDismiss) {
                LaunchedEffect(Unit) { requestExecutionNotifications() }
                RoutedShell(route = AppRoute.Terminal) {
                    TerminalEntryScreen(
                        terminalStore = appViewModel.terminalStore,
                        consoleStore = appViewModel.consoleStore,
                        onOpenEnvironment = { pushRoute(AppRoute.LinuxEnvironment) },
                    )
                }
            }
            entry<AppRoute.FileEditor>(swipeDismiss = swipeDismiss) { route ->
                io.github.mangi.eta.ui.screens.files.CodeEditorScreen(
                    path = route.path,
                    initialLine = route.line,
                    editorState = codeEditorState,
                    onBack = ::popRoute,
                )
            }
            entry<AppRoute.Git>(swipeDismiss = swipeDismiss) {
                // Git 全屏页（完全克隆 aicode GitScreen，2026-11-28）：进页即做仓库发现；
                // 返回手势由 NavDisplay 处理——先出 Git 页再回对话页，与侧滑锚点层叠无冲突。
                GitScreen(
                    stateMachine = agentState.gitPanelState,
                    onOpenDiff = { path, staged ->
                        // diff 全屏查看器（第二批并行件，2026-11-28）：带仓库相对路径与暂存标记推入。
                        pushRoute(AppRoute.GitDiff(path, staged))
                    },
                    onOpenCredentials = {
                        // 凭据与署名独立页（第二批并行件，2026-11-28）。
                        pushRoute(AppRoute.GitCredentials)
                    },
                    onBack = ::popRoute,
                )
            }
            entry<AppRoute.GitDiff>(swipeDismiss = swipeDismiss) { route ->
                // diff 全屏查看器（第二批并行件，2026-11-28）：独立状态机持独立 repository
                //（GitPanelState 的 repository 是私有字段，选中仓库从其 UI 状态同步过来）。
                val context = LocalContext.current
                val diffState = remember(route) {
                    GitDiffState(
                        repository = io.github.mangi.eta.agent.git.EtaGitRepository(
                            io.github.mangi.eta.agent.git.EtaGitEngine(context.applicationContext),
                        ),
                        scope = agentState.uiScope,
                        filePath = route.filePath,
                        staged = route.staged,
                    )
                }
                LaunchedEffect(Unit) {
                    diffState.syncRepoPath(agentState.gitPanelState.state.value.currentRepo)
                }
                GitDiffScreen(
                    stateMachine = diffState,
                    onBack = ::popRoute,
                    onOpenInEditor = { relativePath ->
                        // 「在编辑器打开」：仓库相对路径换算成绑定根内绝对路径推入现有 FileEditor。
                        val repoRoot = agentState.gitPanelState.state.value.currentRepo
                            ?: io.github.mangi.eta.agent.git.EtaGitRepository.BIND_ROOT.absolutePath
                        pushRoute(AppRoute.FileEditor("$repoRoot/$relativePath"))
                    },
                )
            }
            entry<AppRoute.GitCredentials>(swipeDismiss = swipeDismiss) {
                // 凭据与署名页（第二批并行件，2026-11-28）：署名 git config + 凭据 /root/.git-credentials。
                val context = LocalContext.current
                val credentialState = remember {
                    GitCredentialState(
                        context = context.applicationContext,
                        repository = io.github.mangi.eta.agent.git.EtaGitRepository(
                            io.github.mangi.eta.agent.git.EtaGitEngine(context.applicationContext),
                        ),
                        engine = io.github.mangi.eta.agent.git.EtaGitEngine(context.applicationContext),
                        scope = agentState.uiScope,
                    )
                }
                LaunchedEffect(Unit) {
                    credentialState.syncRepoPath(agentState.gitPanelState.state.value.currentRepo)
                }
                GitCredentialsScreen(stateMachine = credentialState, onBack = ::popRoute)
            }
            entry<AppRoute.Tools>(swipeDismiss = swipeDismiss) {
                AgentToolsScreen(
                    state = toolsState,
                    onAction = { action ->
                        when (action) {
                            AgentToolsAction.NavigateBack -> popRoute()
                            AgentToolsAction.OpenBrowser -> pushRoute(AppRoute.Browser)
                            AgentToolsAction.OpenWebToolsSettings -> pushRoute(AppRoute.WebToolsSettings)
                            AgentToolsAction.OpenImageGenSettings -> pushRoute(AppRoute.ImageGenSettings)
                            AgentToolsAction.OpenEnhancements -> pushRoute(AppRoute.SystemEnhance)
                            AgentToolsAction.OpenPermissions -> pushRoute(AppRoute.Permissions)
                            else -> Unit
                        }
                    },
                )
            }
            entry<AppRoute.ConversationTitleSettings>(swipeDismiss = swipeDismiss) {
                ConversationTitleSettingsScreen(onBack = ::popRoute)
            }
            entry<AppRoute.WebToolsSettings>(swipeDismiss = swipeDismiss) {
                WebToolsSettingsScreen(onBack = ::popRoute)
            }
            entry<AppRoute.ImageGenSettings>(swipeDismiss = swipeDismiss) {
                ImageGenSettingsScreen(
                    onBack = ::popRoute,
                    onOpenGallery = { pushRoute(AppRoute.ImageGenGallery) },
                )
            }
            entry<AppRoute.ImageGenGallery>(swipeDismiss = swipeDismiss) {
                ImageGenGalleryScreen(onBack = ::popRoute)
            }
            entry<AppRoute.Subagents>(swipeDismiss = swipeDismiss) {
                SubagentSettingsScreen(onBack = ::popRoute)
            }
            entry<AppRoute.Skills>(swipeDismiss = swipeDismiss) {
                // 从技能商店返回时 Skills 这条 entry 不会重建，只挂 LaunchedEffect(Unit)
                // 会一直显示进店前的旧列表；改成跟随「当前是否停在本页」重跑。
                LaunchedEffect(backStack.lastOrNull() == AppRoute.Skills) {
                    if (backStack.lastOrNull() == AppRoute.Skills) skills.refreshSkills()
                }
                AgentSkillsScreen(
                    state = skills.skillsState,
                    onAction = { action ->
                        when (action) {
                            AgentSkillsAction.NavigateBack -> popRoute()
                            AgentSkillsAction.OpenStore -> pushRoute(AppRoute.SkillStore)
                            is AgentSkillsAction.ImportZip -> skills.importSkillZip(action.uri)
                            AgentSkillsAction.ConfirmZipReplacement -> skills.confirmSkillZipReplacement()
                            AgentSkillsAction.CancelZipReplacement -> skills.cancelSkillZipReplacement()
                            AgentSkillsAction.DismissNotice -> skills.dismissSkillNotice()
                            is AgentSkillsAction.ToggleSkill -> skills.toggleSkill(action.skillId, action.enabled)
                            is AgentSkillsAction.DeleteSkill -> skills.deleteSkill(action.skillId)
                            is AgentSkillsAction.ReinstallBuiltin -> skills.reinstallBuiltin(action.skillId)
                        }
                    },
                )
            }
            entry<AppRoute.SkillStore>(swipeDismiss = swipeDismiss) {
                SkillStoreScreen(
                    onBack = ::popRoute,
                    onSkillInstalled = { skills.refreshSkills() },
                )
            }
            entry<AppRoute.Characters>(swipeDismiss = swipeDismiss) {
                LaunchedEffect(backStack.lastOrNull() == AppRoute.Characters) {
                    if (backStack.lastOrNull() == AppRoute.Characters) characterStore.loadLibrary()
                }
                CharacterLibraryScreen(characterStore, { if (navigator.current() == AppRoute.Characters) pushRoute(it) }, ::popRoute)
            }
            entry<AppRoute.ExpertCenter>(swipeDismiss = swipeDismiss) {
                // 在专家中心新建/召唤/删除后，首页输入栏的专家图标要立刻跟上；
                // 退出这一页时把版本号推一格，按钮随之重读 Prefs。
                DisposableEffect(Unit) {
                    onDispose { agentState.refreshExpertBinding() }
                }
                ExpertCenterScreen(
                    onBack = ::popRoute,
                    onOpenExpert = { name -> pushRoute(AppRoute.ExpertDetail(name)) },
                    refreshToken = agentState.expertBindingVersion,
                )
            }
            entry<AppRoute.ExpertDetail>(swipeDismiss = swipeDismiss) { route ->
                DisposableEffect(Unit) {
                    onDispose { agentState.refreshExpertBinding() }
                }
                ExpertDetailScreen(expertName = route.expertName, onBack = ::popRoute)
            }
            entry<AppRoute.CharacterDetail>(swipeDismiss = swipeDismiss) { route ->
                LaunchedEffect(route.characterId, backStack.lastOrNull() == route) {
                    if (backStack.lastOrNull() == route) characterStore.loadDetail(route.characterId)
                }
                CharacterDetailScreen(route.characterId, characterStore, { if (navigator.current() == route) pushRoute(it) }, ::popRoute) { binding, greeting ->
                    if (navigator.current() == route) {
                        agentState.startCharacterConversation(binding, greeting)
                        closeConversationPane(animate = false)
                        navigator.popToHome()
                        // 开始新故事直接呈现首页；重置导航呈现态，避免多层退栈扫过角色列表。
                        navigationResetKey++
                    }
                }
            }
            entry<AppRoute.CharacterEditor>(swipeDismiss = swipeDismiss) { route ->
                LaunchedEffect(route.characterId, backStack.lastOrNull() == route) {
                    if (backStack.lastOrNull() == route) characterStore.loadEditor(route.characterId)
                }
                CharacterEditorScreen(route.characterId, characterStore, ::popRoute) { id ->
                    if (navigator.current() == route) navigator.replace(AppRoute.CharacterDetail(id))
                }
            }
            entry<AppRoute.CharacterPersona>(swipeDismiss = swipeDismiss) {
                LaunchedEffect(backStack.lastOrNull() == AppRoute.CharacterPersona) {
                    if (backStack.lastOrNull() == AppRoute.CharacterPersona) characterStore.loadPersona()
                }
                CharacterPersonaScreen(characterStore) {
                    if (navigator.current() == AppRoute.CharacterPersona) popRoute()
                }
            }
            entry<AppRoute.CharacterMemory>(swipeDismiss = swipeDismiss) { route ->
                LaunchedEffect(route.characterId, backStack.lastOrNull() == route) {
                    if (backStack.lastOrNull() == route) characterStore.loadMemory(route.characterId)
                }
                CharacterMemoryScreen(route.characterId, characterStore, ::popRoute)
            }
            entry<AppRoute.Permissions>(swipeDismiss = swipeDismiss) {
                LaunchedEffect(Unit) {
                    permissionHealth.refreshPermissionHealth()
                }
                PermissionHealthScreen(
                    state = permissionHealth.permissionHealthState,
                    onAction = { action ->
                        when (action) {
                            PermissionHealthAction.NavigateBack -> popRoute()
                            is PermissionHealthAction.OpenItemAction -> {
                                when (action.itemId) {
                                    LOCAL_NETWORK_PERMISSION_ITEM_ID -> requestLocalNetworkPermission()
                                    "bluetooth" -> requestBluetoothPermission()
                                    "calendar" -> locationPermissionLauncher.launch(io.github.mangi.eta.agent.device.CalendarPermissions.requested)
                                    "notification_policy" -> context.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                                    "accessibility" -> {
                                        runCatching {
                                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                        }
                                    }
                                    "overlay" -> {
                                        runCatching {
                                            context.startActivity(
                                                Intent(
                                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                                    Uri.parse("package:${context.packageName}")
                                                )
                                            )
                                        }
                                    }
                                    "background" -> {
                                        if (RootAccess.isGranted && Build.MANUFACTURER.lowercase() in setOf("oppo", "realme", "oneplus")) {
                                            uiScope.launch(Dispatchers.IO) {
                                                BoundedRootCommandExecutor(AndroidAgentLogger).use {
                                                    it.execute(
                                                        "am start --user current -n " +
                                                            "com.oplus.battery/com.oplus.powermanager.fuelgaue.PowerControlActivity " +
                                                            "--es title Eta --es pkgName io.github.mangi.eta --es drainType APP",
                                                    )
                                                }
                                            }
                                        } else {
                                            runCatching {
                                                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                            }
                                        }
                                    }
                                    "app_list" -> {
                                        runCatching {
                                            context.startActivity(
                                                Intent(
                                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                    Uri.parse("package:${context.packageName}")
                                                )
                                            )
                                        }
                                    }
                                    "location" -> {
                                        when (DeviceLocationProvider.accessState(context)) {
                                            DeviceLocationProvider.AccessState.DENIED -> {
                                                locationPermissionLauncher.launch(
                                                    arrayOf(
                                                        Manifest.permission.ACCESS_COARSE_LOCATION,
                                                        Manifest.permission.ACCESS_FINE_LOCATION,
                                                    )
                                                )
                                            }
                                            DeviceLocationProvider.AccessState.DISABLED -> {
                                                runCatching {
                                                    context.startActivity(
                                                        Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                                                    )
                                                }
                                            }
                                            DeviceLocationProvider.AccessState.AVAILABLE -> {
                                                permissionHealth.refreshPermissionHealth()
                                            }
                                        }
                                    }
                                    "notification_history" -> {
                                        runCatching {
                                            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                                        }
                                    }
                                    "usage_access" -> {
                                        runCatching {
                                            context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                                        }
                                    }
                                    "notifications" -> {
                                        context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                                    }
                                    "root" -> pushRoute(AppRoute.SystemEnhance)
                                }
                            }
                        }
                    },
                )
            }
            entry<AppRoute.SystemEnhance>(swipeDismiss = swipeDismiss) {
                SystemEnhanceScreen(
                    onAction = { action ->
                        when (action) {
                            AgentSystemEnhanceAction.NavigateBack -> popRoute()
                            AgentSystemEnhanceAction.RequestRoot -> { RootAccess.request(context) }
                            AgentSystemEnhanceAction.RefreshRoot -> { RootAccess.refresh(context) }
                        }
                    },
                )
            }
            entry<AppRoute.Workspace>(swipeDismiss = swipeDismiss) {
                WorkspaceScreen(
                    onBack = ::popRoute,
                    onAttachReference = { absolutePath -> agentState.attachWorkspaceReference(absolutePath) },
                )
            }
            entry<AppRoute.Settings>(swipeDismiss = swipeDismiss) {
                SettingsScreen(
                    context = context,
                    onNavigate = { route -> pushRoute(route) },
                    onBack = ::popRoute
                )
            }
            entry<AppRoute.ConversationCategories>(swipeDismiss = swipeDismiss) {
                io.github.mangi.eta.ui.screens.conversations.ConversationCategoriesScreen(
                    categories = agentState.conversationCategories,
                    conversationCategoryIds = agentState.conversationCategoryIds,
                    conversations = agentState.conversationPaneState.conversations,
                    onBack = ::popRoute,
                    onCreate = { name -> agentState.createConversationCategory(name) },
                    onRename = { id, name -> agentState.renameConversationCategory(id, name) },
                    onDelete = { id -> agentState.deleteConversationCategory(id) },
                    onMove = { id, delta -> agentState.moveConversationCategory(id, delta) },
                    onOpenConversation = { id ->
                        agentState.selectConversation(id)
                        popRoute()
                    },
                )
            }

            entry<AppRoute.ScheduledTasks>(swipeDismiss = swipeDismiss) {
                ScheduledTasksScreen(
                    onNavigate = { route -> pushRoute(route) },
                    onBack = { popRoute() },
                )
            }

            entry<AppRoute.ScheduledTaskDetail>(swipeDismiss = swipeDismiss) { route ->
                ScheduledTaskDetailScreen(
                    taskId = route.taskId,
                    onNavigate = { target -> pushRoute(target) },
                    // 点运行记录直接跳进那条归档会话：先切会话，再把定时任务详情弹出栈，
                    // 否则返回时会停在一条已被替换掉的任务页上。
                    onOpenRun = { run, _, _ ->
                        val key = run.archiveConversationKey
                        if (!key.isNullOrBlank()) {
                            selectConversation(key)
                            popRoute()
                        }
                    },
                    onBack = { popRoute() },
                )
            }

            entry<AppRoute.ScheduledTaskEditor>(swipeDismiss = swipeDismiss) { route ->
                ScheduledTaskEditorScreen(
                    taskId = route.taskId,
                    presetId = route.presetId,
                    onBack = { popRoute() },
                )
            }

            entry<AppRoute.SelfCheck>(swipeDismiss = swipeDismiss) {
                io.github.mangi.eta.ui.screens.selfcheck.FeatureSelfCheckScreen(onBack = { popRoute() })
            }
            entry<AppRoute.DiagnosticsPatrol>(swipeDismiss = swipeDismiss) {
                io.github.mangi.eta.ui.screens.selfcheck.DiagnosticsPatrolScreen(onBack = { popRoute() })
            }
            entry<AppRoute.DiagnosticsCenter>(swipeDismiss = swipeDismiss) {
                io.github.mangi.eta.ui.screens.diagnostics.DiagnosticsCenterScreen(onBack = { popRoute() })
            }

            entry<AppRoute.PromptStudio>(swipeDismiss = swipeDismiss) {
                io.github.mangi.eta.ui.screens.prompts.PromptStudioScreen(
                    onBack = ::popRoute,
                    onNavigate = { route -> pushRoute(route) },
                )
            }

            entry<AppRoute.PromptEditor>(swipeDismiss = swipeDismiss) {
                io.github.mangi.eta.ui.screens.prompts.PromptEditorScreen(
                    onBack = ::popRoute,
                    onOpenNewPreset = { pushRoute(AppRoute.PromptPresetEditor(null)) },
                    onManageGroups = { pushRoute(AppRoute.PromptToolGroups) },
                )
            }

            entry<AppRoute.PromptVersions>(swipeDismiss = swipeDismiss) {
                io.github.mangi.eta.ui.screens.prompts.PromptVersionsScreen(onBack = ::popRoute)
            }

            entry<AppRoute.PromptTools>(swipeDismiss = swipeDismiss) {
                io.github.mangi.eta.ui.screens.prompts.PromptToolsScreen(
                    onBack = ::popRoute,
                    onManageGroups = { pushRoute(AppRoute.PromptToolGroups) },
                )
            }

            entry<AppRoute.PromptPresets>(swipeDismiss = swipeDismiss) {
                io.github.mangi.eta.ui.screens.prompts.PromptPresetsScreen(
                    onBack = ::popRoute,
                    onEditPreset = { name -> pushRoute(AppRoute.PromptPresetEditor(name)) },
                )
            }

            entry<AppRoute.PromptPresetEditor>(swipeDismiss = swipeDismiss) { route ->
                io.github.mangi.eta.ui.screens.prompts.PromptEditorScreen(
                    onBack = ::popRoute,
                    presetMode = true,
                    presetName = route.name,
                    onManageGroups = { pushRoute(AppRoute.PromptToolGroups) },
                )
            }

            entry<AppRoute.PromptSnapshots>(swipeDismiss = swipeDismiss) {
                io.github.mangi.eta.ui.screens.prompts.PromptSnapshotsScreen(
                    onBack = ::popRoute,
                    onOpen = { fileName -> pushRoute(AppRoute.PromptSnapshotDetail(fileName)) },
                )
            }

            entry<AppRoute.PromptSnapshotDetail>(swipeDismiss = swipeDismiss) { route ->
                io.github.mangi.eta.ui.screens.prompts.PromptSnapshotDetailScreen(
                    fileName = route.fileName,
                    onBack = ::popRoute,
                )
            }

            entry<AppRoute.PromptEffective>(swipeDismiss = swipeDismiss) {
                io.github.mangi.eta.ui.screens.prompts.PromptEffectiveScreen(
                    onBack = ::popRoute,
                    onOpenSegment = { index -> pushRoute(AppRoute.PromptEffectiveItem(index)) },
                )
            }
            entry<AppRoute.PromptEffectiveItem>(swipeDismiss = swipeDismiss) { route ->
                io.github.mangi.eta.ui.screens.prompts.PromptEffectiveItemScreen(
                    segment = route.segment,
                    onBack = ::popRoute,
                )
            }
            entry<AppRoute.PromptToolGroups>(swipeDismiss = swipeDismiss) {
                io.github.mangi.eta.ui.screens.prompts.PromptToolGroupsScreen(onBack = ::popRoute)
            }
            entry<AppRoute.PromptIntegrity>(swipeDismiss = swipeDismiss) {
                io.github.mangi.eta.ui.screens.prompts.PromptIntegrityScreen(onBack = ::popRoute)
            }
            entry<AppRoute.SpeechSettings>(swipeDismiss = swipeDismiss) {
                SpeechSettingsScreen(
                    onBack = ::popRoute,
                    onNavigate = { route -> pushRoute(route) },
                )
            }
            entry<AppRoute.SpeechRecognition>(swipeDismiss = swipeDismiss) {
                SpeechRecognitionScreen(onBack = ::popRoute)
            }
            entry<AppRoute.SpeechSynthesis>(swipeDismiss = swipeDismiss) {
                SpeechSynthesisScreen(onBack = ::popRoute)
            }
            entry<AppRoute.AppearanceSettings>(swipeDismiss = swipeDismiss) {
                AppearanceSettingsScreen(onBack = ::popRoute)
            }
            entry<AppRoute.DataBackup>(swipeDismiss = swipeDismiss) {
                DataBackupScreen(
                    context = context,
                    onBack = ::popRoute,
                    onExport = agentState::exportBackup,
                    onExportFull = agentState::exportFullBackup,
                    onImport = agentState::importBackup,
                )
            }
            entry<AppRoute.Memory>(swipeDismiss = swipeDismiss) {
                LaunchedEffect(Unit) {
                    memory.refreshMemory()
                }
                AgentMemoryScreen(
                    state = memory.memoryState,
                    onAction = { action ->
                        when (action) {
                            AgentMemoryAction.NavigateBack -> popRoute()
                            is AgentMemoryAction.ToggleEnabled -> memory.setMemoryEnabled(action.enabled)
                            is AgentMemoryAction.ToggleAutoMemory -> memory.setAutomaticReview(memory = action.enabled)
                            is AgentMemoryAction.ToggleAutoSkills -> memory.setAutomaticReview(skills = action.enabled)
                            is AgentMemoryAction.ToggleAutoCompact -> memory.setMemoryAutoCompact(action.enabled)
                            is AgentMemoryAction.SetCoreBudget -> memory.setCoreBudget(action.chars)
                            is AgentMemoryAction.SetHeadingBudget -> memory.setHeadingBudget(action.chars)
                            is AgentMemoryAction.ResetBudgets -> memory.resetMemoryBudgets()
                            AgentMemoryAction.BackupNow -> memory.backupMemory()
                            is AgentMemoryAction.DraftChanged -> memory.updateMemoryDraft(action.content)
                            AgentMemoryAction.Save -> memory.saveMemory()
                            AgentMemoryAction.Clear -> memory.clearMemory()
                            AgentMemoryAction.DismissNotice -> memory.dismissMemoryNotice()
                        }
                    },
                    onOpenDocument = { pushRoute(AppRoute.MemoryDocument) },
                )
            }
            entry<AppRoute.MemoryDocument>(swipeDismiss = swipeDismiss) {
                io.github.mangi.eta.ui.screens.memory.MemoryDocumentScreen(
                    state = memory.memoryState,
                    onAction = { action ->
                        when (action) {
                            is AgentMemoryAction.DraftChanged -> memory.updateMemoryDraft(action.content)
                            AgentMemoryAction.Save -> memory.saveMemory()
                            AgentMemoryAction.Clear -> memory.clearMemory()
                            AgentMemoryAction.NavigateBack -> popRoute()
                            else -> Unit
                        }
                    },
                    onBack = ::popRoute,
                )
            }
            entry<AppRoute.LinuxEnvironment>(swipeDismiss = swipeDismiss) {
                LinuxEnvironmentScreen(
                    context = context,
                    onNavigate = { route -> pushRoute(route) },
                    onBack = ::popRoute,
                )
            }
            entry<AppRoute.LocalMagpie>(swipeDismiss = swipeDismiss) {
                LocalMagpieScreen(
                    context = context,
                    onNavigate = { route -> pushRoute(route) },
                    onBack = ::popRoute,
                )
            }
            entry<AppRoute.SharedFolders>(swipeDismiss = swipeDismiss) {
                SharedFoldersScreen(
                    context = context,
                    onBack = ::popRoute,
                )
            }
            entry<AppRoute.LinuxFiles>(swipeDismiss = swipeDismiss) { route ->
                LinuxFilesScreen(
                    context = context,
                    distribution = route.distribution,
                    onBack = ::popRoute,
                )
            }
            entry<AppRoute.ModelProviders>(swipeDismiss = swipeDismiss) {
                ModelProviderListScreen(
                    onNavigate = { route -> pushRoute(route) },
                    onBack = ::popRoute
                )
            }
            entry<AppRoute.CommunityCatalog>(swipeDismiss = swipeDismiss) {
                CommunityCatalogScreen(
                    store = communityCatalogStore,
                    onNavigate = { route -> pushRoute(route) },
                    onBack = ::popRoute,
                )
            }
            entry<AppRoute.CommunityCatalogProvider>(swipeDismiss = swipeDismiss) { route ->
                CommunityCatalogProviderScreen(
                    catalogId = route.catalogId,
                    store = communityCatalogStore,
                    onImported = { providerId -> navigator.replace(AppRoute.ModelProviderDetail(providerId)) },
                    onBack = ::popRoute,
                )
            }
            entry<AppRoute.GitHubAccount>(swipeDismiss = swipeDismiss) {
                GitHubAccountScreen(onBack = ::popRoute)
            }
            entry<AppRoute.McpServers>(swipeDismiss = swipeDismiss) {
                McpServersScreen(
                    onNavigate = { route -> pushRoute(route) },
                    onBack = ::popRoute,
                )
            }
            entry<AppRoute.McpServerHost>(swipeDismiss = swipeDismiss) {
                McpServerHostScreen(
                    onNavigate = { route -> pushRoute(route) },
                    onBack = ::popRoute,
                )
            }
            entry<AppRoute.McpServerCalls>(swipeDismiss = swipeDismiss) {
                McpServerCallsScreen(onBack = ::popRoute)
            }
            entry<AppRoute.McpServerDetail>(swipeDismiss = swipeDismiss) { route ->
                McpServerDetailScreen(
                    serverId = route.serverId,
                    onBack = ::popRoute,
                )
            }
            entry<AppRoute.ModelProviderDetail>(swipeDismiss = swipeDismiss) { route ->
                ModelProviderDetailScreen(
                    providerId = route.providerId,
                    onNavigate = { target -> pushRoute(target) },
                    onBack = ::popRoute
                )
            }
            entry<AppRoute.ModelProviderNew>(swipeDismiss = swipeDismiss) { route ->
                ModelProviderDetailScreen(
                    newType = route.providerType,
                    onNavigate = { target -> pushRoute(target) },
                    onBack = ::popRoute
                )
            }
            entry<AppRoute.ModelEditor>(swipeDismiss = swipeDismiss) { route ->
                ProviderModelEditScreen(
                    providerId = route.providerId,
                    modelId = route.modelId,
                    onBack = ::popRoute,
                )
            }
        }
    }


    characterStore.notice?.let { notice ->
        WindowDialog(
            show = true,
            title = "角色",
            summary = notice,
            cornerRadius = DialogDefaults.CornerRadius,
            onDismissRequest = characterStore::dismissNotice,
        ) {
            top.yukonga.miuix.kmp.basic.TextButton(
                text = "知道了", onClick = characterStore::dismissNotice, modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    // 工作区 Markdown 预览：在页面层弹出，OverlayBottomSheet 才能自带跟手与返回同步退场。
    workspaceMarkdown?.let { (path, original) ->
        io.github.mangi.eta.ui.markdown.MarkdownFileDialog(
            path = path,
            original = original,
            onDismiss = { workspaceMarkdown = null },
            readDisk = { relative -> io.github.mangi.eta.ui.app.readWorkspaceText(workspaceStore, relative) },
            editRealPath = {
                java.io.File(io.github.mangi.eta.agent.terminal.TerminalRuntime.ROOT_WORKSPACE_PATH, path)
                    .absolutePath
            },
            // 工作区浏览器本身是 sheet，这里用 Dialog 卡片；会话里的卡片保持原来的底部弹层。
            useBottomSheet = false,
        )
    }

    // 底部弹层必须始终在 composition 里（由 show 控制显隐），条件式调用会挂不上窗口导致点了没反应。
    io.github.mangi.eta.ui.components.ConversationMoveCategorySheet(
        conversationTitle = categoryMoveTarget?.title,
        categories = agentState.conversationCategories,
        currentCategoryId = categoryMoveTarget?.let { agentState.conversationCategoryOf(it.id) },
        onPick = { categoryId ->
            categoryMoveTarget?.let { target -> agentState.setConversationCategory(target.id, categoryId) }
            categoryMoveTarget = null
        },
        onCreateAndPick = { name ->
            val target = categoryMoveTarget
            categoryMoveTarget = null
            target?.let { conversation ->
                agentState.createConversationCategory(name)?.let { newId ->
                    agentState.setConversationCategory(conversation.id, newId)
                }
            }
        },
        onDismiss = { categoryMoveTarget = null },
    )

    conversationRenameTarget?.let { conversation ->
        var renameInput by remember(conversation.id) { mutableStateOf(conversation.title) }
        WindowDialog(
            show = true,
            cornerRadius = DialogDefaults.CornerRadius,
            title = stringResource(R.string.conversation_rename_title),
            onDismissRequest = { conversationRenameTarget = null },
        ) {
            Column {
                TextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    label = stringResource(R.string.conversation_rename_hint),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                MiuixDialogActions(
                    confirmText = stringResource(R.string.action_save),
                    confirmEnabled = renameInput.isNotBlank(),
                    onCancel = { conversationRenameTarget = null },
                    onConfirm = {
                        agentState.renameConversation(conversation.id, renameInput)
                        conversationRenameTarget = null
                    },
                    modifier = Modifier.padding(top = 16.dp),
                )
            }
        }
    }

    conversationDeleteTarget?.let { conversation ->
        WindowDialog(
            show = true,
            cornerRadius = DialogDefaults.CornerRadius,
            title = stringResource(R.string.conversation_delete_title),
            summary = stringResource(R.string.conversation_delete_message),
            onDismissRequest = { conversationDeleteTarget = null },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.action_delete),
                destructive = true,
                onCancel = { conversationDeleteTarget = null },
                onConfirm = {
                    agentState.deleteConversation(conversation.id)
                    conversationDeleteTarget = null
                },
            )
        }
    }

    conversationBatchDeleteTarget?.let { conversations ->
        WindowDialog(
            show = true,
            cornerRadius = DialogDefaults.CornerRadius,
            title = stringResource(R.string.conversation_delete_title),
            summary = pluralStringResource(
                R.plurals.conversation_batch_delete_message,
                conversations.size,
                conversations.size,
            ),
            onDismissRequest = { conversationBatchDeleteTarget = null },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.action_delete),
                destructive = true,
                onCancel = { conversationBatchDeleteTarget = null },
                onConfirm = {
                    conversations.forEach { conversation ->
                        agentState.deleteConversation(conversation.id)
                    }
                    conversationBatchDeleteTarget = null
                },
            )
        }
    }

    messageDeleteTarget?.let { target ->
        WindowDialog(
            show = true,
            cornerRadius = DialogDefaults.CornerRadius,
            title = stringResource(R.string.conversation_delete_message_title),
            summary = if (target.laterTurnCount == 0) {
                stringResource(R.string.conversation_delete_message_body)
            } else {
                pluralStringResource(
                    R.plurals.conversation_delete_later_turns,
                    target.laterTurnCount,
                    target.laterTurnCount,
                )
            },
            onDismissRequest = { messageDeleteTarget = null },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.action_delete),
                destructive = true,
                onCancel = { messageDeleteTarget = null },
                onConfirm = {
                    agentState.deleteMessageTurn(target.messageId)
                    messageDeleteTarget = null
                },
            )
        }
    }

    messageRegenerateTarget?.let { target ->
        WindowDialog(
            show = true,
            cornerRadius = DialogDefaults.CornerRadius,
            title = stringResource(R.string.conversation_regenerate_title),
            summary = if (target.laterTurnCount == 0) {
                stringResource(R.string.conversation_regenerate_current_turn)
            } else {
                pluralStringResource(
                    R.plurals.conversation_regenerate_later_turns,
                    target.laterTurnCount,
                    target.laterTurnCount,
                )
            },
            onDismissRequest = { messageRegenerateTarget = null },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.action_regenerate),
                destructive = true,
                onCancel = { messageRegenerateTarget = null },
                onConfirm = {
                    agentState.regenerateMessage(target.messageId)
                    messageRegenerateTarget = null
                },
            )
        }
    }
}

private data class MessageMutationTarget(
    val messageId: String,
    val laterTurnCount: Int,
)
