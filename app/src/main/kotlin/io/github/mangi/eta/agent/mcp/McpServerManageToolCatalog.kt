package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.agent.model.AgentToolSchema
import org.json.JSONArray
import org.json.JSONObject

/**
 * MCP 服务器管理工具的模型侧声明：`list_mcp_servers`（只读）+ `manage_mcp_servers`（写/探活）。
 *
 * 为什么拆两个而不是一个多 action 工具（与 skills_list / skills_manage 同惯例）：
 * 审查档位的只读判定按工具名前缀（`list_`）走，拆开后「只读」档与 Plan 模式仍能列服务器，
 * 写操作则整体落在非只读侧被拒绝/确认；合成一个工具会让 list 也被只读档误杀。
 *
 * 工具名刻意不以 `mcp_` 开头：那个前缀是远端 MCP 工具的命名空间
 * （`mcp_<serverPart>_<tool>_<digest>`），本地工具撞进去会被目录/路由/资源域
 * 当成远端工具处理。`manage_mcp_servers` / `list_mcp_servers` 不撞。
 *
 * 声明挂载点：[io.github.mangi.eta.agent.tool.AgentToolCapabilities.project]
 * （与 expert_manage 一样无条件声明、没有能力开关）；执行在
 * [McpServerManageTools]，由 AgentLocalTools 分发。
 */
internal object McpServerManageToolCatalog {
    const val LIST_TOOL_NAME = "list_mcp_servers"
    const val MANAGE_TOOL_NAME = "manage_mcp_servers"

    val toolNames: Set<String> = setOf(LIST_TOOL_NAME, MANAGE_TOOL_NAME)

    fun appendTo(tools: JSONArray) {
        tools.put(listSchema())
        tools.put(manageSchema())
    }

    /**
     * 审批卡/智能审查等「参数会离开执行线程」的路径用的脱敏副本：
     * bearer_token、headers 的值、config_json（内含令牌）一律打码，
     * 只保留「有没有配、配了哪些头名」这类可裁决信息。原 args 不动。
     */
    fun redactArgs(args: JSONObject): JSONObject {
        val copy = JSONObject(args.toString())
        if (copy.has("bearer_token")) {
            copy.put("bearer_token", if (copy.optString("bearer_token").isBlank()) "" else "***")
        }
        copy.optJSONObject("headers")?.let { headers ->
            val masked = JSONObject()
            headers.keys().forEach { name -> masked.put(name, "***") }
            copy.put("headers", masked)
        }
        if (copy.has("config_json")) copy.put("config_json", "***")
        if (copy.has("url")) copy.put("url", McpEndpointPolicy.redactForDisplay(copy.optString("url")))
        return copy
    }

