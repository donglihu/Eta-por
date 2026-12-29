package io.github.mangi.eta.agent.tool

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 计划批准的结果：由运行侧向用户发确认卡后回填，模型据此决定执行还是改计划。
 */
internal sealed interface PlanApprovalOutcome {
    /** 用户点「确认执行」：放闸，按清单推进。 */
    data object Approved : PlanApprovalOutcome

    /** 用户点「修改计划」或在卡上写了修改意见：不放闸，模型按反馈改清单后重交。 */
    data class Revise(val feedback: String) : PlanApprovalOutcome

    /** 超时无人应答 / 卡被收起 / 通道不可用：不放闸，也不要自动重试刷卡。 */
    data class Unavailable(val reason: String) : PlanApprovalOutcome
}

/**
 * 计划闸门的轮次状态。
 *
 * 闸门要回答三个问题：
 *
 * 1. 这一轮能不能动副作用工具——没提交清单之前不能；
 * 2. 什么时候重新要求清单——**每一轮用户输入**，而不是每次 run 一次；
 * 3. 开了「批准后执行」时，清单交了但用户还没确认，能不能动——不能，
 *    只读照常放行，副作用等批准（[awaitingApproval]）。
 *
 * 第 2 点是曾经的缺口：闸门按 run 武装，运行中用户插话注入的新轮次不再受约束，
 * 表现就是「Plan 模式开着，多轮对话后不生效」。所以 [armForNewUserTurn] 由循环在注入
 * 用户补充指令时调用，返回值表示「上一轮确实交过清单」——界面据此清空旧清单。
 *
 * 第 3 点默认关（[approvalRequired]=false 时交清单即放闸，与历史行为一致）：
 * 现有用户已经习惯交清单直接执行，默认改成每轮弹卡会打断无人值守与连贯执行，
 * 所以批准模式由设置显式开启。
 */
internal class PlanGate(
    val active: Boolean,
    /** 「批准后执行」：交清单后暂停等用户确认，确认前副作用工具继续被挡。 */
    val approvalRequired: Boolean = false,
) {
    private val submitted = AtomicBoolean(false)
    private val approved = AtomicBoolean(!approvalRequired)

    /** 上次为哪份清单发过确认卡（步骤 JSON 指纹）：同清单重交不重复刷卡，改过才再问。 */
    private val lastApprovalFingerprint = AtomicReference<String?>(null)

    /** 本轮是否已经交过清单且（需要时）已获批准：副作用工具的放行条件。 */
    val isReleased: Boolean
        get() = !active || (submitted.get() && approved.get())

    /** 清单已交、但还在等用户批准：与「还没交清单」区分，拒绝文案不同。 */
    val awaitingApproval: Boolean
        get() = active && approvalRequired && submitted.get() && !approved.get()

    /** `update_plan` 真正接收了清单：只有合法清单才算提交，参数错误继续挡。 */
    fun onPlanAccepted() {
        if (!active) return
        submitted.set(true)
        if (!approvalRequired) approved.set(true)
    }

    /**
     * 这份清单是否需要（再）发一次确认卡。
     *
     * 已批准后执行阶段的状态回写不再问；被要求修改/超时后原样重交同一份清单也不再问
     * （避免模型刷卡），清单内容变了才重新问。
     */
    fun needsApproval(stepsFingerprint: String): Boolean =
        awaitingApproval && lastApprovalFingerprint.get() != stepsFingerprint

    /** 记下已为这份清单发过卡；发卡前调用，防并发重复。 */
    fun markApprovalRequested(stepsFingerprint: String) {
        lastApprovalFingerprint.set(stepsFingerprint)
    }

    /** 用户确认执行：放闸，本轮余下的状态回写不再重复批准。 */
    fun onPlanApproved() {
        if (active) approved.set(true)
    }

    /**
     * 新的一轮用户输入到达：重新武装（含批准状态）。
     *
     * @return 需要通知界面清空上一轮清单时为 true（即之前确实交过清单）。
     */
    fun armForNewUserTurn(): Boolean {
        if (!active) return false
        approved.set(!approvalRequired)
        lastApprovalFingerprint.set(null)
        return submitted.getAndSet(false)
    }

    /** 工具是否可以在本轮执行：只读工具始终放行，副作用工具要等清单提交（且获批准）。 */
    fun allowsTool(name: String): Boolean =
        !active || (submitted.get() && approved.get()) || PlanModePolicy.isReadOnlyTool(name)
}
