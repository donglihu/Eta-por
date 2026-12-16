package io.github.mangi.eta.ui.components

import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Language
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.browser.BrowserSessionRegistry
import io.github.mangi.eta.agent.browser.BrowserSessionSnapshot
import io.github.mangi.eta.agent.overlay.toolDisplayName
import io.github.mangi.eta.agent.subagent.AgentSubagentToolCatalog
import io.github.mangi.eta.agent.subagent.SubagentActivitySnapshot
import io.github.mangi.eta.agent.subagent.SubagentRunRegistry
import io.github.mangi.eta.agent.terminal.FileActivityPayload
import io.github.mangi.eta.ui.app.ToolRunStopwatch
import io.github.mangi.eta.ui.components.browser.BrowserReceiptStrip
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolActivityStatusUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 工作过程之外单独出现的工具条目（例如旧会话或语音浮层），沿用时间线节点外观。
 */
@Composable
internal fun ToolActivityInline(
    message: ToolActivityMessageUi,
    onOpenBrowser: () -> Unit,
    showBrowserShortcut: Boolean,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    if (compact) {
        ToolActivityRow(message, onOpenBrowser, showBrowserShortcut, modifier)
        return
    }
    Box(modifier = modifier.padding(horizontal = 16.dp, vertical = 2.dp)) {
        WorkTimelineNode(
            icon = iconForTool(message.toolName),
            tone = message.status.nodeTone(),
            isLast = true,
            connectTop = false,
        ) {
            ToolActivityRow(message, onOpenBrowser, showBrowserShortcut)
        }
    }
}

/**
 * 工具的折叠形态是两行：做了什么，以及一行结论。命令、完整结果和浏览器预览只在展开后
 * 组合，长会话中成百上千个工具行保持轻量。
 */
