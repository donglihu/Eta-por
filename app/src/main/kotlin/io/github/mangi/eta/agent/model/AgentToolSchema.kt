package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject

internal object AgentToolSchema {
    fun coordinateSpace(): JSONObject =
        JSONObject()
            .put("type", "string")
            .put("enum", JSONArray().put("normalized").put("screen").put("screenshot"))
            .put(
                "description",
                "必填。normalized（推荐）：x、y 取 0–999，相对整块屏幕的比例，看截图时用它，不受图片缩放影响；" +
                    "screen：真实屏幕像素，ui_nodes 的 center/bounds 就是这个坐标；" +
                    "screenshot：最近一次附图的原始像素，仅当你确定看到的是未缩放原图时使用。",
            )

    /**
     * 本地工具 schema 的中央入口：顶层参数对象默认注入
     * `additionalProperties: false`，额外字段在校验期就被拦下并给出允许清单，
     * 而不是被执行层静默忽略后让模型误以为生效。
     *
     * 豁免/保留（不注入）：
     * - 已声明 `additionalProperties`（true/false/schema 都原样保留，如自由对象
     *   参数 `arguments: {type:object, additionalProperties:true}` 在嵌套层，
     *   本来就不受顶层注入影响）；
     * - 声明了 `patternProperties` / `propertyNames` / `unevaluatedProperties`
     *   的自由键对象；
     * - 没有 `properties` 的参数对象（可能是自由对象，收紧会误伤）；
     * - 顶层不是 object 的 schema。
     *
     * 入参不就地修改：目录构建里同一份 parameters 可能被复用/再投影，
     * 注入只发生在深拷贝上。
     */
    fun function(
        name: String,
        description: String,
        parameters: JSONObject,
    ): JSONObject =
        JSONObject()
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", name)
                    .put("description", description)
                    .put("parameters", withClosedTopLevel(parameters)),
            )

    private fun withClosedTopLevel(parameters: JSONObject): JSONObject {
        val copy = JSONObject(parameters.toString())
        val type = copy.optString("type")
        val isObject = type == "object" || (type.isEmpty() && copy.has("properties"))
        if (!isObject) return copy
        if (!copy.has("properties")) return copy
        if (copy.has("additionalProperties")) return copy
        if (copy.has("patternProperties") || copy.has("propertyNames") ||
            copy.has("unevaluatedProperties")
        ) {
            return copy
        }
        return copy.put("additionalProperties", false)
    }
}
