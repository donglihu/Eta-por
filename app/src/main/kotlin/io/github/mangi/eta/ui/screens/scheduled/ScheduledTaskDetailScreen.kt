package io.github.mangi.eta.ui.screens.scheduled

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskRun
import io.github.mangi.eta.data.model.enabledModel
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import io.github.mangi.eta.ui.components.EtaCard
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.MiuixDialogActions
import io.github.mangi.eta.ui.components.MiuixScaffoldPage
import io.github.mangi.eta.ui.navigation.AppRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 定时任务详情页。
 *
 * 布局按上游一比一还原：紧凑顶栏（圆形返回 + 任务名 + 圆形编辑）、
 * 控制卡（暂停态 / 大号蓝色「立即试跑」/ 启用定时排期开关）、
 * 「任务指令与配置」分组、「运行时间线」分组，最后是红色删除按钮。
 */
@Composable
internal fun ScheduledTaskDetailScreen(
    taskId: String,
    onNavigate: (AppRoute) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val taskFlow = remember(taskId) { ScheduledTaskRepository.observeTask(taskId, context) }
    val task by taskFlow.collectAsState(initial = null)
    val runs by remember(taskId) {
        ScheduledTaskRepository.observeRuns(taskId, limit = 20, context = context)
    }.collectAsState(initial = emptyList())
    val activeTaskIds by ScheduledTaskRunner.activeTaskIds.collectAsState()
    val providers by ProviderRepository.providersFlow().collectAsState(initial = emptyList())
    val nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showClearMemoConfirm by remember { mutableStateOf(false) }

    val current = task
    if (current == null) {
        // 任务可能刚被别处删掉：给一个明确出口，不要停在空白页。
        MiuixScaffoldPage(
            title = stringResource(R.string.route_scheduled_task_detail),
            onBack = onBack,
            compactTitle = true,
            navigationIcon = {
                ScheduledCircleIconButton(
                    icon = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.action_back),
                    onClick = onBack,
                )
            },
        ) {
            item(key = "missing") {
                Text(
                    text = stringResource(R.string.scheduled_detail_missing),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                )
            }
        }
        return
    }

    val isRunning = current.id in activeTaskIds
    val displayName = current.name.ifBlank { stringResource(R.string.scheduled_unnamed_task) }

    val customModelId = current.modelId?.takeIf { it.isNotBlank() }
    val resolvedModel = remember(providers, customModelId) {
        customModelId?.let { providers.enabledModel(it) }
    }
    val modelDisplay = when {
        customModelId == null -> stringResource(R.string.scheduled_model_follow_default)
        resolvedModel != null -> "${resolvedModel.provider.name} / ${resolvedModel.model.displayName}"
        else -> stringResource(R.string.scheduled_model_unavailable_fallback)
    }

    val onRunOrStop: () -> Unit = {
        if (isRunning) {
            ScheduledTaskRunner.cancelRunningTask(context, current.id)
            Toast.makeText(
                context,
                context.getString(R.string.scheduled_toast_stopping),
                Toast.LENGTH_SHORT,
            ).show()
        } else {
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    ScheduledTaskRunner.triggerManualRun(context, current.id)
                }
                when (result) {
                    ScheduledTaskRunner.ManualTriggerResult.Started -> Unit
                    ScheduledTaskRunner.ManualTriggerResult.AlreadyRunning ->
                        Toast.makeText(
                            context,
                            context.getString(R.string.scheduled_toast_already_running),
                            Toast.LENGTH_SHORT,
                        ).show()
                    ScheduledTaskRunner.ManualTriggerResult.NotFound ->
                        Toast.makeText(
                            context,
                            context.getString(R.string.scheduled_toast_task_not_found),
                            Toast.LENGTH_SHORT,
                        ).show()
                }
            }
        }
    }

    val onToggleEnabled: (Boolean) -> Unit = { enabled ->
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    ScheduledTaskRepository.setEnabled(current.id, enabled, context = context)
                }
            }.onFailure {
                Toast.makeText(
                    context,
                    context.getString(R.string.scheduled_toast_toggle_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    MiuixScaffoldPage(
        title = displayName,
        onBack = onBack,
        compactTitle = true,
        navigationIcon = {
            ScheduledCircleIconButton(
                icon = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = stringResource(R.string.action_back),
                onClick = onBack,
            )
        },
        actions = {
            ScheduledCircleIconButton(
                icon = Icons.Rounded.Edit,
                contentDescription = stringResource(R.string.route_scheduled_task_edit),
                onClick = { onNavigate(AppRoute.ScheduledTaskEditor(taskId = current.id)) },
            )
        },
    ) {
        item(key = "control") {
            TaskControlCard(
                task = current,
                isRunning = isRunning,
                nowMs = nowMs,
                onRunOrStop = onRunOrStop,
                onToggleEnabled = onToggleEnabled,
            )
        }
        item(key = "config_title") {
            ScheduledSectionTitle(stringResource(R.string.scheduled_detail_section_config))
        }
        item(key = "config") {
            TaskConfigCard(task = current, modelDisplay = modelDisplay)
        }
        // 记事本默认是空的（上游截图里也没有这一块），只有任务真的写过游标才出现，
        // 这样既保持界面与上游一致，又不把「供下次运行对比」的能力藏掉。
        if (current.memo.isNotBlank()) {
            item(key = "memo_title") {
                ScheduledSectionTitle(stringResource(R.string.scheduled_detail_memo_title))
            }
            item(key = "memo") {
                MemoCard(
                    memo = current.memo,
                    onClear = { showClearMemoConfirm = true },
                )
            }
        }
        item(key = "timeline_title") {
            ScheduledCaptionTitle(stringResource(R.string.scheduled_detail_section_timeline))
        }
        if (runs.isEmpty()) {
            item(key = "timeline_empty") {
                Text(
                    text = stringResource(R.string.scheduled_detail_timeline_empty),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(
                        start = ScheduledTaskVisuals.PageSidePadding + 8.dp,
                        end = ScheduledTaskVisuals.PageSidePadding + 8.dp,
                    ),
                )
            }
        } else {
            items(
                count = runs.size,
                key = { index -> runs[index].id },
            ) { index ->
                val run = runs[index]
                ScheduledRunCard(
                    run = run,
                    runningNow = isRunning && index == 0,
                    nowMs = nowMs,
                )
            }
        }
        item(key = "delete") {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = ScheduledTaskVisuals.PageSidePadding,
                        end = ScheduledTaskVisuals.PageSidePadding,
                        top = 8.dp,
                        bottom = 8.dp,
                    ),
            ) {
                EtaTextButton(
                    text = stringResource(R.string.scheduled_action_delete_task),
                    onClick = { showDeleteConfirm = true },
                    modifier = Modifier.fillMaxWidth(),
                    minHeight = 48.dp,
                    colors = ButtonDefaults.textButtonColors(
                        textColor = MiuixTheme.colorScheme.error,
                    ),
                )
            }
        }
    }

    if (showDeleteConfirm) {
        EtaWindowDialog(
            show = true,
            title = stringResource(R.string.scheduled_action_delete_task),
            summary = stringResource(R.string.scheduled_delete_dialog_message, displayName),
            onDismissRequest = { showDeleteConfirm = false },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.action_delete),
                destructive = true,
                onCancel = { showDeleteConfirm = false },
                onConfirm = {
                    showDeleteConfirm = false
                    scope.launch {
                        ScheduledTaskRunner.cancelRunningTask(context, current.id)
                        withContext(Dispatchers.IO) {
                            ScheduledTaskRepository.deleteTask(current.id, context = context)
                        }
                        onBack()
                    }
                },
            )
        }
    }

    if (showClearMemoConfirm) {
        EtaWindowDialog(
            show = true,
            title = stringResource(R.string.scheduled_clear_memo_dialog_title),
            summary = stringResource(R.string.scheduled_clear_memo_dialog_message),
            onDismissRequest = { showClearMemoConfirm = false },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.scheduled_action_clear),
                destructive = true,
                onCancel = { showClearMemoConfirm = false },
                onConfirm = {
                    showClearMemoConfirm = false
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            ScheduledTaskRepository.updateMemo(current.id, "", context = context)
                        }
                        Toast.makeText(
                            context,
                            context.getString(R.string.scheduled_toast_memo_cleared),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
            )
        }
    }
}

