package io.github.mangi.eta.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DocumentScanner
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.widget.Toast
import java.util.Calendar
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.browser.AgentBrowserSession
import io.github.mangi.eta.agent.browser.BrowserSessionRegistry
import io.github.mangi.eta.agent.browser.BrowserSessionSnapshot
import io.github.mangi.eta.ui.components.browser.BrowserCompanionPane
import io.github.mangi.eta.ui.components.browser.ChatBrowserDockStage
import io.github.mangi.eta.agent.display.dashboard.AgentConfirmGuard
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.ui.app.AgentConversationRevisionReducer
import io.github.mangi.eta.ui.app.LocalBlurEnabled
import io.github.mangi.eta.ui.markdown.StreamingMarkdownState
import io.github.mangi.eta.ui.markdown.StreamingMarkdownStateCache
import io.github.mangi.eta.ui.model.AgentChatMessageUi
import io.github.mangi.eta.ui.model.AgentModelOptionUi
import io.github.mangi.eta.agent.model.ModelTestDetail
import io.github.mangi.eta.agent.model.ModelTestState
import io.github.mangi.eta.ui.model.AgentCommand
import io.github.mangi.eta.ui.model.CommandConfirmUi
import io.github.mangi.eta.ui.model.CommandPaletteUi
import io.github.mangi.eta.ui.model.CommandResultUi
import io.github.mangi.eta.ui.model.AgentPaletteEntry
import io.github.mangi.eta.ui.model.ToolAccessUiState
import io.github.mangi.eta.ui.model.ToolToggleItem
import io.github.mangi.eta.ui.model.AgentContextUsageUi
import io.github.mangi.eta.ui.model.PlanStepUi
import io.github.mangi.eta.ui.model.AGENT_RUN_MODE_GOAL
import io.github.mangi.eta.ui.model.ProactiveConversationLeadUi
import io.github.mangi.eta.ui.model.ProactiveDispatchUi
import io.github.mangi.eta.ui.model.ProactiveHomeCallbacks
import io.github.mangi.eta.ui.model.QuietDeskFocusOverviewUi
import io.github.mangi.eta.ui.components.chat.ProactiveLeadActionBlock
import io.github.mangi.eta.ui.components.chat.ProactiveOriginAndBriefSheet
import io.github.mangi.eta.ui.components.chat.ProactiveOriginMarker
import io.github.mangi.eta.ui.components.chat.QuietDeskFocusSubtitle
import io.github.mangi.eta.ui.components.chat.QuietDeskNoteList
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.MessageReferenceUi
import io.github.mangi.eta.ui.model.AgentModelPickerUiState
import io.github.mangi.eta.ui.model.MessageEditUiState
import io.github.mangi.eta.ui.model.SearchJumpUiState
import io.github.mangi.eta.ui.model.PendingFileReferenceUi
import io.github.mangi.eta.ui.model.SkillReferenceUi
import io.github.mangi.eta.ui.model.PendingImageUi
import io.github.mangi.eta.ui.model.QueuedMessageUi
import io.github.mangi.eta.ui.model.SystemNoticeCode
import io.github.mangi.eta.ui.model.SystemNoticeMessageUi
import io.github.mangi.eta.ui.model.ResumableRunUiState
import io.github.mangi.eta.ui.model.ThinkingMessageUi
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolSummaryMessageUi
import io.github.mangi.eta.ui.model.UserMessageUi
import io.github.mangi.eta.ui.model.latestContextUsage
import io.github.mangi.eta.ui.voice.SpeechAutoReadAloud
import io.github.mangi.eta.ui.voice.SpeechPlaybackHost
import kotlin.math.exp
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.IconButtonDefaults
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.overlay.OverlayBottomSheet
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.BlurDefaults
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.blur.textureBlur
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

/**
 * 聊天主体：消息流 + 底部输入框。
 *
 * AI 对话使用正向时间线：第一条消息从对话区顶部开始，后续回复顺序向下追加。
 * 空 assistant 占位不参与布局，避免刚发送时出现一个无内容消息节点。
 */
