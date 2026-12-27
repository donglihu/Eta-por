package io.github.mangi.eta.data.db

import android.content.Context
import androidx.room.Room
import io.github.mangi.eta.testsupport.EtaRobolectricTestRunner
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(EtaRobolectricTestRunner::class)
@Config(sdk = [36])
class ScheduledTaskDaoClaimTest {
    private var database: EtaDatabase? = null

    @After
    fun tearDown() {
        database?.close()
    }

    @Test
    fun claimIsConditionalAndAnOccurrenceCanOnlyBeClaimedOnce() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        val db = Room.inMemoryDatabaseBuilder(context, EtaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        database = db
        val dao = db.scheduledTaskDao()
        val scheduledFor = 1_700_000_000_000L
        val advancedTo = scheduledFor + 60_000L

        dao.upsertTask(task(id = "matching", enabled = true, nextRunAt = scheduledFor))
        dao.upsertTask(task(id = "disabled", enabled = false, nextRunAt = scheduledFor))
        dao.upsertTask(task(id = "stale", enabled = true, nextRunAt = scheduledFor + 1L))

        assertEquals(1, dao.claimScheduledOccurrence("matching", scheduledFor, advancedTo))
        assertEquals("duplicate alarm is already claimed", 0,
            dao.claimScheduledOccurrence("matching", scheduledFor, advancedTo))
        assertEquals("disabled task is not claimable", 0,
            dao.claimScheduledOccurrence("disabled", scheduledFor, advancedTo))
        assertEquals("stale alarm does not match the current occurrence", 0,
            dao.claimScheduledOccurrence("stale", scheduledFor, advancedTo))
        assertEquals("unknown task id is not claimable", 0,
            dao.claimScheduledOccurrence("missing", scheduledFor, advancedTo))

        assertEquals(advancedTo, dao.getTask("matching")?.nextRunAt)
        assertEquals(scheduledFor, dao.getTask("disabled")?.nextRunAt)
        assertEquals(scheduledFor + 1L, dao.getTask("stale")?.nextRunAt)
    }

    private fun task(id: String, enabled: Boolean, nextRunAt: Long) = ScheduledTaskEntity(
        id = id,
        name = id,
        prompt = "prompt",
        enabled = enabled,
        triggerKind = "schedule",
        scheduleJson = "{}",
        misfirePolicy = "skip",
        misfireWindowMinutes = 0,
        quietHoursJson = "{}",
        deliveryMode = "none",
        sessionMode = "dedicated",
        dedicatedConversationKey = null,
        modelId = null,
        reasoningEffort = null,
        capabilitiesJson = "[]",
        timeoutSeconds = 60,
        memo = "",
        memoUpdatedAt = 0L,
        nextRunAt = nextRunAt,
        lastRunAt = null,
        lastStatus = null,
        lastSummary = "",
        consecutiveFailures = 0,
        autoDisabledReason = null,
        createdAt = 0L,
        updatedAt = 0L,
    )
}
