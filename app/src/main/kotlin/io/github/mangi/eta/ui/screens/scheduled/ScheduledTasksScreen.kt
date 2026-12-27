package io.github.mangi.eta.ui.screens.scheduled

import io.github.mangi.eta.ui.components.rememberSymbolVector
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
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
import io.github.mangi.eta.agent.scheduler.ScheduledTaskScheduleCalculator
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskPresets
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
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
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Add
import top.yukonga.miuix.kmp.overlay.OverlayBottomSheet
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 定时任务列表页。
 *
 * 布局与上游 `mariusarva/Eta`（backup-20261205）一比一还原：
 * 顶栏玻璃圆钮「+」、`SmallTitle` 分组标题、每个任务一张 `Card` 包 `BasicComponent`
 * （标题 / 排期与交付摘要 / 底部 7dp 圆点 + 12sp 状态行 + 右侧开关），
 * 卡片外边距 12dp 横向、5dp 纵向。
 *
 * 与上游的差异只有一处：上游用的是 Miuix 玻璃拟态组件（`MiuixTopBarActionButton`、
 * `GlassBottomSheet`），本项目 Miuix 版本没有 glass 包，改用同位置的自绘圆钮与
 * `OverlayBottomSheet`，尺寸、间距与层级保持一致。
 */
@Composable
internal fun ScheduledTasksScreen(
    onNavigate: (AppRoute) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val tasks by remember(context) { ScheduledTaskRepository.observeTasks(context) }
        .collectAsState(initial = emptyList())
    val activeTaskIds by ScheduledTaskRunner.activeTaskIds.collectAsState()
    var health by remember(context) { mutableStateOf(ScheduledTaskHealthChecker.inspect(context)) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // 每次点「+」都先弹快速任务选择；已有任务时也一样，不再只在空列表里出现。
    var showPresetPicker by remember { mutableStateOf(false) }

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
                    resources.getString(R.string.scheduled_toast_toggle_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    val onFixHealth: () -> Unit = { openPrimaryHealthFix(context, health) }
    val title = stringResource(R.string.route_scheduled_tasks)
    val createLabel = stringResource(R.string.route_scheduled_task_new)

    MiuixScaffoldPage(
        title = title,
        onBack = onBack,
        actions = {
            MiuixTopBarActionButton(
                icon = rememberSymbolVector(MiuixIcons.Symbol.Add),
                contentDescription = createLabel,
                onClick = { showPresetPicker = true },
            )
        },
    ) {
        if (!health.allHealthy) {
            item(key = "health_banner") {
                HealthBannerCard(health = health, onFix = onFixHealth)
            }
        }
        if (tasks.isEmpty()) {
            item(key = "empty_intro") {
                SmallTitle(text = stringResource(R.string.scheduled_section_quick_start))
            }
            item(key = "empty_hint") {
                Text(
                    text = stringResource(R.string.scheduled_empty_hint),
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                )
            }
            item(key = "presets_card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    ScheduledTaskPresets.all.forEach { preset ->
                        ArrowPreference(
                            title = stringResource(preset.titleRes),
                            summary = "${ScheduledTaskScheduleCalculator.describeSchedule(preset.schedule)} · ${
                                stringResource(preset.subtitleRes)
                            }",
                            onClick = { onNavigate(AppRoute.ScheduledTaskEditor(presetId = preset.id)) },
                        )
                    }
                }
            }
        } else {
            item(key = "tasks_header") {
                val enabledCount = tasks.count { it.enabled }
                SmallTitle(
                    text = stringResource(
                        R.string.scheduled_section_all_tasks,
                        enabledCount,
                        tasks.size,
                    ),
                )
            }
            itemsIndexed(
                items = tasks,
                key = { _, item -> item.id },
            ) { _, task ->
                ScheduledTaskCard(
                    task = task,
                    isRunning = task.id in activeTaskIds,
                    nowMs = nowMs,
                    onClick = { onNavigate(AppRoute.ScheduledTaskDetail(task.id)) },
                    onToggle = { checked -> onToggleEnabled(task, checked) },
                )
            }
        }
    }

    // 快速任务选择：新建任务前先让用户选模板，「空白任务」作为最后一项兜底。
    val pickerTitle = stringResource(R.string.scheduled_new_picker_title)
    OverlayBottomSheet(
        show = showPresetPicker,
        title = pickerTitle,
        onDismissRequest = { showPresetPicker = false },
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            ScheduledTaskPresets.all.forEach { preset ->
                ArrowPreference(
                    title = stringResource(preset.titleRes),
                    summary = "${ScheduledTaskScheduleCalculator.describeSchedule(preset.schedule)} · ${
                        stringResource(preset.subtitleRes)
                    }",
                    onClick = {
                        showPresetPicker = false
                        onNavigate(AppRoute.ScheduledTaskEditor(presetId = preset.id))
                    },
                )
            }
            ArrowPreference(
                title = stringResource(R.string.scheduled_new_blank_title),
                summary = stringResource(R.string.scheduled_new_blank_subtitle),
                onClick = {
                    showPresetPicker = false
                    onNavigate(AppRoute.ScheduledTaskEditor())
                },
            )
            Spacer(Modifier.size(8.dp))
        }
    }
}

/**
 * 后台可靠性提示卡。
 *
 * 上游是 `Card` + `Column`（标题 15sp 中等字重、说明 13sp/18sp 行高、底部整宽主色按钮），
 * 这里逐项对齐。
 */