@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun AgentChatBody(
    messages: List<AgentChatMessageUi>,
    modelPickerState: AgentModelPickerUiState,
    isCompacting: Boolean,
    input: String,
    isStreaming: Boolean,
    reasoningEffort: ReasoningEffort,
    availableReasoningEfforts: List<ReasoningEffort>,
    reasoningCapabilities: ModelReasoningCapabilities?,
    /** 会话运行模式：0=普通、1=计划、2=目标。：不给默认值，漏传直接编译失败（曾因漏传静默退化成普通态）。 */
    runMode: Int,
    /** 计划清单：不给默认值——漏传会直接编译失败，而不是静默让面板永远不显示。 */
    planSteps: List<io.github.mangi.eta.ui.model.PlanStepUi>,
    /** 目标模式步骤清单；与 [planSteps] 同构。 */
    goalSteps: List<io.github.mangi.eta.ui.model.PlanStepUi> = emptyList(),
    /** 目标模式验收条件：逐条「怎么算完成」，可在目标面板里手动编辑。 */
    goalCriteria: List<io.github.mangi.eta.ui.model.PlanStepUi> = emptyList(),
    /** 目标模式的目标描述：面板标题换语义、正文常驻；空串＝还没设定目标。 */
    goalText: String = "",
    onPlanModeChange: (Boolean) -> Unit = {},
    onRunModeChange: (Int) -> Unit = {},
    onClearPlan: () -> Unit,
    /** 目标面板叉号：清目标描述与目标步骤；与 [onClearPlan] 分开，两个面板清的是两份数据。 */
    onClearGoal: () -> Unit = {},
    /** 目标编辑弹窗保存：目标描述与验收条件一起回写当前会话。 */
    onGoalEdited: (String, List<String>) -> Unit = { _, _ -> },
    pendingImages: List<PendingImageUi>,
    pendingFileReferences: List<PendingFileReferenceUi>,
    pendingSkillRefs: List<SkillReferenceUi> = emptyList(),
    queuedMessages: List<QueuedMessageUi> = emptyList(),
    inputSyncVersion: Int = 0,
    messageEdit: MessageEditUiState?,
    onReasoningEffortChange: (ReasoningEffort) -> Unit,
    onCompactContext: () -> Unit,
    canCompactContext: Boolean,
    onModelSelected: (String) -> Unit,
    onTestModel: (AgentModelOptionUi) -> Unit = {},
    modelTestStates: Map<String, ModelTestState> = emptyMap(),
    onShowTestDetail: (AgentModelOptionUi) -> Unit = {},
    modelTestDetail: ModelTestDetail? = null,
    onDismissTestDetail: () -> Unit = {},
    onExpertSelectionChanged: () -> Unit = {},
    /** 外部（专家中心）改过召唤状态时递增，让输入栏图标重读。 */
    expertRefreshToken: Int = 0,
    onSubmit: (String) -> Unit,
    onInterruptAndSubmit: (String) -> Unit = onSubmit,
    onQueueMessage: (String) -> Unit = {},
    onSteerQueuedMessage: (String) -> Unit = {},
    onRecallQueuedMessage: (String, String) -> Unit = { _, _ -> },
    onRemoveQueuedMessage: (String) -> Unit = {},
    onStop: () -> Unit,
    isPaused: Boolean = false,
    onPause: () -> Unit = {},
    onResume: () -> Unit = {},
    onAttachImage: (String) -> Unit,
    onRemoveImage: (String) -> Unit,
    onAttachFiles: (List<String>) -> Unit,
    onAttachFolder: (String) -> Unit,
    onAttachFilePath: (String) -> Unit,
    onRemoveFileReference: (String) -> Unit,
    onRemoveSkillReference: (String) -> Unit = {},
    onEditMessage: (String) -> Unit,
    onCancelMessageEdit: () -> Unit,
    onDeleteMessage: (String) -> Unit,
    onRegenerateMessage: (String) -> Unit,
    onSelectReplyCandidate: (String, Int) -> Unit,
    /** 从这条消息分出新会话；null 表示当前场景不给入口。 */
    onForkMessage: ((String) -> Unit)? = null,
    onSuggestionClick: (String) -> Unit,
    onRunTraceClick: () -> Unit,
    onOpenBrowser: () -> Unit,
    /** 跳到别的会话：点「另一个会话在等你回答」用。 */
    onOpenConversation: ((String) -> Unit)? = null,
    /** 空状态卡与输入框提示条上的「去接入」：跳到模型服务页。 */
    onOpenModelProviders: () -> Unit = {},
    characterName: String? = null,
    /** 草稿键（会话 id）：转给输入框，让未发送的文字按会话存下来。 */
    draftKey: String? = null,
    isDrawerOpen: Boolean = false,
    proactiveLead: ProactiveConversationLeadUi? = null,
    quietDeskDispatches: List<ProactiveDispatchUi> = emptyList(),
    focusOverview: QuietDeskFocusOverviewUi = QuietDeskFocusOverviewUi(),
    proactiveCallbacks: ProactiveHomeCallbacks = ProactiveHomeCallbacks.Empty,
    searchJump: SearchJumpUiState? = null,
    onSearchJumpConsumed: () -> Unit = {},
    resumableRun: ResumableRunUiState? = null,
    onResumeInterruptedRun: () -> Unit = {},
    onDismissInterruptedRun: () -> Unit = {},
    /** 会话框上方的下拉小白条：上滑呼出会话导航。 */
    onOpenNavigator: () -> Unit = {},
    /** 斜杠命令与命令确认卡。 */
    commands: List<AgentCommand> = emptyList(),
    commandConfirm: CommandConfirmUi? = null,
    onConfirmCommand: () -> Unit = {},
    onDismissCommandConfirm: () -> Unit = {},
    /** 命令结果卡：/status、/effort、错误提示，停留到用户关掉。 */
    commandResult: CommandResultUi? = null,
    onDismissCommandResult: () -> Unit = {},
    /** 命令主动展开的面板（/help、/skills、/model）。 */
    commandPalette: CommandPaletteUi? = null,
    onPickPaletteEntry: (AgentPaletteEntry) -> Unit = {},
    onCloseCommandPalette: () -> Unit = {},
    onLongPressPaletteEntry: (AgentPaletteEntry) -> Unit = {},
    inputResetToken: Long = 0,
    toolAccess: ToolAccessUiState,
    referenceCandidates: List<MessageReferenceUi> = emptyList(),
    pendingMessageRefs: List<MessageReferenceUi>,
    onAttachReference: (MessageReferenceUi) -> Unit,
    onRemoveReference: (String) -> Unit,
    onRefreshToolAccess: () -> Unit,
    onToggleTool: (ToolToggleItem, Boolean) -> Unit,
    onAttachSkillReference: (skillId: String, name: String) -> Unit = { _, _ -> },
    onAttachMcpReference: (serverId: String, name: String) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberLazyListState()
    // 可 @ 引用的消息：只取有正文的用户／助手消息，序号按消息流位置给。
    // 先截尾部窗口再映射：面板只展示最后 80 条，前面的消息不必裁剪、压空白、截检索串。
    val referenceCandidates = remember(messages) {
        val windowStart = (messages.size - MessageReferenceCandidateLimit).coerceAtLeast(0)
        buildList(minOf(messages.size, MessageReferenceCandidateLimit)) {
            for (index in windowStart until messages.size) {
                val message = messages[index]
                val rawContent = when (message) {
                    is UserMessageUi -> message.content
                    is AgentMessageUi -> message.content
                    else -> null
                } ?: continue
                val content = rawContent.trim()
                if (content.isEmpty()) continue
                add(
                    MessageReferenceUi(
                        messageId = message.id,
                        // 序号是消息流里的全局位置，窗口截断不能改变编号。
                        sequence = index + 1,
                        fromUser = message is UserMessageUi,
                        preview = content.take(MessageReferencePreviewSourceChars)
                            .replace(MessageReferenceWhitespace, " ")
                            .take(MessageReferencePreviewChars),
                        searchText = content.take(MessageReferenceSearchChars),
                    ),
                )
            }
        }
    }
    val keyboard = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current
    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val isKeyboardVisible = imeBottomPx > 0
    val providedBrowserSession = LocalAgentBrowserSession.current
    val fallbackBrowserSession = remember {
        BrowserSessionRegistry.get(BrowserSessionRegistry.MANUAL_SESSION_KEY)
    }
    val browserSession = providedBrowserSession ?: fallbackBrowserSession
    val browserSnapshot by browserSession.snapshots.collectAsState()
    val windowWidthDp = LocalConfiguration.current.screenWidthDp.dp
    val isCompanionSupported = windowWidthDp >= BROWSER_COMPANION_MIN_WIDTH
    var companionDismissed by remember(browserSession) { mutableStateOf(false) }
    var companionHadStreaming by remember(browserSession) { mutableStateOf(isStreaming) }
    var companionActiveInTurn by remember(browserSession) { mutableStateOf(browserSnapshot.isAgentActive) }
    LaunchedEffect(isStreaming) {
        if (isStreaming) {
            companionActiveInTurn = browserSnapshot.isAgentActive || browserSnapshot.needsUserAttention
        }
    }
    LaunchedEffect(browserSnapshot.isAgentActive, browserSnapshot.needsUserAttention) {
        if (browserSnapshot.isAgentActive || browserSnapshot.needsUserAttention) {
            companionActiveInTurn = true
            companionDismissed = false
        }
    }
    LaunchedEffect(
        isCompanionSupported,
        isStreaming,
        browserSnapshot.available,
        browserSnapshot.isUserControlling,
        browserSnapshot.needsUserAttention,
    ) {
        if (!isCompanionSupported || !browserSnapshot.available) return@LaunchedEffect
        if (isStreaming) {
            companionHadStreaming = true
            return@LaunchedEffect
        }
        if (!companionHadStreaming) return@LaunchedEffect
        if (browserSnapshot.isUserControlling || browserSnapshot.needsUserAttention) {
            browserSession.setIdlePaused(false)
            companionHadStreaming = false
            return@LaunchedEffect
        }
        if (companionActiveInTurn) {
            delay(1_100L)
        }
        companionDismissed = true
        companionHadStreaming = false
        companionActiveInTurn = false
        delay(280L)
        browserSession.setIdlePaused(true)
        delay(90_000L)
        browserSession.releaseIdlePageAsync()
    }
    val showCompanionPane = isCompanionSupported &&
        browserSnapshot.available &&
        !companionDismissed &&
        (companionActiveInTurn || browserSnapshot.isAgentActive || browserSnapshot.isUserControlling || browserSnapshot.needsUserAttention)
    val contextUsage = remember(messages, modelPickerState.selectedModel) {
        val usage = latestContextUsage(messages, modelPickerState.selectedModel)
        val last = messages.asReversed()
            .filterIsInstance<io.github.mangi.eta.ui.model.AgentMessageUi>()
            .firstOrNull { message -> message.usage != null }?.usage
        usage.copy(
            // 与 Token 用量面板的「输出速度（TPS）」同一口径：只算真正在吐 token 的那段，
            // 否则输入框一个数、面板另一个数，用户只会当成算错。
            averageTokensPerSecond = last?.generationTokensPerSecond ?: last?.averageTokensPerSecond,
            latestUsage = usage.latestUsage ?: last,
        )
    }

    val visibleMessages = remember(messages, messageEdit?.targetMessageId, messageEdit?.preserveFollowingMessages) {
        AgentConversationRevisionReducer.visibleMessagesForEdit(
            messages = messages,
            targetMessageId = messageEdit?.takeUnless { it.preserveFollowingMessages }?.targetMessageId,
        ).filterNot { message ->
            message is AgentMessageUi && message.content.isBlank()
        }
    }
    val currentBrowserMessageId = remember(
        visibleMessages,
        browserSnapshot.available,
        browserSnapshot.lastAgentRunId,
        browserSnapshot.lastAgentToolCallId,
    ) {
        val runId = browserSnapshot.lastAgentRunId
        val toolCallId = browserSnapshot.lastAgentToolCallId
        if (!browserSnapshot.available || runId == null || toolCallId == null) {
            null
        } else {
            visibleMessages.lastOrNull { message ->
                message is ToolActivityMessageUi &&
                    message.toolName == "browser_use" &&
                    message.id.startsWith("$runId-tool-") &&
                    message.id.endsWith("-$toolCallId")
            }?.id
        }
    }
    var sentFromKeyboard by remember { mutableStateOf(false) }
    var keepBottomAnchored by remember { mutableStateOf(true) }

    LaunchedEffect(isStreaming) {
        if (isStreaming && sentFromKeyboard) {
            keyboard?.hide()
            sentFromKeyboard = false
        }
    }

    LaunchedEffect(isDrawerOpen) {
        if (isDrawerOpen) {
            keyboard?.hide()
        }
    }

    SpeechPlaybackHost {
        SpeechAutoReadAloud(messages = messages, isStreaming = isStreaming)
        Row(modifier = modifier.fillMaxSize()) {
        AgentChatScaffold(
            visibleMessages = visibleMessages,
            draftKey = draftKey,
            hasMessages = visibleMessages.isNotEmpty(),
            proactiveLead = proactiveLead,
            quietDeskDispatches = quietDeskDispatches,
            focusOverview = focusOverview,
            proactiveCallbacks = proactiveCallbacks,
            onOpenModelProviders = onOpenModelProviders,
            scrollState = scrollState,
            input = input,
            modelPickerState = modelPickerState,
            isCompacting = isCompacting,
            contextUsage = contextUsage,
            isStreaming = isStreaming,
            reasoningEffort = reasoningEffort,
            availableReasoningEfforts = availableReasoningEfforts,
            reasoningCapabilities = reasoningCapabilities,
            runMode = runMode,
            planSteps = planSteps,
            goalSteps = goalSteps,
            goalText = goalText,

            goalCriteria = goalCriteria,
            onRunModeChange = onRunModeChange,
            onClearPlan = onClearPlan,
            onClearGoal = onClearGoal,
            pendingImages = pendingImages,
            pendingFileReferences = pendingFileReferences,
            pendingSkillRefs = pendingSkillRefs,
            queuedMessages = queuedMessages,
            inputSyncVersion = inputSyncVersion,
            messageEdit = messageEdit,
            showEmptySuggestions = !isKeyboardVisible,
            keepBottomAnchored = keepBottomAnchored,
            onBottomAnchorChanged = { keepBottomAnchored = it },
            onSubmit = { text ->
                sentFromKeyboard = true
                // 发送即重新锚定底部：用户从历史上方直接发送时，同帧内 isStreaming 与
                // 新消息一起到位，立即回到底部并恢复后续的流式平滑跟底。
                keepBottomAnchored = true
                onSubmit(text)
            },
            onQueueMessage = onQueueMessage,
            onInterruptAndSubmit = { text ->
                sentFromKeyboard = true
                keepBottomAnchored = true
                onInterruptAndSubmit(text)
            },
            onSteerQueuedMessage = { id ->
                keepBottomAnchored = true
                onSteerQueuedMessage(id)
            },
            onRecallQueuedMessage = onRecallQueuedMessage,
            onRemoveQueuedMessage = onRemoveQueuedMessage,
            onReasoningEffortChange = onReasoningEffortChange,
            onCompactContext = onCompactContext,
            canCompactContext = canCompactContext,
            onModelSelected = onModelSelected,
            onTestModel = onTestModel,
            modelTestStates = modelTestStates,
            onShowTestDetail = onShowTestDetail,
            onExpertSelectionChanged = onExpertSelectionChanged,
            expertRefreshToken = expertRefreshToken,
            onStop = onStop,
            isPaused = isPaused,
            onPause = onPause,
            onResume = onResume,
            onAttachImage = onAttachImage,
            onRemoveImage = onRemoveImage,
            onAttachFiles = onAttachFiles,
            onAttachFolder = onAttachFolder,
            onAttachFilePath = onAttachFilePath,
            onRemoveFileReference = onRemoveFileReference,
            onRemoveSkillReference = onRemoveSkillReference,
            onEditMessage = onEditMessage,
            onCancelMessageEdit = onCancelMessageEdit,
            onDeleteMessage = onDeleteMessage,
            onRegenerateMessage = onRegenerateMessage,
            onSelectReplyCandidate = onSelectReplyCandidate,
            onForkMessage = onForkMessage,
            onSuggestionClick = onSuggestionClick,
            onRunTraceClick = onRunTraceClick,
            onOpenBrowser = {
                if (isCompanionSupported && browserSnapshot.available && companionDismissed) {
                    companionDismissed = false
                } else {
                    onOpenBrowser()
                }
            },
            browserSession = browserSession,
            browserSnapshot = browserSnapshot,
            isKeyboardVisible = isKeyboardVisible,
            suppressedByCompanionPane = showCompanionPane,
            onOpenConversation = onOpenConversation,
            currentBrowserMessageId = currentBrowserMessageId,
            searchJump = searchJump,
            onSearchJumpConsumed = onSearchJumpConsumed,
            resumableRun = resumableRun,
            onResumeInterruptedRun = onResumeInterruptedRun,
            onDismissInterruptedRun = onDismissInterruptedRun,
            onOpenNavigator = onOpenNavigator,
            commands = commands,
            commandConfirm = commandConfirm,
            onConfirmCommand = onConfirmCommand,
            onDismissCommandConfirm = onDismissCommandConfirm,
            commandResult = commandResult,
            onDismissCommandResult = onDismissCommandResult,
            commandPalette = commandPalette,
            onPickPaletteEntry = onPickPaletteEntry,
            onCloseCommandPalette = onCloseCommandPalette,
            onLongPressPaletteEntry = onLongPressPaletteEntry,
            inputResetToken = inputResetToken,
            toolAccess = toolAccess,
            referenceCandidates = referenceCandidates,
            pendingMessageRefs = pendingMessageRefs,
            onAttachReference = onAttachReference,
            onRemoveReference = onRemoveReference,
            onRefreshToolAccess = onRefreshToolAccess,
            onToggleTool = onToggleTool,
            onAttachSkillReference = onAttachSkillReference,
            onAttachMcpReference = onAttachMcpReference,
            modifier = Modifier.weight(1f),
        )
        if (isCompanionSupported) {
            val companionWidth = (windowWidthDp * 0.44f).coerceIn(380.dp, 540.dp)
            AnimatedVisibility(
                visible = showCompanionPane,
                enter = fadeIn(tween(180)) + expandHorizontally(
                    animationSpec = spring(dampingRatio = 0.86f, stiffness = 380f),
                    expandFrom = Alignment.End,
                ),
                exit = fadeOut(tween(140)) + shrinkHorizontally(
                    animationSpec = spring(dampingRatio = 0.92f, stiffness = 460f),
                    shrinkTowards = Alignment.End,
                ),
            ) {
                BrowserCompanionPane(
                    session = browserSession,
                    snapshot = browserSnapshot,
                    topInset = 0.dp,
                    onOpenFullBrowser = onOpenBrowser,
                    onDismiss = {
                        browserSession.setInlineUserControl(false)
                        companionDismissed = true
                        if (!isStreaming && !browserSnapshot.isAgentActive) {
                            browserSession.releaseIdlePageAsync()
                        }
                    },
                    modifier = Modifier.width(companionWidth),
                )
            }
        }
        }
        // 测速失败详情挂在页面层：底部输入栏在卡片输入态会收起，挂在它里面会跟着消失。
        ModelTestDetailSheet(
            detail = modelTestDetail,
            onDismiss = onDismissTestDetail,
        )
    }
}

