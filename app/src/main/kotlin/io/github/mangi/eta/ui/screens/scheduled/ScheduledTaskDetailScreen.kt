package io.github.mangi.eta.ui.screens.scheduled

import io.github.mangi.eta.ui.components.rememberSymbolVector
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner
import io.github.mangi.eta.agent.scheduler.ScheduledTaskScheduleCalculator
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskRun
import io.github.mangi.eta.data.model.ScheduledTaskRunStatus
import io.github.mangi.eta.data.model.enabledModel
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.MiuixDialogActions
import io.github.mangi.eta.ui.components.MiuixScaffoldPage
import io.github.mangi.eta.ui.components.MiuixTopBarActionButton
import io.github.mangi.eta.ui.navigation.AppRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Edit
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 定时任务详情页。
 *
 * 布局与上游 `mariusarva/Eta`（backup-20261205）的 MIUIX 分支一比一还原：
 * 顶栏「编辑」圆钮、控制卡（排期描述 16sp 半粗 + 下次运行 13sp + 整宽文字按钮 + 排期开关）、
 * `SmallTitle`「任务指令与配置」卡（指令正文 14sp/20sp + 模型元信息 12sp + 能力元信息 12sp）、
 * 可选记事本卡、`SmallTitle`「运行时间线」、每条运行一张 `Card` 包 `BasicComponent`
 * （8dp 圆点作 startAction、时间 12sp 作 endActions），最后整宽红色删除按钮。
 *
 * 与上游的差异只有两处，都是本项目没有对应上游依赖：
 * 1. 上游顶栏用 `MiuixTopBarActionButton`（glass 包），本项目用同规格自绘版本；
 * 2. 上游弹窗用 `GlassDialog`，本项目用全 App 统一的 `EtaWindowDialog` + `MiuixDialogActions`。
 */
