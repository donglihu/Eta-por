package io.github.mangi.eta.agent.tool

/**
 * 目标模式（runMode=2）的运行时口径。
 *
 * 与 [PlanModePolicy] 是两条独立通道，刻意不共用常量：
 * 计划模式关心「先交清单再动手」（闸门 + 只读白名单），目标模式关心「把长期目标与步骤
 * 钉在会话上」，不设执行前置条件。把两者压成一个布尔会让目标模式误开计划闸门，
 * 表现就是「选了目标却连只读之外的任何动作都被 PLAN_REQUIRED_FIRST 拒掉」。
 */
internal object GoalModePolicy {
    /** 目标工具名：主会话维护目标描述与目标步骤的唯一入口。 */
    const val GOAL_TOOL_NAME = "update_goal"

    /** 本 run 没有开目标模式，但模型调了 update_goal。 */
    const val CODE_GOAL_MODE_OFF = "GOAL_MODE_OFF"

    /** 建/更新目标时没有给验收条件（对齐 Nexo 的 GOAL_ACCEPTANCE_CRITERIA_REQUIRED）。 */
    const val CODE_GOAL_CRITERIA_REQUIRED = "GOAL_ACCEPTANCE_CRITERIA_REQUIRED"

    /** 目标模式下本轮还没有有效目标就动手：闸门拒绝码（对齐 Nexo 的「先建目标再执行」）。 */
    const val CODE_GOAL_REQUIRED_FIRST = "GOAL_REQUIRED_FIRST"

    /** 子代理 / 体验复盘不得覆盖主会话的目标面板。 */
    const val CODE_GOAL_TOOL_DISABLED = "GOAL_TOOL_DISABLED"

    /** 目标描述的最大长度：对齐 Nexo 的 objective 上限（1–1200 字）。 */
    const val MAX_GOAL_TEXT_CHARS = 1200

    /** 目标步骤数与计划清单同口径，由 AgentModelClient 的 MAX_PLAN_STEP_CHARS 一起约束。 */
    const val MAX_GOAL_STEPS = 40

    /** 验收条件的条数上下限：对齐 Nexo 的 completion_criteria（1–30 条，至少一条）。 */
    const val MAX_GOAL_CRITERIA = 30
    const val MIN_GOAL_CRITERIA = 1

    /** 单条验收条件的长度上限：对齐 Nexo（每条不超过 500 字）。 */
    const val MAX_GOAL_CRITERION_CHARS = 500

    fun goalModeOffMessage(): String =
        "本次运行未启用目标模式，$GOAL_TOOL_NAME 未执行；" +
            "直接按用户要求推进任务，不要输出目标清单，也不要用文字代替清单。"

    fun goalCriteriaRequiredMessage(): String =
        "缺少 criteria（验收条件），$GOAL_TOOL_NAME 未执行。" +
            "先把「怎么算完成」拆成一条一句的验收条件，再连目标与步骤一起重新提交；" +
            "没有可核对的判据不允许建立目标。"

    fun goalRequiredFirstMessage(toolName: String): String =
        "本轮还没有目标与验收条件，$toolName 未执行。先调用 $GOAL_TOOL_NAME 建立目标：" +
            "用 goal 一句话写清最终交付结果（归纳用户意图，不要照抄聊天记录），" +
            "用 criteria 把「怎么算完成」一条一句列全（1–${MAX_GOAL_CRITERIA} 条，每条不超过 " +
            "${MAX_GOAL_CRITERION_CHARS} 字），再给出推进步骤；目标与验收条件都收下之后其它工具才会放行。"

    fun goalToolDisabledMessage(): String =
        "目标清单只由主会话维护，本次调用未生效。"
}
