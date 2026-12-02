package io.github.mangi.eta.agent.display

import android.os.SystemClock

/**
 * 出帧节奏的两个共享开关。
 *
 * 早前这里还有一个 `paused`，注释写「胶囊暂停用」，但仪表盘（AgentDashboardView）
 * 是自绘 View，只有 ✕ / ← 一个按钮，从来没有暂停入口 —— 该字段只有读取点、没有写入点，
 * 属于死功能。留着只会让后来人以为「暂停」是实现的，现已删除。
 */
internal object VirtualScreenFrameGate {
    /** 最近一次向灵屏下发输入的时间：触屏后短时全速追帧，别让操作等下一拍。 */
    @Volatile
    var lastInputAt: Long = 0L

    /**
     * 查看页是否在前台：此时小窗降到半速出帧，避免两份整帧解码互抢 CPU。
     *
     * 写入点：TakeoverActivity 的 onResume / onPause（此前同样只有读取点）。
     */
    @Volatile
    var viewerForeground: Boolean = false

    fun markInput() {
        lastInputAt = SystemClock.elapsedRealtime()
    }

    fun sinceInputMs(): Long = SystemClock.elapsedRealtime() - lastInputAt
}
