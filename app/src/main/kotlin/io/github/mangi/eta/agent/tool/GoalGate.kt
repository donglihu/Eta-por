package io.github.mangi.eta.agent.tool

import java.util.concurrent.atomic.AtomicBoolean

/**
 * 目标闸门的轮次状态。
 *
 * 对齐 Nexo 的建目标流程（GOAL 模式下先 `goal_manage status` → 没有目标就 `create`，
 * 且 `completion_criteria` 非空才收下）：目标模式下**本轮还没有有效目标**时，
 * 除 `update_goal` 以外的调用一律拒绝，逼模型先把「目标 + 验收条件」钉住再干活。
 *
 * 为什么用闸门而不是只靠提示词：提示词是口头约定，模型心情好就先写目标、心情不好直接
 * 开工，表现就是「选了目标模式，面板一直是空的」。闸门把这件事变成确定性行为。
 *
 * 与 [PlanGate] 的差别：计划每轮都要重新交清单（[PlanGate.armForNewUserTurn]），
 * 目标一旦成立就在会话里长存，所以这里**没有重新武装**——只要开跑时已有目标，
 * 整轮直接放行；开跑时没有，就挡到真正收下一次合法目标为止。
 */
internal class GoalGate(
    /** 目标模式 + 主会话 + 正常对话时才生效。 */
    val active: Boolean,
    /** 开跑时会话里已经有「目标 + 验收条件」。 */
    established: Boolean,
) {
    private val released = AtomicBoolean(established)

    /** 本轮是否已经可以正常调用工具。 */
    val isReleased: Boolean
        get() = !active || released.get()

    /** `update_goal` 真正收下了目标（goal 与 criteria 都合法）：放闸。 */
    fun onGoalAccepted() {
        if (active) released.set(true)
    }

    /**
     * 工具能否执行。
     *
     * 目标工具本身永远放行（否则模型连建目标的入口都没有）；其余工具要等目标成立。
     * 这里连只读工具一起挡：目标模式的第一件事就是把终点钉住，先去侦察再从结果里
     * 归纳目标，等于让终点跟着过程漂移，正是用户反馈的「不会自动创建目标」。
     */
    fun allowsTool(name: String): Boolean =
        !active || released.get() || name == GoalModePolicy.GOAL_TOOL_NAME
}
