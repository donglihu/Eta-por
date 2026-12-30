package io.github.mangi.eta.ui.model

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject

/**
 * 计划步骤：plan 阶段由 `update_plan` 工具产出，执行阶段按同一份步骤回写状态。
 *
 * 只存文本与状态，不存工具、模型等执行细节：步骤是给人看的清单，
 * 执行细节留在消息流里，两者混在一起会让面板越滚越长。
 */
@Immutable
internal data class PlanStepUi(
    val text: String,
    val status: String = PLAN_STEP_PENDING,
) {
    val isDone: Boolean get() = status == PLAN_STEP_DONE
    val isActive: Boolean get() = status == PLAN_STEP_ACTIVE
    val isBlocked: Boolean get() = status == PLAN_STEP_BLOCKED
    val isSkipped: Boolean get() = status == PLAN_STEP_SKIPPED

    /** 已了结：完成或明确跳过，不再计入未完成；受阻仍算未完成。 */
    val isSettled: Boolean get() = isDone || isSkipped
}

// 五态口径与 agent 层共用一份（PlanStepStatus），这里只做 UI 侧别名，避免两处漂移。
internal const val PLAN_STEP_PENDING = io.github.mangi.eta.agent.tool.PlanStepStatus.PENDING
internal const val PLAN_STEP_ACTIVE = io.github.mangi.eta.agent.tool.PlanStepStatus.ACTIVE
internal const val PLAN_STEP_DONE = io.github.mangi.eta.agent.tool.PlanStepStatus.DONE
internal const val PLAN_STEP_BLOCKED = io.github.mangi.eta.agent.tool.PlanStepStatus.BLOCKED
internal const val PLAN_STEP_SKIPPED = io.github.mangi.eta.agent.tool.PlanStepStatus.SKIPPED

/**
 * 计划面板的四种整体状态。
 *
 * 判定只看两件事：步骤完成度、run 是否还在跑；
 * 不看输入框那个 planMode 开关——它是会话级偏好，跑完不会自己关，
 * 拿它当面板状态就会出现「7/7 还写规划中」「3/3 还写执行中」。
 */
internal enum class PlanPanelState {
    /** 还没开始任何一步：run 在跑但全部 pending。 */
    PLANNING,

    /** 已经动过至少一步，run 仍在跑。 */
    EXECUTING,

    /** 全部步骤完成；优先于 [EXECUTING]，否则跑完最后一步还会停在执行中。 */
    DONE,

    /** run 已结束但步骤没走完：中断、出错，或模型没把最后一步标成 done。 */
    ENDED,
}

/** 计划面板状态的唯一判定入口；面板渲染与单测共用这一份口径。 */
internal fun planPanelState(steps: List<PlanStepUi>, isRunning: Boolean): PlanPanelState {
    if (steps.isEmpty()) return PlanPanelState.ENDED
    // 全部完成或明确跳过才算 DONE：只跳过不完成也已了结，不能永远停在「已结束」。
    if (steps.all { it.isSettled }) return PlanPanelState.DONE
    if (!isRunning) return PlanPanelState.ENDED
    val started = steps.any { it.isDone || it.isActive || it.isBlocked }
    return if (started) PlanPanelState.EXECUTING else PlanPanelState.PLANNING
}

/**
 * 折叠态标题行显示哪一步的摘要：优先正在执行的那一步，用户折起面板也知道在干什么。
 *
 * 取不到 in_progress 时退回第一条未完成；全部完成时给最后一条，
 * 让「已完成」的折叠行仍能看出这份计划是什么事。
 */
internal fun planFocusStep(steps: List<PlanStepUi>): PlanStepUi? {
    if (steps.isEmpty()) return null
    steps.firstOrNull { it.isActive }?.let { return it }
    // 跳过的步骤不占焦点；受阻的仍是当前卡点，要能一眼看到。
    steps.firstOrNull { !it.isSettled }?.let { return it }
    return steps.last()
}

