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
}

internal const val PLAN_STEP_PENDING = "pending"
internal const val PLAN_STEP_ACTIVE = "in_progress"
internal const val PLAN_STEP_DONE = "done"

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
    if (steps.all { it.isDone }) return PlanPanelState.DONE
    if (!isRunning) return PlanPanelState.ENDED
    val started = steps.any { it.isDone || it.isActive }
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
    steps.firstOrNull { !it.isDone }?.let { return it }
    return steps.last()
}

private val KNOWN_STATUS = setOf(PLAN_STEP_PENDING, PLAN_STEP_ACTIVE, PLAN_STEP_DONE)

/** 状态归一：模型给 `completed`、`doing`、`todo` 这类近义词时统一成三种。 */
internal fun normalizePlanStepStatus(raw: String?): String {
    val value = raw.orEmpty().trim().lowercase()
    if (value in KNOWN_STATUS) return value
    return when {
        value.contains("done") || value.contains("complete") || value.contains("finish") ||
            value.contains("success") || value == "ok" || value == "1" -> PLAN_STEP_DONE
        value.contains("progress") || value.contains("active") || value.contains("doing") ||
            value.contains("running") || value.contains("current") || value == "2" -> PLAN_STEP_ACTIVE
        else -> PLAN_STEP_PENDING
    }
}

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