@Composable
internal fun ScheduledTaskDetailScreen(
    taskId: String,
    onNavigate: (AppRoute) -> Unit,
    onOpenRun: (ScheduledTaskRun, ScheduledTask, Boolean) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val task by remember(context, taskId) {
        ScheduledTaskRepository.observeTask(taskId, context)
    }.collectAsState(initial = null)
    val runs by remember(context, taskId) {
        ScheduledTaskRepository.observeRuns(taskId, limit = 50, context = context)
    }.collectAsState(initial = emptyList())
    val activeTaskIds by ScheduledTaskRunner.activeTaskIds.collectAsState()
    val providers by ProviderRepository.providersFlow().collectAsState(initial = emptyList())
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showClearMemoConfirm by remember { mutableStateOf(false) }

    val isRunning = taskId in activeTaskIds
    val currentTask = task
    val nowMs = System.currentTimeMillis()

    val customModelId = currentTask?.modelId?.takeIf { it.isNotBlank() }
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
            ScheduledTaskRunner.cancelRunningTask(context, taskId)
            Toast.makeText(
                context,
                resources.getString(R.string.scheduled_toast_stopping),
                Toast.LENGTH_SHORT,
            ).show()
        } else {
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    ScheduledTaskRunner.triggerManualRun(context, taskId)
                }
                when (result) {
                    ScheduledTaskRunner.ManualTriggerResult.Started -> Unit
                    ScheduledTaskRunner.ManualTriggerResult.AlreadyRunning ->
                        Toast.makeText(
                            context,
                            resources.getString(R.string.scheduled_toast_already_running),
                            Toast.LENGTH_SHORT,
                        ).show()
                    ScheduledTaskRunner.ManualTriggerResult.NotFound ->
                        Toast.makeText(
                            context,
                            resources.getString(R.string.scheduled_toast_task_not_found),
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
                    ScheduledTaskRepository.setEnabled(taskId, enabled, context = context)
                }
            }.onFailure {
                Toast.makeText(
                    context,
                    resources.getString(R.string.scheduled_toast_toggle_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    val onConfirmDelete: () -> Unit = {
        showDeleteConfirm = false
        scope.launch {
            ScheduledTaskRunner.cancelRunningTask(context, taskId)
            withContext(Dispatchers.IO) {
                ScheduledTaskRepository.deleteTask(taskId, rescheduleAlarm = true, context = context)
            }
            onBack()
        }
    }

    val onConfirmClearMemo: () -> Unit = {
        showClearMemoConfirm = false
        scope.launch {
            withContext(Dispatchers.IO) {
                ScheduledTaskRepository.updateMemo(taskId, "", context = context)
            }
            Toast.makeText(
                context,
                resources.getString(R.string.scheduled_toast_memo_cleared),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    val title = currentTask?.name?.ifBlank { stringResource(R.string.route_scheduled_task_detail) }
        ?: stringResource(R.string.route_scheduled_task_detail)

    MiuixScaffoldPage(
        title = title,
        onBack = onBack,
        actions = {
            if (currentTask != null) {
                MiuixTopBarActionButton(
                    icon = rememberSymbolVector(MiuixIcons.Symbol.Edit),
                    contentDescription = stringResource(R.string.route_scheduled_task_edit),
                    onClick = { onNavigate(AppRoute.ScheduledTaskEditor(taskId = taskId)) },
                )
            }
        },
    ) {
        if (currentTask == null) {
            item(key = "missing") {
                Text(
                    text = stringResource(R.string.scheduled_detail_missing),
                    fontSize = 14.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(24.dp),
                )
            }
        } else {
            item(key = "hero") {
                TaskControlCard(
                    task = currentTask,
                    isRunning = isRunning,
                    nowMs = nowMs,
                    onRunOrStop = onRunOrStop,
                    onToggleEnabled = onToggleEnabled,
                )
            }
            item(key = "prompt_section") {
                SmallTitle(text = stringResource(R.string.scheduled_detail_section_config))
            }
            item(key = "prompt_card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = currentTask.prompt,
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                            color = MiuixTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(
                                R.string.scheduled_detail_miuix_model_meta,
                                modelDisplay,
                                ScheduledTaskUiFormatting.deliveryBadge(currentTask.deliveryMode),
                                stringResource(
                                    if (currentTask.showRunningNotification) {
                                        R.string.scheduled_progress_badge_show_full
                                    } else {
                                        R.string.scheduled_progress_badge_silent
                                    },
                                ),
                            ),
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        Text(
                            text = stringResource(
                                R.string.scheduled_detail_miuix_capabilities_meta,
                                buildCapabilitiesSummary(currentTask),
                            ),
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
            if (currentTask.memo.isNotBlank()) {
                item(key = "memo_section") {
                    SmallTitle(text = stringResource(R.string.scheduled_detail_memo_title))
                }
                item(key = "memo_card") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = currentTask.memo,
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                maxLines = 8,
                                overflow = TextOverflow.Ellipsis,
                            )
                            TextButton(
                                text = stringResource(R.string.scheduled_action_clear_memo),
                                onClick = { showClearMemoConfirm = true },
                            )
                        }
                    }
                }
            }
            item(key = "history_section") {
                SmallTitle(text = stringResource(R.string.scheduled_detail_section_timeline))
            }
            if (runs.isEmpty()) {
                item(key = "history_empty") {
                    Text(
                        text = stringResource(R.string.scheduled_detail_timeline_empty),
                        fontSize = 13.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                    )
                }
            } else {
                itemsIndexed(items = runs, key = { _, run -> run.id }) { _, run ->
                    val runIsLive = isRunning && run.status == ScheduledTaskRunStatus.RUNNING
                    RunTimelineItem(
                        run = run,
                        isLive = runIsLive,
                        nowMs = nowMs,
                        onOpenConversation = { onOpenRun(run, currentTask, runIsLive) },
                    )
                }
            }
            item(key = "danger_zone") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 16.dp),
                ) {
                    TextButton(
                        text = stringResource(R.string.scheduled_action_delete_task),
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.textButtonColors(
                            textColor = MiuixTheme.colorScheme.error,
                        ),
                        onClick = { showDeleteConfirm = true },
                    )
                }
            }
        }
    }

    if (showDeleteConfirm) {
        EtaWindowDialog(
            show = true,
            title = stringResource(R.string.scheduled_action_delete_task),
            summary = stringResource(
                R.string.scheduled_delete_dialog_message,
                currentTask?.name.orEmpty(),
            ),
            onDismissRequest = { showDeleteConfirm = false },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.action_delete),
                destructive = true,
                onCancel = { showDeleteConfirm = false },
                onConfirm = onConfirmDelete,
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
                onConfirm = onConfirmClearMemo,
            )
        }
    }
}

