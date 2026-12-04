package io.github.mangi.eta.ui.screens.scheduled

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.scheduler.ScheduledTaskHealthChecker
import io.github.mangi.eta.agent.scheduler.ScheduledTaskHealthSnapshot
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner
import io.github.mangi.eta.agent.scheduler.ScheduledTaskScheduleCalculator
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskPresets
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.MiuixScaffoldPage
import io.github.mangi.eta.ui.navigation.AppRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 定时任务列表页。
 *
 * 结构对齐本项目其它二级页：后台可靠性自检 → 快速开始（无任务时）→ 任务列表。
 * 每个任务行直接给开关，避免为了暂停一个任务进出详情页两次。
 */
@Composable
internal fun ScheduledTasksScreen(
    onNavigate: (AppRoute) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tasks by remember(context) { ScheduledTaskRepository.observeTasks(context) }
        .collectAsState(initial = emptyList())
    val activeTaskIds by ScheduledTaskRunner.activeTaskIds.collectAsState()
    var health by remember(context) { mutableStateOf(ScheduledTaskHealthChecker.inspect(context)) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    // 精确闹钟、电池白名单、通知权限都可能在系统设置里被改，回前台必须重查一次。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                health = ScheduledTaskHealthChecker.inspect(context)
                nowMs = System.currentTimeMillis()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val onToggleEnabled: (ScheduledTask, Boolean) -> Unit = { task, enabled ->
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    ScheduledTaskRepository.setEnabled(task.id, enabled, context = context)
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
        title = stringResource(R.string.route_scheduled_tasks),
        onBack = onBack,
        actions = {
            Text(
                text = stringResource(R.string.route_scheduled_task_new),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.primary,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable { onNavigate(AppRoute.ScheduledTaskEditor()) }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        },
    ) {
        if (!health.allHealthy) {
            item(key = "health_title") {
                EtaPreferenceGroupTitle(stringResource(R.string.scheduled_health_section_title))
            }
            item(key = "health") {
                EtaPreferenceGroup {
                    HealthRows(health, context)
                }
            }
        }
        if (tasks.isEmpty()) {
            item(key = "presets_title") {
                EtaPreferenceGroupTitle(stringResource(R.string.scheduled_section_quick_start))
            }
            item(key = "presets") {
                EtaPreferenceGroup {
                    ScheduledTaskPresets.all.forEachIndexed { index, preset ->
                        if (index > 0) EtaPreferenceDivider(hasLeading = true)
                        EtaArrowPreference(
                            title = stringResource(preset.titleRes),
                            summary = stringResource(preset.subtitleRes),
                            summaryMaxLines = 2,
                            onClick = { onNavigate(AppRoute.ScheduledTaskEditor(presetId = preset.id)) },
                        )
                    }
                }
            }
            item(key = "empty_hint") {
                Text(
                    text = stringResource(R.string.scheduled_empty_hint),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp),
                )
            }
        } else {
            item(key = "tasks_title") {
                EtaPreferenceGroupTitle(
                    stringResource(
                        R.string.scheduled_section_all_tasks,
                        tasks.count { it.enabled },
                        tasks.size,
                    )
                )
            }
            item(key = "tasks") {
                EtaPreferenceGroup {
                    tasks.forEachIndexed { index, task ->
                        if (index > 0) EtaPreferenceDivider(hasLeading = true)
                        ScheduledTaskRow(
                            task = task,
                            isRunning = task.id in activeTaskIds,
                            nowMs = nowMs,
                            onClick = { onNavigate(AppRoute.ScheduledTaskDetail(task.id)) },
                            onToggle = { checked -> onToggleEnabled(task, checked) },
                        )
                    }
                }
            }
        }
        item(key = "bottom_spacer") { Spacer(Modifier.size(24.dp)) }
    }
}

/** 单个任务行：状态点 + 名称 + 排期摘要 + 开关。 */
@Composable
private fun ScheduledTaskRow(
    task: ScheduledTask,
    isRunning: Boolean,
    nowMs: Long,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val statusText = when {
        isRunning -> stringResource(R.string.scheduled_status_running_background)
        !task.enabled -> stringResource(R.string.scheduled_status_paused)
        task.nextRunAt == null -> stringResource(R.string.scheduled_status_awaiting_first_run)
        else -> stringResource(
            R.string.scheduled_meta_next_run,
            ScheduledTaskScheduleCalculator.formatNextRunLabel(task.nextRunAt, nowMs),
        )
    }
    EtaArrowPreference(
        title = task.name.ifBlank { stringResource(R.string.scheduled_unnamed_task) },
        summary = ScheduledTaskScheduleCalculator.describeSchedule(task.schedule) + " · " + statusText,
        summaryMaxLines = 2,
        startAction = {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(
                        ScheduledTaskUiFormatting.statusDotColor(
                            status = task.lastStatus,
                            runningNow = isRunning,
                            autoDisabled = task.autoDisabledReason != null,
                        )
                    ),
            )
        },
        endActions = {
            Switch(checked = task.enabled, onCheckedChange = onToggle)
        },
        onClick = onClick,
    )
}

/** 三项后台可靠性授权：只显示缺的那几项，避免已正常的项继续占位。 */
@Composable
private fun HealthRows(health: ScheduledTaskHealthSnapshot, context: Context) {
    var shown = false
    if (!health.ignoringBatteryOptimizations) {
        shown = true
        EtaArrowPreference(
            title = stringResource(R.string.scheduled_health_battery_title),
            summary = stringResource(R.string.scheduled_health_battery_summary),
            summaryMaxLines = 3,
            onClick = { context.openScheduledSettings(ScheduledTaskHealthChecker.batteryOptimizationIntent(context)) },
        )
    }
    if (!health.canScheduleExactAlarms) {
        if (shown) EtaPreferenceDivider(hasLeading = true)
        shown = true
        EtaArrowPreference(
            title = stringResource(R.string.scheduled_health_exact_alarm_title),
            summary = stringResource(R.string.scheduled_health_exact_alarm_summary),
            summaryMaxLines = 3,
            onClick = { context.openScheduledSettings(ScheduledTaskHealthChecker.exactAlarmSettingsIntent(context)) },
        )
    }
    if (!health.notificationsEnabled) {
        if (shown) EtaPreferenceDivider(hasLeading = true)
        EtaArrowPreference(
            title = stringResource(R.string.scheduled_health_notification_title),
            summary = stringResource(R.string.scheduled_health_notification_summary),
            summaryMaxLines = 3,
            onClick = { context.openScheduledSettings(ScheduledTaskHealthChecker.notificationSettingsIntent(context)) },
        )
    }
}

/**
 * 部分 ROM 没有对应的系统设置页，直接 startActivity 会抛 ActivityNotFoundException。
 *
 * 统一兜底：主入口失败退回应用详情页，再失败只记日志，绝不把异常抛给界面。
 */
internal fun Context.openScheduledSettings(intent: Intent) {
    runCatching { startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        .onFailure {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(Uri.parse("package:$packageName"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.onFailure { error ->
                AndroidAgentLogger.warn("Scheduled task settings page unavailable: type=${error.safeLogType()}")
            }
        }
}
