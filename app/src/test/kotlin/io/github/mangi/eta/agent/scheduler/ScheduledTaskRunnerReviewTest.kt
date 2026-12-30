package io.github.mangi.eta.agent.scheduler

import android.content.Context
import androidx.room.Room
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskRun
import io.github.mangi.eta.data.model.ScheduledTaskRunStatus
import io.github.mangi.eta.data.model.ScheduledTaskSchedule
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import io.github.mangi.eta.data.model.ScheduledTaskTriggerSource
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import io.github.mangi.eta.testsupport.EtaRobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 78eac39 语义的 Runner 层回归（与 ScheduledTaskRepositoryClaimTest 去重）：
 * ClaimTest 已覆盖重复 finish 的 alreadyTerminal、markNotified 回填、迟到
 * started 不覆盖终态行；这里只补它没覆盖的 Runner 入口与任务状态列行为。
 */
@RunWith(EtaRobolectricTestRunner::class)
@Config(sdk = [36])
class ScheduledTaskRunnerReviewTest {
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

    private suspend fun claimedRun(task: ScheduledTask): String =
        ScheduledTaskRepository.claimScheduledOccurrence(
            task = task,
            scheduledForAt = task.nextRunAt!!,
            nowMs = task.nextRunAt!!,
            context = context,
        )!!.runId

    @Test
    fun manualOverlapWritesNoRecordAndDoesNotPolluteLastStatus() = runBlocking {
        val task = intervalTask("manual-overlap")
        val winnerRunId = claimedRun(task)
        val release = seedActiveExecution(task.id, winnerRunId)
        try {
            val launched = invokeLaunchExecution(
                task = task,
                triggerSource = ScheduledTaskTriggerSource.MANUAL,
                scheduledForAt = null,
                advanceSchedule = false,
                claimedRunId = null,
            )
            assertEquals(false, launched)
        } finally {
            release()
        }
        val runs = ScheduledTaskRepository.listRuns(task.id, context = context)
        assertEquals(1, runs.size)
        assertEquals(ScheduledTaskRunStatus.RUNNING, runs.single().status)
        assertEquals(
            ScheduledTaskRunStatus.RUNNING,
            ScheduledTaskRepository.getTask(task.id, context)!!.lastStatus,
        )
    }

    @Test
    fun claimedOverlapFinishesClaimedRunAsSkippedWithoutExtraRecord() = runBlocking {
        val task = intervalTask("claimed-overlap")
        val winnerRunId = claimedRun(task)
        // 第二个排期已被 claim（RUNNING 记录在库），但同任务仍有执行在跑。
        val loserRunId = "sched-loser-claimed"
        ScheduledTaskRepository.recordRunStarted(
            ScheduledTaskRun(
                id = loserRunId,
                taskId = task.id,
                triggerSource = ScheduledTaskTriggerSource.SCHEDULE,
                scheduledForAt = task.nextRunAt,
                startedAt = now0 + intervalMs,
                status = ScheduledTaskRunStatus.RUNNING,
            ),
            context = context,
        )
        val release = seedActiveExecution(task.id, winnerRunId)
        try {
            val launched = invokeLaunchExecution(
                task = task,
                triggerSource = ScheduledTaskTriggerSource.SCHEDULE,
                scheduledForAt = task.nextRunAt,
                advanceSchedule = true,
                claimedRunId = loserRunId,
            )
            assertEquals(false, launched)
        } finally {
            release()
        }
        // 已 claim 的记录同 runId 转 SKIPPED，不新增第三条、不二次推进排期。
        val runs = ScheduledTaskRepository.listRuns(task.id, context = context)
        assertEquals(2, runs.size)
        assertEquals(
            ScheduledTaskRunStatus.SKIPPED,
            ScheduledTaskRepository.getRun(loserRunId, context)!!.status,
        )
        assertEquals(
            ScheduledTaskRunStatus.RUNNING,
            ScheduledTaskRepository.getRun(winnerRunId, context)!!.status,
        )
        assertEquals(
            now0 + 2 * intervalMs,
            ScheduledTaskRepository.getTask(task.id, context)!!.nextRunAt,
        )
    }