/**
 * 控制卡，与上游 `MiuixTaskControlCard` 同构：
 * 上方 Column（排期描述 16sp 半粗、下次运行 13sp、间距后整宽文字按钮），
 * 下方 `SwitchPreference`（标题 + 启用态说明）。
 */
@Composable
private fun TaskControlCard(
    task: ScheduledTask,
    isRunning: Boolean,
    nowMs: Long,
    onRunOrStop: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
) {
    val scheduleText = ScheduledTaskScheduleCalculator.describeSchedule(task.schedule)
    val nextText = if (task.enabled && task.nextRunAt != null) {
        stringResource(
            R.string.scheduled_next_run_prefix,
            ScheduledTaskScheduleCalculator.formatNextRunLabel(task.nextRunAt, nowMs),
        )
    } else if (!task.autoDisabledReason.isNullOrBlank()) {
        task.autoDisabledReason.orEmpty()
    } else {
        stringResource(R.string.scheduled_status_currently_paused)
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .padding(top = 8.dp, bottom = 12.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = scheduleText,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = MiuixTheme.colorScheme.onSurface,
            )
            Text(
                text = nextText,
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Spacer(modifier = Modifier.height(4.dp))
            TextButton(
                text = if (isRunning) {
                    stringResource(R.string.scheduled_action_stop)
                } else {
                    stringResource(R.string.scheduled_action_run_now)
                },
                modifier = Modifier.fillMaxWidth(),
                colors = if (isRunning) {
                    ButtonDefaults.textButtonColors(textColor = MiuixTheme.colorScheme.error)
                } else {
                    ButtonDefaults.textButtonColorsPrimary()
                },
                onClick = onRunOrStop,
            )
        }
        SwitchPreference(
            title = stringResource(R.string.scheduled_detail_enable_schedule_title),
            summary = stringResource(
                if (task.enabled) {
                    R.string.scheduled_detail_enable_schedule_on_summary
                } else {
                    R.string.scheduled_detail_enable_schedule_off_summary
                },
            ),
            checked = task.enabled,
            onCheckedChange = onToggleEnabled,
        )
    }
}

/**
 * 单条运行记录，与上游 `MiuixRunTimelineItem` 同构。
 *
 * `Card` 横向 12dp、纵向 4dp；`BasicComponent` 的 `startAction` 是 8dp 状态圆点
 * （右侧再留 10dp），`endActions` 是 12sp 时间；摘要为空时按「实时查看 / 查看对话」兜底。
 */
@Composable
private fun RunTimelineItem(
    run: ScheduledTaskRun,
    isLive: Boolean,
    nowMs: Long,
    onOpenConversation: () -> Unit,
) {
    val canOpen = !run.archiveConversationKey.isNullOrBlank() &&
        (isLive || (run.status != ScheduledTaskRunStatus.RUNNING && run.status != ScheduledTaskRunStatus.SKIPPED))
    val dotColor = ScheduledTaskUiFormatting.statusDotColor(
        status = run.status,
        runningNow = isLive,
        autoDisabled = false,
    )
    val headline = buildString {
        append(ScheduledTaskUiFormatting.statusLabel(run.status, runningNow = isLive))
        append(" · ")
        append(ScheduledTaskUiFormatting.triggerSourceLabel(run.triggerSource))
        val duration = ScheduledTaskUiFormatting.formatDuration(run.durationMs)
        if (duration.isNotEmpty()) append(" · ").append(duration)
    }
    val timeText = ScheduledTaskUiFormatting.formatTimestamp(run.startedAt, nowMs)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        BasicComponent(
            onClick = if (canOpen) onOpenConversation else null,
            title = headline,
            summary = run.summary.ifBlank {
                when {
                    isLive -> stringResource(R.string.scheduled_timeline_tap_live)
                    canOpen -> stringResource(R.string.scheduled_timeline_tap_conversation)
                    else -> ""
                }
            },
            startAction = {
                Box(
                    modifier = Modifier
                        .padding(end = 10.dp)
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
            },
            endActions = {
                Text(
                    text = timeText,
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            },
        )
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