    private fun listSchema(): JSONObject = AgentToolSchema.function(
        name = LIST_TOOL_NAME,
        description = "列出已配置的 MCP 服务器：id、名称、地址（query 已打码）、启用状态、协议模式、" +
            "认证方式、是否已配令牌、自定义请求头名、已发现工具数与名单。永不返回令牌或请求头的值。" +
            "用户问「我配了哪些 MCP」「XX 服务器开着吗」时用它；要增删改/启停/探活改用 $MANAGE_TOOL_NAME。",
        parameters = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put(
                        "include_tools",
                        JSONObject().put("type", "boolean")
                            .put("description", "是否附带每台服务器的工具名列表，默认 true。"),
                    ),
            ),
    )

    private fun manageSchema(): JSONObject = AgentToolSchema.function(
        name = MANAGE_TOOL_NAME,
        description = "管理 MCP 服务器配置：添加、导入、修改、删除、启用/停用、探活刷新工具列表。" +
            "用户说「帮我加一个 MCP 服务器」「把这个 mcpServers 配置导进来」「删掉/停用 XX 服务器」" +
            "「测一下 XX 还连得上吗」时用它，不要让用户去设置页手动填表或操控屏幕。" +
            "写操作（add/import/update/remove/enable）会先弹确认卡给用户批准，批准后才执行；" +
            "令牌与请求头只进加密存储、永不回显。仅支持 HTTP 传输（Streamable HTTP / SSE 自动协商），" +
            "stdio/command 型需先自建 HTTP 桥接。公网地址必须 https；局域网/本机可用 http（会警告明文）。" +
            "OAuth 授权需用户在设置页完成，本工具不能代办。新增/启用后其工具从下一轮对话起可用。",
        parameters = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put(
                        "action",
                        JSONObject().put("type", "string")
                            .put(
                                "enum",
                                JSONArray()
                                    .put("add").put("import").put("update").put("remove")
                                    .put("enable").put("disable").put("test"),
                            )
                            .put(
                                "description",
                                "add 新增一台；import 导入 mcpServers JSON 配置；update 修改已有；" +
                                    "remove 删除（连同加密凭据）；enable/disable 启用/停用；" +
                                    "test 探活并刷新工具列表。列举用 $LIST_TOOL_NAME。",
                            ),
                    )
                    .put(
                        "server_id",
                        JSONObject().put("type", "string")
                            .put("description", "目标服务器 id（list_mcp_servers 返回）。update/remove/enable/disable/test 定位用，优先于 name。"),
                    )
                    .put(
                        "name",
                        JSONObject().put("type", "string")
                            .put("description", "服务器名称。add 必填且不能与已有重名；定位已有服务器时也可用它；update 改名时须同时给 server_id 定位、name 填新名。"),
                    )
                    .put(
                        "url",
                        JSONObject().put("type", "string")
                            .put("description", "MCP 服务器 HTTP(S) 地址，如 https://example.com/mcp 或 http://192.168.1.10:8080/mcp。add 必填；不能内嵌账号密码。"),
                    )
                    .put(
                        "transport",
                        JSONObject().put("type", "string")
                            .put("enum", JSONArray().put("http").put("stdio"))
                            .put("description", "传输方式，只支持 http（默认）；stdio 会被拒绝并说明需 HTTP 桥接。"),
                    )
                    .put(
                        "protocol_mode",
                        JSONObject().put("type", "string")
                            .put("enum", JSONArray().put("auto").put("latest").put("legacy"))
                            .put("description", "协议模式：auto 自动协商（默认）；latest 强制新协议；legacy 强制旧协议（2025-11-25）。"),
                    )
                    .put(
                        "authorization_type",
                        JSONObject().put("type", "string")
                            .put("enum", JSONArray().put("none").put("bearer").put("oauth"))
                            .put(
                                "description",
                                "认证方式。省略时按是否给了 bearer_token 推断（给了=bearer，没给=none）。" +
                                    "oauth 不能经本工具完成授权，会被拒绝并指引去设置页。",
                            ),
                    )
                    .put(
                        "bearer_token",
                        JSONObject().put("type", "string")
                            .put(
                                "description",
                                "Bearer 令牌，进加密存储、永不回显。update 时省略=不改现有令牌，传空串=清空并切到无认证。",
                            ),
                    )
                    .put(
                        "headers",
                        JSONObject().put("type", "object")
                            .put("additionalProperties", JSONObject().put("type", "string"))
                            .put(
                                "description",
                                "自定义请求头对象，如 {\"X-Api-Key\":\"...\"}，值进加密存储、永不回显。" +
                                    "update 时省略=不改，传 {}=清空，传对象=整体替换。" +
                                    "Authorization: Bearer xxx 会自动提升为 bearer_token。",
                            ),
                    )
                    .put(
                        "enabled",
                        JSONObject().put("type", "boolean")
                            .put("description", "是否启用。add 默认 true；update 时可顺带改启停。"),
                    )
                    .put(
                        "probe",
                        JSONObject().put("type", "boolean")
                            .put(
                                "description",
                                "写入前/后是否先探活发现工具。add/import 默认 true（连不上则不落库，与设置页一致）；" +
                                    "服务器暂时离线也要先存下时传 false。update 默认 false。",
                            ),
                    )
                    .put(
                        "config_json",
                        JSONObject().put("type", "string")
                            .put(
                                "description",
                                "action=import 时必填：Claude Desktop / Cursor 风格的 mcpServers JSON 全文。" +
                                    "其中令牌同样只进加密存储、永不回显；重名条目会被跳过并说明。",
                            ),
                    ),
            )
            .put("required", JSONArray().put("action")),
    )
}