/**
 * 任务小记事本卡：给模型下次运行对比用的游标，默认不出现，写了才显示。
 *
 * 与上游截图保持一致的排版（纯文本 + 底部一个次要按钮），
 * 但只在 memo 非空时插入，所以正常任务页与上游视觉完全一致。
 */
@Composable
private fun MemoCard(
    memo: String,
    onClear: () -> Unit,
) {
    EtaCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = ScheduledTaskVisuals.PageSidePadding,
                end = ScheduledTaskVisuals.PageSidePadding,
                bottom = ScheduledTaskVisuals.CardSpacing,
            ),
        insideMargin = PaddingValues(0.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = ScheduledTaskVisuals.CardInsidePadding,
                    vertical = 14.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = memo,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                maxLines = 8,
                overflow = TextOverflow.Ellipsis,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            EtaTextButton(
                text = stringResource(R.string.scheduled_action_clear_memo),
                onClick = onClear,
            )
        }
    }
}

/**
 * 控制卡：状态行 + 立即试跑 + 启用排期开关。
 *
 * 上游截图里「当前已暂停」在卡片内部、蓝色主按钮正上方，分割线以下才是排期开关行，
 * 所以这里保持「上组（状态 + 按钮） / 分割线 / 下组（开关）」的三段结构。
 */
