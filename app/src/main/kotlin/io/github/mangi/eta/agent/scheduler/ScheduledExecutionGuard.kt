package io.github.mangi.eta.agent.scheduler

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 定时任务单任务防重入登记表。
 *
 * 占坑必须发生在执行协程启动之前（LAZY 占坑后 start），且释放必须用
 * [release] 的 `remove(key, value)` 语义：并发落败者即使走到清理路径，
 * 也删不掉胜者的条目。抽成纯逻辑是为了让并发双触发可单测锁定。
 */
internal class ScheduledExecutionRegistry<T> {
    private val activeByTaskId = ConcurrentHashMap<String, T>()

    /** 原子占坑：成功返回 true；已有执行在跑返回 false，调用方不得启动执行。 */
    fun claim(taskId: String, execution: T): Boolean =
        activeByTaskId.putIfAbsent(taskId, execution) == null

    /** 仅当登记的正是自己时才释放；落败者/迟到清理删不掉胜者条目。 */
    fun release(taskId: String, execution: T): Boolean =
        activeByTaskId.remove(taskId, execution)

    fun get(taskId: String): T? = activeByTaskId[taskId]

    fun contains(taskId: String): Boolean = activeByTaskId.containsKey(taskId)

    fun taskIds(): Set<String> = activeByTaskId.keys.toSet()
}

/**
 * 单次执行的终态单写门：正常完成、看门狗超时、用户取消、Detached、崩溃
 * 五条收尾路径竞争时，只有第一个 [tryClaim] 成功者能写终态记录；
 * 迟到结果（超时后才返回的 run 结果）拿不到门，按 runId 直接忽略。
 */
internal class ScheduledTerminalGate {
    private val claimed = AtomicBoolean(false)

    fun tryClaim(): Boolean = claimed.compareAndSet(false, true)

    val isClaimed: Boolean get() = claimed.get()
}
