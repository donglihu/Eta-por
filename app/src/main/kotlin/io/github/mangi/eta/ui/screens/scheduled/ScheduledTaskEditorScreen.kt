package io.github.mangi.eta.ui.screens.scheduled

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.scheduler.ScheduledTaskScheduleCalculator
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskCapabilities
import io.github.mangi.eta.data.model.ScheduledTaskDeliveryMode
import io.github.mangi.eta.data.model.ScheduledTaskMisfirePolicy
import io.github.mangi.eta.data.model.ScheduledTaskPresets
import io.github.mangi.eta.data.model.ScheduledTaskQuietHours
import io.github.mangi.eta.data.model.ScheduledTaskSchedule
import io.github.mangi.eta.data.model.ScheduledTaskSessionMode
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import io.github.mangi.eta.ui.components.EtaChoiceChip
import io.github.mangi.eta.ui.components.EtaPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaSwitchPreference
import io.github.mangi.eta.ui.components.MiuixScaffoldPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 定时任务新建 / 编辑页。
 *
 * 三块内容：任务内容（名称 + 指令）、运行时间（触发方式与参数）、通知方式与更多设置。
 * 保存前先过 [ScheduledTaskScheduleCalculator.validateSchedule]，排期非法就直接提示，不落库。
 */
@Composable
internal fun ScheduledTaskEditorScreen(
    taskId: String?,
    presetId: String?,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var loaded by remember(taskId) { mutableStateOf(taskId == null) }
    var task by remember(taskId) { mutableStateOf<ScheduledTask?>(null) }
    var name by remember(taskId) { mutableStateOf("") }
    var prompt by remember(taskId) { mutableStateOf("") }
    var schedule by remember(taskId) { mutableStateOf(ScheduledTaskSchedule()) }
    var deliveryMode by remember(taskId) { mutableStateOf(ScheduledTaskDeliveryMode.ALWAYS) }
    var sessionMode by remember(taskId) { mutableStateOf(ScheduledTaskSessionMode.ISOLATED) }
    var showRunningNotification by remember(taskId) { mutableStateOf(false) }
    var capabilities by remember(taskId) { mutableStateOf(ScheduledTaskCapabilities()) }
    var misfirePolicy by remember(taskId) { mutableStateOf(ScheduledTaskMisfirePolicy.RUN_ONCE_WITHIN_WINDOW) }
    var quietHours by remember(taskId) { mutableStateOf(ScheduledTaskQuietHours()) }
    var timeoutSeconds by remember(taskId) { mutableStateOf(ScheduledTask.DEFAULT_TIMEOUT_SECONDS) }
    var advancedExpanded by remember(taskId) { mutableStateOf(false) }
    var saving by remember(taskId) { mutableStateOf(false) }

    // 已有任务：读库回填；新建 + 预设：套用模板默认值。
    LaunchedEffect(taskId, presetId) {
        if (taskId != null) {
            val existing = withContext(Dispatchers.IO) {
                ScheduledTaskRepository.getTask(taskId, context)
            }
            if (existing != null) {
                task = existing
                name = existing.name
                prompt = existing.prompt
                schedule = existing.schedule
                deliveryMode = existing.deliveryMode
                sessionMode = existing.sessionMode
                showRunningNotification = existing.showRunningNotification
                capabilities = existing.capabilities
                misfirePolicy = existing.misfirePolicy
                quietHours = existing.quietHours
                timeoutSeconds = existing.timeoutSeconds
            }
            loaded = true
            return@LaunchedEffect
        }
        ScheduledTaskPresets.find(presetId)?.let { preset ->
            name = context.getString(preset.defaultNameRes)
            prompt = context.getString(preset.promptRes)
            schedule = preset.schedule
            deliveryMode = preset.deliveryMode
            sessionMode = preset.sessionMode
            capabilities = preset.capabilities
        }
        loaded = true
    }

    fun save() {
        val trimmedName = name.trim()
        val trimmedPrompt = prompt.trim()
        if (trimmedPrompt.isBlank()) {
            Toast.makeText(context, context.getString(R.string.scheduled_editor_prompt_required), Toast.LENGTH_SHORT).show()
            return
        }
        val validation = ScheduledTaskScheduleCalculator.validateSchedule(
            schedule = schedule,
            nowMs = System.currentTimeMillis(),
        )
        if (validation != null) {
            Toast.makeText(context, validation, Toast.LENGTH_SHORT).show()
            return
        }
        saving = true
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val base = task ?: ScheduledTask(
                        id = "",
                        name = "",
                        prompt = "",
                        createdAt = System.currentTimeMillis(),
                    )
                    ScheduledTaskRepository.saveTask(
                        task = base.copy(
                            name = trimmedName.ifBlank {
                                context.getString(R.string.scheduled_unnamed_task)
                            },
                            prompt = trimmedPrompt,
                            schedule = schedule,
                            deliveryMode = deliveryMode,
                            sessionMode = sessionMode,
                            showRunningNotification = showRunningNotification,
                            capabilities = capabilities,
                            misfirePolicy = misfirePolicy,
                            quietHours = quietHours,
                            timeoutSeconds = timeoutSeconds,
                        ),
                        context = context,
                    )
                }
            }.onSuccess { onBack() }
                .onFailure {
                    Toast.makeText(context, context.getString(R.string.scheduled_editor_save_failed), Toast.LENGTH_SHORT).show()
                }
            saving = false
        }
    }

    if (!loaded) {
        MiuixScaffoldPage(
            title = stringResource(R.string.route_scheduled_task_edit),
            onBack = onBack,
        ) {
            item(key = "loading") { Spacer(Modifier.size(1.dp)) }
        }
        return
    }

    MiuixScaffoldPage(
        title = stringResource(
            if (taskId == null) R.string.route_scheduled_task_new else R.string.route_scheduled_task_edit
        ),
        onBack = onBack,
        actions = {
            Text(
                text = stringResource(R.string.scheduled_editor_save),
                style = MiuixTheme.textStyles.body2,
                color = if (saving) MiuixTheme.colorScheme.disabledOnSecondaryVariant else MiuixTheme.colorScheme.primary,
                modifier = Modifier
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .clickable(enabled = !saving) { save() }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        },
    ) {
        item(key = "content_title") {
            EtaPreferenceGroupTitle(stringResource(R.string.scheduled_editor_section_content))
        }
        item(key = "content") {
            EtaPreferenceGroup(insideMargin = androidx.compose.foundation.layout.PaddingValues(16.dp)) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    TextField(
                        value = name,
                        onValueChange = { name = it.take(80) },
                        label = stringResource(R.string.scheduled_editor_name_label),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))
                    TextField(
                        value = prompt,
                        onValueChange = { prompt = it.take(8000) },
                        label = stringResource(R.string.scheduled_editor_prompt_label),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        item(key = "schedule_title") {
            EtaPreferenceGroupTitle(stringResource(R.string.scheduled_editor_section_schedule))
        }
        item(key = "trigger_kind") {
            EtaPreferenceGroup(insideMargin = androidx.compose.foundation.layout.PaddingValues(16.dp)) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.scheduled_editor_trigger_kind),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TriggerKindChips(selected = schedule.kind) { kind ->
                            schedule = schedule.copy(
                                kind = kind,
                                triggerAtEpochMs = if (kind == ScheduledTaskTriggerKind.ONCE) {
                                    schedule.triggerAtEpochMs ?: (System.currentTimeMillis() + 60 * 60 * 1000L)
                                } else {
                                    schedule.triggerAtEpochMs
                                },
                            )
                        }
                    }
                }
            }
        }
        item(key = "schedule_params") {
            EtaPreferenceGroup(insideMargin = androidx.compose.foundation.layout.PaddingValues(16.dp)) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    ScheduleParamsEditor(schedule = schedule, onChange = { schedule = it })
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.scheduled_editor_schedule_preview) + "：" +
                            ScheduledTaskScheduleCalculator.describeSchedule(schedule),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }

        item(key = "delivery_title") {
            EtaPreferenceGroupTitle(stringResource(R.string.scheduled_editor_section_delivery))
        }
        item(key = "delivery") {
            EtaPreferenceGroup {
                DeliveryModeRows(selected = deliveryMode) { deliveryMode = it }
                EtaPreferenceDivider(hasLeading = true)
                EtaSwitchPreference(
                    title = stringResource(R.string.scheduled_editor_show_progress_title),
                    summary = stringResource(R.string.scheduled_editor_show_progress_summary),
                    summaryMaxLines = 3,
                    checked = showRunningNotification,
                    onCheckedChange = { showRunningNotification = it },
                )
            }
        }

        item(key = "advanced_title") {
            EtaPreferenceGroupTitle(stringResource(R.string.scheduled_editor_section_session_policy))
        }
        item(key = "advanced") {
            EtaPreferenceGroup {
                EtaSwitchPreference(
                    title = stringResource(R.string.scheduled_editor_session_mode),
                    summary = ScheduledTaskUiFormatting.sessionModeLabel(sessionMode),
                    summaryMaxLines = 2,
                    checked = sessionMode == ScheduledTaskSessionMode.DEDICATED,
                    onCheckedChange = { dedicated ->
                        sessionMode = if (dedicated) {
                            ScheduledTaskSessionMode.DEDICATED
                        } else {
                            ScheduledTaskSessionMode.ISOLATED
                        }
                    },
                )
                EtaPreferenceDivider(hasLeading = true)
                EtaSwitchPreference(
                    title = stringResource(R.string.scheduled_editor_misfire_policy),
                    summary = stringResource(
                        if (misfirePolicy == ScheduledTaskMisfirePolicy.RUN_ONCE_WITHIN_WINDOW) {
                            R.string.scheduled_misfire_option_catchup
                        } else {
                            R.string.scheduled_misfire_option_skip
                        }
                    ),
                    summaryMaxLines = 2,
                    checked = misfirePolicy == ScheduledTaskMisfirePolicy.RUN_ONCE_WITHIN_WINDOW,
                    onCheckedChange = { catchUp ->
                        misfirePolicy = if (catchUp) {
                            ScheduledTaskMisfirePolicy.RUN_ONCE_WITHIN_WINDOW
                        } else {
                            ScheduledTaskMisfirePolicy.SKIP
                        }
                    },
                )
                EtaPreferenceDivider(hasLeading = true)
                EtaSwitchPreference(
                    title = stringResource(R.string.scheduled_editor_quiet_hours_title),
                    summary = stringResource(R.string.scheduled_editor_quiet_hours_summary),
                    summaryMaxLines = 2,
                    checked = quietHours.enabled,
                    onCheckedChange = { quietHours = quietHours.copy(enabled = it) },
                )
            }
        }

        item(key = "capabilities_title") {
            EtaPreferenceGroupTitle(stringResource(R.string.scheduled_editor_section_capabilities))
        }
        item(key = "capabilities") {
            EtaPreferenceGroup {
                CapabilitySwitch(
                    title = stringResource(R.string.scheduled_cap_browser_title),
                    summary = stringResource(R.string.scheduled_cap_browser_summary),
                    checked = capabilities.browserTools,
                ) { capabilities = capabilities.copy(browserTools = it) }
                EtaPreferenceDivider(hasLeading = true)
                CapabilitySwitch(
                    title = stringResource(R.string.scheduled_cap_device_read_title),
                    summary = stringResource(R.string.scheduled_cap_device_read_summary),
                    checked = capabilities.deviceReadTools,
                ) { capabilities = capabilities.copy(deviceReadTools = it) }
                EtaPreferenceDivider(hasLeading = true)
                CapabilitySwitch(
                    title = stringResource(R.string.scheduled_cap_device_action_title),
                    summary = stringResource(R.string.scheduled_cap_device_action_summary),
                    checked = capabilities.deviceActionTools,
                ) { capabilities = capabilities.copy(deviceActionTools = it) }
                EtaPreferenceDivider(hasLeading = true)
                CapabilitySwitch(
                    title = stringResource(R.string.scheduled_cap_terminal_title),
                    summary = stringResource(R.string.scheduled_cap_terminal_summary),
                    checked = capabilities.terminalTools,
                ) { capabilities = capabilities.copy(terminalTools = it) }
                EtaPreferenceDivider(hasLeading = true)
                CapabilitySwitch(
                    title = stringResource(R.string.scheduled_cap_mcp_title),
                    summary = stringResource(R.string.scheduled_cap_mcp_summary),
                    checked = capabilities.mcpTools,
                ) { capabilities = capabilities.copy(mcpTools = it) }
                EtaPreferenceDivider(hasLeading = true)
                CapabilitySwitch(
                    title = stringResource(R.string.scheduled_cap_gui_title),
                    summary = stringResource(R.string.scheduled_cap_gui_summary),
                    checked = capabilities.guiTools,
                ) { capabilities = capabilities.copy(guiTools = it) }
            }
        }

        item(key = "timeout") {
            EtaPreferenceGroup(insideMargin = androidx.compose.foundation.layout.PaddingValues(16.dp)) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    TextField(
                        value = timeoutSeconds.toString(),
                        onValueChange = { input ->
                            timeoutSeconds = input.filter(Char::isDigit).take(4).toIntOrNull()
                                ?.coerceIn(ScheduledTask.MIN_TIMEOUT_SECONDS, ScheduledTask.MAX_TIMEOUT_SECONDS)
                                ?: ScheduledTask.DEFAULT_TIMEOUT_SECONDS
                        },
                        label = stringResource(R.string.scheduled_editor_timeout),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        if (task != null) {
            item(key = "delete") {
                EtaPreferenceGroup {
                    EtaPreference(
                        title = stringResource(R.string.scheduled_detail_delete_title),
                        summary = stringResource(R.string.scheduled_detail_delete_summary),
                        summaryMaxLines = 2,
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    ScheduledTaskRepository.deleteTask(task!!.id, context = context)
                                }
                                onBack()
                            }
                        },
                    )
                }
            }
        }
        item(key = "bottom_spacer") { Spacer(Modifier.size(24.dp)) }
    }
}