    @Test
    fun finishDoesNotWipeArchiveKeyOrModelLabel() = runBlocking {
        val task = intervalTask("finish-keeps-archive")
        val runId = claimedRun(task)
        ScheduledTaskRepository.recordRunStarted(
            ScheduledTaskRun(
                id = runId,
                taskId = task.id,
                triggerSource = ScheduledTaskTriggerSource.SCHEDULE,
                scheduledForAt = task.nextRunAt,
                startedAt = now0 + intervalMs,
                status = ScheduledTaskRunStatus.RUNNING,
                archiveConversationKey = "task-${task.id}",
                modelLabel = "provider / model",
            ),
            context = context,
        )
        ScheduledTaskRepository.recordRunFinished(
            ScheduledTaskRun(
                id = runId,
                taskId = task.id,
                triggerSource = ScheduledTaskTriggerSource.SCHEDULE,
                scheduledForAt = task.nextRunAt,
                startedAt = now0 + intervalMs,
                finishedAt = now0 + intervalMs + 1_000L,
                status = ScheduledTaskRunStatus.FAILED,
                summary = "crash",
            ),
            advanceSchedule = true,
            nowMs = now0 + intervalMs + 1_000L,
            rescheduleAlarm = false,
            context = context,
        )
        val run = ScheduledTaskRepository.getRun(runId, context)!!
        assertEquals("task-${task.id}", run.archiveConversationKey)
        assertEquals("provider / model", run.modelLabel)
    }

    @Test
    fun lateStartedDoesNotRegressTaskLastStatusToRunning() = runBlocking {
        val task = intervalTask("late-started")
        val runId = claimedRun(task)
        ScheduledTaskRepository.recordRunFinished(
            ScheduledTaskRun(
                id = runId,
                taskId = task.id,
                triggerSource = ScheduledTaskTriggerSource.SCHEDULE,
                scheduledForAt = task.nextRunAt,
                startedAt = now0 + intervalMs,
                finishedAt = now0 + intervalMs + 1_000L,
                status = ScheduledTaskRunStatus.FAILED,
                summary = "boom",
            ),
            advanceSchedule = true,
            nowMs = now0 + intervalMs + 1_000L,
            rescheduleAlarm = false,
            context = context,
        )
        ScheduledTaskRepository.recordRunStarted(
            ScheduledTaskRun(
                id = runId,
                taskId = task.id,
                triggerSource = ScheduledTaskTriggerSource.SCHEDULE,
                scheduledForAt = task.nextRunAt,
                startedAt = now0 + intervalMs,
                status = ScheduledTaskRunStatus.RUNNING,
            ),
            context = context,
        )
        // ClaimTest 已断言记录行不回退；这里补任务状态列不回退。
        assertEquals(
            ScheduledTaskRunStatus.FAILED,
            ScheduledTaskRepository.getTask(task.id, context)!!.lastStatus,
        )
    }

    // ---- Runner 私有入口的反射桥（只改测试、不改生产代码） ----

    private fun seedActiveExecution(taskId: String, runId: String): () -> Unit {
        val registryField = ScheduledTaskRunner::class.java
            .getDeclaredField("activeExecutions").apply { isAccessible = true }
        val registry = registryField.get(ScheduledTaskRunner)
        val activeClass = Class.forName(
            "io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner\$ActiveExecution"
        )
        val constructor = activeClass.declaredConstructors
            .maxByOrNull { it.parameterCount }!!
            .apply { isAccessible = true }
        val args = constructor.parameterTypes.map { type ->
            when {
                type == String::class.java -> taskId
                Job::class.java.isAssignableFrom(type) -> Job()
                type == AtomicBoolean::class.java -> AtomicBoolean(false)
                else -> type.getDeclaredConstructor().newInstance()
            }
        }.toMutableList()
        args[1] = runId
        val active = constructor.newInstance(*args.toTypedArray())
        val claim = registry.javaClass.getMethod("claim", String::class.java, Any::class.java)
        assertTrue(claim.invoke(registry, taskId, active) as Boolean)
        val releaseMethod = registry.javaClass
            .getMethod("release", String::class.java, Any::class.java)
        return { releaseMethod.invoke(registry, taskId, active) }
    }

    private fun invokeLaunchExecution(
        task: ScheduledTask,
        triggerSource: ScheduledTaskTriggerSource,
        scheduledForAt: Long?,
        advanceSchedule: Boolean,
        claimedRunId: String?,
    ): Boolean {
        val method = ScheduledTaskRunner::class.java.declaredMethods
            .first { it.name == "launchExecution" }
            .apply { isAccessible = true }
        val resultRef = AtomicReference<Result<Boolean>?>()
        val latch = CountDownLatch(1)
        val continuation = object : Continuation<Boolean> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Boolean>) {
                resultRef.set(result)
                latch.countDown()
            }
        }
        // 参数顺序：context, task, triggerSource, scheduledForAt,
        // advanceSchedule, claimedRunId, continuation。
        val args = arrayOf<Any?>(
            context, task, triggerSource, scheduledForAt,
            advanceSchedule, claimedRunId, continuation,
        )
        val returned = method.invoke(ScheduledTaskRunner, *args)
        if (returned is Boolean) return returned
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        return resultRef.get()!!.getOrThrow()
    }
}