@Composable
internal fun ToolActivityRow(
    message: ToolActivityMessageUi,
    onOpenBrowser: () -> Unit,
    showBrowserShortcut: Boolean,
    modifier: Modifier = Modifier,
    showTitle: Boolean = true,
) {
    val running = message.status == ToolActivityStatusUi.Running
    val elapsedSeconds = rememberRunningSeconds(message)
    if (message.toolName == AgentSubagentToolCatalog.TOOL_NAME) {
        val snapshot = remember(message.command, message.argumentsSummary, message.resultSummary, message.status) {
            SubagentActivitySnapshot.decode(message.command) ?: SubagentActivitySnapshot(
                subagentType = message.argumentsSummary.substringBefore(" · ").ifBlank { "subagent" },
                description = message.argumentsSummary.substringAfter(" · ", message.argumentsSummary),
                status = when (message.status) {
                    ToolActivityStatusUi.Running -> SubagentActivitySnapshot.STATUS_RUNNING
                    ToolActivityStatusUi.Failed -> SubagentActivitySnapshot.STATUS_FAILED
                    else -> SubagentActivitySnapshot.STATUS_COMPLETED
                },
                output = message.resultSummary.orEmpty(),
            )
        }
        // 切走会话时进度事件可能被丢掉：消息里的快照会停在很早的状态，甚至解析失败退化成
        // 只有「完成 · N 次工具调用」的占位。所以这里按 toolCallId 从进程内注册表兜底，
        // 且不受消息状态限制——已结束的子代理同样需要把步骤补回来。
        val toolCallId = remember(message.id) {
            Regex("^.*-tool-\\d+-(.+)$").find(message.id)?.groupValues?.getOrNull(1).orEmpty()
        }
        var liveJson by remember(message.id) { mutableStateOf<String?>(null) }
        LaunchedEffect(message.id, toolCallId, snapshot.subagentId, snapshot.status) {
            if (toolCallId.isBlank() && snapshot.subagentId.isBlank()) {
                liveJson = null
                return@LaunchedEffect
            }
            while (true) {
                val live = if (toolCallId.isNotBlank()) {
                    SubagentRunRegistry.snapshotForToolCall(toolCallId)
                } else {
                    SubagentRunRegistry.latestSnapshot(snapshot.subagentId)
                }
                if (live != null) liveJson = live
                val liveStatus = SubagentActivitySnapshot.decode(liveJson)?.status
                val messageDone = snapshot.status != SubagentActivitySnapshot.STATUS_RUNNING
                if (messageDone && liveStatus != null &&
                    liveStatus != SubagentActivitySnapshot.STATUS_RUNNING
                ) {
                    return@LaunchedEffect
                }
                delay(1000)
            }
        }
        val effective = SubagentActivitySnapshot.decode(liveJson) ?: snapshot
        SubagentActivityRow(
            message = message,
            snapshot = effective,
            elapsedSeconds = elapsedSeconds,
            modifier = modifier,
        )
        return
    }
    var expanded by rememberSaveable(message.id) { mutableStateOf(false) }
    var showFileSheet by rememberSaveable(message.id) { mutableStateOf(false) }
    // 只有「当前浏览器」条目订阅实时会话快照，避免每个工具行都跟随快照重组。
    val providedBrowserSession = LocalAgentBrowserSession.current
    val fallbackBrowserSession = remember {
        BrowserSessionRegistry.get(BrowserSessionRegistry.MANUAL_SESSION_KEY)
    }
    val browserSession = providedBrowserSession ?: fallbackBrowserSession
    val browserSnapshot = if (showBrowserShortcut) {
        browserSession.snapshots.collectAsState().value
    } else {
        null
    }
    val failed = message.status == ToolActivityStatusUi.Failed
    val outcome = remember(message.status, message.resultSummary) { message.outcomeLine() }
    val browserLine = browserSnapshot?.let { snapshot ->
        when {
            snapshot.isLoading -> stringResource(R.string.tool_browser_loading, snapshot.progress)
            snapshot.host.isNotBlank() && snapshot.title.isNotBlank() -> "${snapshot.host} · ${snapshot.title}"
            snapshot.host.isNotBlank() -> snapshot.host
            else -> null
        }
    }
    val filePayload = remember(message.command) { FileActivityPayload.decode(message.command) }
    val isEncodedFilePayload = remember(message.command) { FileActivityPayload.isEncoded(message.command) }
    val filePresentation = filePayload?.let { payload ->
        rememberFileActivityRowPresentation(
            payload = payload,
            argumentsSummary = message.argumentsSummary,
            outcome = outcome,
            running = running,
            failed = failed,
        )
    }
    val isTerminal = message.isTerminalTool()
    val terminalFirstCmd = remember(isTerminal, message.command) {
        if (isTerminal) extractTerminalFirstCommand(message.command) else null
    }
    val terminalExitCode = remember(isTerminal, failed, message.resultSummary) {
        if (isTerminal && failed) extractTerminalExitCode(message.resultSummary) else null
    }
    val title = when {
        filePresentation != null -> filePresentation.title
        terminalFirstCmd != null -> {
            val baseLabel = toolDisplayName(message.toolName)
            if (message.argumentsSummary.contains("Linux", ignoreCase = true)) {
                "$baseLabel (Linux) · $terminalFirstCmd"
            } else {
                "$baseLabel · $terminalFirstCmd"
            }
        }
        else -> message.argumentsSummary.ifBlank { toolDisplayName(message.toolName) }
    }
    val subtitle = when {
        browserLine != null -> browserLine
        filePresentation != null -> filePresentation.subtitle
        terminalExitCode != null -> terminalFailureDetailLine(message.resultSummary)
        else -> outcome
    }
    val trailingBadge: ToolRowBadgeUi? = when {
        filePresentation != null -> filePresentation.badge
        terminalExitCode != null -> ToolRowBadgeUi.ErrorPill(
            stringResource(R.string.terminal_exit_code_badge, terminalExitCode),
        )
        else -> null
    }
    // 结果只有一行且已作为结论显示时，展开不会带来新信息，不提供展开入口。
    val resultDetail = message.resultSummary?.trim()?.takeIf { it.isNotEmpty() && it != outcome }
    val hasDetail = when {
        filePayload != null -> filePayload.hasExpandableBody ||
            (failed && (!outcome.isNullOrBlank() || resultDetail != null)) ||
            showBrowserShortcut
        else -> (!message.command.isNullOrBlank() && !isEncodedFilePayload) ||
            resultDetail != null ||
            showBrowserShortcut
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = WorkRowHeight)
                .clip(RoundedCornerShape(10.dp))
                .then(if (hasDetail) Modifier.clickable { expanded = !expanded } else Modifier)
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                if (showTitle) {
                    ShimmerText(
                        text = title,
                        active = running,
                        style = MiuixTheme.textStyles.body2,
                        color = if (running) {
                            MiuixTheme.colorScheme.onSurface
                        } else {
                            MiuixTheme.colorScheme.onSurfaceVariantSummary
                        },
                    )
                }
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = if (isTerminal && browserLine == null) {
                            MiuixTheme.textStyles.footnote2.copy(fontFamily = FontFamily.Monospace)
                        } else {
                            MiuixTheme.textStyles.footnote2
                        },
                        color = if (failed) {
                            StatusError
                        } else {
                            MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.75f)
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = if (showTitle) 1.dp else 0.dp),
                    )
                }
            }
            if (trailingBadge != null) {
                ToolRowTrailingBadge(
                    badge = trailingBadge,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            if (elapsedSeconds != null && elapsedSeconds >= RUNNING_TIMER_THRESHOLD_SECONDS) {
                Text(
                    text = stringResource(R.string.tool_elapsed_seconds, elapsedSeconds),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.75f),
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            if (hasDetail) {
                ExpandChevron(
                    expanded = expanded,
                    contentDescription = stringResource(
                        if (expanded) R.string.tool_details_collapse else R.string.tool_details_expand,
                    ),
                    modifier = Modifier.padding(start = 6.dp, end = 8.dp),
                )
            }
        }

        AnimatedVisibility(visible = expanded) {
            if (filePayload != null) {
                FileActivityInlineCard(
                    payload = filePayload,
                    failed = failed,
                    failureSummary = resultDetail ?: outcome,
                    onOpenFull = { showFileSheet = true },
                    modifier = Modifier.padding(top = 2.dp, bottom = 8.dp, end = 4.dp),
                )
            } else {
                ToolActivityDetail(
                    message = message,
                    browserSnapshot = browserSnapshot,
                    showBrowserShortcut = showBrowserShortcut,
                    onOpenBrowser = onOpenBrowser,
                )
            }
        }
    }

    if (filePayload != null && filePresentation != null) {
        FileActivitySheet(
            show = showFileSheet,
            payload = filePayload,
            title = filePresentation.sheetTitle,
            onDismiss = { showFileSheet = false },
        )
    }
}