/** 触发方式选择：一次性 / 每天 / 工作日 / 每周 / 间隔 / Cron。 */
@Composable
private fun TriggerKindChips(
    selected: ScheduledTaskTriggerKind,
    onSelect: (ScheduledTaskTriggerKind) -> Unit,
) {
    val labels = listOf(
        ScheduledTaskTriggerKind.ONCE to R.string.scheduled_trigger_once,
        ScheduledTaskTriggerKind.DAILY to R.string.scheduled_trigger_daily,
        ScheduledTaskTriggerKind.WEEKDAYS to R.string.scheduled_trigger_weekdays,
        ScheduledTaskTriggerKind.WEEKLY to R.string.scheduled_trigger_weekly,
        ScheduledTaskTriggerKind.INTERVAL to R.string.scheduled_trigger_interval,
        ScheduledTaskTriggerKind.CRON to R.string.scheduled_trigger_cron,
    )
    labels.forEach { (kind, labelRes) ->
        EtaChoiceChip(
            text = stringResource(labelRes),
            selected = kind == selected,
            onClick = { onSelect(kind) },
        )
    }
}

/** 各触发方式自己的参数：时间、星期、间隔分钟、Cron 表达式。 */
@Composable
private fun ScheduleParamsEditor(
    schedule: ScheduledTaskSchedule,
    onChange: (ScheduledTaskSchedule) -> Unit,
) {
    when (schedule.kind) {
        ScheduledTaskTriggerKind.ONCE -> {
            // 一次性任务用「从现在起 N 分钟」表达，避免引入日期选择器；
            // 保存时由 schedule 里的绝对时间戳决定，不依赖这里展示的分钟数。
            val minutesFromNow = ((schedule.triggerAtEpochMs ?: System.currentTimeMillis()) - System.currentTimeMillis())
                .coerceAtLeast(0L) / 60_000L
            TextField(
                value = minutesFromNow.toString(),
                onValueChange = { input ->
                    val minutes = input.filter(Char::isDigit).take(6).toLongOrNull() ?: 60L
                    onChange(schedule.copy(triggerAtEpochMs = System.currentTimeMillis() + minutes * 60_000L))
                },
                label = stringResource(R.string.scheduled_editor_once_delay_label) + "（分钟）",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        ScheduledTaskTriggerKind.DAILY,
        ScheduledTaskTriggerKind.WEEKDAYS,
        ScheduledTaskTriggerKind.WEEKLY,
        -> {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextField(
                    value = schedule.hour.toString(),
                    onValueChange = { input ->
                        val hour = input.filter(Char::isDigit).take(2).toIntOrNull()?.coerceIn(0, 23) ?: 9
                        onChange(schedule.copy(hour = hour))
                    },
                    label = stringResource(R.string.scheduled_editor_hour_label),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                TextField(
                    value = schedule.minute.toString(),
                    onValueChange = { input ->
                        val minute = input.filter(Char::isDigit).take(2).toIntOrNull()?.coerceIn(0, 59) ?: 0
                        onChange(schedule.copy(minute = minute))
                    },
                    label = stringResource(R.string.scheduled_editor_minute_label),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            if (schedule.kind == ScheduledTaskTriggerKind.WEEKLY) {
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val dayLabels = listOf(
                        1 to R.string.scheduled_weekday_narrow_mon,
                        2 to R.string.scheduled_weekday_narrow_tue,
                        3 to R.string.scheduled_weekday_narrow_wed,
                        4 to R.string.scheduled_weekday_narrow_thu,
                        5 to R.string.scheduled_weekday_narrow_fri,
                        6 to R.string.scheduled_weekday_narrow_sat,
                        7 to R.string.scheduled_weekday_narrow_sun,
                    )
                    dayLabels.forEach { (day, labelRes) ->
                        val selected = day in schedule.daysOfWeek
                        EtaChoiceChip(
                            text = stringResource(labelRes),
                            selected = selected,
                            onClick = {
                                val next = if (selected) {
                                    schedule.daysOfWeek - day
                                } else {
                                    schedule.daysOfWeek + day
                                }
                                onChange(schedule.copy(daysOfWeek = next))
                            },
                        )
                    }
                }
            }
        }
        ScheduledTaskTriggerKind.INTERVAL -> {
            TextField(
                value = schedule.intervalMinutes.toString(),
                onValueChange = { input ->
                    val minutes = input.filter(Char::isDigit).take(5).toIntOrNull()
                        ?.coerceIn(
                            ScheduledTaskScheduleCalculator.MIN_INTERVAL_MINUTES,
                            ScheduledTaskScheduleCalculator.MAX_INTERVAL_MINUTES,
                        )
                        ?: 60
                    onChange(schedule.copy(intervalMinutes = minutes))
                },
                label = stringResource(R.string.scheduled_editor_interval_label) + "（分钟）",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        ScheduledTaskTriggerKind.CRON -> {
            TextField(
                value = schedule.cronExpression,
                onValueChange = { input -> onChange(schedule.copy(cronExpression = input.take(80))) },
                label = stringResource(R.string.scheduled_editor_cron_label),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 三种交付方式：每次通知 / 仅变动提醒 / 静默归档。 */
@Composable
private fun DeliveryModeRows(
    selected: ScheduledTaskDeliveryMode,
    onSelect: (ScheduledTaskDeliveryMode) -> Unit,
) {
    val options = listOf(
        ScheduledTaskDeliveryMode.ALWAYS to R.string.scheduled_delivery_option_always,
        ScheduledTaskDeliveryMode.ON_CHANGE to R.string.scheduled_delivery_option_on_change,
        ScheduledTaskDeliveryMode.SILENT to R.string.scheduled_delivery_option_silent,
    )
    options.forEach { (mode, labelRes) ->
        io.github.mangi.eta.ui.components.EtaRadioButtonPreference(
            title = stringResource(labelRes),
            selected = mode == selected,
            onClick = { onSelect(mode) },
        )
        if (mode != options.last().first) EtaPreferenceDivider(hasLeading = true)
    }
}

/** 能力开关的统一外观：标题 + 说明 + 右侧开关。 */
@Composable
private fun CapabilitySwitch(
    title: String,
    summary: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    EtaSwitchPreference(
        title = title,
        summary = summary,
        summaryMaxLines = 2,
        checked = checked,
        onCheckedChange = onCheckedChange,
    )
}
