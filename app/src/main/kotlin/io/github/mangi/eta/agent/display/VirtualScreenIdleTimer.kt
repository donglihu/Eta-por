package io.github.mangi.eta.agent.display

import io.github.mangi.eta.data.model.VirtualScreenIdleTimeout

/**
 * 空闲回收判据：**只有真正在跑的 run 才算「忙」**，观看态不算。
 *
 * 早前 App 侧把 `watchProfile != null`（浮窗展开／贴边折叠／接管页）也算进 `activeRun`，
 * 于是「任务结束但浮窗还留着」时 helper 收到的永远是 `activeRun=true`，
 * 本对象的 [expired] 恒为 false —— 屏与唤醒锁一路常驻到 4 小时兜底，
 * 用户侧表现就是「任务结束灵屏不销毁」。
 *
 * 现在分两档：
 * - [running]：有 run 持有租约，永不回收；
 * - [watching]：没 run 但有人在看（浮窗／接管页）。给一段宽限 [WATCH_GRACE_FACTOR] 倍的空闲时间，
 *   用户真的离开（浮窗收起／接管页退出）后立刻回到普通阈值。
 *
 * 空闲阈值 0（永不关闭）依旧不回收。
 */
internal class VirtualScreenIdleTimer(
    minutes: Int,
    private val now: () -> Long,
    active: Boolean = false,
    watched: Boolean = false,
) {
    private var timeoutMinutes = VirtualScreenIdleTimeout.normalize(minutes)
    private var running = active
    private var watching = watched
    private var lastActivity = now()

    @Synchronized
    fun update(minutes: Int, active: Boolean, watched: Boolean = false) {
        timeoutMinutes = VirtualScreenIdleTimeout.normalize(minutes)
        if (running != active) lastActivity = now()
        running = active
        watching = watched
    }

    @Synchronized
    fun touch() { lastActivity = now() }

    /** 当前生效阈值（毫秒）：有人看时放宽 [WATCH_GRACE_FACTOR] 倍；0 表示永不回收。 */
    private fun effectiveWindowMs(): Long {
        if (timeoutMinutes <= 0) return 0L
        val factor = if (watching) WATCH_GRACE_FACTOR else 1
        return timeoutMinutes * 60_000L * factor
    }

    @Synchronized
    fun expired(): Boolean {
        if (running) return false
        val window = effectiveWindowMs()
        if (window <= 0L) return false
        return now() - lastActivity >= window
    }

    companion object {
        /** 观看态的宽限倍数：默认 5 分钟阈值下留 25 分钟给用户回头看结果。 */
        const val WATCH_GRACE_FACTOR = 5
    }
}
