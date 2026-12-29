package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.tool.GoalModePolicy
import org.json.JSONArray
import org.json.JSONObject

/**
 * `update_goal`：把当前目标描述与目标步骤交给界面。
 *
 * 与 `update_plan` 同构，但语义不同：`goal` 是整轮任务的终点与衡量标准，
 * 目标模式会话里它常驻在输入框上方面板；步骤只是推进目标的待办，可以反复回写状态。
 * 工具本身不改文件、不动设备，执行方（[AgentModelClient]）只做校验与转发，
 * 落库由界面进程统一负责（[io.github.mangi.eta.agent.runtime.AgentEvent.GoalUpdated] → 会话状态 → 会话行）。
 */
internal object AgentGoalToolCatalog {
    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = GoalModePolicy.GOAL_TOOL_NAME,
                description = "维护当前任务的目标与目标步骤（会话框上方的目标面板）。" +
                    "目标模式下第一轮就要用它；普通模式下只有任务明确需要多轮推进且交付物要逐条验收时才用，" +
                    "简单问答与单步操作不要建目标——普通模式建了目标会把本会话自动切换到目标模式。" +
                    "第一轮先把目标写成一句话的交付结果，再把「怎么算完成」拆成 criteria 验收条件，最后给出推进目标的步骤清单。" +
                    "之后每开始或完成一步就回写全量步骤状态，让用户看到进度。" +
                    "目标或范围发生变化时一并更新 goal，不要留下与现状不符的旧目标。" +
                    "用户在运行中补充新指令＝新的一轮：先核对目标是否仍成立，再更新清单。" +
                    "只描述目标与步骤文本、状态，不要写工具名、路径或内部推理。",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "goal",
                                JSONObject().put("type", "string")
                                    .put("description", "一句话写清最终交付结果与验收标准；与上一轮相同也要原样带上。"),
                            )
                            .put(
                                "criteria",
                                JSONObject().put("type", "array")
                                    .put("description", "验收条件：一条一句「怎么算完成」，逐条可核对；每次都提交全量，与上一轮相同也要原样带上，已完成条目保留 status=done。最多 30 条，超出截断并回告；重复条目会被合并。")
                                    .put(
                                        "items",
                                        JSONObject()
                                            .put("type", "object")
                                            .put(
                                                "properties",
                                                JSONObject()
                                                    .put(
                                                        "text",
                                                        JSONObject().put("type", "string")
                                                            .put("description", "一条可独立核对的验收判据，不要写抽象口号。"),
                                                    )
                                                    .put(
                                                        "status",
                                                        JSONObject().put("type", "string")
                                                            .put("enum", JSONArray().put("pending").put("in_progress").put("done").put("blocked").put("skipped"))
                                                            .put("description", "pending 未验收；done 已逐条核对通过；blocked 受阻暂时无法验收；skipped 经确认不再验收。未全部 done 不得宣称目标完成。"),
                                                    ),
                                            )
                                            .put("required", JSONArray().put("text")),
                                    ),
                            )
                            .put(
                                "steps",
                                JSONObject()
                                    .put("type", "array")
                                    .put("description", "推进目标的完整步骤清单，顺序即执行顺序；每次都提交全量，不要只提交增量。最多 40 步，超出截断并回告；重复步骤会被合并。")
                                    .put(
                                        "items",
                                        JSONObject()
                                            .put("type", "object")
                                            .put(
                                                "properties",
                                                JSONObject()
                                                    .put(
                                                        "text",
                                                        JSONObject().put("type", "string")
                                                            .put("description", "一步一句话，写清交付结果，不要写抽象口号。"),
                                                    )
                                                    .put(
                                                        "status",
                                                        JSONObject().put("type", "string")
                                                            .put("enum", JSONArray().put("pending").put("in_progress").put("done").put("blocked").put("skipped"))
                                                            .put("description", "pending 未开始；in_progress 进行中；done 已完成；blocked 受阻做不下去；skipped 明确跳过不做。"),
                                                    ),
                                            )
                                            .put("required", JSONArray().put("text")),
                                    ),
                            ),
                    )
                    .put("required", JSONArray().put("goal")),
            ),
        )
    }
}