@Composable
private fun TaskControlCard(
    task: ScheduledTask,
    isRunning: Boolean,
    nowMs: Long,
    onRunOrStop: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
) {
    EtaCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = ScheduledTaskVisuals.PageSidePadding,
                end = ScheduledTaskVisuals.PageSidePadding,
                bottom = ScheduledTaskVisuals.CardSpacing,
            ),
        insideMargin = PaddingValues(0.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ScheduledTaskVisuals.CardInsidePadding)
                    .padding(top = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = ScheduledTaskUiFormatting.controlStatusLine(task, isRunning, nowMs),
                    fontSize = 14.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                EtaTextButton(
                    text = if (isRunning) {
                        stringResource(R.string.scheduled_action_stop)
                    } else {
                        stringResource(R.string.scheduled_action_run_now)
                    },
                    onClick = onRunOrStop,
                    modifier = Modifier.fillMaxWidth(),
                    minHeight = ScheduledTaskVisuals.RunButtonHeight,
                    cornerRadius = ScheduledTaskVisuals.RunButtonCornerRadius,
                    colors = if (isRunning) {
                        ButtonDefaults.textButtonColors(textColor = MiuixTheme.colorScheme.error)
                    } else {
                        ButtonDefaults.textButtonColorsPrimary()
                    },
                )
            }
            ScheduledCardDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = ScheduledTaskVisuals.CardInsidePadding,
                        end = 12.dp,
                        top = 12.dp,
                        bottom = 12.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.scheduled_detail_enable_schedule_title),
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(
                            if (task.enabled) {
                                R.string.scheduled_detail_enable_schedule_on_summary
                            } else {
                                R.string.scheduled_detail_enable_schedule_off_summary
                            },
                        ),
                        fontSize = 15.sp,
                        lineHeight = 20.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(checked = task.enabled, onCheckedChange = onToggleEnabled)
            }
        }
    }
}

/**
 * 任务指令与配置卡：指令正文、执行模型、通知与会话、能力范围四段。
 *
 * 前三段是「左标题 + 右灰值」，最后一段的值是长串能力列表，改成标题在上、值在下，
 * 与上游截图里能力范围占满两行的排版一致。
 */
