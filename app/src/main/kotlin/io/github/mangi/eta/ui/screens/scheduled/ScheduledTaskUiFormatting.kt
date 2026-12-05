package io.github.mangi.eta.ui.screens.scheduled

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.scheduler.ScheduledTaskScheduleCalculator
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskDeliveryMode
import io.github.mangi.eta.data.model.ScheduledTaskRunStatus
import io.github.mangi.eta.data.model.ScheduledTaskSchedule
import io.github.mangi.eta.data.model.ScheduledTaskSessionMode
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import io.github.mangi.eta.data.model.ScheduledTaskTriggerSource
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.StatusIdle
import io.github.mangi.eta.ui.components.StatusRunning
import io.github.mangi.eta.ui.components.StatusSuccess
import io.github.mangi.eta.ui.components.StatusWarning
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object ScheduledTaskUiFormatting {
    private val TIME_ONLY_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("HH:mm", Locale.US)

    fun deliveryBadge(mode: ScheduledTaskDeliveryMode): String = when (mode) {
        ScheduledTaskDeliveryMode.ALWAYS ->
            AppStrings.get(R.string.scheduled_delivery_badge_always, "每次通知")
        ScheduledTaskDeliveryMode.ON_CHANGE ->
            AppStrings.get(R.string.scheduled_delivery_badge_on_change, "仅变动提醒")
        ScheduledTaskDeliveryMode.SILENT ->
            AppStrings.get(R.string.scheduled_delivery_badge_silent, "静默归档")
    }

    fun sessionModeLabel(mode: ScheduledTaskSessionMode): String = when (mode) {
        ScheduledTaskSessionMode.ISOLATED ->
            AppStrings.get(R.string.scheduled_session_mode_isolated_label, "每次独立归档（不刷主聊天）")
        ScheduledTaskSessionMode.DEDICATED ->
            AppStrings.get(R.string.scheduled_session_mode_dedicated_label, "固定专属对话频道")
    }

    /** 详情页「通知与会话」用的短标签：独立归档 / 固定频道。 */
    fun sessionBadge(mode: ScheduledTaskSessionMode): String = when (mode) {
        ScheduledTaskSessionMode.ISOLATED ->
            AppStrings.get(R.string.scheduled_session_badge_isolated, "独立归档")
        ScheduledTaskSessionMode.DEDICATED ->
            AppStrings.get(R.string.scheduled_session_badge_dedicated, "固定频道")
    }

    /** 详情页「通知与会话」用的进度标签：静默运行 / 显示进度。 */
    fun progressBadge(showRunningNotification: Boolean): String = if (showRunningNotification) {
        AppStrings.get(R.string.scheduled_progress_badge_show, "显示进度")
    } else {
        AppStrings.get(R.string.scheduled_progress_badge_silent, "静默运行")
    }

    fun statusLabel(status: ScheduledTaskRunStatus?, runningNow: Boolean): String {
        if (runningNow || status == ScheduledTaskRunStatus.RUNNING) {
            return AppStrings.get(R.string.scheduled_status_running, "运行中")
        }
        return when (status) {
            ScheduledTaskRunStatus.DELIVERED ->
                AppStrings.get(R.string.scheduled_status_delivered, "已送达")
            ScheduledTaskRunStatus.NO_CHANGE ->
                AppStrings.get(R.string.scheduled_status_no_change, "无变化")
            ScheduledTaskRunStatus.SKIPPED ->
                AppStrings.get(R.string.scheduled_status_skipped, "已跳过")
            ScheduledTaskRunStatus.FAILED ->
                AppStrings.get(R.string.scheduled_status_failed, "执行失败")
            ScheduledTaskRunStatus.TIMEOUT ->
                AppStrings.get(R.string.scheduled_status_timeout, "已超时")
            ScheduledTaskRunStatus.CANCELLED ->
                AppStrings.get(R.string.scheduled_status_cancelled, "已停止")
            ScheduledTaskRunStatus.RUNNING ->
                AppStrings.get(R.string.scheduled_status_running, "运行中")
            null ->
                AppStrings.get(R.string.scheduled_status_never_run, "尚未运行")
        }
    }

    fun triggerSourceLabel(source: ScheduledTaskTriggerSource): String = when (source) {
        ScheduledTaskTriggerSource.SCHEDULE ->
            AppStrings.get(R.string.scheduled_trigger_source_schedule, "定时触发")
        ScheduledTaskTriggerSource.MANUAL ->
            AppStrings.get(R.string.scheduled_trigger_source_manual, "手动试跑")
        ScheduledTaskTriggerSource.MISFIRE_CATCHUP ->
            AppStrings.get(R.string.scheduled_trigger_source_misfire_catchup, "延迟补跑")
    }

    fun formatTimestamp(epochMs: Long?, nowMs: Long = System.currentTimeMillis()): String {
        if (epochMs == null || epochMs <= 0L) return ""
        val zone = ZoneId.systemDefault()
        val nowDate = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val target = Instant.ofEpochMilli(epochMs).atZone(zone)
        val hhmm = target.format(TIME_ONLY_FORMATTER)
        return when {
            target.toLocalDate() == nowDate ->
                AppStrings.get(R.string.scheduled_timestamp_today, "今天 %1\$s", hhmm)
            target.toLocalDate() == nowDate.minusDays(1) ->
                AppStrings.get(R.string.scheduled_timestamp_yesterday, "昨天 %1\$s", hhmm)
            else ->
                AppStrings.get(
                    R.string.scheduled_date_time_short,
                    "%1\$d月%2\$d日 %3\$s",
                    target.monthValue,
                    target.dayOfMonth,
                    hhmm,
                )
        }
    }

    fun formatDuration(durationMs: Long?): String {
        if (durationMs == null || durationMs < 0L) return ""
        val seconds = durationMs / 1000L
        return when {
            seconds < 1L -> AppStrings.get(R.string.scheduled_duration_under_1s, "<1 秒")
            seconds < 60L -> AppStrings.get(R.string.scheduled_duration_seconds, "%1\$d 秒", seconds)
            else -> AppStrings.get(
                R.string.scheduled_duration_minutes_seconds,
                "%1\$d 分 %2\$d 秒",
                seconds / 60,
                seconds % 60,
            )
        }
    }

    @Composable
    fun statusDotColor(status: ScheduledTaskRunStatus?, runningNow: Boolean, autoDisabled: Boolean): Color = when {
        runningNow || status == ScheduledTaskRunStatus.RUNNING -> StatusRunning
        autoDisabled || status == ScheduledTaskRunStatus.FAILED || status == ScheduledTaskRunStatus.TIMEOUT -> StatusError
        status == ScheduledTaskRunStatus.DELIVERED -> StatusSuccess
        status == ScheduledTaskRunStatus.SKIPPED -> StatusWarning
        else -> StatusIdle
    }

    /** 详情页控制卡上方的状态行：暂停 / 运行中 / 熔断 / 下次运行。 */
    fun controlStatusLine(
        task: ScheduledTask,
        runningNow: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): String = when {
        runningNow -> AppStrings.get(R.string.scheduled_status_running_background, "正在后台运行…")
        !task.enabled -> AppStrings.get(R.string.scheduled_status_currently_paused, "当前已暂停")
        !task.autoDisabledReason.isNullOrBlank() -> task.autoDisabledReason.orEmpty()
        else -> AppStrings.get(
            R.string.scheduled_next_run_prefix,
            "下次运行：%1\$s",
            ScheduledTaskScheduleCalculator.formatNextRunLabel(task.nextRunAt, nowMs),
        )
    }

    /**
     * 列表卡第二行：排期时刻 · 交付方式。
     *
     * 上游两张卡分别是「12月5日 08:00」配「今天 11:20」、「12月2日 10:57」配「12月2日 11:18」：
     * 第二行时刻都早于第三行的运行时刻、且同一天，说明这一行是**那次运行对应的排期时刻**
     * （08:00 排期、11:20 才检查、超过 3 小时补跑窗口 → 已跳过），不是下一次触发时刻。
     *
     * 因此有运行记录时把锚点对齐到该次排期；从没跑过的新任务显示下一次触发时刻；
     * 两者都算不出来才退回规则描述，保证这一行始终有内容。
     */
    fun scheduleMomentLine(
        task: ScheduledTask,
        nowMs: Long = System.currentTimeMillis(),
        scheduledForAt: Long? = null,
    ): String {
        val moment = scheduledForAt?.takeIf { it > 0L }
            ?: task.lastRunAt?.takeIf { it > 0L }?.let { anchor -> alignScheduleMoment(task.schedule, anchor) }
            ?: task.nextRunAt?.takeIf { it > 0L }
            ?: ScheduledTaskScheduleCalculator.computeNextRunAt(task.schedule, nowMs)
        val head = moment?.let { formatAbsoluteTimestamp(it, nowMs) }
            ?: ScheduledTaskScheduleCalculator.describeSchedule(task.schedule)
        return head + " · " + deliveryBadge(task.deliveryMode)
    }

    /**
     * 把「运行时刻」还原成它对应的排期时刻。
     *
     * 固定时刻类排期（每天 / 工作日 / 每周）的排期点就是当天的小时分钟；
     * 若该时刻晚于锚点说明跨了一天，往前推一天。一次性任务直接用设定时刻。
     * 间隔与 Cron 的排期链只有运行记录本身知道，这里返回锚点，不编造时刻。
     */
    fun alignScheduleMoment(schedule: ScheduledTaskSchedule, anchorMs: Long): Long {
        val zone = ZoneId.systemDefault()
        val anchor = Instant.ofEpochMilli(anchorMs).atZone(zone)
        return when (schedule.kind) {
            ScheduledTaskTriggerKind.DAILY,
            ScheduledTaskTriggerKind.WEEKDAYS,
            ScheduledTaskTriggerKind.WEEKLY -> {
                var candidate = anchor
                    .withHour(schedule.hour.coerceIn(0, 23))
                    .withMinute(schedule.minute.coerceIn(0, 59))
                    .withSecond(0)
                    .withNano(0)
                if (candidate.isAfter(anchor)) candidate = candidate.minusDays(1)
                candidate.toInstant().toEpochMilli()
            }
            ScheduledTaskTriggerKind.ONCE -> schedule.triggerAtEpochMs ?: anchorMs
            ScheduledTaskTriggerKind.INTERVAL,
            ScheduledTaskTriggerKind.CRON -> anchorMs
        }
    }

    /** 绝对日期时间：`12月5日 08:00`；跨年时补上年份避免歧义。 */
    fun formatAbsoluteTimestamp(
        epochMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val zone = ZoneId.systemDefault()
        val target = Instant.ofEpochMilli(epochMs).atZone(zone)
        val nowYear = Instant.ofEpochMilli(nowMs).atZone(zone).year
        val hhmm = target.format(TIME_ONLY_FORMATTER)
        return if (target.year == nowYear) {
            AppStrings.get(
                R.string.scheduled_date_time_short,
                "%1\$d月%2\$d日 %3\$s",
                target.monthValue,
                target.dayOfMonth,
                hhmm,
            )
        } else {
            AppStrings.get(
                R.string.scheduled_date_time_with_year,
                "%1\$d年%2\$d月%3\$d日 %4\$s",
                target.year,
                target.monthValue,
                target.dayOfMonth,
                hhmm,
            )
        }
    }

    /**
     * 列表卡第三行：时间 · 状态 · 结论摘要。
     *
     * 摘要不在这里截断，交给单行 Text 做省略号处理，避免中文按字符切出半个词。
     */
    fun statusMomentLine(
        task: ScheduledTask,
        runningNow: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        if (runningNow) return AppStrings.get(R.string.scheduled_status_running_background, "正在后台运行…")
        task.autoDisabledReason?.takeIf { it.isNotBlank() }?.let { return it }
        val status = task.lastStatus
        if (status == null) {
            return if (task.enabled) {
                val next = task.nextRunAt
                if (next == null) {
                    AppStrings.get(R.string.scheduled_status_awaiting_first_run, "等待首次触发")
                } else {
                    AppStrings.get(
                        R.string.scheduled_meta_next_run,
                        "下次 %1\$s",
                        ScheduledTaskScheduleCalculator.formatNextRunLabel(next, nowMs),
                    )
                }
            } else {
                AppStrings.get(R.string.scheduled_status_paused, "已暂停")
            }
        }
        val timeText = formatTimestamp(task.lastRunAt, nowMs)
        val statusText = statusLabel(status, runningNow = false)
        val summary = task.lastSummary.trim()
        return buildString {
            if (timeText.isNotEmpty()) append(timeText).append(" · ")
            append(statusText)
            if (summary.isNotEmpty()) append(" · ").append(summary)
        }
    }
}
