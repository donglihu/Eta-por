package io.github.mangi.eta.agent.display

import android.content.Context
import android.os.SystemClock
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * 触屏输入专用通道：单线程串行下发，只在队尾合并连续拖动。
 * 以前每个触摸事件各起一个协程各自抢管道，拖动时几十条请求互相排队，
 * 手感就是"慢半拍"；现在按下即发、拖动只留最新一跳。
 */
internal object VirtualScreenInputPump {
    private class Item(
        val context: Context,
        val sessionId: String,
        val args: JSONObject,
        val onResult: ((Boolean) -> Unit)?,
    )

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "xaw-input").apply { isDaemon = true }
    }
    private val lock = Any()
    private val queue = java.util.ArrayDeque<Item>()
    private var running = false

    fun submit(context: Context, sessionId: String, args: JSONObject, onResult: ((Boolean) -> Unit)? = null) {
        VirtualScreenFrameGate.markInput()
        // 注入可追溯：坐标落区问题是灵屏最难查的一类 bug（如滑进了系统手势区）。
        VscrDiag.line(
            "注入 " + args.optString("action") +
                " x=" + args.optInt("x") + " y=" + args.optInt("y") +
                " x1=" + args.optInt("x1") + " y1=" + args.optInt("y1") +
                " x2=" + args.optInt("x2") + " y2=" + args.optInt("y2") +
                " dur=" + args.optInt("durationMs")
        )
        val item = Item(context.applicationContext, sessionId, args, onResult)
        synchronized(lock) {
            if (args.optString("action") == "swipe") {
                val last = queue.peekLast()
                if (last != null && last.args.optString("action") == "swipe") queue.pollLast()
            }
            queue.addLast(item)
            if (running) return
            running = true
        }
        executor.execute { drain() }
    }

    private fun drain() {
        while (true) {
            val item = synchronized(lock) {
                val head = queue.pollFirst()
                if (head == null) running = false
                head
            } ?: return
            dispatchWithRetry(item)
        }
    }

    /**
     * 下发一条输入；遇到「屏正被 AI 工具占着」在**固定总预算**内重投，不丢用户的手势。
     *
     * 早前这里 `getOrDefault(false)` 后直接 `onResult?.invoke(ok)` 就结束，
     * 而调用方（浮窗／接管页）都不消费这个布尔，于是 AI 持锁期间的每一次点击
     * 都是「静默丢弃」——用户侧表现就是「AI 操作时人工点不动」。
     *
     * 预算语义（与旧实现的差别，别再按旧注释理解）：
     * - 单条输入最多占用 [BUSY_RETRY_BUDGET_MS]（600ms）墙钟，从进入本函数开始计时；
     * - 每次尝试最多等锁 [BUSY_LOCK_WAIT_MS]（150ms），且不超过剩余预算；
     * - 尝试次数上限 [MAX_BUSY_ATTEMPTS]（含首次尝试）；
     * - 三条任一耗尽立刻放弃并回 false，绝不再出现「2.2s 后才无声失败」的尾巴。
     */
    private fun dispatchWithRetry(item: Item) {
        val action = item.args.optString("action")
        val phase = item.args.optString("phase")
        val deadline = SystemClock.elapsedRealtime() + BUSY_RETRY_BUDGET_MS
        /*
         * 代际基线：每次非 move 的人工输入真正注入前会 +1。
         * 重投前若发现它已经变了，说明这段时间里界面已被别的人工输入推进过，
         * 再补发这条旧事件只会落到新界面上（典型：连点两次，第二次补发点到了新页面）。
         */
        val baseGeneration = VirtualScreenSession.manualInputGenerationFor(item.sessionId)
        var attempt = 0
        while (true) {
            attempt++
            // attempt 先自增再判丢弃：首次进入时 attempt==1，条件为 false，首帧照常注入。
            if (dropTouchMoveOnRetry(action, phase, attempt)) {
                VscrDiag.line("注入丢弃 touch/move：重投轮不重放中间帧 attempt=" + attempt)
                item.onResult?.invoke(false)
                return
            }
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) {
                VscrDiag.line(
                    "注入放弃 action=" + action + " code=BUSY_BUDGET_EXHAUSTED 尝试=" + attempt
                )
                item.onResult?.invoke(false)
                return
            }
            val lockWait = minOf(remaining, BUSY_LOCK_WAIT_MS)
            val result = runCatching {
                VirtualScreenSession.inputForViewer(item.context, item.sessionId, item.args, lockWait)
            }.onFailure {
                VscrDiag.line("注入异常 action=" + action + " type=" + it.javaClass.simpleName)
            }.getOrNull()
            if (result == null) {
                item.onResult?.invoke(false)
                return
            }
            val payload = runCatching { JSONObject(result.content) }.getOrNull()
            val ok = payload?.optBoolean("ok") == true
            val code = payload?.optString("code").orEmpty()
            if (ok || code != "VIRTUAL_SCREEN_BUSY") {
                if (!ok) {
                    // 非 busy 的失败必须留痕，否则「点了没反应」永远查不到原因。
                    VscrDiag.line("注入失败 action=" + action + " code=" + code.ifBlank { "UNKNOWN" } + " 尝试=" + attempt)
                }
                item.onResult?.invoke(ok)
                return
            }
            if (attempt >= MAX_BUSY_ATTEMPTS) {
                VscrDiag.line("注入放弃 action=" + action + " code=VIRTUAL_SCREEN_BUSY 尝试=" + attempt)
                item.onResult?.invoke(false)
                return
            }
            if (baseGeneration != null) {
                val nowGeneration = VirtualScreenSession.manualInputGenerationFor(item.sessionId)
                if (nowGeneration != null && nowGeneration != baseGeneration) {
                    VscrDiag.line(
                        "注入放弃 action=" + action + " code=SCREEN_CHANGED 尝试=" + attempt +
                            " 代际=" + baseGeneration + "→" + nowGeneration
                    )
                    item.onResult?.invoke(false)
                    return
                }
            }
            val backoff = BUSY_RETRY_DELAY_MS * attempt
            val sleep = minOf(backoff, deadline - SystemClock.elapsedRealtime())
            if (sleep <= 0L) {
                VscrDiag.line("注入放弃 action=" + action + " code=BUSY_BUDGET_EXHAUSTED 尝试=" + attempt)
                item.onResult?.invoke(false)
                return
            }
            try {
                Thread.sleep(sleep)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                item.onResult?.invoke(false)
                return
            }
        }
    }

    /**
     * 单条人工输入抢锁的总预算（ms）。
     *
     * 600ms 是「用户还觉得是即时响应」的上限；超了就丢弃，让后续手势重新排队，
     * 而不是把一条过期事件拖到 2s 后再注入。
     */
    private const val BUSY_RETRY_BUDGET_MS = 600L

    /** 单次尝试等屏锁的上限：远小于 AI 工具持锁的 15s，只为「AI 恰好在收尾」这种短窗口让路。 */
    private const val BUSY_LOCK_WAIT_MS = 150L

    /** 单条输入最多尝试次数（含首次），不是「重投次数」。 */
    private const val MAX_BUSY_ATTEMPTS = 3

    /** 线性退避基数：第 n 次重投前等 n×100ms，仍受总预算压制。 */
    private const val BUSY_RETRY_DELAY_MS = 100L
}

/**
 * 重投轮是否该丢弃这条输入。
 *
 * 只有 `touch` 的 `move` 帧、且**不是首次尝试**时才丢：
 * - 首次尝试必须注入，否则连续手势（拖动／滚动／滑块／拖拽排序）退化成「只投 down/up」；
 * - 重投轮丢弃，因为 move 是相对上一跳的位移，等锁 600ms 后补发的 move 早已对不上手指
 *   真实位置，补发只会把灵屏里的手指拉回旧坐标（拖动一顿、回弹）。
 *
 * 抽成纯函数是为了能被单测直接钉住「首次不丢、重投丢」这条语义。
 */
internal fun dropTouchMoveOnRetry(action: String, phase: String, attempt: Int): Boolean =
    action == "touch" && phase == "move" && attempt > 1
