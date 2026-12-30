package io.github.mangi.eta.data.repository

import android.content.Context
import androidx.room.Room
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskRun
import io.github.mangi.eta.data.model.ScheduledTaskRunStatus
import io.github.mangi.eta.data.model.ScheduledTaskSchedule
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import io.github.mangi.eta.data.model.ScheduledTaskTriggerSource
import io.github.mangi.eta.testsupport.EtaRobolectricTestRunner
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * claim/持久化/恢复回归：claim 与 RUNNING 记录同事务、Skip 先 claim、
 * finish 不二次推进、reconcile 不误标进程内活 run。
 */
@RunWith(EtaRobolectricTestRunner::class)
@Config(sdk = [36])
class ScheduledTaskRepositoryClaimTest {
    private var database: EtaDatabase? = null
    private lateinit var context: Context

    private val now0 = 1_700_000_000_000L
    private val intervalMs = 60 * 60_000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication() as Context
        val db = Room.inMemoryDatabaseBuilder(context, EtaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        database = db
        ScheduledTaskRepository.init(context)
        ScheduledTaskRepository.databaseOverride = db
        ScheduledTaskRepository.activeTaskIdsProvider = { emptySet() }
    }

    @After
    fun tearDown() {
        ScheduledTaskRepository.databaseOverride = null
        ScheduledTaskRepository.activeTaskIdsProvider = { emptySet() }
        database?.close()
    }

    private suspend fun intervalTask(id: String): ScheduledTask =
        ScheduledTaskRepository.saveTask(
            task = ScheduledTask(
                id = id,
                name = id,
                prompt = "prompt",
                enabled = true,
                schedule = ScheduledTaskSchedule(
                    kind = ScheduledTaskTriggerKind.INTERVAL,
                    intervalMinutes = 60,
                ),
            ),
            nowMs = now0,
            rescheduleAlarm = false,
            context = context,
        )

    @Test
    fun claimInsertsRunningRecordAndReconcileRecoversItAfterProcessDeath() = runBlocking {
        val task = intervalTask("claim-recover")
        val scheduledFor = task.nextRunAt!!
        assertEquals(now0 + intervalMs, scheduledFor)

        val claimed = ScheduledTaskRepository.claimScheduledOccurrence(
            task = task,
            scheduledForAt = scheduledFor,
            nowMs = scheduledFor,
            context = context,
        )
        assertNotNull(claimed)
        // claim 已推进排期，且 RUNNING 记录同事务落库。
        assertEquals(scheduledFor + intervalMs, claimed!!.nextRunAt)
        val runsAfterClaim = ScheduledTaskRepository.listRuns(task.id, context = context)
        assertEquals(1, runsAfterClaim.size)
        assertEquals(claimed.runId, runsAfterClaim.single().id)
        assertEquals(ScheduledTaskRunStatus.RUNNING, runsAfterClaim.single().status)
        assertEquals(scheduledFor, runsAfterClaim.single().scheduledForAt)

        // 重复 claim 同一排期失败，不再插入第二条记录。
        assertNull(
            ScheduledTaskRepository.claimScheduledOccurrence(
                task = task,
                scheduledForAt = scheduledFor,
                nowMs = scheduledFor,
                context = context,
            )
        )
        assertEquals(1, ScheduledTaskRepository.listRuns(task.id, context = context).size)

        // 模拟 claim 后进程死亡：reconcile 把悬空 RUNNING 标失败，排期不回滚。
        ScheduledTaskRepository.reconcileAfterRestartOrClockChange(
            nowMs = scheduledFor + 5_000L,
            recomputeAllSchedules = false,
            rescheduleAlarm = false,
            context = context,
        )
        val recovered = ScheduledTaskRepository.listRuns(task.id, context = context).single()
        assertEquals(ScheduledTaskRunStatus.FAILED, recovered.status)
        assertEquals(scheduledFor + 5_000L, recovered.finishedAt)
        val after = ScheduledTaskRepository.getTask(task.id, context)!!
        assertEquals(ScheduledTaskRunStatus.FAILED, after.lastStatus)
        assertEquals(scheduledFor + intervalMs, after.nextRunAt)
        assertTrue(after.enabled)
    }

    @Test
    fun concurrentSkipClaimsRecordOnlyOneSkippedRun() = runBlocking {
        val task = intervalTask("skip-concurrent")
        val scheduledFor = task.nextRunAt!!

        val results = listOf(
            async {
                ScheduledTaskRepository.claimAndRecordSkipped(
                    task = task,
                    scheduledForAt = scheduledFor,
                    triggerSource = ScheduledTaskTriggerSource.SCHEDULE,
                    reason = "skip-a",
                    nowMs = scheduledFor,
                    context = context,
                )
            },
            async {
                ScheduledTaskRepository.claimAndRecordSkipped(
                    task = task,
                    scheduledForAt = scheduledFor,
                    triggerSource = ScheduledTaskTriggerSource.SCHEDULE,
                    reason = "skip-b",
                    nowMs = scheduledFor,
                    context = context,
                )
            },
        ).awaitAll()

        assertEquals(listOf(false, true), results.sorted())
        val runs = ScheduledTaskRepository.listRuns(task.id, context = context)
        assertEquals(1, runs.size)
        assertEquals(ScheduledTaskRunStatus.SKIPPED, runs.single().status)
        // 排期只推进一次。
        assertEquals(
            scheduledFor + intervalMs,
            ScheduledTaskRepository.getTask(task.id, context)!!.nextRunAt,
        )
    }