/**
 * 状态归一：与 agent 层共用 [io.github.mangi.eta.agent.tool.PlanStepStatus.normalize]。
 *
 * 旧实现 contains("done") 会把 not_done / undone / 未完成误判成已完成，
 * 且没有 blocked / skipped 两态，受阻与跳过只能伪装成 pending。
 */
internal fun normalizePlanStepStatus(raw: String?): String =
    io.github.mangi.eta.agent.tool.PlanStepStatus.normalize(raw)

/** 计划清单的 JSON 编解码：工具结果、事件载荷与数据库列共用同一份口径。 */
internal object PlanStepsCodec {
    fun arrayToSteps(array: JSONArray?): List<PlanStepUi> {
        if (array == null) return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val text = item.optString("text").ifBlank { item.optString("step") }.trim()
                if (text.isEmpty()) continue
                add(PlanStepUi(text = text, status = normalizePlanStepStatus(item.optString("status"))))
            }
        }
    }

    fun decode(raw: String?): List<PlanStepUi> {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return emptyList()
        val array = runCatching { JSONArray(value) }.getOrNull() ?: return emptyList()
        return arrayToSteps(array)
    }

    fun encode(steps: List<PlanStepUi>): String {
        if (steps.isEmpty()) return ""
        val array = JSONArray()
        steps.forEach { step ->
            if (step.text.isBlank()) return@forEach
            array.put(
                JSONObject()
                    .put("text", step.text)
                    .put("status", normalizePlanStepStatus(step.status)),
            )
        }
        return array.toString()
    }
}

/**
 * 把「一行一条」的验收条件文本合并回带状态的条目。
 *
 * 文本与旧条目完全相同的保留旧状态：用户只想改目标标题时，已经核对通过的判据不该被打回未验收。
 * 新行一律从 pending 起步——编辑文本本身不等于验收通过。
 * 手填（面板弹窗）与模型回写走同一份上限口径（[io.github.mangi.eta.agent.tool.GoalModePolicy.MAX_GOAL_CRITERIA]）。
 */
internal fun mergeGoalCriteria(
    lines: List<String>,
    previous: List<PlanStepUi>,
): List<PlanStepUi> {
    val byText = previous.associateBy { it.text }
    return lines
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .take(io.github.mangi.eta.agent.tool.GoalModePolicy.MAX_GOAL_CRITERIA)
        .map { text -> byText[text] ?: PlanStepUi(text = text) }
}

/**
 * 用户手动保存目标（面板弹窗）的数据层口径：归一 + 校验 + 合并验收状态。
 *
 * 返回 null 表示无效编辑（目标为空或验收条件不足一条），调用方不落库；
 * 返回新状态时 goalText/goalCriteria 已是面板应立即回显的值。
 * 抽成纯函数是为了让「未发送新对话保存后不回显」这类回归有单测锁定：
 * 保存路径只负责分配会话 id 与持久化，不再各自拼一份归一逻辑。
 */
internal fun applyManualGoalEdit(
    state: AgentChatHomeUiState,
    goalText: String,
    criteriaLines: List<String>,
): AgentChatHomeUiState? {
    val policy = io.github.mangi.eta.agent.tool.GoalModePolicy
    val text = goalText.trim().take(policy.MAX_GOAL_TEXT_CHARS)
    val lines = criteriaLines
        .map { line -> line.trim().take(policy.MAX_GOAL_CRITERION_CHARS) }
        .filter(String::isNotEmpty)
        .distinct()
        .take(policy.MAX_GOAL_CRITERIA)
    if (text.isEmpty() || lines.size < policy.MIN_GOAL_CRITERIA) return null
    val normalized = mergeGoalCriteria(lines, state.goalCriteria)
    if (state.goalText == text && state.goalCriteria == normalized) return state
    return state.copy(goalText = text, goalCriteria = normalized)
}
