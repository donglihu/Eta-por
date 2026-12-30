package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.prompt.AgentToolPolicy
import io.github.mangi.eta.agent.tool.AgentToolAvailability
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import org.json.JSONArray
import org.json.JSONObject

/**
 * 工具目录的唯一构建入口。
 *
 * 请求侧（[AgentModelClient]）与「当前生效提示词」预览共用这一份，
 * 避免两处各写一份 flag 导致"预览 19 个、实际发 34 个"这类对不上。
 */
internal object AgentToolDirectory {
    fun build(
        terminalTools: Boolean,
        browserTools: Boolean,
        deviceDirectTools: Boolean,
        deviceSensitiveReadTools: Boolean,
        deviceSensitiveActionTools: Boolean,
        skillGitHubDiscovery: Boolean,
        skillGitHubInstall: Boolean,
        memoryTools: Boolean,
        memoryWritable: Boolean,
        capabilities: AgentToolCapabilities,
        localWebSearch: Boolean,
        localProfile: LocalToolProfile,
        policy: AgentToolPolicy,
        additionalTools: JSONArray? = null,
        restrictedToolNames: Set<String>? = null,
        rewriteReply: Boolean = false,
        /** 工具能力页关掉的工具名；默认空集合（= 全开），调用方按需传 Prefs.disabledTools()。 */
        disabledTools: Set<String> = emptySet(),
    ): JSONArray {
        if (rewriteReply) return JSONArray()
        // 纯聊天档不声明任何工具，请求里也不会带 tools 字段。
        if (localProfile == LocalToolProfile.CHAT) return JSONArray()
        val tools = AgentToolCatalog.build(
            terminalTools = terminalTools,
            browserTools = browserTools,
            deviceDirectTools = deviceDirectTools,
            deviceSensitiveReadTools = deviceSensitiveReadTools,
            deviceSensitiveActionTools = deviceSensitiveActionTools,
            skillGitHubDiscovery = skillGitHubDiscovery,
            skillGitHubInstall = skillGitHubInstall,
            memoryTools = memoryTools,
            memoryWritable = memoryWritable,
            capabilities = capabilities,
            localWebSearch = localWebSearch,
            disabledTools = disabledTools,
        )
        if (additionalTools != null) {
            // additionalTools（子智能体、角色记忆、MCP 与宿主托管工具）同样要过逐工具开关：
            // 之前这里无条件 put，等于给被关掉的工具留了一条从目录直通请求的侧门。
            for (index in 0 until additionalTools.length()) {
                val tool = additionalTools.optJSONObject(index) ?: continue
                val name = tool.optJSONObject("function")?.optString("name").orEmpty()
                if (AgentToolAvailability.isToolEnabled(name, disabledTools)) tools.put(tool)
            }
        }
        val policyTools = policy.filterTools(tools, capabilities.runtimeInspectorEnabled)
        val selected = if (restrictedToolNames == null) {
            policyTools
        } else JSONArray().also { filtered ->
            for (index in 0 until policyTools.length()) {
                val schema = policyTools.getJSONObject(index)
                if (schema.optJSONObject("function")?.optString("name") in restrictedToolNames) filtered.put(schema)
            }
        }
        return selected
    }

    /**
     * MCP 动态组转正：已打开的 `mcp:<serverPart>` 组，把该 server 的真实工具 schema
     * 并回目录，让模型按全名直调，不再依赖易错的 `tool_call` 双层 JSON
     * （猜短名、漏 digest 后缀那类失败从根上消失）。仍属按需加载：没开的组照旧不下发。
     *
     * 逐工具开关与专家工具集在这里照常把关；工具白名单（[AgentToolPolicy]）不在目录侧拦——
     * digest 全名不可能出现在用户勾选的清单里，放行语义移到执行侧「所属组已打开」。
     */
    fun appendOpenedMcpTools(
        tools: JSONArray,
        additionalTools: JSONArray,
        openedGroups: Set<String>,
        disabledTools: Set<String> = emptySet(),
        activeExpert: io.github.mangi.eta.agent.expert.Expert? = null,
        /** 组内逐工具放行名（窄放行档）：与 openedGroups 取并集，不放行未命中的同组工具。 */
        openedToolNames: Set<String> = emptySet(),
    ): JSONArray {
        // 提前返回必须同时看 openedToolNames：窄放行档下 openedGroups 里没有 mcp:* 组
        // （整组解锁口径已剔除它们），只看 openedGroups 会在这里直接原样返回，
        // 于是「点名放行的 MCP 工具」永远回灌不进来。
        if (openedGroups.none { it.startsWith(AgentToolGroups.MCP_GROUP_PREFIX) } &&
            openedToolNames.none { it.startsWith("mcp_") }
        ) {
            return tools
        }
        val merged = JSONArray()
        for (index in 0 until tools.length()) {
            tools.optJSONObject(index)?.let { merged.put(it) }
        }
        for (index in 0 until additionalTools.length()) {
            val schema = additionalTools.optJSONObject(index) ?: continue
            val name = schema.optJSONObject("function")?.optString("name").orEmpty()
            if (!name.startsWith("mcp_")) continue
            val serverPart = name.removePrefix("mcp_").substringBefore('_')
            val groupId = "${AgentToolGroups.MCP_GROUP_PREFIX}$serverPart"
            // 与 holdDeferredGroups 的 :146 必须同口径：只放行「整组已开」或「该工具被点名放行」。
            // 少这一处，窄放行档下 holdDeferredGroups 放行的工具会在回灌阶段被整组拦掉（静默分叉）。
            if (groupId !in openedGroups && name !in openedToolNames) continue
            if (!AgentToolAvailability.isToolEnabled(name, disabledTools)) continue
            if (activeExpert?.toolAllowed(name) == false) continue
            merged.put(schema)
        }
        return merged
    }