@Composable
private fun TaskConfigCard(
    task: ScheduledTask,
    modelDisplay: String,
) {
    val notifySession = listOf(
        ScheduledTaskUiFormatting.deliveryBadge(task.deliveryMode),
        ScheduledTaskUiFormatting.progressBadge(task.showRunningNotification),
        ScheduledTaskUiFormatting.sessionBadge(task.sessionMode),
    ).joinToString(" · ")

    EtaCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = ScheduledTaskVisuals.PageSidePadding,
                end = ScheduledTaskVisuals.PageSidePadding,
                bottom = ScheduledTaskVisuals.CardSpacing,
            ),
        insideMargin = PaddingValues(0.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = task.prompt,
                fontSize = 16.sp,
                lineHeight = 24.sp,
                color = MiuixTheme.colorScheme.onSurface,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = ScheduledTaskVisuals.CardInsidePadding,
                        vertical = 16.dp,
                    ),
            )
            ScheduledCardDivider()
            ScheduledValueRow(
                title = stringResource(R.string.scheduled_field_model),
                value = modelDisplay,
            )
            ScheduledCardDivider()
            ScheduledValueRow(
                title = stringResource(R.string.scheduled_detail_field_notify_session),
                value = notifySession,
                valueMaxLines = 2,
            )
            ScheduledCardDivider()
            ScheduledStackedValueRow(
                title = stringResource(R.string.scheduled_detail_field_capabilities),
                value = buildCapabilitiesSummary(task),
            )
        }
    }
}

/**
 * 单条运行记录卡：两行结构，与上游截图一致。
 *
 * 第一行 状态点 + 「已跳过 · 定时触发 · <1 秒」，时间右对齐在同一行；
 * 第二行 结论摘要「错过触发时间超过补跑窗口，已跳过」。
 * 上游实测第一行 ink 高 10.7dp（约 17sp），摘要行更小更灰。
 */
@Composable
private fun ScheduledRunCard(
    run: ScheduledTaskRun,
    runningNow: Boolean,
    nowMs: Long,
) {
    val dotColor = ScheduledTaskUiFormatting.statusDotColor(
        status = run.status,
        runningNow = runningNow,
        autoDisabled = false,
    )
    val headline = buildString {
        append(ScheduledTaskUiFormatting.statusLabel(run.status, runningNow))
        append(" · ")
        append(ScheduledTaskUiFormatting.triggerSourceLabel(run.triggerSource))
        val duration = ScheduledTaskUiFormatting.formatDuration(run.durationMs)
        if (duration.isNotEmpty()) append(" · ").append(duration)
    }
    val timeText = ScheduledTaskUiFormatting.formatTimestamp(
        run.finishedAt ?: run.startedAt,
        nowMs,
    )
    val summary = run.summary.trim().ifBlank {
        if (runningNow) stringResource(R.string.scheduled_timeline_tap_live) else ""
    }

    EtaCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = ScheduledTaskVisuals.PageSidePadding,
                end = ScheduledTaskVisuals.PageSidePadding,
                bottom = ScheduledTaskVisuals.CardSpacing,
            ),
        insideMargin = PaddingValues(0.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = ScheduledTaskVisuals.CardInsidePadding,
                    vertical = 14.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(ScheduledTaskVisuals.StatusDotSize)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = headline,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (timeText.isNotEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = timeText,
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                    )
                }
            }
            if (summary.isNotEmpty()) {
                Text(
                    text = summary,
                    fontSize = 15.sp,
                    lineHeight = 20.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}

/** 能力范围文案：只列开启的项，全关时给「仅纯对话推理」。 */
@Composable
private fun buildCapabilitiesSummary(task: ScheduledTask): String {
    val caps = task.capabilities
    val list = buildList {
        if (caps.browserTools) add(stringResource(R.string.scheduled_cap_short_browser))
        if (caps.deviceReadTools) add(stringResource(R.string.scheduled_cap_device_read_title))
        if (caps.deviceActionTools) add(stringResource(R.string.scheduled_cap_device_action_title))
        if (caps.terminalTools) add(stringResource(R.string.scheduled_cap_short_terminal))
        if (caps.mcpTools) add("MCP")
        if (caps.guiTools) add(stringResource(R.string.scheduled_cap_short_gui))
    }
    return if (list.isEmpty()) {
        stringResource(R.string.scheduled_cap_none)
    } else {
        list.joinToString(" · ")
    }
}