private val BROWSER_COMPANION_MIN_WIDTH = 840.dp

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun AgentChatScaffold(
    draftKey: String? = null,
    visibleMessages: List<AgentChatMessageUi>,
    hasMessages: Boolean,
    proactiveLead: ProactiveConversationLeadUi? = null,
    quietDeskDispatches: List<ProactiveDispatchUi> = emptyList(),
    focusOverview: QuietDeskFocusOverviewUi = QuietDeskFocusOverviewUi(),
    proactiveCallbacks: ProactiveHomeCallbacks = ProactiveHomeCallbacks.Empty,
    /** 未接入模型时的「去接入」入口：一路透传到空状态卡与输入框提示条。 */
    onOpenModelProviders: () -> Unit = {},
    scrollState: LazyListState,
    input: String,
    modelPickerState: AgentModelPickerUiState,
    isCompacting: Boolean,
    contextUsage: AgentContextUsageUi,
    isStreaming: Boolean,
    reasoningEffort: ReasoningEffort,
    availableReasoningEfforts: List<ReasoningEffort>,
    reasoningCapabilities: ModelReasoningCapabilities?,
    /** 会话运行模式：0=普通、1=计划、2=目标。：不给默认值，漏传直接编译失败（曾因漏传静默退化成普通态）。 */
    runMode: Int,
    /** 计划清单：不给默认值——漏传会直接编译失败，而不是静默让面板永远不显示。 */
    planSteps: List<io.github.mangi.eta.ui.model.PlanStepUi>,
    /** 目标模式步骤清单。 */
    /** 目标模式的目标描述：面板标题换语义、正文常驻；空串＝还没设定目标。 */
    goalText: String = "",
    goalSteps: List<io.github.mangi.eta.ui.model.PlanStepUi> = emptyList(),
    /** 目标模式验收条件：逐条「怎么算完成」，可在目标面板里手动编辑。 */
    goalCriteria: List<io.github.mangi.eta.ui.model.PlanStepUi> = emptyList(),
    onPlanModeChange: (Boolean) -> Unit = {},
    onRunModeChange: (Int) -> Unit = {},
    onClearPlan: () -> Unit,
    /** 目标面板叉号：清目标描述与目标步骤；与 [onClearPlan] 分开，两个面板清的是两份数据。 */
    onClearGoal: () -> Unit = {},
    /** 目标编辑弹窗保存：目标描述与验收条件一起回写当前会话。 */
    onGoalEdited: (String, List<String>) -> Unit = { _, _ -> },
    pendingImages: List<PendingImageUi>,
    pendingFileReferences: List<PendingFileReferenceUi>,
    pendingSkillRefs: List<SkillReferenceUi> = emptyList(),
    queuedMessages: List<QueuedMessageUi>,
    inputSyncVersion: Int,
    messageEdit: MessageEditUiState?,
    showEmptySuggestions: Boolean,
    keepBottomAnchored: Boolean,
    onBottomAnchorChanged: (Boolean) -> Unit,
    onSubmit: (String) -> Unit,
    onInterruptAndSubmit: (String) -> Unit,
    onQueueMessage: (String) -> Unit,
    onSteerQueuedMessage: (String) -> Unit,
    onRecallQueuedMessage: (String, String) -> Unit,
    onRemoveQueuedMessage: (String) -> Unit,
    onReasoningEffortChange: (ReasoningEffort) -> Unit,
    onCompactContext: () -> Unit,
    canCompactContext: Boolean,
    onModelSelected: (String) -> Unit,
    onTestModel: (AgentModelOptionUi) -> Unit = {},
    modelTestStates: Map<String, ModelTestState> = emptyMap(),
    onShowTestDetail: (AgentModelOptionUi) -> Unit = {},
    onExpertSelectionChanged: () -> Unit = {},
    /** 外部（专家中心）改过召唤状态时递增，让输入栏图标重读。 */
    expertRefreshToken: Int = 0,
    onStop: () -> Unit,
    isPaused: Boolean = false,
    onPause: () -> Unit = {},
    onResume: () -> Unit = {},
    onAttachImage: (String) -> Unit,
    onRemoveImage: (String) -> Unit,
    onAttachFiles: (List<String>) -> Unit,
    onAttachFolder: (String) -> Unit,
    onAttachFilePath: (String) -> Unit,
    onRemoveFileReference: (String) -> Unit,
    onRemoveSkillReference: (String) -> Unit = {},
    onEditMessage: (String) -> Unit,
    onCancelMessageEdit: () -> Unit,
    onDeleteMessage: (String) -> Unit,
    onRegenerateMessage: (String) -> Unit,
    onSelectReplyCandidate: (String, Int) -> Unit,
    onForkMessage: ((String) -> Unit)? = null,
    onSuggestionClick: (String) -> Unit,
    onRunTraceClick: () -> Unit,
    onOpenBrowser: () -> Unit,
    onOpenConversation: ((String) -> Unit)? = null,
    currentBrowserMessageId: String?,
    searchJump: SearchJumpUiState? = null,
    onSearchJumpConsumed: () -> Unit = {},
    resumableRun: ResumableRunUiState? = null,
    onResumeInterruptedRun: () -> Unit = {},
    onDismissInterruptedRun: () -> Unit = {},
    onOpenNavigator: () -> Unit = {},
    commands: List<AgentCommand> = emptyList(),
    commandConfirm: CommandConfirmUi? = null,
    onConfirmCommand: () -> Unit = {},
    onDismissCommandConfirm: () -> Unit = {},
    /** 命令结果卡：/status、/effort、错误提示，停留到用户关掉。 */
    commandResult: CommandResultUi? = null,
    onDismissCommandResult: () -> Unit = {},
    /** 命令主动展开的面板（/help、/skills、/model）。 */
    commandPalette: CommandPaletteUi? = null,
    onPickPaletteEntry: (AgentPaletteEntry) -> Unit = {},
    onCloseCommandPalette: () -> Unit = {},
    onLongPressPaletteEntry: (AgentPaletteEntry) -> Unit = {},
    inputResetToken: Long = 0,
    toolAccess: ToolAccessUiState,
    referenceCandidates: List<MessageReferenceUi> = emptyList(),
    pendingMessageRefs: List<MessageReferenceUi>,
    onAttachReference: (MessageReferenceUi) -> Unit,
    onRemoveReference: (String) -> Unit,
    onRefreshToolAccess: () -> Unit,
    onToggleTool: (ToolToggleItem, Boolean) -> Unit,
    onAttachSkillReference: (skillId: String, name: String) -> Unit = { _, _ -> },
    onAttachMcpReference: (serverId: String, name: String) -> Unit = { _, _ -> },
    browserSession: AgentBrowserSession? = null,
    browserSnapshot: BrowserSessionSnapshot = BrowserSessionSnapshot(),
    isKeyboardVisible: Boolean = false,
    suppressedByCompanionPane: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val surfaceColor = MiuixTheme.colorScheme.surface
    // 卡内输入态：审批卡展开输入框时收起底部聊天输入框，避免两个输入框同时在场。
    var cardInputActive by remember { mutableStateOf(false) }
    val frostEnabled = hasMessages && LocalBlurEnabled.current && isRuntimeShaderSupported()
    // Backdrop 必须包含不透明底色，否则文字边缘模糊到透明区域时会出现黑边。
    val messageBackdrop = rememberLayerBackdrop(backgroundColor = surfaceColor)

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .then(if (cardInputActive) Modifier.imePadding() else Modifier),
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(
            left = 0.dp,
            top = 0.dp,
            right = 0.dp,
            bottom = 0.dp,
        ),
        bottomBar = {
            val isStreamingReplyText = isStreaming && visibleMessages.lastOrNull() is AgentMessageUi
            if (!cardInputActive) AgentChatBottomBar(
                draftKey = draftKey,
                browserSession = browserSession,
                browserSnapshot = browserSnapshot,
                isStreamingReplyText = isStreamingReplyText,
                isKeyboardVisible = isKeyboardVisible,
                suppressedByCompanionPane = suppressedByCompanionPane,
                onOpenBrowser = onOpenBrowser,
                messageBackdrop = messageBackdrop.takeIf { frostEnabled },
                input = input,
                modelPickerState = modelPickerState,
                onOpenModelProviders = onOpenModelProviders,
                isCompacting = isCompacting,
                contextUsage = contextUsage,
                showContextUsage = hasMessages,
                isStreaming = isStreaming,
                reasoningEffort = reasoningEffort,
                availableReasoningEfforts = availableReasoningEfforts,
                reasoningCapabilities = reasoningCapabilities,
                planSteps = planSteps,
                goalSteps = goalSteps,
                goalText = goalText,

                goalCriteria = goalCriteria,
                runMode = runMode,
                onRunModeChange = onRunModeChange,
                onClearPlan = onClearPlan,
                onClearGoal = onClearGoal,
                pendingImages = pendingImages,
                pendingFileReferences = pendingFileReferences,
            pendingSkillRefs = pendingSkillRefs,
                queuedMessages = queuedMessages,
                inputSyncVersion = inputSyncVersion,
                messageEdit = messageEdit,
                onSubmit = onSubmit,
                onInterruptAndSubmit = onInterruptAndSubmit,
            onQueueMessage = onQueueMessage,
                onSteerQueuedMessage = onSteerQueuedMessage,
                onRecallQueuedMessage = onRecallQueuedMessage,
                onRemoveQueuedMessage = onRemoveQueuedMessage,
                onReasoningEffortChange = onReasoningEffortChange,
                onCompactContext = onCompactContext,
                canCompactContext = canCompactContext,
                onModelSelected = onModelSelected,
                onTestModel = onTestModel,
                modelTestStates = modelTestStates,
                onShowTestDetail = onShowTestDetail,
                onExpertSelectionChanged = onExpertSelectionChanged,
                expertRefreshToken = expertRefreshToken,
                onStop = onStop,
            isPaused = isPaused,
            onPause = onPause,
            onResume = onResume,
                onAttachImage = onAttachImage,
                onRemoveImage = onRemoveImage,
                onAttachFiles = onAttachFiles,
                onAttachFolder = onAttachFolder,
                onAttachFilePath = onAttachFilePath,
                onRemoveFileReference = onRemoveFileReference,
            onRemoveSkillReference = onRemoveSkillReference,
                onCancelMessageEdit = onCancelMessageEdit,
                onOpenNavigator = onOpenNavigator,
                commands = commands,
                commandConfirm = commandConfirm,
                onConfirmCommand = onConfirmCommand,
                onDismissCommandConfirm = onDismissCommandConfirm,
                commandResult = commandResult,
                onDismissCommandResult = onDismissCommandResult,
                commandPalette = commandPalette,
                onPickPaletteEntry = onPickPaletteEntry,
                onCloseCommandPalette = onCloseCommandPalette,
                onLongPressPaletteEntry = onLongPressPaletteEntry,
                inputResetToken = inputResetToken,
                toolAccess = toolAccess,
                referenceCandidates = referenceCandidates,
                pendingMessageRefs = pendingMessageRefs,
                onAttachReference = onAttachReference,
                onRemoveReference = onRemoveReference,
                onRefreshToolAccess = onRefreshToolAccess,
                onToggleTool = onToggleTool,
                onAttachSkillReference = onAttachSkillReference,
                onAttachMcpReference = onAttachMcpReference,
            )
        },
    ) { innerPadding ->
        val bottomPadding = innerPadding.calculateBottomPadding()
        val localDensity = LocalDensity.current
        val exitDriftPx = with(localDensity) { 20.dp.roundToPx() }
        val enterDriftPx = with(localDensity) { 24.dp.roundToPx() }
        val emptyEnterDriftPx = with(localDensity) { 10.dp.roundToPx() }
        // 整体用 Box：消息内容按原样占满。
        // 任务待办面板不再浮在这里，它移到了 bottomBar 里、输入框的正上方
        // （见 AgentChatBottomBar）：浮层会压住消息区，位置也不对。
        Box(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                if (resumableRun != null) {
                    AgentResumableRunBanner(
                        onResume = onResumeInterruptedRun,
                        onDismiss = onDismissInterruptedRun,
                        summary = resumableRun.summary,
                    )
                }
                AnimatedContent(
                    targetState = hasMessages,
                    transitionSpec = {
                        if (targetState) {
                            (fadeIn(
                                animationSpec = tween(durationMillis = 280, delayMillis = 60, easing = EmptyChatContentEnterEasing),
                            ) + slideInVertically(
                                animationSpec = tween(durationMillis = 300, delayMillis = 60, easing = EmptyChatContentEnterEasing),
                                initialOffsetY = { enterDriftPx },
                            )).togetherWith(
                                fadeOut(animationSpec = tween(durationMillis = 220, easing = FastOutLinearInEasing)) +
                                    slideOutVertically(
                                        animationSpec = tween(durationMillis = 240, easing = FastOutLinearInEasing),
                                        targetOffsetY = { -exitDriftPx },
                                    ) + scaleOut(
                                        animationSpec = tween(durationMillis = 240, easing = FastOutLinearInEasing),
                                        targetScale = 0.94f,
                                    ),
                            ).using(SizeTransform(clip = false))
                        } else {
                            (fadeIn(
                                animationSpec = tween(durationMillis = 260, delayMillis = 40, easing = EmptyChatContentEnterEasing),
                            ) + slideInVertically(
                                animationSpec = tween(durationMillis = 280, delayMillis = 40, easing = EmptyChatContentEnterEasing),
                                initialOffsetY = { emptyEnterDriftPx },
                            ) + scaleIn(
                                animationSpec = tween(durationMillis = 280, delayMillis = 40, easing = EmptyChatContentEnterEasing),
                                initialScale = 0.95f,
                            )).togetherWith(
                                fadeOut(animationSpec = tween(durationMillis = 160, easing = FastOutLinearInEasing)),
                            ).using(SizeTransform(clip = false))
                        }
                    },
                    label = "empty_to_chat_transition",
                    modifier = Modifier.fillMaxWidth().weight(1f),
                ) { showingMessages ->
                if (!showingMessages) {
                    EmptyChatState(
                        showSuggestions = showEmptySuggestions,
                        onSuggestionClick = onSuggestionClick,
                        modelReady = modelPickerState.hasUsableModel,
                        onOpenModelProviders = onOpenModelProviders,
                        quietDeskDispatches = quietDeskDispatches,
                        focusOverview = focusOverview,
                        proactiveCallbacks = proactiveCallbacks,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(bottom = bottomPadding),
                    )
                } else {
                    AgentConversationMessages(
                        visibleMessages = visibleMessages,
                        scrollState = scrollState,
                        isStreaming = isStreaming,
                        bottomInset = bottomPadding,
                        conversationKey = draftKey.orEmpty(),
                        proactiveLead = proactiveLead,
                        proactiveCallbacks = proactiveCallbacks,
                        onSubmit = onSubmit,
                        onCardEditingChanged = { cardInputActive = it },
                        cardEditing = cardInputActive,
                        keepBottomAnchored = keepBottomAnchored,
                        onBottomAnchorChanged = onBottomAnchorChanged,
                        onSuggestionClick = onSuggestionClick,
                        onRunTraceClick = onRunTraceClick,
                        onOpenBrowser = onOpenBrowser,
                        onOpenConversation = onOpenConversation,
                        onEditMessage = onEditMessage,
                        onDeleteMessage = onDeleteMessage,
                        onRegenerateMessage = onRegenerateMessage,
                        onSelectReplyCandidate = onSelectReplyCandidate,
                        onEditGeneratedImage = onAttachImage,
                        onForkMessage = onForkMessage,
                        messageActionsEnabled = !isStreaming && messageEdit == null,
                        editTargetMessageId = messageEdit?.targetMessageId,
                        currentBrowserMessageId = currentBrowserMessageId,
                        searchJump = searchJump,
                        onSearchJumpConsumed = onSearchJumpConsumed,
                        modifier = Modifier
                            .fillMaxSize()
                            .then(if (frostEnabled) Modifier.layerBackdrop(messageBackdrop) else Modifier),
                    )
                }
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun AgentConversationMessages(
    visibleMessages: List<AgentChatMessageUi>,
    scrollState: LazyListState,
    isStreaming: Boolean,
    bottomInset: Dp,
    /** 当前会话 key：审批卡按它做归属过滤，新会话不吃上一会话的卡。 */
    conversationKey: String = "",
    proactiveLead: ProactiveConversationLeadUi? = null,
    proactiveCallbacks: ProactiveHomeCallbacks = ProactiveHomeCallbacks.Empty,
    /** 问答卡选完后要把结果当成一条新用户消息提交，才能推动下一轮。 */
    onSubmit: ((String) -> Unit)? = null,
    /** 卡内是否正在输入：宿主据此收起底部输入框。 */
    onCardEditingChanged: ((Boolean) -> Unit)? = null,
    /** 卡内输入态：展开时把卡滚进可视区，别让键盘压着。 */
    cardEditing: Boolean = false,
    keepBottomAnchored: Boolean,
    onBottomAnchorChanged: (Boolean) -> Unit,
    assistantOverlay: Boolean = false,
    onSuggestionClick: (String) -> Unit = {},
    onRunTraceClick: () -> Unit = {},
    onOpenBrowser: () -> Unit = {},
    onOpenConversation: ((String) -> Unit)? = null,
    onEditMessage: (String) -> Unit = {},
    onDeleteMessage: (String) -> Unit = {},
    onRegenerateMessage: (String) -> Unit = {},
    onSelectReplyCandidate: (String, Int) -> Unit = { _, _ -> },
    onEditGeneratedImage: ((String) -> Unit)? = null,
    onForkMessage: ((String) -> Unit)? = null,
    messageActionsEnabled: Boolean = false,
    editTargetMessageId: String? = null,
    currentBrowserMessageId: String? = null,
    searchJump: SearchJumpUiState? = null,
    onSearchJumpConsumed: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    // 上一版条目只作复用比对，不参与组合观察。
    val previousTimelineEntries = remember { arrayOf(emptyList<AgentTimelineEntry>()) }
    val timelineEntries = remember(visibleMessages) {
        visibleMessages.toTimelineEntries(previous = previousTimelineEntries[0])
    }
    SideEffect { previousTimelineEntries[0] = timelineEntries }
    val activeWorkProcessKey = if (isStreaming) {
        (timelineEntries.lastOrNull() as? AgentTimelineEntry.WorkProcess)?.key
    } else {
        null
    }
    // 复制按钮只出现在每轮对话的最终结果上，中间步骤的过渡文本不提供复制入口。
    // 流式进行中当前这一轮尚未收尾，此时的“最后一条正文”只是中间步骤，不标记。
    val finalResultMessageIds = remember(visibleMessages, isStreaming) {
        resolveFinalResultMessageIds(visibleMessages, isStreaming = isStreaming)
    }
    // 流式消息的渲染会话按 id 提升到列表层持有：item 滚出视口被 LazyColumn 销毁后，
    // 滑回时复用同一解析会话与打字机进度，避免整段内容重新解析并重放显现动画。
    val streamingMarkdownStates = remember { StreamingMarkdownStateCache() }
    // 回收边界：条目自身挂载期间由 attachContent 保护；思考行没有条目级记账点，
    // 因此把仍在消息列表里的思考消息一并保留。切会话、编辑/删除、历史裁剪掉的
    // 流式会话在这里被收走，并把终态文档交给有界静态缓存。
    val retainedStreamingStateIds = remember(visibleMessages) {
        buildSet {
            visibleMessages.forEach { message ->
                when (message) {
                    is AgentMessageUi -> if (message.isStreaming) add(message.id)
                    is ThinkingMessageUi -> add(message.id)
                    else -> Unit
                }
            }
        }
    }
    LaunchedEffect(retainedStreamingStateIds) {
        streamingMarkdownStates.discardUnused(retainedStreamingStateIds)
    }
    // 审批卡：AI 被拦下来的一步。挂在列表末尾跟消息一起滚，不另占浮层。
    val pendingApprovals by AgentConfirmGuard.pendings.collectAsState()
    val confirmContext = LocalContext.current
    // 底部目标 = timelineEntries + 本会话待答卡 + 其他会话卡 + 底部 sentinel。
    // 早先只取 timelineEntries.size（不含审批卡 item），滑动到底触发跟随后，
    // 跟随决策会把视图拽回「卡的上一项」，提问卡多选时用户滚到卡底部
    // 找「确认(N 项)」会被弹回选项处，永远点不到确认（2026-11-25 修复）。
    val visibleApprovalCount = pendingApprovals.count {
        !it.expired() && (it.conversationKey.isBlank() || it.conversationKey == conversationKey)
    }
    val elsewhereApprovalCount = pendingApprovals.count {
        !it.expired() && it.conversationKey.isNotBlank() && it.conversationKey != conversationKey
    }
    val proactiveHeaderItemCount = if (!assistantOverlay && proactiveLead != null) 1 else 0
    val bottomItemIndex = timelineEntries.size + visibleApprovalCount + elsewhereApprovalCount + proactiveHeaderItemCount
    val openingProactiveReplyId = remember(visibleMessages, proactiveLead, isStreaming, assistantOverlay) {
        if (assistantOverlay || proactiveLead == null) {
            null
        } else {
            val openingSegment = visibleMessages.takeWhile { it !is UserMessageUi }
            val openingAgentReply = openingSegment.filterIsInstance<AgentMessageUi>().lastOrNull()
            openingAgentReply?.takeIf { !it.isStreaming }?.id
        }
    }
    var showProactiveSheet by remember { mutableStateOf(false) }
    var sheetIncludeOrigin by remember { mutableStateOf(true) }
    var sheetBriefSlug by remember { mutableStateOf<String?>(null) }
    // 进入/切换会话后落到最新一条：从胶囊、通知跳进来时也能直接看到最新回复，
    // 不用再手动点那个"到底部"箭头。只在进入时跳一次，之后用户往上翻历史不会被拽回来。
    var didJumpToLatest by remember { mutableStateOf(false) }
    LaunchedEffect(visibleMessages.isNotEmpty()) {
        if (didJumpToLatest || visibleMessages.isEmpty()) return@LaunchedEffect
        didJumpToLatest = true
        // 等列表把历史条目排好再定位，避免滚到中间位置。
        delay(80)
        onBottomAnchorChanged(true)
        scrollState.scrollToItem(Int.MAX_VALUE)
    }
    // 卡内输入展开：等键盘动画起来再滚，把卡推到可视区。
    LaunchedEffect(cardEditing) {
        if (cardEditing) {
            delay(150)
            onBottomAnchorChanged(true)
            scrollState.animateScrollToItem(Int.MAX_VALUE)
        }
    }
    val isUserDragging by scrollState.interactionSource.collectIsDraggedAsState()
    val isAtBottom by remember(scrollState) {
        derivedStateOf { !scrollState.canScrollForward }
    }
    val densityScale = LocalDensity.current.density
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(
        isUserDragging,
        isAtBottom,
        keepBottomAnchored,
    ) {
        val next = resolveKeepBottomAnchored(
            current = keepBottomAnchored,
            isUserDragging = isUserDragging,
            isAtBottom = isAtBottom,
        )
        if (next != keepBottomAnchored) {
            onBottomAnchorChanged(next)
        }
    }

    val tailMessage = visibleMessages.lastOrNull() as? AgentMessageUi
    val currentTailMessage by rememberUpdatedState(tailMessage)
    // 显现进度属于尾部条目的高频状态；列表作用域只观察离散化后的布尔值。
    val isTailRendering by remember {
        derivedStateOf {
            currentTailMessage?.let { message ->
                streamingMarkdownStates.states[message.id]?.let { state ->
                    state.revealedContent != message.content
                }
            } == true
        }
    }
    var isBottomSettling by remember { mutableStateOf(isStreaming) }

    LaunchedEffect(isStreaming, isTailRendering, keepBottomAnchored, isUserDragging) {
        if (!keepBottomAnchored || isUserDragging) {
            isBottomSettling = false
        } else if (isStreaming || isTailRendering) {
            isBottomSettling = true
        } else if (isBottomSettling) {
            // 显现完成后还会切换稳定排版并插入操作行，等其完成测量再收口跟底。
            withFrameNanos { }
            withFrameNanos { }
            snapshotFlow { !scrollState.canScrollForward }.first { it }
            isBottomSettling = false
        }
    }

    val shouldFollowBottom by rememberUpdatedState(
        resolveBottomFollowEnabled(
            isStreaming = isStreaming,
            keepBottomAnchored = keepBottomAnchored,
            isUserDragging = isUserDragging,
            isBottomSettling = isBottomSettling,
        )
    )
    val currentBottomItemIndex by rememberUpdatedState(bottomItemIndex)
    val bottomFollowDecisions = remember(scrollState) {
        Channel<BottomFollowDecision>(Channel.CONFLATED)
    }

    LaunchedEffect(
        bottomItemIndex,
        keepBottomAnchored,
        isUserDragging,
        isStreaming,
    ) {
        if (shouldRequestInitialBottom(
                isStreaming = isStreaming,
                keepBottomAnchored = keepBottomAnchored,
                isUserDragging = isUserDragging,
            )
        ) {
            scrollState.requestScrollToItem(bottomItemIndex)
        }
    }

    // 搜索命中跳转：先解除底部锚定（否则流式运行中的跟底会把视图拉回尾部），
    // 再滚到命中条目并临时高亮；全程走同一次观察到的条目索引。
    var highlightMessageId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(searchJump?.token) {
        val jump = searchJump ?: return@LaunchedEffect
        val index = timelineEntries.indexOfFirst { entry -> entry.containsMessage(jump.messageId) }
        if (index < 0) {
            onSearchJumpConsumed()
            return@LaunchedEffect
        }
        onBottomAnchorChanged(false)
        scrollState.animateScrollToItem(index)
        onBottomAnchorChanged(false)
        highlightMessageId = jump.messageId
        delay(SEARCH_HIGHLIGHT_DURATION_MS)
        highlightMessageId = null
        onSearchJumpConsumed()
    }

    // 流式输出及渲染收尾期间发布最新的跟底距离。历史消息中的步骤/思考展开同样会改变
    // 列表高度，但那是用户主动查看内容，不能被误判成尾部文字增长。
    LaunchedEffect(scrollState) {
        snapshotFlow {
            val layoutInfo = scrollState.layoutInfo
            val sentinel = layoutInfo.visibleItemsInfo.firstOrNull { item ->
                item.key == ChatBottomSentinelKey
            }
            BottomFollowLayout(
                enabled = shouldFollowBottom,
                bottomItemIndex = currentBottomItemIndex,
                sentinelBottom = sentinel?.let { it.offset + it.size },
                // 输入器高度属于滚动内容的 bottom inset，而不是滚动容器高度。
                // 跟底目标应是 afterContentPadding 之前的正文边界。
                viewportEnd = layoutInfo.viewportEndOffset - layoutInfo.afterContentPadding,
                lastVisibleIndex = layoutInfo.visibleItemsInfo.lastOrNull()?.index,
            )
        }
            .distinctUntilChanged()
            .collect { layout ->
                val decision = resolveBottomFollowDecision(
                    enabled = layout.enabled,
                    bottomItemIndex = layout.bottomItemIndex,
                    sentinelBottom = layout.sentinelBottom,
                    viewportEnd = layout.viewportEnd,
                    lastVisibleIndex = layout.lastVisibleIndex,
                )
                bottomFollowDecisions.trySend(decision)
            }
    }

    // 一个持续存在的帧时钟从当前屏幕位置追向最新目标。新字符继续到达时只更新目标，
    // 不取消并重启动画，因此速度连续；用户开始拖动后，enabled=false 会立即停止跟随。
    LaunchedEffect(scrollState, bottomFollowDecisions) {
        var remainingDistancePx = 0f
        var requestIndex: Int? = null
        var previousFrameNanos = 0L

        fun accept(decision: BottomFollowDecision) {
            remainingDistancePx = decision.scrollByPx.toFloat()
            requestIndex = decision.requestIndex
        }

        while (currentCoroutineContext().isActive) {
            if (remainingDistancePx <= 0f && requestIndex == null) {
                accept(bottomFollowDecisions.receive())
                previousFrameNanos = 0L
            }
            while (true) {
                val latest = bottomFollowDecisions.tryReceive().getOrNull() ?: break
                accept(latest)
            }

            if (!shouldFollowBottom) {
                remainingDistancePx = 0f
                requestIndex = null
                continue
            }

            requestIndex?.let { targetIndex ->
                scrollState.requestScrollToItem(targetIndex)
                requestIndex = null
                remainingDistancePx = 0f
                return@let
            }
            if (remainingDistancePx <= 0f) continue

            val frameNanos = withFrameNanos { it }
            val elapsedSeconds = if (previousFrameNanos == 0L) {
                1f / 60f
            } else {
                ((frameNanos - previousFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
            }
            previousFrameNanos = frameNanos

            while (true) {
                val latest = bottomFollowDecisions.tryReceive().getOrNull() ?: break
                accept(latest)
            }
            if (!shouldFollowBottom || requestIndex != null || remainingDistancePx <= 0f) continue

            val step = smoothBottomFollowStep(
                distancePx = remainingDistancePx,
                elapsedSeconds = elapsedSeconds,
                density = densityScale,
            )
            var consumedStep = 0f
            try {
                scrollState.scroll {
                    scrollBy(step)
                    consumedStep = step
                }
                remainingDistancePx = if (consumedStep > 0f) {
                    (remainingDistancePx - consumedStep).coerceAtLeast(0f)
                } else {
                    0f
                }
            } catch (cancelled: CancellationException) {
                if (!currentCoroutineContext().isActive) throw cancelled
                remainingDistancePx = 0f
            }
        }
    }

    // 滚动层保持整屏，输入器作为后绘制浮层；输入器高度进入列表的
    // afterContentPadding，确保跟到底部时最后一行停在输入器上方。
    Box(modifier = modifier.clipToBounds()) {
        LazyColumn(
            state = scrollState,
            verticalArrangement = Arrangement.Top,
            modifier = Modifier
                .fillMaxSize()
                .scrollEndHaptic()
                .overScrollVertical(),
            contentPadding = PaddingValues(
                top = 16.dp,
                bottom = bottomInset + 16.dp,
            ),
            overscrollEffect = null,
        ) {
            if (!assistantOverlay && proactiveLead != null) {
                item(key = "proactive_origin_marker") {
                    ProactiveOriginMarker(
                        lead = proactiveLead,
                        onClick = {
                            sheetIncludeOrigin = true
                            sheetBriefSlug = proactiveLead.briefSlug
                            showProactiveSheet = true
                        },
                    )
                }
            }
            items(
                items = timelineEntries,
                key = { it.key },
                contentType = { it.contentType() },
            ) { entry ->
                val itemModifier = Modifier.animateItem(
                    fadeInSpec = tween(durationMillis = 180),
                    placementSpec = null,
                    // 历史轮次被编辑、删除或重新生成时必须立即退出；退出动画会让已从
                    // 状态中裁掉的旧消息继续绘制，并与同位置的新流式消息短暂重叠。
                    fadeOutSpec = null,
                )
                val highlightedMessageId = highlightMessageId
                val entryModifier = if (highlightedMessageId != null && entry.containsMessage(highlightedMessageId)) {
                    itemModifier.then(Modifier.searchHitHighlight())
                } else {
                    itemModifier
                }
                when (entry) {
                    is AgentTimelineEntry.Message -> {
                        val message = entry.message
                        Column(modifier = entryModifier) {
                        ChatMessageItem(
                            message = message,
                            assistantOverlay = assistantOverlay,
                            retainedStreamingState = rememberRetainedStreamingState(
                                cache = streamingMarkdownStates,
                                message = message,
                            ),
                            onSuggestionClick = onSuggestionClick,
                            onRunTraceClick = onRunTraceClick,
                            onOpenBrowser = onOpenBrowser,
                            showBrowserShortcut = message is ToolActivityMessageUi &&
                                message.toolName == "browser_use" &&
                                message.id == currentBrowserMessageId,
                            showCopyAction = message !is AgentMessageUi ||
                                message.characterEditable || message.id in finalResultMessageIds,
                            showMessageActions = message.id in finalResultMessageIds ||
                                (message is AgentMessageUi && message.characterEditable),
                            messageActionsEnabled = messageActionsEnabled,
                            isEditing = message.id == editTargetMessageId,
                            onEditMessage = onEditMessage,
                            onDeleteMessage = onDeleteMessage,
                            onRegenerateMessage = onRegenerateMessage,
                            onSelectReplyCandidate = onSelectReplyCandidate,
                            onEditGeneratedImage = if (!assistantOverlay) onEditGeneratedImage else null,
                            onForkMessage = onForkMessage,
                            modifier = Modifier,
                        )
                        if (!assistantOverlay && proactiveLead != null && message.id == openingProactiveReplyId) {
                            ProactiveLeadActionBlock(
                                lead = proactiveLead,
                                callbacks = proactiveCallbacks,
                                onOpenBrief = { slug ->
                                    sheetIncludeOrigin = false
                                    sheetBriefSlug = slug
                                    showProactiveSheet = true
                                },
                            )
                        }
                        }
                    }

                    is AgentTimelineEntry.WorkProcess -> {
                        entry.messages.forEach { message ->
                            if (message is ThinkingMessageUi && message.isStreaming) {
                                streamingMarkdownStates.getOrCreate(message.id)
                            }
                        }
                        AgentWorkProcess(
                            id = entry.key,
                            active = entry.key == activeWorkProcessKey,
                            messages = entry.messages,
                            assistantOverlay = assistantOverlay,
                            onOpenBrowser = onOpenBrowser,
                            currentBrowserMessageId = currentBrowserMessageId,
                            retainedStreamingStates = streamingMarkdownStates.states,
                            modifier = entryModifier,
                        )
                    }
                }
            }
            // 本会话的待答卡：审批卡与提问卡可能同时存在（模型提问时恰好也有一步待批），
            // 两张都要显示，不能用 firstOrNull 让其中一张被另一张挡住。
            pendingApprovals.filter {
                // 过期卡不能再挂出来：点了没反应、也不会自己消失（2026-11-08 审核发现）。
                !it.expired() && (it.conversationKey.isBlank() || it.conversationKey == conversationKey)
            }.forEach { approval ->
                item(key = "approval-card-${approval.token}") {
                    AgentApprovalCard(
                        approval = AgentApprovalUi(
                            token = approval.token,
                            title = approval.title,
                            // 提问不是危险动作，别把「不可撤销」贴到问卷上。
                            riskLabel = if (approval.source == io.github.mangi.eta.agent.display.dashboard.PendingApproval.SOURCE_ASK) "" else approval.riskLabel,
                            fields = approval.fields.map { it.label to it.value },
                            quiet = approval.quiet,
                            repeatCount = approval.repeatCount,
                            body = approval.body,
                            options = approval.options.map {
                                AgentApprovalOptionUi(it.id, it.label, it.description)
                            },
                            allowMultiple = approval.allowMultiple,
                            // 卡上的「跳过」在两种来源下语义不同，UI 必须知道自己是哪一种：
                            // 审批卡改成「拒绝执行」，提问卡保留「跳过」。
                            source = approval.source,
                        ),
                        onChoose = { id ->
                            // 返回非空 = 模型主动提问那条线：那一轮已经结束，
                            // 必须把选择当成新消息提交，否则要么不继续、要么继续的是上一步。
                            val followUp = AgentConfirmGuard.choose(confirmContext, approval.token, id)
                            if (followUp != null) onSubmit?.invoke(followUp)
                        },
                        onChooseMany = { ids ->
                            val followUp = AgentConfirmGuard.chooseMany(confirmContext, approval.token, ids)
                            if (followUp != null) onSubmit?.invoke(followUp)
                        },
                        onChooseFreeform = { text, extraIds ->
                            val followUp = AgentConfirmGuard.chooseFreeform(
                                confirmContext, approval.token, text, extraIds,
                            )
                            if (followUp != null) onSubmit?.invoke(followUp)
                        },
                        onEditingChanged = { onCardEditingChanged?.invoke(it) },
                        onSkip = {
                            val followUp = AgentConfirmGuard.skip(confirmContext, approval.token)
                            if (followUp != null) onSubmit?.invoke(followUp)
                        },
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
            pendingApprovals.filter {
                !it.expired() && it.conversationKey.isNotBlank() && it.conversationKey != conversationKey
            }.forEach { other ->
                item(key = "approval-elsewhere-${other.token}") {
                    // 一行灰字太容易被划过去，改成带底色的卡片：标题 + 问题 + 去处理。
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                            .background(
                                color = MiuixTheme.colorScheme.primary.copy(alpha = 0.10f),
                                shape = RoundedCornerShape(16.dp),
                            )
                            .clickable(enabled = onOpenConversation != null) {
                                onOpenConversation?.invoke(other.conversationKey)
                            }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "另一个会话在等你",
                                style = MiuixTheme.textStyles.body2,
                                fontWeight = FontWeight.Medium,
                                color = MiuixTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "去处理",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Text(
                            text = "「${other.title}」",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }
            item(key = ChatBottomSentinelKey) {
                Spacer(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp),
                )
            }
        }

        if (!assistantOverlay && proactiveLead != null) {
            ProactiveOriginAndBriefSheet(
                show = showProactiveSheet,
                originSummary = if (sheetIncludeOrigin) proactiveLead.originSummary else "",
                briefSlug = sheetBriefSlug,
                loadBrief = proactiveCallbacks.onLoadBrief,
                exportBrief = proactiveCallbacks.onExportBriefToWorkspace,
                onDismiss = { showProactiveSheet = false },
            )
        }

        AnimatedVisibility(
            visible = !keepBottomAnchored && !isAtBottom,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = bottomInset + 12.dp),
            enter = fadeIn(tween(160)) + scaleIn(tween(180), initialScale = 0.82f),
            exit = fadeOut(tween(100)) + scaleOut(tween(120), targetScale = 0.86f),
        ) {
            IconButton(
                // 与输入框同一套浮起层次：消息背景接近按钮底色时仍能一眼认出。
                modifier = Modifier
                    .dropShadow(
                        shape = CircleShape,
                        shadow = Shadow(radius = 8.dp, color = Color.Black, alpha = 0.08f),
                    )
                    .squircleBorder(
                        width = 0.5.dp,
                        color = MiuixTheme.colorScheme.outline.copy(alpha = 0.55f),
                        cornerRadius = IconButtonDefaults.CornerRadius,
                    ),
                onClick = {
                    onBottomAnchorChanged(true)
                    coroutineScope.launch {
                        scrollState.animateScrollToItem(bottomItemIndex)
                    }
                },
                backgroundColor = MiuixTheme.colorScheme.surfaceContainerHigh,
                minWidth = 40.dp,
                minHeight = 40.dp,
            ) {
                Icon(
                    imageVector = Icons.Rounded.ArrowDownward,
                    contentDescription = stringResource(R.string.ui_back_to_bottom_32282e),
                    modifier = Modifier.size(18.dp),
                    tint = MiuixTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

private data class BottomFollowLayout(
    val enabled: Boolean,
    val bottomItemIndex: Int,
    val sentinelBottom: Int?,
    val viewportEnd: Int,
    val lastVisibleIndex: Int?,
)

internal data class BottomFollowDecision(
    val scrollByPx: Int = 0,
    val requestIndex: Int? = null,
)

internal fun resolveBottomFollowDecision(
    enabled: Boolean,
    bottomItemIndex: Int,
    sentinelBottom: Int?,
    viewportEnd: Int,
    lastVisibleIndex: Int?,
): BottomFollowDecision {
    if (!enabled) return BottomFollowDecision()
    val overflow = sentinelBottom?.minus(viewportEnd)
    return when {
        overflow != null && overflow > 0 -> BottomFollowDecision(scrollByPx = overflow)
        sentinelBottom == null &&
            lastVisibleIndex != null &&
            lastVisibleIndex < bottomItemIndex -> BottomFollowDecision(requestIndex = bottomItemIndex)
        else -> BottomFollowDecision()
    }
}

internal fun smoothBottomFollowStep(
    distancePx: Float,
    elapsedSeconds: Float,
    density: Float,
): Float {
    if (distancePx <= 0f || elapsedSeconds <= 0f) return 0f
    if (distancePx <= BOTTOM_FOLLOW_SNAP_DISTANCE_PX) return distancePx

    val frameSeconds = elapsedSeconds.coerceAtMost(BOTTOM_FOLLOW_MAX_FRAME_SECONDS)
    val easedStep = distancePx * (1f - exp(-frameSeconds / BOTTOM_FOLLOW_RESPONSE_SECONDS))
    val speedLimitedStep = BOTTOM_FOLLOW_MAX_SPEED_DP_PER_SECOND * density * frameSeconds
    return min(distancePx, min(easedStep.coerceAtLeast(BOTTOM_FOLLOW_MIN_STEP_PX), speedLimitedStep))
}

/** 该列表条目是否包含指定消息：用于搜索命中定位与高亮。 */
internal fun AgentTimelineEntry.containsMessage(messageId: String): Boolean = when (this) {
    is AgentTimelineEntry.Message -> message.id == messageId
    is AgentTimelineEntry.WorkProcess -> messages.any { message -> message.id == messageId }
}

/** 搜索命中后的临时高亮底色。 */
@Composable
private fun Modifier.searchHitHighlight(): Modifier = background(
    color = MiuixTheme.colorScheme.primary.copy(alpha = 0.15f),
    shape = RoundedCornerShape(16.dp),
)

internal sealed interface AgentTimelineEntry {
    val key: String

    data class Message(
        val message: AgentChatMessageUi,
    ) : AgentTimelineEntry {
        override val key: String = message.id
    }

    data class WorkProcess(
        override val key: String,
        val messages: List<AgentChatMessageUi>,
    ) : AgentTimelineEntry
}

/**
 * 投影层只替换真正变化的消息实例；工作过程分组若成员实例全部未变，就复用上一版条目，
 * 让已结束的分组在正文流式刷新时保持参数同一性并跳过重组。
 */
internal fun List<AgentChatMessageUi>.toTimelineEntries(
    previous: List<AgentTimelineEntry> = emptyList(),
): List<AgentTimelineEntry> = buildList {
    val previousWork = previous.asSequence()
        .filterIsInstance<AgentTimelineEntry.WorkProcess>()
        .associateBy { it.key }
    val workMessages = mutableListOf<AgentChatMessageUi>()

    fun flushWorkProcess() {
        if (workMessages.isEmpty()) return
        // 纯重试记录没有相邻的思考/工具步骤时直接独立渲染，避免出现空壳“已完成分析”标题。
        if (workMessages.all { it is SystemNoticeMessageUi && it.code == SystemNoticeCode.ModelRetry }) {
            workMessages.forEach { add(AgentTimelineEntry.Message(it)) }
            workMessages.clear()
            return
        }
        val key = "work-${workMessages.first().id}"
        val reusable = previousWork[key]?.takeIf { entry ->
            entry.messages.size == workMessages.size &&
                entry.messages.indices.all { index -> entry.messages[index] === workMessages[index] }
        }
        add(reusable ?: AgentTimelineEntry.WorkProcess(key = key, messages = workMessages.toList()))
        workMessages.clear()
    }

    this@toTimelineEntries.forEach { message ->
        if (message.isWorkProcessMessage()) {
            workMessages += message
        } else {
            flushWorkProcess()
            add(AgentTimelineEntry.Message(message))
        }
    }
    flushWorkProcess()
}

private fun AgentTimelineEntry.contentType(): Any = when (this) {
    is AgentTimelineEntry.WorkProcess -> AgentTimelineEntry.WorkProcess::class
    is AgentTimelineEntry.Message -> message::class
}

private fun AgentChatMessageUi.isWorkProcessMessage(): Boolean =
    this is ThinkingMessageUi ||
        this is ToolActivityMessageUi ||
        this is ToolSummaryMessageUi ||
        (this is SystemNoticeMessageUi && code == SystemNoticeCode.ModelRetry)

/**
 * 一轮对话（两条用户消息之间）里最后一条终态结果（Agent 正文，或停止/报错等系统结果提示）
 * 视为最终结果，其余为中间步骤。流式传输期间当前轮次尚未结束，最后一轮不标记，
 * 等传输结束后操作栏才出现；之前已结束轮次的最终结果不受影响。
 */
internal fun resolveFinalResultMessageIds(
    messages: List<AgentChatMessageUi>,
    isStreaming: Boolean = false,
): Set<String> {
    val ids = LinkedHashSet<String>()
    var lastResultMessageId: String? = null
    messages.forEach { message ->
        when (message) {
            is UserMessageUi -> {
                lastResultMessageId?.let(ids::add)
                lastResultMessageId = null
            }
            is AgentMessageUi -> lastResultMessageId = message.id
            is SystemNoticeMessageUi -> if (message.isTurnTerminalNotice()) {
                lastResultMessageId = message.id
            }
            else -> Unit
        }
    }
    if (!isStreaming) {
        lastResultMessageId?.let(ids::add)
    }
    return ids
}

/**
 * 系统提示里只有「本轮就此结束」的那几种算终态结果（停止、报错、中断、空回复），
 * 它们上面要挂复制/重试入口。上下文压缩记录、改写结果提示与本地命令提示都不算，
 * 否则会把操作栏从真正的那条回复上偷走。
 */
private fun SystemNoticeMessageUi.isTurnTerminalNotice(): Boolean =
    code != SystemNoticeCode.ContextCompaction &&
        code != SystemNoticeCode.CommandNote &&
        code != SystemNoticeCode.ModelRetry &&
        !id.startsWith("rewrite-result-")

@Composable
private fun AgentChatBottomBar(
    draftKey: String? = null,
    messageBackdrop: LayerBackdrop?,
    browserSession: AgentBrowserSession? = null,
    browserSnapshot: BrowserSessionSnapshot = BrowserSessionSnapshot(),
    isStreamingReplyText: Boolean = false,
    isKeyboardVisible: Boolean = false,
    suppressedByCompanionPane: Boolean = false,
    onOpenBrowser: () -> Unit = {},
    input: String,
    modelPickerState: AgentModelPickerUiState,
    /** 未接入模型时输入框上方提示条的「去接入」。 */
    onOpenModelProviders: () -> Unit = {},
    isCompacting: Boolean,
    contextUsage: AgentContextUsageUi,
    showContextUsage: Boolean,
    isStreaming: Boolean,
    reasoningEffort: ReasoningEffort,
    availableReasoningEfforts: List<ReasoningEffort>,
    reasoningCapabilities: ModelReasoningCapabilities?,
    /** 会话运行模式：0=普通、1=计划、2=目标。：不给默认值，漏传直接编译失败（曾因漏传静默退化成普通态）。 */
    runMode: Int,
    /** 计划清单：不给默认值——漏传会直接编译失败，而不是静默让面板永远不显示。 */
    planSteps: List<io.github.mangi.eta.ui.model.PlanStepUi>,
    /** 目标模式步骤清单。 */
    /** 目标模式的目标描述：面板标题换语义、正文常驻；空串＝还没设定目标。 */
    goalText: String = "",
    goalSteps: List<io.github.mangi.eta.ui.model.PlanStepUi> = emptyList(),
    /** 目标模式验收条件：逐条「怎么算完成」，可在目标面板里手动编辑。 */
    goalCriteria: List<io.github.mangi.eta.ui.model.PlanStepUi> = emptyList(),
    onPlanModeChange: (Boolean) -> Unit = {},
    onRunModeChange: (Int) -> Unit = {},
    onClearPlan: () -> Unit,
    /** 目标面板叉号：清目标描述与目标步骤；与 [onClearPlan] 分开，两个面板清的是两份数据。 */
    onClearGoal: () -> Unit = {},
    /** 目标编辑弹窗保存：目标描述与验收条件一起回写当前会话。 */
    onGoalEdited: (String, List<String>) -> Unit = { _, _ -> },
    pendingImages: List<PendingImageUi>,
    pendingFileReferences: List<PendingFileReferenceUi>,
    pendingSkillRefs: List<SkillReferenceUi> = emptyList(),
    queuedMessages: List<QueuedMessageUi>,
    inputSyncVersion: Int,
    messageEdit: MessageEditUiState?,
    onSubmit: (String) -> Unit,
    onInterruptAndSubmit: (String) -> Unit,
    onQueueMessage: (String) -> Unit,
    onSteerQueuedMessage: (String) -> Unit,
    onRecallQueuedMessage: (String, String) -> Unit,
    onRemoveQueuedMessage: (String) -> Unit,
    onReasoningEffortChange: (ReasoningEffort) -> Unit,
    onCompactContext: () -> Unit,
    canCompactContext: Boolean,
    onModelSelected: (String) -> Unit,
    onTestModel: (AgentModelOptionUi) -> Unit = {},
    modelTestStates: Map<String, ModelTestState> = emptyMap(),
    onShowTestDetail: (AgentModelOptionUi) -> Unit = {},
    onExpertSelectionChanged: () -> Unit = {},
    /** 外部（专家中心）改过召唤状态时递增，让输入栏图标重读。 */
    expertRefreshToken: Int = 0,
    onStop: () -> Unit,
    isPaused: Boolean = false,
    onPause: () -> Unit = {},
    onResume: () -> Unit = {},
    onAttachImage: (String) -> Unit,
    onRemoveImage: (String) -> Unit,
    onAttachFiles: (List<String>) -> Unit,
    onAttachFolder: (String) -> Unit,
    onAttachFilePath: (String) -> Unit,
    onRemoveFileReference: (String) -> Unit,
    onRemoveSkillReference: (String) -> Unit = {},
    onCancelMessageEdit: () -> Unit,
    onOpenNavigator: () -> Unit = {},
    commands: List<AgentCommand> = emptyList(),
    commandConfirm: CommandConfirmUi? = null,
    onConfirmCommand: () -> Unit = {},
    onDismissCommandConfirm: () -> Unit = {},
    /** 命令结果卡：/status、/effort、错误提示，停留到用户关掉。 */
    commandResult: CommandResultUi? = null,
    onDismissCommandResult: () -> Unit = {},
    /** 命令主动展开的面板（/help、/skills、/model）。 */
    commandPalette: CommandPaletteUi? = null,
    onPickPaletteEntry: (AgentPaletteEntry) -> Unit = {},
    onCloseCommandPalette: () -> Unit = {},
    onLongPressPaletteEntry: (AgentPaletteEntry) -> Unit = {},
    inputResetToken: Long = 0,
    toolAccess: ToolAccessUiState,
    referenceCandidates: List<MessageReferenceUi> = emptyList(),
    pendingMessageRefs: List<MessageReferenceUi>,
    onAttachReference: (MessageReferenceUi) -> Unit,
    onRemoveReference: (String) -> Unit,
    onRefreshToolAccess: () -> Unit,
    onToggleTool: (ToolToggleItem, Boolean) -> Unit,
    onAttachSkillReference: (skillId: String, name: String) -> Unit = { _, _ -> },
    onAttachMcpReference: (serverId: String, name: String) -> Unit = { _, _ -> },
) {
    // 目标编辑弹窗状态放在底部栏：面板与弹窗同源，切会话时随组合一起销毁，
    // 不会把「上一个会话的编辑中草稿」带到新会话。
    var goalEditorVisible by remember(draftKey) { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            // Scaffold bottomBar 槽位以无界高度测量：给整列封顶，
            // 防止子级 fillMaxHeight/weight 拿到 Int.MAX_VALUE 崩溃。
            .heightIn(max = 720.dp)
            .imePadding(),
    ) {
        if (messageBackdrop != null) {
            val blurColors = BlurDefaults.blurColors(
                blendColors = listOf(
                    BlendColorEntry(MiuixTheme.colorScheme.surface.copy(alpha = 0.72f))
                ),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(ChatBottomFrostHeight)
                    // DstIn 让真实磨砂在顶部透明、靠近输入框时逐渐变实，消除硬裁切线。
                    .graphicsLayer {
                        compositingStrategy = CompositingStrategy.Offscreen
                    }
                    .drawWithContent {
                        drawContent()
                        drawRect(
                            brush = Brush.verticalGradient(
                                colors = listOf(Color.Transparent, Color.Black),
                            ),
                            blendMode = BlendMode.DstIn,
                        )
                    }
                    .textureBlur(
                        backdrop = messageBackdrop,
                        shape = RectangleShape,
                        blurRadius = 20f,
                        colors = blurColors,
                    ),
            )
        } else {
            // 空白主页沿用原来的轻微渐隐，不改变主页视觉。
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(16.dp)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Transparent,
                                MiuixTheme.colorScheme.surface,
                            ),
                        )
                    ),
            )
        }
        if (browserSession != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.BottomCenter,
            ) {
                ChatBrowserDockStage(
                    session = browserSession,
                    snapshot = browserSnapshot,
                    isStreaming = isStreaming,
                    isStreamingReplyText = isStreamingReplyText,
                    isKeyboardVisible = isKeyboardVisible,
                    hasInputDeckConflict = queuedMessages.isNotEmpty() ||
                        pendingImages.isNotEmpty() ||
                        pendingFileReferences.isNotEmpty() ||
                        messageEdit != null,
                    suppressedByCompanionPane = suppressedByCompanionPane,
                    glassBackdrop = messageBackdrop,
                    onOpenFullBrowser = onOpenBrowser,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MiuixTheme.colorScheme.surface)
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
        ) {
            LocalProfileSwitchToast(modifier = Modifier.fillMaxWidth())
            AnimatedVisibility(
                visible = commandResult != null,
                enter = fadeIn(tween(140)) + expandVertically(tween(160)),
                exit = fadeOut(tween(100)) + shrinkVertically(tween(140)),
            ) {
                commandResult?.let { result ->
                    AgentCommandResultCard(
                        result = result,
                        onDismiss = onDismissCommandResult,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
            }
            AnimatedVisibility(
                visible = commandConfirm != null,
                enter = fadeIn(tween(140)) + expandVertically(tween(160)),
                exit = fadeOut(tween(100)) + shrinkVertically(tween(140)),
            ) {
                commandConfirm?.let { confirm ->
                    AgentCommandConfirmCard(
                        confirm = confirm,
                        onAccept = onConfirmCommand,
                        onDismiss = onDismissCommandConfirm,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
            }
            ChatNavigatorHandle(onOpen = onOpenNavigator)
            // 任务待办面板：贴在输入框正上方（同一列内、输入栏之上）。
            //
            // 为什么不再浮在会话顶部：浮层会把消息区压掉一大块，标题行常年压在内容上，
            // 展开后更是一片遮挡；而且「计划」这类信息本来就属于输入区的一部分，
            // 停在输入框上方才是它该在的位置（2026-11-20 用户反馈）。
            //
            // 为什么能放回 bottomBar：面板自带高度上限 + 内部滚动，展开态不会把槽位撑爆；
            // 面板里的手势被 nestedScroll 锁在自己身上，不会再带着消息列表一起滚。
            AgentPlanPanel(
                steps = if (runMode == AGENT_RUN_MODE_GOAL) goalSteps else planSteps,
                isRunning = isStreaming,
                expandedKey = draftKey,
                goalMode = runMode == AGENT_RUN_MODE_GOAL,
                goal = goalText,
                criteria = goalCriteria,
                onClear = if (runMode == AGENT_RUN_MODE_GOAL) onClearGoal else onClearPlan,
                onEditGoal = { goalEditorVisible = true },
                modifier = Modifier.padding(bottom = 6.dp),
            )
            if (goalEditorVisible) {
                AgentGoalEditorDialog(
                    initialGoal = goalText,
                    initialCriteria = goalCriteria,
                    onDismiss = { goalEditorVisible = false },
                    onSave = { text, criteria ->
                        goalEditorVisible = false
                        onGoalEdited(text, criteria)
                    },
                )
            }
            AgentChatInputBar(
                input = input,
                draftKey = draftKey,
                modelPickerState = modelPickerState,
                onOpenModelProviders = onOpenModelProviders,
                isCompacting = isCompacting,
                contextUsage = contextUsage,
                showContextUsage = showContextUsage,
                isStreaming = isStreaming,
                reasoningEffort = reasoningEffort,
                availableReasoningEfforts = availableReasoningEfforts,
                reasoningCapabilities = reasoningCapabilities,
                runMode = runMode,
                onRunModeChange = onRunModeChange,
                pendingImages = pendingImages,
                pendingFileReferences = pendingFileReferences,
            pendingSkillRefs = pendingSkillRefs,
                queuedMessages = queuedMessages,
                inputSyncVersion = inputSyncVersion,
                isEditingMessage = messageEdit != null,
                editHasLaterTurns = messageEdit?.hasLaterTurns == true,
                preserveFollowingMessages = messageEdit?.preserveFollowingMessages == true,
                onSubmit = onSubmit,
                onInterruptAndSubmit = onInterruptAndSubmit,
            onQueueMessage = onQueueMessage,
                onSteerQueuedMessage = onSteerQueuedMessage,
                onRecallQueuedMessage = onRecallQueuedMessage,
                onRemoveQueuedMessage = onRemoveQueuedMessage,
                onReasoningEffortChange = onReasoningEffortChange,
                onCompactContext = onCompactContext,
                canCompactContext = canCompactContext,
                onModelSelected = onModelSelected,
                onTestModel = onTestModel,
                modelTestStates = modelTestStates,
                onShowTestDetail = onShowTestDetail,
                onExpertSelectionChanged = onExpertSelectionChanged,
                expertRefreshToken = expertRefreshToken,
                onStop = onStop,
            isPaused = isPaused,
            onPause = onPause,
            onResume = onResume,
                onAttachImage = onAttachImage,
                onRemoveImage = onRemoveImage,
                onAttachFiles = onAttachFiles,
                onAttachFolder = onAttachFolder,
                onAttachFilePath = onAttachFilePath,
                onRemoveFileReference = onRemoveFileReference,
            onRemoveSkillReference = onRemoveSkillReference,
                onCancelMessageEdit = onCancelMessageEdit,
                commands = commands,
                pinnedPalette = commandPalette,
                onPickPaletteEntry = onPickPaletteEntry,
                onClosePalette = onCloseCommandPalette,
                onLongPressPaletteEntry = onLongPressPaletteEntry,
                suppressPalette = commandResult != null,
                inputResetToken = inputResetToken,
                toolAccess = toolAccess,
                referenceCandidates = referenceCandidates,
                pendingMessageRefs = pendingMessageRefs,
                onAttachReference = onAttachReference,
                onRemoveReference = onRemoveReference,
                onRefreshToolAccess = onRefreshToolAccess,
                onToggleTool = onToggleTool,
                onAttachSkillReference = onAttachSkillReference,
                onAttachMcpReference = onAttachMcpReference,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

}

/**
 * 测速详情弹层，对齐 aicode ModelTestDetailBottomSheet：底部弹层、成功与失败同一布局、
 * 无关闭/取消按钮（点外部或返回即收起）。顶栏：模型名 + 状态徽章（200 OK / HTTP xxx · 耗时）+ 复制调试日志。
 */
@Composable
private fun ModelTestDetailSheet(detail: ModelTestDetail?, onDismiss: () -> Unit) {
    var shown by remember { mutableStateOf(detail) }
    // 面板退场动画期间 detail 已为 null，保留最后一次内容避免闪空。
    if (detail != null) shown = detail
    val current = shown ?: return
    val result = current.result
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    OverlayBottomSheet(
        show = detail != null,
        title = stringResource(R.string.model_test_detail_title),
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = current.modelName,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = if (result.success) {
                            ModelTestSuccessColor.copy(alpha = 0.15f)
                        } else {
                            MiuixTheme.colorScheme.error.copy(alpha = 0.15f)
                        },
                    ) {
                        Text(
                            text = if (result.success) {
                                "200 OK · ${result.latencyMs}ms"
                            } else {
                                val status = if (result.responseCode > 0) {
                                    "HTTP ${result.responseCode}"
                                } else {
                                    stringResource(R.string.model_test_failed_short)
                                }
                                "$status · ${result.latencyMs}ms"
                            },
                            style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold),
                            color = if (result.success) ModelTestSuccessColor else MiuixTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                IconButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(modelTestDebugLog(current)))
                        copied = true
                        Toast.makeText(context, context.getString(R.string.copy_copied), Toast.LENGTH_SHORT).show()
                    },
                    minWidth = 36.dp,
                    minHeight = 36.dp,
                ) {
                    Icon(
                        imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                        contentDescription = stringResource(R.string.model_test_copy_debug),
                        modifier = Modifier.size(18.dp),
                        tint = if (copied) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp)
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (result.requestUrl.isNotBlank()) {
                    ModelTestDebugSection(stringResource(R.string.model_test_req_url), result.requestUrl)
                }
                if (result.requestHeaders.isNotEmpty()) {
                    ModelTestDebugSection(
                        stringResource(R.string.model_test_req_headers),
                        result.requestHeaders.entries.joinToString("\n") { "${it.key}: ${it.value}" },
                    )
                }
                if (result.requestBody.isNotBlank()) {
                    ModelTestDebugSection(stringResource(R.string.model_test_req_body), result.requestBody)
                }
                if (result.responseHeaders.isNotEmpty()) {
                    ModelTestDebugSection(
                        stringResource(R.string.model_test_resp_headers),
                        result.responseHeaders.entries.joinToString("\n") { "${it.key}: ${it.value}" },
                    )
                }
                if (result.responseBody.isNotBlank()) {
                    ModelTestDebugSection(stringResource(R.string.model_test_resp_body), result.responseBody)
                }
                if (result.errorDetail.isNotBlank() && result.errorDetail != result.responseBody) {
                    ModelTestDebugSection(
                        stringResource(R.string.model_test_error_detail),
                        result.errorDetail,
                        isError = true,
                    )
                }
            }
        }
    }
}

/** 详情弹层的分节：小标题 + 等宽字体内容块。 */
@Composable
private fun ModelTestDebugSection(
    label: String,
    content: String,
    isError: Boolean = false,
) {
    Column {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Bold),
            color = if (isError) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = content,
            style = MiuixTheme.textStyles.footnote2.copy(
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            ),
            color = if (isError) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurface,
            modifier = Modifier
                .fillMaxWidth()
                .squircleSurface(
                    color = if (isError) {
                        MiuixTheme.colorScheme.error.copy(alpha = 0.12f)
                    } else {
                        MiuixTheme.colorScheme.surfaceVariant
                    },
                    cornerRadius = 8.dp,
                )
                .padding(8.dp),
        )
    }
}

/** 复制到剪贴板的完整调试日志，结构与 aicode buildFullDebugLog 一致。 */
private fun modelTestDebugLog(detail: ModelTestDetail): String {
    val result = detail.result
    return buildString {
        appendLine("=== Model Test Debug Info ===")
        appendLine("Model: ${detail.modelName}")
        appendLine("Success: ${result.success}")
        appendLine("Latency: ${result.latencyMs}ms")
        if (result.responseCode > 0) appendLine("Status Code: ${result.responseCode}")
        if (result.message.isNotBlank()) appendLine("Message: ${result.message}")
        appendLine()
        appendLine("--- Request ---")
        appendLine("URL: ${result.requestUrl}")
        if (result.requestHeaders.isNotEmpty()) {
            appendLine("Headers:")
            result.requestHeaders.forEach { (k, v) -> appendLine("  $k: $v") }
        }
        if (result.requestBody.isNotBlank()) {
            appendLine("Body:")
            appendLine(result.requestBody)
        }
        appendLine()
        appendLine("--- Response ---")
        if (result.responseHeaders.isNotEmpty()) {
            appendLine("Headers:")
            result.responseHeaders.forEach { (k, v) -> appendLine("  $k: $v") }
        }
        if (result.responseBody.isNotBlank()) {
            appendLine("Body:")
            appendLine(result.responseBody)
        }
        if (result.errorDetail.isNotBlank() && result.errorDetail != result.responseBody) {
            appendLine()
            appendLine("--- Error Detail ---")
            appendLine(result.errorDetail)
        }
    }
}

/**
 * 列表层持有的流式会话跟着条目挂载/卸载记账：条目还在组合里就不会被回收，
 * 滚出视口后才交给 [StreamingMarkdownStateCache.discardUnused] 收走，
 * 滑回时静态渲染，不会重放打字机。
 */
@Composable
private fun rememberRetainedStreamingState(
    cache: StreamingMarkdownStateCache,
    message: AgentChatMessageUi,
): StreamingMarkdownState? {
    val agentMessage = message as? AgentMessageUi ?: return null
    if (!agentMessage.isStreaming && !cache.states.containsKey(agentMessage.id)) return null
    val state = cache.getOrCreate(agentMessage.id)
    DisposableEffect(state) {
        state.attachContent()
        onDispose { state.detachContent() }
    }
    return state
}

private val ChatBottomFrostHeight = 24.dp

private const val ChatBottomSentinelKey = "agent-chat-bottom-sentinel"
private const val BOTTOM_FOLLOW_RESPONSE_SECONDS = 0.085f
private const val BOTTOM_FOLLOW_MAX_FRAME_SECONDS = 0.05f
private const val BOTTOM_FOLLOW_MAX_SPEED_DP_PER_SECOND = 720f
private const val BOTTOM_FOLLOW_MIN_STEP_PX = 0.5f
private const val BOTTOM_FOLLOW_SNAP_DISTANCE_PX = 0.75f
/** 搜索命中高亮保持时长。 */
private const val SEARCH_HIGHLIGHT_DURATION_MS = 2400L

/** @ 引用面板只列尾部这么多条消息。 */
private const val MessageReferenceCandidateLimit = 80
/** 预览只压前 200 字的空白，够看出是哪一句。 */
private const val MessageReferencePreviewSourceChars = 200
private const val MessageReferencePreviewChars = 60
/** @ 检索用的正文窗口。 */
private const val MessageReferenceSearchChars = 1_000
/** 空白压缩正则只编译一次，不随每条消息重建。 */
private val MessageReferenceWhitespace = Regex("\\s+")

internal fun resolveKeepBottomAnchored(
    current: Boolean,
    isUserDragging: Boolean,
    isAtBottom: Boolean,
): Boolean = when {
    isUserDragging -> isAtBottom
    isAtBottom -> true
    else -> current
}

internal fun resolveBottomFollowEnabled(
    isStreaming: Boolean,
    keepBottomAnchored: Boolean,
    isUserDragging: Boolean,
    isBottomSettling: Boolean = false,
): Boolean = (isStreaming || isBottomSettling) && keepBottomAnchored && !isUserDragging

internal fun shouldRequestInitialBottom(
    isStreaming: Boolean,
    keepBottomAnchored: Boolean,
    isUserDragging: Boolean,
): Boolean = isStreaming && keepBottomAnchored && !isUserDragging

private val EmptyChatContentEnterEasing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

internal fun resolveHomeGreetingRes(hourOfDay: Int): Int = when (hourOfDay) {
    in 6..8 -> R.string.home_greeting_early_morning
    in 9..11 -> R.string.home_greeting_morning
    in 12..13 -> R.string.home_greeting_noon
    in 14..17 -> R.string.home_greeting_afternoon
    in 18..22 -> R.string.home_greeting_evening
    else -> R.string.home_greeting_late_night
}

@Composable
private fun EmptyChatState(
    showSuggestions: Boolean,
    onSuggestionClick: (String) -> Unit,
    /** 有可用模型才显示建议词；没模型时先解决「发不出去」的问题。 */
    modelReady: Boolean,
    onOpenModelProviders: () -> Unit,
    quietDeskDispatches: List<ProactiveDispatchUi> = emptyList(),
    focusOverview: QuietDeskFocusOverviewUi = QuietDeskFocusOverviewUi(),
    proactiveCallbacks: ProactiveHomeCallbacks = ProactiveHomeCallbacks.Empty,
    modifier: Modifier = Modifier,
) {
    val character = LocalRoleplayChat.current
    val isCharacterConversation = character != null
    var currentHour by remember { mutableIntStateOf(Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            currentHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        }
    }
    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(bottom = 56.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (character != null) {
                CharacterAvatar(
                    name = character.characterName,
                    avatarPath = character.avatarPath,
                    size = 88.dp,
                    shape = CircleShape,
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = character.characterName,
                    style = MiuixTheme.textStyles.title2,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.chat_character_story_start),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            } else if (modelReady) {
                Column(
                    modifier = Modifier.padding(horizontal = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    EtaMascotLogo()
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = stringResource(resolveHomeGreetingRes(currentHour)),
                        style = MiuixTheme.textStyles.title2.copy(
                            fontSize = 21.sp,
                            lineHeight = 28.sp,
                            fontWeight = FontWeight.Medium,
                            letterSpacing = (-0.2).sp,
                        ),
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.88f),
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                Text(
                    text = "先接入一个模型",
                    style = MiuixTheme.textStyles.headline1,
                    color = MiuixTheme.colorScheme.onSurface,
                )
            }

            if (quietDeskDispatches.isNotEmpty()) {
                Spacer(modifier = Modifier.height(18.dp))
                QuietDeskNoteList(
                    dispatches = quietDeskDispatches,
                    compact = false,
                    onOpenDispatch = proactiveCallbacks.onOpenDispatch,
                    onDismissDispatch = proactiveCallbacks.onDismissDispatch,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
            } else if (modelReady) {
                QuietDeskFocusSubtitle(
                    activeCount = focusOverview.activeCount,
                    onClick = {},
                    modifier = Modifier.padding(top = 14.dp),
                )
            }

            Spacer(modifier = Modifier.height(32.dp))

            if (!modelReady) {
                ModelSetupCard(
                    onOpenModelProviders = onOpenModelProviders,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
            }

        }
    }
}

/**
 * 空会话 + 没有可用模型时的引导卡。
 *
 * 为什么不用气泡 tour：配置模型要跨三层页面、还要填 Key，
 * 气泡挡着反而不好操作；这里直接把入口摆在首屏正中间，一步进目录。
 */
@Composable
private fun ModelSetupCard(
    onOpenModelProviders: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // 不用 EtaCard：它的 insideMargin 在这张「标题 + 两行说明 + 按钮」的卡上会让首行
    // 贴到圆角内沿，实测被白色圆角裁掉半行。这里改成自绘容器 + 显式 padding，
    // 内边距由 padding 保证，内容一定落在 surface 之内。
    Column(
        modifier = modifier
            .fillMaxWidth()
            .squircleSurface(color = MiuixTheme.colorScheme.surface, cornerRadius = 20.dp)
            .squircleBorder(
                width = 0.5.dp,
                color = MiuixTheme.colorScheme.outline.copy(alpha = 0.5f),
                cornerRadius = 20.dp,
            )
            .padding(horizontal = 16.dp, vertical = 16.dp),
    ) {
        Text(
            text = "还没有可用的模型",
            style = MiuixTheme.textStyles.body1,
            fontWeight = FontWeight.SemiBold,
            color = MiuixTheme.colorScheme.onSurface,
        )
        Text(
            text = "接入一个供应商和模型就能开始对话。目录里有一批现成配置，填个 Key 就行。",
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(top = 6.dp, bottom = 10.dp),
        )
        EtaTextButton(
            text = "从目录添加",
            onClick = onOpenModelProviders,
        )
    }
}

@Composable
private fun SuggestionCard(
    item: SuggestionItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .squircleSurface(color = MiuixTheme.colorScheme.surface, cornerRadius = 16.dp)
            .squircleBorder(
                width = 0.5.dp,
                color = MiuixTheme.colorScheme.outline.copy(alpha = 0.5f),
                cornerRadius = 16.dp,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 14.dp),
    ) {
        Icon(
            imageVector = item.icon,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MiuixTheme.colorScheme.primary,
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = item.title,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private data class SuggestionItem(
    val title: String,
    val icon: ImageVector,
    val prompt: String,
)

/**
 * 会话框上方的小白条：上滑（或轻点）呼出会话导航。
 *
 * 顶栏已经有历史、新建、模型、⋯ 一排入口，再塞一个只会更挤；
 * 长会话里往回翻的动作天然发生在输入框附近，所以把入口挪到这里。
 */
@Composable
private fun ChatNavigatorHandle(onOpen: () -> Unit) {
    val density = LocalDensity.current
    val triggerPx = with(density) { 16.dp.toPx() }
    var upwardDrag by remember { mutableFloatStateOf(0f) }
    // 外面这层只负责把热区摆到中间，本身不吃手势：只有小白条周围那一小块能滑能点，
    // 否则整行都会变成隐形按钮，误触概率太高。
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .width(44.dp)
                .height(14.dp)
                .clickable(onClick = onOpen)
                .pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onDragStart = { upwardDrag = 0f },
                        onDragCancel = { upwardDrag = 0f },
                        onDragEnd = {
                            // 只认「往上」的位移，往下拖当作误触直接丢弃。
                            if (upwardDrag <= -triggerPx) onOpen()
                            upwardDrag = 0f
                        },
                    ) { _, dragAmount ->
                        upwardDrag = (upwardDrag + dragAmount).coerceAtMost(0f)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .width(40.dp)
                    .height(4.dp)
                    .background(
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.36f),
                        shape = RoundedCornerShape(2.dp),
                    ),
            )
        }
    }
}