/**
 * 连续调用同一工具的分组：标题汇总次数，展开后每次调用只占一行，失败的调用仍可单独展开。
 */
@Composable
internal fun ToolGroupRow(
    group: AgentWorkStep.ToolGroup,
    onOpenBrowser: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by rememberSaveable(group.key) { mutableStateOf(false) }
    val running = group.running
    val latest = group.calls.last()
    val title = toolDisplayName(group.toolName) + " · " +
        pluralStringResource(R.plurals.tool_group_calls, group.calls.size, group.calls.size)
    val groupFileNames = remember(group.calls) {
        group.calls.mapNotNull { call ->
            FileActivityPayload.decode(call.command)?.let { p ->
                p.fileName.ifBlank { p.query.takeIf { it.isNotBlank() } }
            }
        }.distinct()
    }
    val subtitle = when {
        running -> FileActivityPayload.decode(latest.command)?.oneLineSummary()?.takeIf(String::isNotBlank)
            ?: (if (latest.isTerminalTool()) extractTerminalFirstCommand(latest.command) else null)
            ?: latest.argumentsSummary.takeIf(String::isNotBlank)
        group.failedCount > 0 -> pluralStringResource(
            R.plurals.work_summary_failed,
            group.failedCount,
            group.failedCount,
        )
        groupFileNames.isNotEmpty() -> {
            val sep = stringResource(R.string.trace_list_separator)
            val head = groupFileNames.take(3).joinToString(sep)
            if (groupFileNames.size > 3) "$head…" else head
        }
        else -> null
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = WorkRowHeight)
                .clip(RoundedCornerShape(10.dp))
                .clickable { expanded = !expanded }
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                ShimmerText(
                    text = title,
                    active = running,
                    style = MiuixTheme.textStyles.body2,
                    color = if (running) {
                        MiuixTheme.colorScheme.onSurface
                    } else {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                    },
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MiuixTheme.textStyles.footnote2,
                        color = if (!running && group.failedCount > 0) {
                            StatusError
                        } else {
                            MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.75f)
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 1.dp),
                    )
                }
            }
            ExpandChevron(
                expanded = expanded,
                contentDescription = stringResource(
                    if (expanded) R.string.tool_details_collapse else R.string.tool_details_expand,
                ),
                modifier = Modifier.padding(start = 6.dp, end = 8.dp),
            )
        }
        AnimatedVisibility(visible = expanded) {
            Column(modifier = Modifier.padding(bottom = 4.dp)) {
                group.calls.forEach { call ->
                    Row(verticalAlignment = Alignment.Top) {
                        Box(
                            modifier = Modifier
                                .padding(top = 13.dp, end = 8.dp)
                                .size(5.dp)
                                .clip(CircleShape)
                                .background(call.status.dotColor()),
                        )
                        ToolActivityRow(
                            message = call,
                            onOpenBrowser = onOpenBrowser,
                            showBrowserShortcut = false,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolActivityDetail(
    message: ToolActivityMessageUi,
    browserSnapshot: BrowserSessionSnapshot?,
    showBrowserShortcut: Boolean,
    onOpenBrowser: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp, bottom = 8.dp, end = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!message.command.isNullOrBlank() && !FileActivityPayload.isEncoded(message.command)) {
            ToolCommandBlock(command = message.command, context = message.argumentsSummary)
        }
        val result = message.resultSummary?.takeIf(String::isNotBlank)
        if (result != null) {
            SelectionContainer {
                Text(
                    text = result,
                    style = if (message.isTerminalTool()) {
                        MiuixTheme.textStyles.footnote2.copy(fontFamily = FontFamily.Monospace)
                    } else {
                        MiuixTheme.textStyles.footnote2
                    },
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = MAX_RESULT_LINES,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .squircleSurface(
                            color = MiuixTheme.colorScheme.surfaceContainer,
                            cornerRadius = 10.dp,
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                )
            }
        }
        if (showBrowserShortcut) {
            val providedBrowserSession = LocalAgentBrowserSession.current
            val fallbackBrowserSession = remember {
                BrowserSessionRegistry.get(BrowserSessionRegistry.MANUAL_SESSION_KEY)
            }
            val browserSession = providedBrowserSession ?: fallbackBrowserSession
            val receipts = browserSession.receipts.collectAsState().value
            if (receipts.isNotEmpty()) {
                BrowserReceiptStrip(
                    receipts = receipts,
                    onOpenBrowser = onOpenBrowser,
                )
            } else {
                browserSnapshot?.takeIf { it.available }?.let { snapshot ->
                    BrowserPagePreview(snapshot = snapshot)
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(
                    text = stringResource(R.string.ui_open_current_browser_58358e),
                    onClick = onOpenBrowser,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    minHeight = 36.dp,
                    textStyle = MiuixTheme.textStyles.body2,
                )
            }
        }
    }
}

/**
 * 运行计时只在工具执行中组合，每秒仅使这一小段文字重组。
 *
 * 起点按「工具调用」而非「Composable」保存：进程内已有起点直接沿用，否则用消息落库的
 * 起点（需过进程纪元判据）换算出单调起点，两者都没有才补记一次「现在」。
 * 先前用 rememberSaveable(id) 现场取起点，切会话时组合销毁、记录丢失，正在执行的
 * 工具会从 3 秒重新计时，看起来像「两百多秒跳回几秒」。
 *
 * 已用秒数取单调钟差值：旧实现拿墙钟做差，系统校时/NTP 会让秒数跳变或长时间卡在 0，
 * `coerceAtLeast(0)` 只能兜住负数，兜不住「卡住不动」。
 */
@Composable
private fun rememberRunningSeconds(message: ToolActivityMessageUi): Int? {
    if (message.status != ToolActivityStatusUi.Running) return null
    val id = message.id
    // 组合期只注册一次（幂等）；返回值是单调钟起点，仅用作 effect key。
    val startedAtElapsed = remember(id, message.startedAtMillis) {
        ToolRunStopwatch.resolveElapsedStart(id, message.startedAtMillis)
    }
    var seconds by remember(id) { mutableIntStateOf(0) }
    LaunchedEffect(id, startedAtElapsed) {
        while (true) {
            // 映射被清掉时退回组合期解析出的单调起点，同一时钟域，不会负也不会跳大。
            val elapsedMillis = ToolRunStopwatch.elapsedSince(id)
                ?: (SystemClock.elapsedRealtime() - startedAtElapsed)
            seconds = (elapsedMillis / 1_000L).toInt().coerceAtLeast(0)
            delay(1_000)
        }
    }
    return seconds
}

internal fun ToolActivityMessageUi.isTerminalTool(): Boolean =
    toolName in setOf("terminal", "terminal_job", "terminal_daemon", "run_command")

@Composable
private fun ToolActivityStatusUi.dotColor() = when (this) {
    ToolActivityStatusUi.Running -> StatusRunning
    ToolActivityStatusUi.Success -> MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.45f)
    ToolActivityStatusUi.Failed -> StatusError
    ToolActivityStatusUi.Unknown -> MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.45f)
}

private const val RUNNING_TIMER_THRESHOLD_SECONDS = 3
private const val MAX_RESULT_LINES = 12

/**
 * 浏览器工具的实时页面预览：迷你地址条 + 当前视口截图。
 *
 * 截图只在页面加载中或内容稳定后的低频节拍刷新；组合销毁即停止，
 * 不做后台轮询。截图不可用时退化为图标占位。
 */
@Composable
private fun BrowserPagePreview(
    snapshot: BrowserSessionSnapshot,
    modifier: Modifier = Modifier,
) {
    val providedBrowserSession = LocalAgentBrowserSession.current
    val fallbackBrowserSession = remember {
        BrowserSessionRegistry.get(BrowserSessionRegistry.MANUAL_SESSION_KEY)
    }
    val browserSession = providedBrowserSession ?: fallbackBrowserSession
    var preview by remember(snapshot.url) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(snapshot.url, snapshot.isLoading) {
        while (true) {
            val image = withContext(Dispatchers.IO) {
                browserSession.capturePreview()?.let { decodeDataUrlBitmap(it.dataUrl) }
            }
            if (image != null) preview = image
            delay(if (snapshot.isLoading) 1_200L else 4_000L)
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .squircleSurface(
                color = MiuixTheme.colorScheme.surfaceContainer,
                cornerRadius = 10.dp,
            ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(if (snapshot.isLoading) StatusRunning else StatusSuccess),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = snapshot.host.ifBlank { snapshot.displayUrl },
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val image = preview
        if (image != null) {
            Image(
                bitmap = image,
                contentDescription = stringResource(R.string.tool_browser_preview),
                modifier = Modifier.fillMaxWidth(),
                contentScale = ContentScale.FillWidth,
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Language,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MiuixTheme.colorScheme.outline,
                )
            }
        }
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            if (snapshot.title.isNotBlank()) {
                Text(
                    text = snapshot.title,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (snapshot.displayUrl.isNotBlank()) {
                Text(
                    text = snapshot.displayUrl,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.8f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ToolCommandBlock(
    command: String,
    context: String,
    modifier: Modifier = Modifier,
) {
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    var copied by remember(command) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            kotlinx.coroutines.delay(1_400)
            copied = false
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .squircleSurface(
                color = MiuixTheme.colorScheme.surface,
                cornerRadius = 10.dp,
            )
            .squircleBorder(
                width = 0.5.dp,
                color = MiuixTheme.colorScheme.outline.copy(alpha = 0.5f),
                cornerRadius = 10.dp,
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = context.ifBlank { stringResource(R.string.shell_command) },
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = {
                    @Suppress("DEPRECATION")
                    clipboardManager.setText(AnnotatedString(command))
                    copied = true
                },
                minWidth = 32.dp,
                minHeight = 32.dp,
            ) {
                Icon(
                    imageVector = if (copied) Icons.Rounded.Check
                        else Icons.Rounded.ContentCopy,
                    contentDescription = stringResource(
                        if (copied) R.string.copy_copied else R.string.copy_command,
                    ),
                    modifier = Modifier.size(14.dp),
                    tint = if (copied) {
                        MiuixTheme.colorScheme.primary
                    } else {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.8f)
                    },
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .height(0.5.dp)
                .background(MiuixTheme.colorScheme.outline.copy(alpha = 0.45f)),
        )
        SelectionContainer {
            // 展开后的完整命令按容器宽度自动换行（对齐 aicode 卡片）；横向滚动只会把
            // 超宽部分藏到视口外。收起态的单行截断由上方 subtitle(maxLines=1) 负责，互不影响。
            Text(
                text = command,
                style = MiuixTheme.textStyles.footnote2.copy(fontFamily = FontFamily.Monospace),
                color = MiuixTheme.colorScheme.onSurface,
                softWrap = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            )
        }
    }
}
