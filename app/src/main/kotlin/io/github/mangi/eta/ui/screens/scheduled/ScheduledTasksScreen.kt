package io.github.mangi.eta.ui.screens.scheduled

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.scheduler.ScheduledTaskHealthChecker
import io.github.mangi.eta.agent.scheduler.ScheduledTaskHealthSnapshot
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskPresets
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaCard
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.MiuixScaffoldPage
import io.github.mangi.eta.ui.navigation.AppRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType

/**
 * 定时任务列表页。
 *
 * 布局按上游一比一还原：圆形返回 + 圆形加号、折叠大标题「定时任务」、
 * 一行灰色计数副标题，然后是每个任务一张独立卡片（名称 / 排期与交付 / 状态三段 + 右侧开关）。
 * 后台可靠性自检仍然保留，但只在有缺项时出现，并且排在任务列表之后，
 * 避免健康提示把任务卡挤出首屏。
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
    val scheduledMoments by remember(context) {
        ScheduledTaskRepository.observeLatestScheduledMoments(context)
    }.collectAsState(initial = emptyMap())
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
        navigationIcon = {
            ScheduledCircleIconButton(
                icon = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = stringResource(R.string.action_back),
                onClick = onBack,
            )
        },
        actions = {
            ScheduledCircleIconButton(
                icon = Icons.Rounded.Add,
                contentDescription = stringResource(R.string.route_scheduled_task_new),
                onClick = { onNavigate(AppRoute.ScheduledTaskEditor()) },
            )
        },
    ) {
        if (tasks.isEmpty()) {
            item(key = "presets_title") { ScheduledSectionTitle(stringResource(R.string.scheduled_section_quick_start)) }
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
                    modifier = Modifier.padding(
                        start = ScheduledTaskVisuals.PageSidePadding + 8.dp,
                        end = ScheduledTaskVisuals.PageSidePadding + 8.dp,
                        bottom = 8.dp,
                    ),
                )
            }
        } else {
            item(key = "tasks_count") {
                Text(
                    text = stringResource(
                        R.string.scheduled_section_all_tasks,
                        tasks.count { it.enabled },
                        tasks.size,
                    ),
                    fontSize = 15.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(
                        start = ScheduledTaskVisuals.PageSidePadding,
                        end = ScheduledTaskVisuals.PageSidePadding,
                        bottom = 10.dp,
                    ),
                )
            }
            items(
                count = tasks.size,
                key = { index -> tasks[index].id },
            ) { index ->
                val task = tasks[index]
                ScheduledTaskCard(
                    task = task,
                    isRunning = task.id in activeTaskIds,
                    scheduledForAt = scheduledMoments[task.id],
                    nowMs = nowMs,
                    onClick = { onNavigate(AppRoute.ScheduledTaskDetail(task.id)) },
                    onToggle = { checked -> onToggleEnabled(task, checked) },
                )
            }
        }
        if (!health.allHealthy) {
            item(key = "health_title") {
                // LazyColumn 的 item 不会自动竖向排列，标题前的留白必须自己套一层 Column。
                Column {
                    Spacer(Modifier.height(ScheduledTaskVisuals.CardSpacing))
                    ScheduledSectionTitle(stringResource(R.string.scheduled_health_section_title))
                }
            }
            item(key = "health") {
                EtaPreferenceGroup {
                    HealthRows(health, context)
                }
            }
        }
    }
}

/**
 * 单个任务卡：名称、排期与交付、状态三段纵向排列，右侧固定开关。
 *
 * 开关与整张卡是两个独立点击目标：点卡进详情，点开关只切启用状态，
 * 所以开关用 clearAndSetSemantics 之外的默认语义，不并进卡的 clickable。
 */
@Composable
private fun ScheduledTaskCard(
    task: ScheduledTask,
    isRunning: Boolean,
    scheduledForAt: Long?,
    nowMs: Long,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val scheduleLine = ScheduledTaskUiFormatting.scheduleMomentLine(task, nowMs, scheduledForAt)
    val statusLine = ScheduledTaskUiFormatting.statusMomentLine(task, isRunning, nowMs)
    val dotColor = ScheduledTaskUiFormatting.statusDotColor(
        status = task.lastStatus,
        runningNow = isRunning,
        autoDisabled = !task.autoDisabledReason.isNullOrBlank(),
    )

    EtaCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = ScheduledTaskVisuals.PageSidePadding,
                end = ScheduledTaskVisuals.PageSidePadding,
                bottom = ScheduledTaskVisuals.CardSpacing,
            ),
        insideMargin = PaddingValues(0.dp),
        pressFeedbackType = PressFeedbackType.Sink,
        showIndication = true,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = ScheduledTaskVisuals.CardInsidePadding,
                    end = 12.dp,
                    top = 16.dp,
                    bottom = 16.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = task.name.ifBlank { stringResource(R.string.scheduled_unnamed_task) },
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Medium,
                    // 上游两张卡都是停用态、文字统一降为次要灰；启用态仍用主文字色保持层次。
                    color = if (task.enabled) {
                        MiuixTheme.colorScheme.onSurface
                    } else {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = scheduleLine,
                    fontSize = 15.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(ScheduledTaskVisuals.StatusDotSize)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = statusLine,
                        fontSize = 15.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = task.enabled, onCheckedChange = onToggle)
        }
    }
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
