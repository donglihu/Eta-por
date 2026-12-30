package io.github.mangi.eta.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
internal interface ScheduledTaskDao {
    @Query("SELECT * FROM scheduled_tasks ORDER BY enabled DESC, COALESCE(next_run_at, 9223372036854775807) ASC, updated_at DESC")
    fun observeTasks(): Flow<List<ScheduledTaskEntity>>

    @Query("SELECT * FROM scheduled_tasks WHERE id = :taskId LIMIT 1")
    fun observeTask(taskId: String): Flow<ScheduledTaskEntity?>

    @Query("SELECT * FROM scheduled_tasks ORDER BY enabled DESC, COALESCE(next_run_at, 9223372036854775807) ASC, updated_at DESC")
    suspend fun allTasks(): List<ScheduledTaskEntity>

    @Query("SELECT * FROM scheduled_tasks WHERE id = :taskId LIMIT 1")
    suspend fun getTask(taskId: String): ScheduledTaskEntity?

    @Query("SELECT * FROM scheduled_tasks WHERE enabled = 1 AND next_run_at IS NOT NULL ORDER BY next_run_at ASC LIMIT 1")
    suspend fun nextEnabledTask(): ScheduledTaskEntity?

    @Query("SELECT * FROM scheduled_tasks WHERE enabled = 1 AND next_run_at IS NOT NULL AND next_run_at <= :nowMs ORDER BY next_run_at ASC")
    suspend fun dueTasks(nowMs: Long): List<ScheduledTaskEntity>

    @Upsert
    suspend fun upsertTask(entity: ScheduledTaskEntity)

    @Query("UPDATE scheduled_tasks SET next_run_at = :nextRunAt WHERE id = :taskId AND enabled = 1 AND next_run_at = :scheduledForAt")
    suspend fun claimScheduledOccurrence(taskId: String, scheduledForAt: Long, nextRunAt: Long?): Int

    /**
     * claim/启动时只写运行状态列，不整行覆盖 memo/排期/enabled；
     * 且仅当该 run 仍为 running 时才写，迟到 started 不把已终态任务打回 running。
     */
    @Query(
        "UPDATE scheduled_tasks SET last_run_at = :startedAt, last_status = 'running', updated_at = :startedAt " +
            "WHERE id = :taskId AND EXISTS (SELECT 1 FROM scheduled_task_runs " +
            "WHERE id = :runId AND status = 'running')"
    )
    suspend fun markTaskRunStarted(taskId: String, runId: String, startedAt: Long)

    /** finish/skip 只写结果状态列；next_run_at 已由 claim 推进，这里绝不二次推进或覆盖用户改期。 */
    @Query(
        "UPDATE scheduled_tasks SET last_run_at = :lastRunAt, last_status = :lastStatus, " +
            "last_summary = :lastSummary, updated_at = :updatedAt WHERE id = :taskId"
    )
    suspend fun updateTaskRunFinished(
        taskId: String,
        lastRunAt: Long,
        lastStatus: String,
        lastSummary: String,
        updatedAt: Long,
    )

    @Query("UPDATE scheduled_tasks SET consecutive_failures = consecutive_failures + 1 WHERE id = :taskId")
    suspend fun incrementConsecutiveFailures(taskId: String)

    @Query("UPDATE scheduled_tasks SET consecutive_failures = 0 WHERE id = :taskId")
    suspend fun resetConsecutiveFailures(taskId: String)

    @Query(
        "UPDATE scheduled_tasks SET enabled = 0, next_run_at = NULL, auto_disabled_reason = :reason, " +
            "updated_at = :updatedAt WHERE id = :taskId"
    )
    suspend fun setAutoDisabled(taskId: String, reason: String, updatedAt: Long)

    @Query("UPDATE scheduled_tasks SET auto_disabled_reason = NULL WHERE id = :taskId")
    suspend fun clearAutoDisabledReason(taskId: String)

    /** ONCE 已 claim 完成：仅当排期仍为空（用户未在运行期间改期重排）才停用，不覆盖新排期。 */
    @Query(
        "UPDATE scheduled_tasks SET enabled = 0, updated_at = :updatedAt " +
            "WHERE id = :taskId AND next_run_at IS NULL"
    )
    suspend fun disableOneShotIfNoNextRun(taskId: String, updatedAt: Long): Int

    /** reconcile 重算排期只写 enabled/next_run_at 列。 */
    @Query(
        "UPDATE scheduled_tasks SET enabled = :enabled, next_run_at = :nextRunAt, updated_at = :updatedAt " +
            "WHERE id = :taskId"
    )
    suspend fun updateTaskSchedule(taskId: String, enabled: Boolean, nextRunAt: Long?, updatedAt: Long)

