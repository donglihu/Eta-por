package io.github.mangi.eta.agent.tool

import org.json.JSONArray

/**
 * 本 run 开跑时会话里已成立的目标快照：目标原文、验收条件、当前步骤。
 *
 * 为什么每 run 重新注入而不是靠历史：目标只在 `update_goal` 的工具调用/结果里出现过，
 * 上下文一压缩就被摘要吞掉，模型下一轮就忘了终点在哪、验收还差几条，只能凭摘要
 * 猜（审查结论「目标不回注、压缩后丢」）。注入点是系统消息段——压缩与历史裁剪都
 * 原样保留系统段（见 AgentContextCompactor / AgentHistoryTrimmer 对 systemCount 的
 * 保护），所以这段天然不可裁，不需要给压缩器开特例。
 *
 * 快照取开跑时刻：run 内模型自己回写的更新走工具结果回显，不靠这段刷新。
 */
internal data class GoalRunContext(
    val goal: String,
    val criteria: List<Item> = emptyList(),
    val steps: List<Item> = emptyList(),
) {
    data class Item(val text: String, val status: String)

    /** 当前步骤：优先进行中的那一步，否则第一条未了结（待办/受阻）的步骤。 */
    val currentStep: Item?
        get() = steps.firstOrNull { it.status == PlanStepStatus.ACTIVE }
            ?: steps.firstOrNull { !PlanStepStatus.isSettled(it.status) }

    /** 渲染成系统段正文；目标为空返回 null（没目标就不注入，省前缀）。 */
    fun render(): String? {
        val goalText = goal.trim()
        if (goalText.isEmpty()) return null
        return buildString {
            append("【当前目标（每轮以此为准，不要因上下文压缩或摘要而遗忘或改口径）】\n")
            append("目标：").append(goalText).append('\n')
            if (criteria.isNotEmpty()) {
                val done = criteria.count { it.status == PlanStepStatus.DONE }
                append("验收条件（已通过 ").append(done).append('/').append(criteria.size)
                    .append("，逐条对照实际结果核对后才可标 done；未全部 done 不得宣称目标完成）：\n")
                criteria.forEachIndexed { index, item ->
                    append(index + 1).append(". [").append(item.status).append("] ")
                        .append(item.text).append('\n')
                }
            }
            currentStep?.let { step ->
                append("当前步骤：[").append(step.status).append("] ").append(step.text).append('\n')
            }
            append("推进中每开始/完成/受阻/跳过一步都用 ")
                .append(GoalModePolicy.GOAL_TOOL_NAME)
                .append(" 回写全量步骤与 criteria 状态（pending / in_progress / done / blocked / skipped）；")
                .append("目标或范围变化先更新目标再继续，不要悄悄缩小范围或替换终点。")
        }
    }

    companion object {
        /** 从会话落库的 JSON 列还原；解析失败按空处理，不让坏数据挡住 run。 */
        fun fromJson(goal: String, criteriaJson: String, stepsJson: String): GoalRunContext =
            GoalRunContext(
                goal = goal,
                criteria = parseItems(criteriaJson, GoalModePolicy.MAX_GOAL_CRITERIA),
                steps = parseItems(stepsJson, GoalModePolicy.MAX_GOAL_STEPS),
            )

        private fun parseItems(raw: String, maxItems: Int): List<Item> {
            val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
            return buildList {
                for (index in 0 until array.length()) {
                    if (size >= maxItems) break
                    val item = array.optJSONObject(index) ?: continue
                    val text = item.optString("text").trim()
                    if (text.isEmpty()) continue
                    add(Item(text, PlanStepStatus.normalize(item.optString("status"))))
                }
            }
        }
    }
}