    /**
     * 把延迟组里的工具从目录摘下，并把两个入口补进目录。
     *
     * **必须在所有裁剪之后调用**（能力投影 → 逐工具开关 → 工具白名单 → 子代理/专家裁剪）：
     *
     * - 顺序反过来会让「本来就不可能出现的工具」也进 hold 清单，`tool_call` 转发过来
     *   才在参数校验阶段报「不在目录里」，错误码与真实原因（被关掉/不可用）对不上；
     * - 两个入口按 [AgentToolGroupCatalog.entryToolNames] 补回，但同样过逐工具开关
     *   （[AgentToolAvailability.isToolEnabled]）：被用户关掉后不再声明，「关了就不出现」
     *   的语义与其它工具一致。安全性不靠这里兜：执行侧闸门看到的始终是解包后的真名。
     *
     * 摘下的 schema 写进 [heldSchemas]：内层参数校验要用它，否则 `tool_call` 转发过来的
     * 真名会因为没有 schema 被判成「不在目录里」。
     */
    fun holdDeferredGroups(
        tools: JSONArray,
        heldSchemas: MutableMap<String, JSONObject>,
        disabledTools: Set<String> = emptySet(),
        /** 本 run 已打开的组：组内工具转正为原生下发，不再 hold。 */
        openedGroups: Set<String> = emptySet(),
        /** 组内逐工具放行名（窄放行档）：命中的工具即便所属组只开了子集也要转正。 */
        openedToolNames: Set<String> = emptySet(),
        /**
         * 本 run 的分组视图；null 时回落纯静态表。
         *
         * **必须传**：MCP 工具在静态表里 `groupOf` 返回 null，会走下面的「未分组 → keep」分支，
         * 于是 MCP 的组级/工具级裁剪在目录侧完全静默失效（C2 白改）。传了视图才能让
         * `mcp:<serverPart>` 动态组在这里被正确识别并按开关裁掉。
         */
        view: AgentToolGroupView? = null,
    ): JSONArray {
        val entryNames = AgentToolGroupCatalog.entryToolNames
        val kept = JSONArray()
        for (index in 0 until tools.length()) {
            val schema = tools.optJSONObject(index) ?: continue
            val function = schema.optJSONObject("function") ?: continue
            val name = function.optString("name")
            if (name.isBlank() || name in entryNames) continue
            // 优先用 run 级视图：它同时认识静态组与 MCP 动态组（静态表对 mcp_ 名字返回 null）。
            val group = view?.groupOf(name) ?: AgentToolGroups.groupOf(name)
            // 常驻组、未分组工具、MCP 与宿主追加工具原则上保留，但先过逐工具开关：
            // 被禁工具既不进目录也不写入 heldSchemas（remove 防上一轮残留）。
            if (group == null || group == AgentToolGroups.BASIC) {
                if (AgentToolAvailability.isToolEnabled(name, disabledTools)) kept.put(schema)
                else heldSchemas.remove(name)
                continue
            }
            // 组已打开 → 组内工具转正为原生函数直接下发：模型按真名直调，不再依赖易错的
            // tool_call 双层 JSON（漏写 tool 字段那类失败从根上没有了）。仍属按需加载：
            // 只有开过的组才转正，没开的组照旧 hold。
            // 整组已开、或该工具被窄放行点名 → 都转正；两者取并集，窄放行不会连带放行同组其它工具。
            if (group in openedGroups || name in openedToolNames) {
                if (AgentToolAvailability.isToolEnabled(name, disabledTools)) kept.put(schema)
                else heldSchemas.remove(name)
                continue
            }
            heldSchemas[name] = function.optJSONObject("parameters") ?: JSONObject()
        }
        // 两个入口也要过逐工具开关：用户在能力页把它们关掉后仍声明，
        // 「关了还在跑」的侧门就又开了一条（与 additionalTools 那一路同一个理由）。
        AgentToolGroupCatalog.appendSchemas(
            kept,
            includeUseGroup = AgentToolAvailability.isToolEnabled(AgentToolGroupCatalog.USE_GROUP, disabledTools),
            includeCall = AgentToolAvailability.isToolEnabled(AgentToolGroupCatalog.CALL, disabledTools),
            includeSearch = AgentToolAvailability.isToolEnabled(AgentToolGroupCatalog.SEARCH, disabledTools),
        )
        return kept
    }
}