    /** reconcile 标中断只写状态列，且仅当任务仍停在 running（活 run 的 finish 已写终态则不覆盖）。 */
    @Query(
        "UPDATE scheduled_tasks SET last_status = 'failed', " +
            "last_summary = CASE WHEN last_summary = '' THEN :summary ELSE last_summary END, " +
            "updated_at = :updatedAt WHERE id = :taskId AND last_status = 'running'"
    )
    suspend fun markTaskInterrupted(taskId: String, summary: String, updatedAt: Long): Int

    /** reconcile 收尾悬空 run：仅 running 行可被标失败，已终态不覆盖。 */
    @Query(
        "UPDATE scheduled_task_runs SET status = 'failed', finished_at = :finishedAt, " +
            "summary = CASE WHEN summary = '' THEN :summary ELSE summary END " +
            "WHERE id = :runId AND status = 'running'"
    )
    suspend fun finishDanglingRun(runId: String, finishedAt: Long, summary: String): Int

    @Query("UPDATE scheduled_tasks SET memo = :memo, memo_updated_at = :updatedAt, updated_at = :updatedAt WHERE id = :taskId")
    suspend fun updateMemo(taskId: String, memo: String, updatedAt: Long)

    @Query("DELETE FROM scheduled_tasks WHERE id = :taskId")
    suspend fun deleteTask(taskId: String)

    @Query("SELECT * FROM scheduled_task_runs WHERE task_id = :taskId ORDER BY started_at DESC LIMIT :limit")
    fun observeRuns(taskId: String, limit: Int = 50): Flow<List<ScheduledTaskRunEntity>>

    /**
     * 每个任务最近一次带排期时刻的运行的排期时刻。
     *
     * 列表卡第二行要显示「那次运行对应的排期时刻」，只有运行记录知道准确值；
     * 按任务取最大值即可（排期时刻随时间单调推进），不额外建表也不改 schema。
     */
    @Query(
        "SELECT task_id AS taskId, MAX(scheduled_for_at) AS scheduledForAt " +
            "FROM scheduled_task_runs WHERE scheduled_for_at IS NOT NULL GROUP BY task_id"
    )
    fun observeLatestScheduledMoments(): Flow<List<ScheduledTaskScheduleMoment>>

    @Query("SELECT * FROM scheduled_task_runs WHERE task_id = :taskId ORDER BY started_at DESC LIMIT :limit")
    suspend fun listRuns(taskId: String, limit: Int = 50): List<ScheduledTaskRunEntity>

    @Query("SELECT * FROM scheduled_task_runs WHERE id = :runId LIMIT 1")
    suspend fun getRun(runId: String): ScheduledTaskRunEntity?

    @Query("SELECT * FROM scheduled_task_runs WHERE status = 'running'")
    suspend fun runningRuns(): List<ScheduledTaskRunEntity>

    @Upsert
    suspend fun upsertRun(entity: ScheduledTaskRunEntity)

    /** 首次落库用：已存在（claim 已插入）则忽略，绝不整行覆盖终态/notified。 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertRunIgnore(entity: ScheduledTaskRunEntity): Long

    /**
     * recordRunStarted 补字段：只更新仍在 running 的行，且不写 status/finished_at/notified，
     * 迟到的 started 回调覆盖不了已落的终态与通知标记。
     */
    @Query(
        "UPDATE scheduled_task_runs SET trigger_source = :triggerSource, " +
            "scheduled_for_at = :scheduledForAt, started_at = :startedAt, summary = :summary, " +
            "archive_conversation_key = :archiveConversationKey, model_label = :modelLabel " +
            "WHERE id = :runId AND status = 'running'"
    )
    suspend fun updateRunStartedFields(
        runId: String,
        triggerSource: String,
        scheduledForAt: Long?,
        startedAt: Long,
        summary: String,
        archiveConversationKey: String?,
        modelLabel: String,
    ): Int

    /**
     * finish 列级更新：只写终态列且仅 running 行可转终态，不抹
     * archive_conversation_key/model_label/notified（notified 由 markNotified 回填）。
     */
    @Query(
        "UPDATE scheduled_task_runs SET finished_at = :finishedAt, status = :status, " +
            "summary = :summary WHERE id = :runId AND status = 'running'"
    )
    suspend fun updateRunFinishedFields(runId: String, finishedAt: Long?, status: String, summary: String): Int

    /** 通知成功后列级回填 notified，不整行覆盖。 */
    @Query("UPDATE scheduled_task_runs SET notified = 1 WHERE id = :runId")
    suspend fun markNotified(runId: String): Int

    @Query(
        "DELETE FROM scheduled_task_runs WHERE task_id = :taskId AND id NOT IN (" +
            "SELECT id FROM scheduled_task_runs WHERE task_id = :taskId ORDER BY started_at DESC LIMIT :keepCount" +
            ")"
    )
    suspend fun trimRuns(taskId: String, keepCount: Int = 100)

    /** 备份恢复用：整体替换前先清空。 */
    @Query("DELETE FROM scheduled_tasks")
    suspend fun deleteAllTasks()

    @Query("DELETE FROM scheduled_task_runs")
    suspend fun deleteAllRuns()
}
