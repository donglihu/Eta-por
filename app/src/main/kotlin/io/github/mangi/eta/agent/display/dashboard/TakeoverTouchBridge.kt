package io.github.mangi.eta.agent.display.dashboard

import android.content.Context
import android.view.MotionEvent
import io.github.mangi.eta.agent.display.VirtualScreenInputPump
import io.github.mangi.eta.agent.display.VirtualScreenViewport
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/**
 * 注入门。AI 侧每次注入前问一句，用户接管期间一律拒绝。
 *
 * 接线点：`VirtualScreenSession.execute()` 里 `action in setOf("tap","swipe","touch","long_press")`
 * 且调用方是模型（`manual == false`）时 `require(AgentInjectionGate.isOpen(runId))`，
 * 被拦时返回 `USER_TAKEOVER`，让模型知道「人接手了，先等」。
 */
internal object AgentInjectionGate {
    /**
     * 正在被人工接管的 run 集合。
     *
     * 早前这里是单个 `forcedClosed: AtomicBoolean` + 全局 `currentMode()` 判定，
     * 于是「用户接管 A 屏」会把进程里**所有**会话的 AI 注入一起拒掉
     * （`USER_TAKEOVER`），并发的 B 屏任务被误伤。
     * 现在按 run 定向：只有被接管的那一个 run 封门。
     */
    private val closedRuns = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun close(runId: String) {
        if (runId.isNotBlank()) closedRuns.add(runId)
    }

    fun open(runId: String) {
        if (runId.isNotBlank()) closedRuns.remove(runId)
    }

    /** 清空全部门：会话关闭时兜底，避免陈旧 run 永久封门。 */
    fun clear() {
        closedRuns.clear()
    }

    /**
     * 这个 run 的门是否放行。
     *
     * 只认「这个 run 自己有没有被接管」，不再看全局 mode —— 全局判定正是
     * 误伤其它会话的根因。任务挂起、空闲、结束都不封。
     *
     * runId 为空表示调用方无法归属到具体 run：放行。宁可少封一次，
     * 也不要把整条注入面焊死（2026102703 实测踩到过焊死）。
     */
    fun isOpen(runId: String?): Boolean {
        if (runId.isNullOrBlank()) return true
        return runId !in closedRuns
    }
}

/**
 * 接管触摸桥：把悬浮窗上的手指动作，按 1:1 映射回 VirtualDisplay 并注入。
 *
 * 关键行为：
 * - 一切坐标经 [VirtualScreenViewport] 换算，FIT_CENTER 的留白区不参与（返回 false 让窗口拖动接管）；
 * - 用户一按下就抢占控制权（`onPreempt`），再补这一帧 DOWN，避免 AI 与人的手势互相踩；
 * - MOVE 只保留最新一格（[pendingMove]），拖动时不会把队列撑爆，也不会出现「慢半拍」；
 * - 抬指/取消/多指一律做手势收尾，绝不留半截 DOWN 在灵屏里。
 */
internal class TakeoverTouchBridge(
    private val context: Context,
    private val sessionId: String,
    private val stateSnapshot: () -> AgentDashboardState,
    private val onPreempt: () -> Unit,
) {
    private var viewport: VirtualScreenViewport? = null
    private val pendingMove = AtomicReference<VirtualScreenViewport.Point?>(null)
    private val moving = AtomicBoolean(false)
    private val pressed = AtomicBoolean(false)
    private var lastPoint: VirtualScreenViewport.Point? = null

    fun updateLayout(viewWidth: Int, viewHeight: Int, displayWidth: Int, displayHeight: Int) {
        viewport = VirtualScreenViewport.fit(viewWidth, viewHeight, displayWidth, displayHeight)
    }

    fun mapPoint(x: Float, y: Float, clamp: Boolean = false): VirtualScreenViewport.Point? =
        viewport?.toDisplay(x, y, clamp)

    /** 供上层做「点哪儿了」的调试与可视化。 */
    fun isPressed(): Boolean = pressed.get()

    fun onTouchEvent(event: MotionEvent): Boolean {
        val vp = viewport ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val point = vp.toDisplay(event.x, event.y) ?: return false
                if (!stateSnapshot().mode.inputOwnedByUser) onPreempt()
                pressed.set(true)
                lastPoint = point
                submit("down", point)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!pressed.get()) return false
                val point = vp.toDisplay(event.x, event.y, clamp = true) ?: return true
                lastPoint = point
                pendingMove.set(point)
                pumpMoves()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!pressed.compareAndSet(true, false)) return false
                pendingMove.set(null)
                val point = vp.toDisplay(event.x, event.y, clamp = true) ?: lastPoint
                if (point != null) {
                    submit(if (event.actionMasked == MotionEvent.ACTION_CANCEL) "cancel" else "up", point)
                }
                lastPoint = null
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // 单指协议，多指只做收尾：不留半截 DOWN 给灵屏。
                val point = lastPoint
                if (pressed.compareAndSet(true, false) && point != null) submit("cancel", point)
                return true
            }
        }
        return false
    }

    /** 交还控制权前把在飞手势收干净。 */
    fun cancelInflight() {
        pendingMove.set(null)
        val point = lastPoint
        if (pressed.compareAndSet(true, false) && point != null) submit("cancel", point)
        lastPoint = null
    }

    private fun pumpMoves() {
        if (!moving.compareAndSet(false, true)) return
        val point = pendingMove.getAndSet(null)
        if (point == null) {
            moving.set(false)
            return
        }
        submit("move", point) {
            moving.set(false)
            if (pendingMove.get() != null) pumpMoves()
        }
    }

    private fun submit(
        phase: String,
        point: VirtualScreenViewport.Point,
        onDone: ((Boolean) -> Unit)? = null,
    ) {
        val args = JSONObject()
            .put("action", "touch")
            .put("phase", phase)
            .put("x", point.x)
            .put("y", point.y)
        VirtualScreenInputPump.submit(context, sessionId, args, onDone)
    }
}
