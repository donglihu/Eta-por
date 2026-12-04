package io.github.mangi.eta.ui.screens.scheduled

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner
import io.github.mangi.eta.agent.scheduler.ScheduledTaskScheduleCalculator
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskRun
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaSwitchPreference
import io.github.mangi.eta.ui.components.MiuixScaffoldPage
import io.github.mangi.eta.ui.navigation.AppRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 定时任务详情页：控制中心 + 运行时间线。
 *
 * 能在这里做的都是「对单个任务」的动作：开关、立即试跑、停止、编辑、删除。
 * 运行记录只读，点一条即进入它自己的归档会话继续追问。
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
    val nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    val current = task
    if (current == null) {
        // 任务可能刚被别处删掉：给一个明确出口，不要停在空白页。
        MiuixScaffoldPage(title = stringResource(R.string.route_scheduled_task_detail), onBack = onBack) {
            item(key = "missing") {
                Text(
                    text = stringResource(R.string.scheduled_detail_missing),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 32.dp, vertical = 12.dp),
                )
            }
        }
        return
    }

    val isRunning = current.id in activeTaskIds
    fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    MiuixScaffoldPage(
        title = stringResource(R.string.route_scheduled_task_detail),
        onBack = onBack,
        actions = {
            Text(
                text = stringResource(R.string.route_scheduled_task_edit),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .clickable { onNavigate(AppRoute.ScheduledTaskEditor(taskId = current.id)) },
            )
        },
    ) {
        item(key = "overview_title") {
            EtaPreferenceGroupTitle(current.name.ifBlank { stringResource(R.string.scheduled_unnamed_task) })
        }
        item(key = "overview") {
            EtaPreferenceGroup {
                EtaSwitchPreference(
                    title = stringResource(R.string.scheduled_detail_enabled_title),
                    summary = when {
                        isRunning -> stringResource(R.string.scheduled_status_running_background)
                        !current.enabled -> stringResource(R.string.scheduled_status_currently_paused)
                        else -> null
                    },
                    checked = current.enabled,
                    onCheckedChange = { enabled ->
                        scope.launch(Dispatchers.IO) {
                            ScheduledTaskRepository.setEnabled(current.id, enabled, context = context)
                        }
                    },
                )
                EtaPreferenceDivider(hasLeading = true)
                EtaPreference(
                    title = stringResource(R.string.scheduled_detail_schedule_title),
                    summary = ScheduledTaskScheduleCalculator.describeSchedule(current.schedule),
                )
                EtaPreferenceDivider(hasLeading = true)
                EtaPreference(
                    title = stringResource(R.string.scheduled_detail_next_run_title),
                    summary = ScheduledTaskScheduleCalculator.formatNextRunLabel(current.nextRunAt, nowMs),
                )
                EtaPreferenceDivider(hasLeading = true)
                EtaPreference(
                    title = stringResource(R.string.scheduled_detail_delivery_title),
                    summary = ScheduledTaskUiFormatting.deliveryBadge(current.deliveryMode) + " · " +
                        ScheduledTaskUiFormatting.sessionModeLabel(current.sessionMode),
                )
                current.autoDisabledReason?.let { reason ->
                    EtaPreferenceDivider(hasLeading = true)
                    EtaPreference(
                        title = stringResource(R.string.scheduled_detail_auto_disabled_title),
                        summary = reason,
                        summaryMaxLines = 3,
                    )
                }
            }
        }
        item(key = "actions") {
            EtaPreferenceGroup {
                EtaArrowPreference(
                    title = if (isRunning) {
                        stringResource(R.string.scheduled_action_stop)
                    } else {
                        stringResource(R.string.scheduled_action_run_now)
                    },
                    onClick = {
                        if (isRunning) {
                            ScheduledTaskRunner.cancelRunningTask(context, current.id)
                        } else {
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    ScheduledTaskRunner.triggerManualRun(context, current.id)
                                }
                                when (result) {
                                    ScheduledTaskRunner.ManualTriggerResult.Started -> Unit
                                    ScheduledTaskRunner.ManualTriggerResult.AlreadyRunning ->
                                        toast(context.getString(R.string.scheduled_detail_already_running))
                                    ScheduledTaskRunner.ManualTriggerResult.NotFound ->
                                        toast(context.getString(R.string.scheduled_detail_missing))
                                }
                            }
                        }
                    },
                )
                EtaPreferenceDivider(hasLeading = true)
                EtaArrowPreference(
                    title = stringResource(R.string.scheduled_detail_prompt_title),
                    summary = current.prompt,
                    summaryMaxLines = 3,
                    onClick = { onNavigate(AppRoute.ScheduledTaskEditor(taskId = current.id)) },
                )
                if (current.memo.isNotBlank()) {
                    EtaPreferenceDivider(hasLeading = true)
                    EtaPreference(
                        title = stringResource(R.string.scheduled_detail_memo_title),
                        summary = current.memo,
                        summaryMaxLines = 4,
                    )
                }
            }
        }
        item(key = "runs_title") {
            EtaPreferenceGroupTitle(stringResource(R.string.scheduled_detail_runs_title))
        }
        if (runs.isEmpty()) {
            item(key = "runs_empty") {
                Text(
                    text = stringResource(R.string.scheduled_detail_runs_empty),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 32.dp),
                )
            }
        } else {
            item(key = "runs") {
                EtaPreferenceGroup {
                    runs.forEachIndexed { index, run ->
                        if (index > 0) EtaPreferenceDivider(hasLeading = true)
                        ScheduledRunRow(run = run, runningNow = isRunning && index == 0)
                    }
                }
            }
        }
        item(key = "delete") {
            EtaPreferenceGroup {
                EtaArrowPreference(
                    title = stringResource(R.string.scheduled_detail_delete_title),
                    summary = stringResource(R.string.scheduled_detail_delete_summary),
                    summaryMaxLines = 2,
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                ScheduledTaskRepository.deleteTask(current.id, context = context)
                            }
                            onBack()
                        }
                    },
                )
            }
        }
        item(key = "bottom_spacer") { Spacer(Modifier.size(24.dp)) }
    }
}

/** 单条运行记录：状态 · 时间 / 触发方式 · 耗时 · 结论摘要。 */
@Composable
private fun ScheduledRunRow(
    run: ScheduledTaskRun,
    runningNow: Boolean,
) {
    val status = ScheduledTaskUiFormatting.statusLabel(run.status, runningNow)
    val time = ScheduledTaskUiFormatting.formatTimestamp(run.finishedAt ?: run.startedAt)
    val duration = ScheduledTaskUiFormatting.formatDuration(run.durationMs)
    val trigger = ScheduledTaskUiFormatting.triggerSourceLabel(run.triggerSource)
    EtaPreference(
        title = "$status · $time",
        summary = listOfNotNull(trigger, duration.takeIf { it.isNotBlank() }, run.summary.takeIf { it.isNotBlank() })
            .joinToString(" · "),
        summaryMaxLines = 2,
    )
}