    @Test
    fun finishDoesNotAdvanceScheduleAgainOrOverwriteMemo() = runBlocking {
        val task = intervalTask("finish-no-advance")
        val scheduledFor = task.nextRunAt!!
        val claimed = ScheduledTaskRepository.claimScheduledOccurrence(
            task = task,
            scheduledForAt = scheduledFor,
            nowMs = scheduledFor,
            context = context,
        )!!
        // 运行期间写入 memo，finish 不得整行回滚。
        assertTrue(
            ScheduledTaskRepository.updateMemo(task.id, "memo-during-run", scheduledFor + 1_000L, context)
        )

        val finishedAt = scheduledFor + 30 * 60_000L
        val commit = ScheduledTaskRepository.recordRunFinished(
            run = ScheduledTaskRun(
                id = claimed.runId,
                taskId = task.id,
                triggerSource = ScheduledTaskTriggerSource.SCHEDULE,
                scheduledForAt = scheduledFor,
                startedAt = scheduledFor,
                finishedAt = finishedAt,
                status = ScheduledTaskRunStatus.DELIVERED,
                summary = "done",
            ),
            advanceSchedule = true,
            nowMs = finishedAt,
            rescheduleAlarm = false,
            context = context,
        )
        assertNotNull(commit)
        // INTERVAL 周期锚定 claim 时刻，不因运行时长再推迟一整个间隔。
        assertEquals(scheduledFor + intervalMs, commit!!.task.nextRunAt)
        assertEquals("memo-during-run", commit.task.memo)
        assertEquals(ScheduledTaskRunStatus.DELIVERED, commit.task.lastStatus)
        assertFalse(commit.autoDisabledNow)
        // finish 复用 claim 的记录，不新增第二条。
        assertEquals(1, ScheduledTaskRepository.listRuns(task.id, context = context).size)
    }

    @Test
    fun reconcileDoesNotFailLiveRun() = runBlocking {
        val task = intervalTask("reconcile-live")
        val scheduledFor = task.nextRunAt!!
        val claimed = ScheduledTaskRepository.claimScheduledOccurrence(
            task = task,
            scheduledForAt = scheduledFor,
            nowMs = scheduledFor,
            context = context,
        )!!

        // 进程内仍在运行：改时区触发的 reconcile 不得误标、不覆盖已 claim 排期。
        ScheduledTaskRepository.activeTaskIdsProvider = { setOf(task.id) }
        ScheduledTaskRepository.reconcileAfterRestartOrClockChange(
            nowMs = scheduledFor + 5_000L,
            recomputeAllSchedules = true,
            rescheduleAlarm = false,
            context = context,
        )
        val run = ScheduledTaskRepository.getRun(claimed.runId, context)!!
        assertEquals(ScheduledTaskRunStatus.RUNNING, run.status)
        assertNull(run.finishedAt)
        val after = ScheduledTaskRepository.getTask(task.id, context)!!
        assertEquals(ScheduledTaskRunStatus.RUNNING, after.lastStatus)
        assertEquals(scheduledFor + intervalMs, after.nextRunAt)
    }

    @Test
    fun finishIsIdempotentAndStartedDoesNotOverwriteTerminalOrNotified() = runBlocking {
        val task = intervalTask("finish-idempotent")
        val scheduledFor = task.nextRunAt!!
        val claimed = ScheduledTaskRepository.claimScheduledOccurrence(
            task = task, scheduledForAt = scheduledFor, nowMs = scheduledFor, context = context,
        )!!
        val failed = ScheduledTaskRun(
            id = claimed.runId, taskId = task.id,
            triggerSource = ScheduledTaskTriggerSource.SCHEDULE,
            scheduledForAt = scheduledFor, startedAt = scheduledFor,
            finishedAt = scheduledFor + 1_000L,
            status = ScheduledTaskRunStatus.FAILED, summary = "boom", notified = true,
        )
        val first = ScheduledTaskRepository.recordRunFinished(failed, advanceSchedule = true, nowMs = scheduledFor + 1_000L, rescheduleAlarm = false, context = context)
        assertFalse(first!!.alreadyTerminal)
        // notified 只由 markNotified 列级回填，finish 本身不写。
        assertFalse(ScheduledTaskRepository.getRun(claimed.runId, context)!!.notified)
        ScheduledTaskRepository.markNotified(claimed.runId, context)
        // 重复 finish：alreadyTerminal 标记，不重复计数、不覆盖 notified、不推进排期。
        val dup = ScheduledTaskRepository.recordRunFinished(failed.copy(notified = false), advanceSchedule = true, nowMs = scheduledFor + 2_000L, rescheduleAlarm = false, context = context)
        assertTrue(dup!!.alreadyTerminal)
        // 迟到的 recordRunStarted：列级更新带 WHERE status='running'，覆盖不了终态。
        ScheduledTaskRepository.recordRunStarted(failed.copy(status = ScheduledTaskRunStatus.RUNNING, finishedAt = null, notified = false), context = context)
        val run = ScheduledTaskRepository.getRun(claimed.runId, context)!!
        assertEquals(ScheduledTaskRunStatus.FAILED, run.status)
        assertTrue(run.notified)
        val after = ScheduledTaskRepository.getTask(task.id, context)!!
        assertEquals(1, after.consecutiveFailures)
        assertEquals(scheduledFor + intervalMs, after.nextRunAt)
    }
}