@Composable
private fun HealthBannerCard(
    health: ScheduledTaskHealthSnapshot,
    onFix: () -> Unit,
) {
    val (title, summary, actionText) = healthGuidance(health)
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .padding(top = 8.dp, bottom = 12.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurface,
            )
            Text(
                text = summary,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            TextButton(
                text = actionText,
                onClick = onFix,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
    }
}

/**
 * 单个任务卡，与上游 `MiuixScheduledTaskCard` 完全同构。
 *
 * `BasicComponent` 自带标题 / 摘要两行与右侧 `endActions` 槽位；
 * 状态行放在 `bottomAction` 里，靠 7dp 圆点 + 12sp 灰字还原上游第三行。
 */
@Composable
private fun ScheduledTaskCard(
    task: ScheduledTask,
    isRunning: Boolean,
    nowMs: Long,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val scheduleLine = buildScheduleMetaLine(task, nowMs)
    val statusLine = buildStatusMetaLine(task, isRunning, nowMs)
    val dotColor = ScheduledTaskUiFormatting.statusDotColor(
        status = task.lastStatus,
        runningNow = isRunning,
        autoDisabled = !task.autoDisabledReason.isNullOrBlank(),
    )

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        BasicComponent(
            onClick = onClick,
            title = task.name.ifBlank { stringResource(R.string.scheduled_unnamed_task) },
            summary = scheduleLine,
            bottomAction = {
                Row(
                    modifier = Modifier.padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Text(
                        text = statusLine,
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
            endActions = {
                Switch(checked = task.enabled, onCheckedChange = onToggle)
            },
        )
    }
}

/** 第二行：排期描述 · 交付方式，启用且有下次触发时追加 ` · 下次 …`。 */
@Composable
private fun buildScheduleMetaLine(task: ScheduledTask, nowMs: Long): String {
    val scheduleText = ScheduledTaskScheduleCalculator.describeSchedule(task.schedule)
    val deliveryText = ScheduledTaskUiFormatting.deliveryBadge(task.deliveryMode)
    val nextText = if (task.enabled && task.nextRunAt != null) {
        " · " + stringResource(
            R.string.scheduled_meta_next_run,
            ScheduledTaskScheduleCalculator.formatNextRunLabel(task.nextRunAt, nowMs),
        )
    } else {
        ""
    }
    return "$scheduleText · $deliveryText$nextText"
}

/** 第三行：运行中 / 熔断原因 / 等待首次触发 / 时间 · 状态 · 摘要。 */
@Composable
private fun buildStatusMetaLine(task: ScheduledTask, isRunning: Boolean, nowMs: Long): String {
    if (isRunning) return stringResource(R.string.scheduled_status_running_background)
    if (!task.autoDisabledReason.isNullOrBlank()) return task.autoDisabledReason
    if (task.lastStatus == null) {
        return stringResource(
            if (task.enabled) {
                R.string.scheduled_status_awaiting_first_run
            } else {
                R.string.scheduled_status_paused
            },
        )
    }
    val statusText = ScheduledTaskUiFormatting.statusLabel(task.lastStatus, runningNow = false)
    val timeText = ScheduledTaskUiFormatting.formatTimestamp(task.lastRunAt, nowMs)
    val summarySnippet = task.lastSummary.trim().take(36)
    return buildString {
        if (timeText.isNotEmpty()) append(timeText).append(" · ")
        append(statusText)
        if (summarySnippet.isNotEmpty()) append(" · ").append(summarySnippet)
    }
}

@Composable
private fun healthGuidance(health: ScheduledTaskHealthSnapshot): Triple<String, String, String> =
    when {
        !health.ignoringBatteryOptimizations -> Triple(
            stringResource(R.string.scheduled_health_battery_title),
            stringResource(R.string.scheduled_health_battery_summary),
            stringResource(R.string.scheduled_health_battery_action),
        )
        !health.canScheduleExactAlarms -> Triple(
            stringResource(R.string.scheduled_health_exact_alarm_title),
            stringResource(R.string.scheduled_health_exact_alarm_summary),
            stringResource(R.string.scheduled_health_exact_alarm_action),
        )
        else -> Triple(
            stringResource(R.string.scheduled_health_notification_title),
            stringResource(R.string.scheduled_health_notification_summary),
            stringResource(R.string.scheduled_health_notification_action),
        )
    }

/**
 * 打开最该修的那一项系统设置。
 *
 * 主入口失败退回应用详情页，再失败只记日志：部分 ROM 没有对应设置页，
 * 直接 startActivity 会抛 ActivityNotFoundException。
 */
private fun openPrimaryHealthFix(context: Context, health: ScheduledTaskHealthSnapshot) {
    val intent = when {
        !health.ignoringBatteryOptimizations -> ScheduledTaskHealthChecker.batteryOptimizationIntent(context)
        !health.canScheduleExactAlarms -> ScheduledTaskHealthChecker.exactAlarmSettingsIntent(context)
        else -> ScheduledTaskHealthChecker.notificationSettingsIntent(context)
    }
    runCatching { context.startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        .onFailure {
            runCatching {
                val fallback = if (!health.ignoringBatteryOptimizations) {
                    ScheduledTaskHealthChecker.batterySettingsFallbackIntent(context)
                } else {
                    ScheduledTaskHealthChecker.appDetailsIntent(context)
                }
                context.startActivity(Intent(fallback).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure { error ->
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                            .setData(Uri.parse("package:${context.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }.onFailure { inner ->
                    AndroidAgentLogger.warn(
                        "Scheduled task settings page unavailable: type=${inner.safeLogType()}"
                    )
                }
            }
        }
}
