package io.github.mangi.eta.agent.tool

import org.json.JSONArray
import org.json.JSONObject

/**
 * 计划 / 目标步骤与验收条件的状态口径：五态，解析、面板、提示词、schema 共用这一份。
 *
 * - [PENDING] 未开始 / 未验收
 * - [ACTIVE] 进行中
 * - [DONE] 已完成 / 已逐条核对通过
 * - [BLOCKED] 受阻：做不下去且需要外部条件变化，不等于失败放弃
 * - [SKIPPED] 已跳过：明确决定不做，不再计入未完成
 *
 * 归一必须先处理否定形再做包含匹配：旧实现 `contains("done")` 会把 `not_done` /
 * `undone` 误判成已完成（中文同理：「未完成」包含「完成」），等于模型说没做完、
 * 面板却打勾。顺序因此固定为：精确表 → 否定形 → 受阻/跳过 → 完成 → 进行中。
 */
internal object PlanStepStatus {
    const val PENDING = "pending"
    const val ACTIVE = "in_progress"
    const val DONE = "done"
    const val BLOCKED = "blocked"
    const val SKIPPED = "skipped"

    val ALL: List<String> = listOf(PENDING, ACTIVE, DONE, BLOCKED, SKIPPED)

    private val DONE_WORDS = setOf(
        DONE, "completed", "complete", "finished", "finish", "success", "successful",
        "succeeded", "passed", "pass", "verified", "ok", "1",
        "已完成", "完成", "已通过", "通过", "已验收",
    )
    private val ACTIVE_WORDS = setOf(
        ACTIVE, "inprogress", "active", "doing", "running", "current", "started",
        "working", "2", "进行中", "正在进行", "执行中",
    )
    private val BLOCKED_WORDS = setOf(
        BLOCKED, "block", "stuck", "waiting", "wait", "on_hold", "hold",
        "failed", "failure", "error",
        "受阻", "被阻塞", "阻塞", "卡住", "等待中", "失败",
    )
    private val SKIPPED_WORDS = setOf(
        SKIPPED, "skip", "cancelled", "canceled", "cancel", "dropped", "wont_do",
        "not_applicable", "na", "n_a",
        "已跳过", "跳过", "已取消", "取消", "不做",
    )
    private val PENDING_WORDS = setOf(
        PENDING, "todo", "to_do", "not_started", "not_done", "undone", "incomplete",
        "unfinished", "not_complete", "not_completed", "not_passed", "not_verified",
        "not_blocked", "3",
        "未开始", "未完成", "没完成", "未通过", "待办", "待验收",
    )

    /** 状态归一：近义词、否定形与复合词统一成五态之一，未知一律 [PENDING]。 */
    fun normalize(raw: String?): String {
        val value = raw.orEmpty().trim().lowercase()
            .replace('-', '_').replace(' ', '_')
            .replace(Regex("_+"), "_").trim('_')
        if (value.isEmpty()) return PENDING
        when (value) {
            in PENDING_WORDS -> return PENDING
            in BLOCKED_WORDS -> return BLOCKED
            in SKIPPED_WORDS -> return SKIPPED
            in DONE_WORDS -> return DONE
            in ACTIVE_WORDS -> return ACTIVE
        }
        // 否定形优先于一切包含匹配：not_done / undone / incomplete / 未完成 都不是完成。
        if (value.startsWith("not_") || value.startsWith("no_") ||
            value.contains("undone") || value.contains("incomplete") ||
            value.contains("unfinished") ||
            value.contains("未完成") || value.contains("没完成") ||
            value.contains("未通过") || value.contains("未开始")
        ) {
            return PENDING
        }
        return when {
            value.contains("blocked") || value.contains("stuck") ||
                value.contains("阻塞") || value.contains("受阻") || value.contains("卡住") -> BLOCKED
            value.contains("skipped") || value.contains("cancel") ||
                value.contains("跳过") || value.contains("取消") -> SKIPPED
            value.contains("done") || value.contains("complete") || value.contains("finish") ||
                value.contains("success") || value.contains("passed") ||
                value.contains("已完成") || value.contains("已通过") -> DONE
            value.contains("progress") || value.contains("active") || value.contains("doing") ||
                value.contains("running") || value.contains("current") ||
                value.contains("进行中") -> ACTIVE
            else -> PENDING
        }
    }

    /** 已了结：完成或明确跳过，都不再算未完成。受阻仍是未完成。 */
    fun isSettled(status: String): Boolean = status == DONE || status == SKIPPED
}

/**
 * `update_plan` / `update_goal` 清单归一：去重、封顶、状态归一，并把丢弃量回告模型。
 *
 * 旧实现计划清单无步数上限，模型一次交几百步会把面板与上下文一起撑爆，且重复条目
 * 原样进面板。截断不能静默：丢了几条必须写回工具结果，模型才知道清单被裁过、
 * 该合并步骤重交，而不是以为全部都在执行。
 */
internal object PlanListNormalizer {
    data class Result(
        val items: JSONArray,
        /** 模型提交的非空条目数（去重/截断前）。 */
        val submitted: Int,
        /** 因文本重复被合并掉的条目数。 */
        val duplicatesDropped: Int,
        /** 因超过上限被截断的条目数。 */
        val truncated: Int,
    ) {
        val notice: String?
            get() = buildList {
                if (truncated > 0) add("超过上限，已截断 $truncated 条（只保留前 ${items.length()} 条），请合并步骤后重新提交完整清单")
                if (duplicatesDropped > 0) add("已合并 $duplicatesDropped 条重复条目")
            }.takeIf { it.isNotEmpty() }?.joinToString("；")
    }

    /**
     * @param textKeys 文本字段的候选键名，按优先级取第一个非空（如 steps 的 text/step、
     * criteria 的 text/criterion）。
     */
    fun normalize(
        array: JSONArray?,
        maxItems: Int,
        maxTextChars: Int,
        textKeys: List<String>,
    ): Result {
        val items = JSONArray()
        if (array == null) return Result(items, 0, 0, 0)
        val indexByKey = HashMap<String, Int>()
        var submitted = 0
        var duplicates = 0
        var truncated = 0
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val text = textKeys.firstNotNullOfOrNull { key ->
                item.optString(key).trim().takeIf { it.isNotEmpty() }
            } ?: continue
            submitted++
            val clipped = text.take(maxTextChars)
            val key = clipped.lowercase().replace(Regex("\\s+"), " ")
            val status = PlanStepStatus.normalize(item.optString("status"))
            val existingIndex = indexByKey[key]
            if (existingIndex != null) {
                duplicates++
                // 同文重复保留先出现的位置；后一条已完成而先一条还没完成时升级状态，
                // 避免模型在同一份清单里把同一件事写两遍、面板却停在未完成。
                val existing = items.getJSONObject(existingIndex)
                if (existing.optString("status") != PlanStepStatus.DONE &&
                    status == PlanStepStatus.DONE
                ) {
                    existing.put("status", PlanStepStatus.DONE)
                }
                continue
            }
            if (items.length() >= maxItems) {
                truncated++
                continue
            }
            indexByKey[key] = items.length()
            items.put(JSONObject().put("text", clipped).put("status", status))
        }
        return Result(items, submitted, duplicates, truncated)
    }
}
