package io.github.mangi.eta.data.repository

import android.content.Context
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.scheduler.ScheduledTaskAlarmScheduler
import io.github.mangi.eta.agent.scheduler.ScheduledTaskScheduleCalculator
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.ScheduledTaskDao
import io.github.mangi.eta.data.db.ScheduledTaskEntity
import io.github.mangi.eta.data.db.ScheduledTaskRunEntity
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskCapabilities
import io.github.mangi.eta.data.model.ScheduledTaskDeliveryMode
import io.github.mangi.eta.data.model.ScheduledTaskMisfirePolicy
import io.github.mangi.eta.data.model.ScheduledTaskQuietHours
import io.github.mangi.eta.data.model.ScheduledTaskRun
import io.github.mangi.eta.data.model.ScheduledTaskRunStatus
import io.github.mangi.eta.data.model.ScheduledTaskSchedule
import io.github.mangi.eta.data.model.ScheduledTaskSessionMode
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import io.github.mangi.eta.data.model.ScheduledTaskTriggerSource
import java.time.ZoneId
import java.util.UUID
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal object ScheduledTaskRepository {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var appContext: Context? = null

    /**
     * 闹钟处理与 reconcile 共用同一把锁：冷启动/改时区 reconcile 不得与 onAlarmFired
     * 的 claim/launch 抢跑（否则会把刚 claim 的活 run 标失败、覆盖已推进的排期）。
     * Runner 的 onAlarmFired 持有此锁；reconcile 在内部获取。
     */
    internal val scheduleMutex = Mutex()

    /** 进程内正在执行的任务 id 提供者，由 ScheduledTaskRunner 注册；reconcile 据此排除活 run。 */
    @Volatile
    internal var activeTaskIdsProvider: () -> Set<String> = { emptySet() }

    /** 单元测试注入内存库用；生产恒为 null。 */
    @Volatile
    internal var databaseOverride: EtaDatabase? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun database(context: Context? = null): EtaDatabase {
        databaseOverride?.let { return it }
        val ctx = context?.applicationContext ?: appContext
            ?: error("ScheduledTaskRepository 未初始化")
        return EtaDatabase.get(ctx)
    }

    private fun dao(context: Context? = null): ScheduledTaskDao =
        database(context).scheduledTaskDao()

    fun observeTasks(context: Context? = null): Flow<List<ScheduledTask>> =
        dao(context).observeTasks().map { list -> list.map { it.toDomain() } }

    fun observeTask(taskId: String, context: Context? = null): Flow<ScheduledTask?> =
        dao(context).observeTask(taskId).map { it?.toDomain() }

    fun observeRuns(taskId: String, limit: Int = 50, context: Context? = null): Flow<List<ScheduledTaskRun>> =
        dao(context).observeRuns(taskId, limit).map { list -> list.map { it.toDomain() } }

    /**
     * 每个任务最近一次的排期时刻，供列表卡第二行显示「那次运行对应的排期时刻」。
     *
     * 只读投影，不做任何写入，也不改表结构。
     */
    fun observeLatestScheduledMoments(context: Context? = null): Flow<Map<String, Long>> =
        dao(context).observeLatestScheduledMoments().map { rows ->
            rows.mapNotNull { row -> row.scheduledForAt?.let { row.taskId to it } }.toMap()
        }

    suspend fun allTasks(context: Context? = null): List<ScheduledTask> =
        dao(context).allTasks().map { it.toDomain() }

    suspend fun getTask(taskId: String, context: Context? = null): ScheduledTask? =
        dao(context).getTask(taskId)?.toDomain()

    suspend fun nextEnabledTask(context: Context? = null): ScheduledTask? =
        dao(context).nextEnabledTask()?.toDomain()

    suspend fun dueTasks(nowMs: Long = System.currentTimeMillis(), context: Context? = null): List<ScheduledTask> =
        dao(context).dueTasks(nowMs).map { it.toDomain() }

    /** claim 成功的结果：运行记录已在同一事务内落库，执行段复用 [runId]，不得重复插入。 */
    data class ClaimedOccurrence(
        val runId: String,
        val nextRunAt: Long?,
    )

    /**
     * 原子 claim 本次排期并推进 next_run_at，同时在同一 Room 事务内插入 RUNNING 运行记录
     * 并把任务状态列标为 running。进程在 claim 后、launch 前死亡时，reconcile 能凭这条
     * 悬空 RUNNING 记录发现并标失败，不再静默丢排期。claim 失败（已被并发闹钟抢走）返回 null。
     */
    suspend fun claimScheduledOccurrence(
        task: ScheduledTask,
        scheduledForAt: Long,
        triggerSource: ScheduledTaskTriggerSource = ScheduledTaskTriggerSource.SCHEDULE,
        nowMs: Long = System.currentTimeMillis(),
        defaultZone: ZoneId = ZoneId.systemDefault(),
        context: Context? = null,
    ): ClaimedOccurrence? {
        val nextRunAt = ScheduledTaskScheduleCalculator.computeNextRunAt(
            schedule = task.schedule,
            afterMs = maxOf(nowMs, scheduledForAt),
            quietHours = task.quietHours,
            defaultZone = defaultZone,
        )
        val db = database(context)
        val d = db.scheduledTaskDao()
        return db.withTransaction {
            if (d.claimScheduledOccurrence(task.id, scheduledForAt, nextRunAt) != 1) {
                return@withTransaction null
            }
            val runId = "sched-${UUID.randomUUID()}"
            d.upsertRun(
                ScheduledTaskRun(
                    id = runId,
                    taskId = task.id,
                    triggerSource = triggerSource,
                    scheduledForAt = scheduledForAt,
                    startedAt = nowMs,
                    status = ScheduledTaskRunStatus.RUNNING,
                ).toEntity()
            )
            d.markTaskRunStarted(task.id, runId, nowMs)
            ClaimedOccurrence(runId = runId, nextRunAt = nextRunAt)
        }
    }

    /**
     * Skip 路径：先 claim 再记 skipped，同一事务完成。并发闹钟只有一个 claim 成功，
     * 因此只会落一条 skipped 记录、排期只推进一次。返回是否由本次调用记账。
     */
    suspend fun claimAndRecordSkipped(
        task: ScheduledTask,
        scheduledForAt: Long,
        triggerSource: ScheduledTaskTriggerSource,
        reason: String,
        nowMs: Long = System.currentTimeMillis(),
        defaultZone: ZoneId = ZoneId.systemDefault(),
        context: Context? = null,
    ): Boolean {
        val nextRunAt = ScheduledTaskScheduleCalculator.computeNextRunAt(
            schedule = task.schedule,
            afterMs = maxOf(nowMs, scheduledForAt),
            quietHours = task.quietHours,
            defaultZone = defaultZone,
        )
        val db = database(context)
        val d = db.scheduledTaskDao()
        val recorded = db.withTransaction {
            if (d.claimScheduledOccurrence(task.id, scheduledForAt, nextRunAt) != 1) {
                return@withTransaction false
            }
            d.upsertRun(
                ScheduledTaskRun(
                    id = "sched-skip-${UUID.randomUUID()}",
                    taskId = task.id,
                    triggerSource = triggerSource,
                    scheduledForAt = scheduledForAt,
                    startedAt = nowMs,
                    finishedAt = nowMs,
                    status = ScheduledTaskRunStatus.SKIPPED,
                    summary = reason,
                    notified = false,
                ).toEntity()
            )
            d.trimRuns(task.id, keepCount = 100)
            d.updateTaskRunFinished(
                taskId = task.id,
                lastRunAt = nowMs,
                lastStatus = ScheduledTaskRunStatus.SKIPPED.wireValue,
                lastSummary = reason.take(300),
                updatedAt = nowMs,
            )
            // ONCE 跳过即消费完毕：排期已推进为空时停用（用户已改期则 next 非空，不覆盖）。
            if (task.schedule.kind == ScheduledTaskTriggerKind.ONCE) {
                d.disableOneShotIfNoNextRun(task.id, nowMs)
            }
            true
        }
        if (recorded) {
            resolveContext(context)?.let { ScheduledTaskAlarmScheduler.syncNextAlarm(it) }
        }
        return recorded
    }

    suspend fun listRuns(taskId: String, limit: Int = 50, context: Context? = null): List<ScheduledTaskRun> =
        dao(context).listRuns(taskId, limit).map { it.toDomain() }

    suspend fun getRun(runId: String, context: Context? = null): ScheduledTaskRun? =
        dao(context).getRun(runId)?.toDomain()

    /**
     * 新建或更新定时任务，并自动重算下一次触发时间与系统闹钟。
     *
     * 手动启用或修改排期时会清除旧的自动熔断原因和连续失败计数。
     */
    suspend fun saveTask(
        task: ScheduledTask,
        nowMs: Long = System.currentTimeMillis(),
        defaultZone: ZoneId = ZoneId.systemDefault(),
        rescheduleAlarm: Boolean = true,
        context: Context? = null,
    ): ScheduledTask {
        val normalizedId = task.id.ifBlank { UUID.randomUUID().toString() }
        val existing = dao(context).getTask(normalizedId)?.toDomain()
        val dedicatedKey = if (task.sessionMode == ScheduledTaskSessionMode.DEDICATED) {
            task.dedicatedConversationKey?.takeIf { it.isNotBlank() }
                ?: existing?.dedicatedConversationKey?.takeIf { it.isNotBlank() }
                ?: "task-$normalizedId"
        } else {
            task.dedicatedConversationKey
        }
        val nextRunAt = if (task.enabled) {
            ScheduledTaskScheduleCalculator.computeNextRunAt(
                schedule = task.schedule,
                afterMs = nowMs,
                quietHours = task.quietHours,
                defaultZone = defaultZone,
            )
        } else {
            null
        }
        val effectiveEnabled = if (task.schedule.kind == ScheduledTaskTriggerKind.ONCE && task.enabled && nextRunAt == null) {
            false
        } else {
            task.enabled
        }
        val normalized = task.copy(
            id = normalizedId,
            name = task.name.trim(),
            prompt = task.prompt.trim(),
            enabled = effectiveEnabled,
            dedicatedConversationKey = dedicatedKey,
            timeoutSeconds = task.timeoutSeconds.coerceIn(
                ScheduledTask.MIN_TIMEOUT_SECONDS,
                ScheduledTask.MAX_TIMEOUT_SECONDS,
            ),
            misfireWindowMinutes = task.misfireWindowMinutes.coerceIn(5, 24 * 60),
            memo = task.memo.take(ScheduledTask.MAX_MEMO_CHARS),
            nextRunAt = if (effectiveEnabled) nextRunAt else null,
            consecutiveFailures = if (effectiveEnabled) 0 else task.consecutiveFailures,
            autoDisabledReason = if (effectiveEnabled) null else task.autoDisabledReason,
            createdAt = existing?.createdAt?.takeIf { it > 0L } ?: task.createdAt.takeIf { it > 0L } ?: nowMs,
            updatedAt = nowMs,
        )
        dao(context).upsertTask(normalized.toEntity())
        if (rescheduleAlarm) {
            resolveContext(context)?.let { ScheduledTaskAlarmScheduler.syncNextAlarm(it) }
        }
        return normalized
    }

    suspend fun setEnabled(
        taskId: String,
        enabled: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        defaultZone: ZoneId = ZoneId.systemDefault(),
        rescheduleAlarm: Boolean = true,
        context: Context? = null,
    ): ScheduledTask? {
        val current = getTask(taskId, context) ?: return null
        val updated = current.copy(
            enabled = enabled,
            consecutiveFailures = if (enabled) 0 else current.consecutiveFailures,
            autoDisabledReason = if (enabled) null else current.autoDisabledReason,
        )
        return saveTask(
            task = updated,
            nowMs = nowMs,
            defaultZone = defaultZone,
            rescheduleAlarm = rescheduleAlarm,
            context = context,
        )
    }

    suspend fun updateMemo(
        taskId: String,
        memo: String,
        nowMs: Long = System.currentTimeMillis(),
        context: Context? = null,
    ): Boolean {
        val current = getTask(taskId, context) ?: return false
        val trimmed = memo.trim().take(ScheduledTask.MAX_MEMO_CHARS)
        dao(context).updateMemo(current.id, trimmed, nowMs)
        return true
    }

    suspend fun deleteTask(
        taskId: String,
        rescheduleAlarm: Boolean = true,
        context: Context? = null,
    ) {
        dao(context).deleteTask(taskId)
        if (rescheduleAlarm) {
            resolveContext(context)?.let { ScheduledTaskAlarmScheduler.syncNextAlarm(it) }
        }
    }

    /**
     * 记录运行开始。claim 路径的 RUNNING 记录已在 claim 事务内插入，这里以同一 runId
     * upsert 补齐 archive/model 等字段，不会重复插入；手动触发则在此首次落库。
     * 任务侧只写状态列，事务保证记录与状态一致。
     */
    suspend fun recordRunStarted(
        run: ScheduledTaskRun,
        context: Context? = null,
    ) {
        val db = database(context)
        val d = db.scheduledTaskDao()
        db.withTransaction {
            // 契约：claim 的 RUNNING 记录以 claim 事务生成的 runId 为准；这里先 INSERT OR
            // IGNORE（手动触发首次落库），再列级补字段且带 WHERE status='running'，
            // 不整行 upsert，避免覆盖终态与 notified 列。
            d.insertRunIgnore(run.toEntity())
            val e = run.toEntity()
            d.updateRunStartedFields(
                runId = e.id,
                triggerSource = e.triggerSource,
                scheduledForAt = e.scheduledForAt,
                startedAt = e.startedAt,
                summary = e.summary,
                archiveConversationKey = e.archiveConversationKey,
                modelLabel = e.modelLabel,
            )
            d.markTaskRunStarted(run.taskId, run.id, run.startedAt)
        }
    }

    /**
     * 提交单次执行结果：更新运行记录、任务状态列与连续失败计数（SQL 自增/清零），
     * 达阈值时自动熔断暂停。
     *
     * 排期推进只发生在 claim 时：已 claim 的 finish 绝不二次推进 next_run_at
     * （INTERVAL 周期不再等于运行时长+间隔，DAILY/CRON 不吞排期），也不整行覆盖
     * enabled/next_run_at/memo——运行期间用户改期不会被 finish 回滚。
     * [advanceSchedule] 仅作 ONCE 停用标记（不推进排期，推进只发生在 claim）：
     * true 表示本次是已 claim 的排期运行（ONCE 完成且未被改期时停用），
     * false 表示手动试跑（不触碰排期与启用状态）。
     *
     * 返回更新后的任务快照（含是否触发了自动熔断）。
     */
    suspend fun recordRunFinished(
        run: ScheduledTaskRun,
        advanceSchedule: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        defaultZone: ZoneId = ZoneId.systemDefault(),
        rescheduleAlarm: Boolean = true,
        context: Context? = null,
    ): FinishedRunCommit? {
        val db = database(context)
        val d = db.scheduledTaskDao()
        val commit = db.withTransaction {
            // 幂等：同一 runId 已落终态时重复 finish 直接返回快照，不重复计数、
            // 不覆盖 notified/终态。排期推进只发生在 claim（以 scheduledForAt 为锚
            // CAS 推进），finish 永不推进，故重复 finish 对排期天然幂等。
            val existingRun = d.getRun(run.id)
            if (existingRun != null && existingRun.status != ScheduledTaskRunStatus.RUNNING.wireValue) {
                val task = d.getTask(run.taskId)?.toDomain()
                    ?: return@withTransaction null
                return@withTransaction FinishedRunCommit(task = task, autoDisabledNow = false, alreadyTerminal = true)
            }
            // 列级 finish：无记录时首次插入（手动 skip 等），已有 running 记录只更新
            // 终态列，不抹 archiveConversationKey/modelLabel/notified。
            d.insertRunIgnore(run.toEntity())
            d.updateRunFinishedFields(run.id, run.finishedAt, run.status.wireValue, run.summary)
            d.trimRuns(run.taskId, keepCount = 100)
            val current = d.getTask(run.taskId)?.toDomain()
                ?: return@withTransaction null

            // 连续失败计数走 SQL 自增/清零，不读-改-写整行，避免并发 finish/memo 互相回滚。
            when {
                run.status.isSuccess -> d.resetConsecutiveFailures(run.taskId)
                run.status.countsAsFailure -> d.incrementConsecutiveFailures(run.taskId)
                else -> Unit
            }
            val nextFailures = d.getTask(run.taskId)?.consecutiveFailures
                ?: current.consecutiveFailures
            val autoDisabled = run.status.countsAsFailure &&
                current.enabled &&
                nextFailures >= ScheduledTask.MAX_CONSECUTIVE_FAILURES

            d.updateTaskRunFinished(
                taskId = run.taskId,
                lastRunAt = run.finishedAt ?: nowMs,
                lastStatus = run.status.wireValue,
                lastSummary = run.summary.take(300),
                updatedAt = nowMs,
            )
            when {
                autoDisabled -> d.setAutoDisabled(
                    taskId = run.taskId,
                    reason = AppStrings.quantity(
                        R.plurals.scheduled_auto_disabled_consecutive_failures,
                        nextFailures,
                        "连续失败 %1\$d 次，已自动暂停以避免反复耗电与重试",
                        "连续失败 %1\$d 次，已自动暂停以避免反复耗电与重试",
                        nextFailures,
                    ),
                    updatedAt = nowMs,
                )
                run.status.isSuccess -> d.clearAutoDisabledReason(run.taskId)
                else -> Unit
            }
            // ONCE 已 claim 运行结束：仅当 next_run_at 仍为空（运行期间未改期）才停用。
            if (advanceSchedule &&
                current.schedule.kind == ScheduledTaskTriggerKind.ONCE &&
                run.status != ScheduledTaskRunStatus.RUNNING
            ) {
                d.disableOneShotIfNoNextRun(run.taskId, nowMs)
            }
            val updatedTask = d.getTask(run.taskId)?.toDomain() ?: current
            FinishedRunCommit(task = updatedTask, autoDisabledNow = autoDisabled)
        }
        if (commit != null && rescheduleAlarm) {
            resolveContext(context)?.let { ScheduledTaskAlarmScheduler.syncNextAlarm(it) }
        }
        return commit
    }

    /** 通知发送成功后列级回填 notified；未调用则保持 false（表示未确认送达）。 */
    suspend fun markNotified(runId: String, context: Context? = null) {
        dao(context).markNotified(runId)
    }

    /**
     * 进程重启或系统时间/时区变化时，清理上次进程残留的 running 状态并重算排期。
     *
     * 与 onAlarmFired 共用 [scheduleMutex] 串行化，且排除进程内正在运行的任务：
     * 改时间/时区发生在活 run 期间、或冷启动 reconcile 与闹钟 claim 抢跑时，
     * 不得把活 run 标失败、不得覆盖已 claim 推进的 next_run_at。
     * 全部写入走事务 + 列级 UPDATE，不整行覆盖 memo/排期。
     */
    suspend fun reconcileAfterRestartOrClockChange(
        nowMs: Long = System.currentTimeMillis(),
        defaultZone: ZoneId = ZoneId.systemDefault(),
        recomputeAllSchedules: Boolean = false,
        rescheduleAlarm: Boolean = true,
        context: Context? = null,
    ) {
        scheduleMutex.withLock {
            val db = database(context)
            val d = db.scheduledTaskDao()
            val interruptedSummary = AppStrings.get(
                R.string.scheduled_run_interrupted_process_exit,
                "执行期间应用进程退出，任务已中断",
            )
            val activeTaskIds = activeTaskIdsProvider()
            db.withTransaction {
                d.runningRuns()
                    .filter { it.taskId !in activeTaskIds }
                    .forEach { entity ->
                        d.finishDanglingRun(entity.id, nowMs, interruptedSummary)
                    }
                d.allTasks().map { it.toDomain() }.forEach { task ->
                    if (task.id in activeTaskIds) return@forEach
                    if (task.lastStatus == ScheduledTaskRunStatus.RUNNING) {
                        d.markTaskInterrupted(task.id, interruptedSummary, nowMs)
                    }
                    if (task.enabled && (recomputeAllSchedules || task.nextRunAt == null)) {
                        val recomputed = ScheduledTaskScheduleCalculator.computeNextRunAt(
                            schedule = task.schedule,
                            afterMs = nowMs,
                            quietHours = task.quietHours,
                            defaultZone = defaultZone,
                        )
                        if (recomputed == null &&
                            task.schedule.kind == ScheduledTaskTriggerKind.ONCE
                        ) {
                            d.updateTaskSchedule(task.id, enabled = false, nextRunAt = null, updatedAt = nowMs)
                        } else {
                            d.updateTaskSchedule(task.id, enabled = true, nextRunAt = recomputed, updatedAt = nowMs)
                        }
                    }
                }
            }
            if (rescheduleAlarm) {
                resolveContext(context)?.let { ScheduledTaskAlarmScheduler.syncNextAlarm(it) }
            }
        }
    }

    data class FinishedRunCommit(
        val task: ScheduledTask,
        val autoDisabledNow: Boolean,
        /** true 表示该 run 此前已落终态、本次为重复 finish：调用方不得重复通知。 */
        val alreadyTerminal: Boolean = false,
    )

    private fun resolveContext(context: Context?): Context? =
        context?.applicationContext ?: appContext

    private fun ScheduledTaskEntity.toDomain(): ScheduledTask {
        val kind = ScheduledTaskTriggerKind.fromWireValue(triggerKind)
        val parsedSchedule = runCatching {
            json.decodeFromString<ScheduledTaskSchedule>(scheduleJson)
        }.getOrElse { ScheduledTaskSchedule(kind = kind) }.copy(kind = kind)
        val parsedQuietHours = runCatching {
            json.decodeFromString<ScheduledTaskQuietHours>(quietHoursJson)
        }.getOrElse { ScheduledTaskQuietHours() }
        val parsedCaps = runCatching {
            json.decodeFromString<ScheduledTaskCapabilities>(capabilitiesJson)
        }.getOrElse { ScheduledTaskCapabilities() }
        return ScheduledTask(
            id = id,
            name = name,
            prompt = prompt,
            enabled = enabled,
            schedule = parsedSchedule,
            misfirePolicy = ScheduledTaskMisfirePolicy.fromWireValue(misfirePolicy),
            misfireWindowMinutes = misfireWindowMinutes,
            quietHours = parsedQuietHours,
            deliveryMode = ScheduledTaskDeliveryMode.fromWireValue(deliveryMode),
            showRunningNotification = showRunningNotification,
            sessionMode = ScheduledTaskSessionMode.fromWireValue(sessionMode),
            dedicatedConversationKey = dedicatedConversationKey,
            modelId = modelId,
            reasoningEffort = reasoningEffort,
            capabilities = parsedCaps,
            timeoutSeconds = timeoutSeconds,
            memo = memo,
            memoUpdatedAt = memoUpdatedAt,
            nextRunAt = nextRunAt,
            lastRunAt = lastRunAt,
            lastStatus = lastStatus?.let(ScheduledTaskRunStatus::fromWireValue),
            lastSummary = lastSummary,
            consecutiveFailures = consecutiveFailures,
            autoDisabledReason = autoDisabledReason,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )
    }

    private fun ScheduledTask.toEntity(): ScheduledTaskEntity =
        ScheduledTaskEntity(
            id = id,
            name = name,
            prompt = prompt,
            enabled = enabled,
            triggerKind = schedule.kind.wireValue,
            scheduleJson = json.encodeToString(schedule),
            misfirePolicy = misfirePolicy.wireValue,
            misfireWindowMinutes = misfireWindowMinutes,
            quietHoursJson = json.encodeToString(quietHours),
            deliveryMode = deliveryMode.wireValue,
            showRunningNotification = showRunningNotification,
            sessionMode = sessionMode.wireValue,
            dedicatedConversationKey = dedicatedConversationKey,
            modelId = modelId,
            reasoningEffort = reasoningEffort,
            capabilitiesJson = json.encodeToString(capabilities),
            timeoutSeconds = timeoutSeconds,
            memo = memo,
            memoUpdatedAt = memoUpdatedAt,
            nextRunAt = nextRunAt,
            lastRunAt = lastRunAt,
            lastStatus = lastStatus?.wireValue,
            lastSummary = lastSummary,
            consecutiveFailures = consecutiveFailures,
            autoDisabledReason = autoDisabledReason,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )

    private fun ScheduledTaskRunEntity.toDomain(): ScheduledTaskRun =
        ScheduledTaskRun(
            id = id,
            taskId = taskId,
            triggerSource = ScheduledTaskTriggerSource.fromWireValue(triggerSource),
            scheduledForAt = scheduledForAt,
            startedAt = startedAt,
            finishedAt = finishedAt,
            status = ScheduledTaskRunStatus.fromWireValue(status),
            summary = summary,
            notified = notified,
            archiveConversationKey = archiveConversationKey,
            modelLabel = modelLabel,
        )

    private fun ScheduledTaskRun.toEntity(): ScheduledTaskRunEntity =
        ScheduledTaskRunEntity(
            id = id,
            taskId = taskId,
            triggerSource = triggerSource.wireValue,
            scheduledForAt = scheduledForAt,
            startedAt = startedAt,
            finishedAt = finishedAt,
            status = status.wireValue,
            summary = summary,
            notified = notified,
            archiveConversationKey = archiveConversationKey,
            modelLabel = modelLabel,
        )
}
