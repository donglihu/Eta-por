package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.prompt.AgentToolPolicy
import io.github.mangi.eta.agent.roleplay.CharacterMemoryTools
import io.github.mangi.eta.agent.subagent.AgentSubagentToolCatalog
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.AgentToolRequirements
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具按需加载：分组表覆盖完整性 + 目录 hold + 转发解包 + 开组状态。
 *
 * 与 [AgentToolDirectoryDisabledToolsTest] 同一套构造方式：刻意不加 `@RunWith`，
 * 这些类都不碰 Android，纯 JVM 才不会被 arm64 上的 Robolectric 静默跳过。
 */
class AgentToolGroupsTest {

    @Test
    fun everyDirectoryToolBelongsToExactlyOneGroup() {
        val names = fullDirectory().names()
        val ungrouped = AgentToolGroups.ungrouped(names)
        assertEquals("目录里每个工具都必须落在某一组里（新工具漏登记会在这里暴露）", emptySet<String>(), ungrouped)
        names.forEach { name ->
            val groups = groupsContaining(name)
            assertEquals("$name 只能属于一个组，实际：$groups", 1, groups.size)
        }
    }

    @Test
    fun residentGroupCoversToolingThePromptNames() {
        // 提示词直接点名这些工具（技能索引段、记忆段、计划段），延迟它们会造成
        // 「提示词教模型用、请求里没有」的错位。
        val mentioned = setOf(
            "ask_user", "update_plan", "get_current_context", "memory_get", "memory_write",
            "skills_list", "skills_read", "skills_read_resource", "skills_manage",
            "subagent", "subagent_profile", "expert_manage",
        )
        mentioned.forEach { name ->
            assertEquals("$name 必须常驻", AgentToolGroups.BASIC, AgentToolGroups.groupOf(name))
        }
    }

    @Test
    fun deferredGroupsNeverContainEntryOrResidentTools() {
        val deferred = AgentToolGroups.deferredGroups.flatMap { it.toolNames }.toSet()
        AgentToolGroupCatalog.entryToolNames.forEach { name ->
            assertFalse("$name 是机制入口，不能落进延迟组", name in deferred)
        }
        AgentToolGroups.members(AgentToolGroups.BASIC).orEmpty().forEach { name ->
            assertFalse("$name 是常驻工具，不能同时在延迟组", name in deferred)
        }
    }

    @Test
    fun offModeDirectoryKeepsEveryToolAndDeclaresNoEntry() {
        // OFF 档就是改动前的目录：延迟组工具照旧全量声明，两个入口一个都不加。
        val names = fullDirectory().names()
        listOf("tap", "terminal", "read_file", "observe_screen", "set_alarm").forEach { name ->
            assertTrue("$name 在 OFF 档必须与改动前一样声明", name in names)
        }
        AgentToolGroupCatalog.entryToolNames.forEach { name ->
            assertFalse("OFF 档不追加机制入口：$name", name in names)
        }
    }

    @Test
    fun holdIsOnlyEverAnExtraStepOnTopOfTheFullDirectory() {
        // OFF 档 = 全量目录，一个字节都不变；hold 是在它之上再摘一次。
        val full = fullDirectory().names()
        val held = LinkedHashMap<String, JSONObject>()
        val afterHold = AgentToolDirectory.holdDeferredGroups(fullDirectory(), held).names()
        assertTrue("hold 只减不增：$afterHold", afterHold.all { it in full || it in AgentToolGroupCatalog.entryToolNames })
        assertTrue(afterHold.containsAll(full - AgentToolGroups.toolNames))
    }

    @Test
    fun holdRemovesDeferredToolsAndAppendsTheTwoEntries() {
        val held = LinkedHashMap<String, JSONObject>()
        val names = AgentToolDirectory.holdDeferredGroups(fullDirectory(), held).names()

        // 延迟组的工具都从目录里消失，但 schema 被留住（内层参数校验要用）。
        assertFalse("tap" in names)
        assertFalse("terminal" in names)
        assertFalse("read_file" in names)
        assertNotNull(held["tap"])
        assertNotNull(held["terminal"])

        // 常驻工具照旧声明（update_plan 只在 planMode 为真的目录里，见 AgentToolCatalog）。
        assertTrue("skills_read" in names)
        assertTrue("ask_user" in names)
        assertTrue("memory_get" in names)

        // 两个入口必须有，否则机制不可用。
        assertTrue(AgentToolGroupCatalog.USE_GROUP in names)
        assertTrue(AgentToolGroupCatalog.CALL in names)

        // hold 之后目录明显变小：这就是首轮前缀的收益来源。
        assertTrue(
            "hold 后目录应显著变小：${names.size} vs ${fullDirectory().names().size}",
            names.size * 2 < fullDirectory().names().size,
        )
    }

    @Test
    fun openedGroupToolsBecomeNativeInsteadOfHeld() {
        val held = LinkedHashMap<String, JSONObject>()
        val names = AgentToolDirectory.holdDeferredGroups(
            fullDirectory(),
            held,
            openedGroups = setOf("terminal"),
        ).names()
        // 已打开的组：工具转正为原生下发（在 names 里），且不再进 heldSchemas。
        assertTrue("terminal 组已打开应原生下发", "terminal" in names)
        assertNull("terminal 不应再被 hold", held["terminal"])
        // 未打开的组照旧 hold。
        assertFalse("screen 未打开仍应被摘", "tap" in names)
        assertNotNull("tap 应进 heldSchemas", held["tap"])
    }

    @Test
    fun holdNeverTouchesMcpOrHostTools() {
        val extra = JSONArray().put(toolSchema("mcp_server_search_012345"))
        val full = directory(additionalTools = extra)
        val names = AgentToolDirectory.holdDeferredGroups(full, LinkedHashMap()).names()
        assertTrue("第三方工具体积不可控、生命周期随 server，不参与 hold", "mcp_server_search_012345" in names)
    }

    @Test
    fun entryToolsFollowThePerToolSwitch() {
        val full = fullDirectory()
        // 能力页把某个入口关掉后不能继续声明它：否则「关了还在跑」的侧门又开一条。
        val names = AgentToolDirectory.holdDeferredGroups(
            full,
            LinkedHashMap(),
            disabledTools = setOf(AgentToolGroupCatalog.CALL),
        ).names()
        assertFalse(AgentToolGroupCatalog.CALL in names)
        assertTrue(AgentToolGroupCatalog.USE_GROUP in names)

        val both = AgentToolDirectory.holdDeferredGroups(
            full,
            LinkedHashMap(),
            disabledTools = setOf(AgentToolGroupCatalog.USE_GROUP, AgentToolGroupCatalog.CALL),
        ).names()
        assertFalse(AgentToolGroupCatalog.USE_GROUP in both)
        assertFalse(AgentToolGroupCatalog.CALL in both)
    }

    @Test
    fun firstRoundPayloadDropIsMeasuredNotGuessed() {
        val full = fullDirectory()
        val held = AgentToolDirectory.holdDeferredGroups(fullDirectory(), LinkedHashMap())
        val fullChars = full.toString().length
        val heldChars = held.toString().length
        val ratio = heldChars.toDouble() / fullChars
        println("tools_budget full=$fullChars chars (${full.names().size} tools) " +
            "group=$heldChars chars (${held.names().size} tools) ratio=${"%.3f".format(ratio)}")
        // 验收线：无 MCP 目录下首轮相对 OFF 档下降 ≥ 50%。
        assertTrue(
            "首轮 tools 前缀应下降一半以上，实际 $heldChars / $fullChars = ${"%.3f".format(ratio)}",
            ratio <= 0.5,
        )
    }

    @Test
    fun forwardedCallTakesTheInnerToolResourceDomain() {
        val inner = (AgentToolGroupCatalog.resolve(
            toolCall(AgentToolGroupCatalog.CALL, """{"tool":"terminal","arguments":"{}"}"""),
            openedGroups = setOf("terminal"),
        ) as AgentToolGroupCatalog.EffectiveCall.Forwarded).inner
        // 资源闸门必须按真名算槽位：用 tool_call 算会落到 DEVICE:fallback，
        // 让屏幕操作与文件读写互相排队。
        val ticket = AgentResourceGate.ticketOf(inner.name, JSONObject(), "conv")
        assertEquals(io.github.mangi.eta.agent.tool.ToolDomain.SHELL, ticket.domain)
        assertTrue("槽位应按真名算：${ticket.key}", ticket.key.orEmpty().startsWith("SHELL:"))
    }

    // —— 转发解包 ——

    @Test
    fun directCallsPassThroughUntouched() {
        val call = toolCall("observe_screen", "{}")
        val resolved = AgentToolGroupCatalog.resolve(call, openedGroups = emptySet())
        assertEquals(AgentToolGroupCatalog.EffectiveCall.Direct(call), resolved)
    }

    @Test
    fun forwardingRequiresTheGroupToBeOpen() {
        val call = toolCall(
            AgentToolGroupCatalog.CALL,
            """{"tool":"tap","arguments":"{\"x\":1,\"y\":2}"}""",
        )
        val closed = AgentToolGroupCatalog.resolve(call, openedGroups = emptySet())
        assertTrue(closed is AgentToolGroupCatalog.EffectiveCall.Rejected)
        assertEquals("TOOL_GROUP_NOT_OPEN", (closed as AgentToolGroupCatalog.EffectiveCall.Rejected).code)

        val opened = AgentToolGroupCatalog.resolve(call, openedGroups = setOf("screen"))
        assertTrue(opened is AgentToolGroupCatalog.EffectiveCall.Forwarded)
        opened as AgentToolGroupCatalog.EffectiveCall.Forwarded
        assertEquals("tap", opened.inner.name)
        assertEquals("""{"x":1,"y":2}""", opened.inner.argumentsJson)
        assertEquals("screen", opened.group)
        // 内层沿用 outer 的 id：会话与界面都按 tool_call_id 配对结果。
        assertEquals(call.id, opened.inner.id)
    }

    @Test
    fun forwardingRejectsResidentUnknownAndMalformedCalls() {
        fun reject(tool: String, arguments: String): String {
            val call = toolCall(
                AgentToolGroupCatalog.CALL,
                """{"tool":"$tool","arguments":"$arguments"}""",
            )
            val resolved = AgentToolGroupCatalog.resolve(call, openedGroups = setOf("screen", "file"))
            assertTrue("$tool 应被拒绝：$resolved", resolved is AgentToolGroupCatalog.EffectiveCall.Rejected)
            return (resolved as AgentToolGroupCatalog.EffectiveCall.Rejected).code
        }
        assertEquals("TOOL_NOT_DEFERRED", reject("update_plan", "{}"))
        assertEquals("UNKNOWN_TOOL", reject("make_coffee", "{}"))
        // 内层参数是不是合法 JSON 不在这里判：解包后由 AgentLoop 的校验器与二次解析负责，
        // 这里只保证「组开没开、工具认不认识」。

        val broken = AgentToolGroupCatalog.resolve(
            toolCall(AgentToolGroupCatalog.CALL, "not-json"),
            openedGroups = setOf("screen"),
        )
        assertTrue(broken is AgentToolGroupCatalog.EffectiveCall.Rejected)
        assertEquals("INVALID_TOOL_ARGUMENTS", (broken as AgentToolGroupCatalog.EffectiveCall.Rejected).code)
    }

    @Test
    fun disabledToolIsRejectedWithTheSameCodeAsOffModeDirectCalls() {
        // OFF 档直调被关掉的工具 → AgentToolGuard.CODE_TOOL_DISABLED；
        // GROUP 档经 tool_call 转发同一个工具必须是同一个码，否则模型会读到两套说法。
        val rejected = AgentToolGroupCatalog.resolve(
            toolCall(AgentToolGroupCatalog.CALL, """{"tool":"tap","arguments":"{}"}"""),
            openedGroups = setOf("screen"),
            disabledTools = setOf("tap"),
        )
        assertEquals(
            io.github.mangi.eta.agent.tool.AgentToolGuard.CODE_TOOL_DISABLED,
            (rejected as AgentToolGroupCatalog.EffectiveCall.Rejected).code,
        )
        // 没被关的工具照常转发。
        val allowed = AgentToolGroupCatalog.resolve(
            toolCall(AgentToolGroupCatalog.CALL, """{"tool":"tap","arguments":"{}"}"""),
            openedGroups = setOf("screen"),
            disabledTools = setOf("terminal"),
        )
        assertTrue(allowed is AgentToolGroupCatalog.EffectiveCall.Forwarded)
    }

    @Test
    fun innerArgumentsAcceptObjectAndMissingForms() {
        val asObject = AgentToolGroupCatalog.resolve(
            toolCall(AgentToolGroupCatalog.CALL, """{"tool":"tap","arguments":{"x":1}}"""),
            openedGroups = setOf("screen"),
        )
        assertEquals(
            """{"x":1}""",
            (asObject as AgentToolGroupCatalog.EffectiveCall.Forwarded).inner.argumentsJson,
        )

        val missing = AgentToolGroupCatalog.resolve(
            toolCall(AgentToolGroupCatalog.CALL, """{"tool":"tap"}"""),
            openedGroups = setOf("screen"),
        )
        assertEquals(
            "{}",
            (missing as AgentToolGroupCatalog.EffectiveCall.Forwarded).inner.argumentsJson,
        )
    }

    @Test
    fun missingToolFieldRequestsAnExplicitRetryWithoutChoosingATool() {
        listOf("""{"command":"fixture","cwd":"/"}""", """{"name":"tap","x":1}""", "{}").forEach { payload ->
            val rejected = AgentToolGroupCatalog.resolve(
                toolCall(AgentToolGroupCatalog.CALL, payload),
                openedGroups = setOf("terminal", "file", "screen"),
            ) as AgentToolGroupCatalog.EffectiveCall.Rejected
            assertEquals("INVALID_TOOL_ARGUMENTS", rejected.code)
            assertTrue(rejected.message.contains("缺少 tool 字段"))
            assertTrue(rejected.message.contains(AgentToolGroupCatalog.SEARCH))
            assertTrue(rejected.message.contains("工具完整名"))
            assertFalse(rejected.message.contains("terminal"))
        }
    }

    @Test
    fun toolNameAliasesAreTolerated() {
        // 兼容明确的旧选择器；name 仅在有参数封装时不是业务字段。
        listOf("tool_name", "function", "name").forEach { alias ->
            val resolved = AgentToolGroupCatalog.resolve(
                toolCall(AgentToolGroupCatalog.CALL, """{"$alias":"tap","arguments":"{\"x\":1}"}"""),
                openedGroups = setOf("screen"),
            )
            assertTrue(
                "$alias 作为工具名别名应被接受：$resolved",
                resolved is AgentToolGroupCatalog.EffectiveCall.Forwarded,
            )
            resolved as AgentToolGroupCatalog.EffectiveCall.Forwarded
            assertEquals("tap", resolved.inner.name)
            assertEquals("""{"x":1}""", resolved.inner.argumentsJson)
        }
    }

    @Test
    fun nestedFunctionRecoversTargetAndArgumentsFromTheSameCall() {
        val call = toolCall(
            AgentToolGroupCatalog.CALL,
            """{"function":{"name":"device_ping","arguments":{"label":"fixture"}}}""",
        )
        val forwarded = AgentToolGroupCatalog.resolve(
            call, openedGroups = setOf("mcp:a8c4c85c"), view = mcpView(),
        ) as AgentToolGroupCatalog.EffectiveCall.Forwarded
        assertEquals(call, forwarded.outer)
        assertEquals(call.id, forwarded.inner.id)
        assertEquals("mcp_a8c4c85c_device_ping_ab12cd34", forwarded.inner.name)
        assertEquals("fixture", JSONObject(forwarded.inner.argumentsJson).getString("label"))
    }

    @Test
    fun explicitToolPreservesFlatBusinessFieldsNamedNameAndFunction() {
        val forwarded = AgentToolGroupCatalog.resolve(
            toolCall(AgentToolGroupCatalog.CALL,
                """{"tool":"device_ping","name":"fixture","function":{"name":"business","arguments":[1]}}"""),
            openedGroups = setOf("mcp:a8c4c85c"), view = mcpView(),
        ) as AgentToolGroupCatalog.EffectiveCall.Forwarded
        val args = JSONObject(forwarded.inner.argumentsJson)
        assertEquals("mcp_a8c4c85c_device_ping_ab12cd34", forwarded.inner.name)
        assertEquals("fixture", args.getString("name"))
        assertEquals("business", args.getJSONObject("function").getString("name"))
        assertFalse(args.has("tool"))
    }

    @Test
    fun rejectsConflictingSelectorsArgumentsAndUnsupportedTypes() {
        listOf(
            """{"tool_name":"tap","function":{"name":"swipe","arguments":{}}}""",
            """{"function":{"name":"tap","arguments":{}},"arguments":{}}""",
            """{"tool":17,"tool_name":"tap","arguments":{}}""",
            """{"tool":{"name":"tap"},"arguments":{}}""",
            """{"function":{"name":17,"arguments":{}}}""",
            """{"function":{"name":"tap","arguments":[1]}}""",
        ).forEach { payload ->
            val result = AgentToolGroupCatalog.resolve(
                toolCall(AgentToolGroupCatalog.CALL, payload), openedGroups = setOf("screen"),
            )
            assertTrue(payload, result is AgentToolGroupCatalog.EffectiveCall.Rejected)
            assertEquals(payload, "INVALID_TOOL_ARGUMENTS", (result as AgentToolGroupCatalog.EffectiveCall.Rejected).code)
        }
    }

    @Test
    fun flattenedInnerArgumentsAreRecovered() {
        // tool 在、arguments 缺，其余键平铺在外层：剩余键当作内层参数，而不是丢掉变 {}。
        val resolved = AgentToolGroupCatalog.resolve(
            toolCall(AgentToolGroupCatalog.CALL, """{"tool":"terminal","command":"ls","cwd":"/"}"""),
            openedGroups = setOf("terminal"),
        )
        assertTrue(resolved is AgentToolGroupCatalog.EffectiveCall.Forwarded)
        val inner = JSONObject((resolved as AgentToolGroupCatalog.EffectiveCall.Forwarded).inner.argumentsJson)
        assertEquals("ls", inner.getString("command"))
        assertEquals("/", inner.getString("cwd"))
        assertFalse(inner.has("tool"))
    }

    @Test
    fun mcpAliasResolutionAcceptsOnlyAUniqueMatchInTheRequestedServer() {
        val view = mcpView()
        val canonical = "mcp_a8c4c85c_device_ping_ab12cd34"
        val registered = AgentToolGroupView.McpMatch.Registered(canonical)
        listOf(canonical, "device_ping", "Device_Ping", "mcp_a8c4c85c_device_ping", canonical.uppercase()).forEach { alias ->
            assertEquals(alias, registered, view.matchMcpName(alias))
        }
        assertEquals(
            AgentToolGroupView.McpMatch.Registered("mcp_a8c4c85c_script_run_ef56ab78"),
            view.matchMcpName("script/run/original_action_name_longer_than_thirty_chars"),
        )
        listOf("mcp_a8c4c85c_device_ping_00000000", "mcp_other_device_ping", "make_coffee").forEach { alias ->
            assertNull(alias, view.matchMcpName(alias))
        }
        assertNull(AgentToolGroupView.static().matchMcpName("device_ping"))
    }

    @Test
    fun ambiguousMcpAliasCannotFallBackToTheOnlyOpenGroupOrTheOnlyRegisteredTool() {
        val first = "mcp_alpha_echo_01234567"
        val second = "mcp_beta_echo_12345678"
        listOf(false, true).forEach { secondOmitted ->
            val view = AgentToolGroupView.of(
                serverGroups = if (secondOmitted) mapOf("mcp:alpha" to setOf(first))
                    else mapOf("mcp:alpha" to setOf(first), "mcp:beta" to setOf(second)),
                summaries = emptyMap(),
                originalMcpNames = if (secondOmitted) mapOf(first to "echo") else mapOf(first to "echo", second to "echo"),
                omittedMcpNames = if (secondOmitted) mapOf(second to "echo") else emptyMap(),
            )
            fun dispatch(target: String) = AgentToolGroupCatalog.resolve(
                toolCall(AgentToolGroupCatalog.CALL, JSONObject().put("tool", target).toString()),
                openedGroups = setOf("mcp:alpha"), view = view,
            )
            val ambiguous = dispatch("echo") as AgentToolGroupCatalog.EffectiveCall.Rejected
            assertEquals("AMBIGUOUS_MCP_TOOL", ambiguous.code)
            assertFalse(ambiguous.message.contains(second))
            val exact = dispatch(first) as AgentToolGroupCatalog.EffectiveCall.Forwarded
            assertEquals(first, exact.inner.name)
            val other = dispatch("mcp_beta_echo") as AgentToolGroupCatalog.EffectiveCall.Rejected
            assertEquals(if (secondOmitted) "MCP_TOOL_LIMIT_REACHED" else "TOOL_GROUP_NOT_OPEN", other.code)
        }
    }

    @Test
    fun nativeMcpAliasStillRequiresDeclarationAndTheCanonicalAccessChecks() {
        val canonical = "mcp_a8c4c85c_device_ping_ab12cd34"
        val alias = "mcp_a8c4c85c_device_ping"
        val session = AgentToolGroupSession(view = mcpView())
        fun route(name: String = alias, declared: Set<String> = emptySet(), disabled: Set<String> = emptySet(),
            allow: ((String) -> Boolean)? = null) = AgentToolGroupCatalog.resolveRoundEntry(
            name, declared, disabledTools = disabled, expertAllowed = allow, session = session,
        )
        assertEquals("TOOL_GROUP_NOT_OPEN", route().rejection?.code)
        assertNull(session.open("mcp:a8c4c85c"))
        val held = route()
        assertEquals(canonical, held.name)
        assertEquals("TOOL_NOT_AVAILABLE", held.rejection?.code)
        assertTrue(held.rejection!!.message.contains(AgentToolGroupCatalog.CALL))
        assertEquals("TOOL_DISABLED", route(disabled = setOf(canonical)).rejection?.code)
        assertEquals("TOOL_NOT_ALLOWED_BY_EXPERT", route(allow = { it != canonical }).rejection?.code)
        assertEquals(AgentToolGroupCatalog.RoundEntry(canonical), route(declared = setOf(canonical)))
        assertEquals("TOOL_NOT_AVAILABLE", route(name = "device_ping", declared = setOf(canonical)).rejection?.code)
        assertEquals("UNKNOWN_TOOL", route(name = "mcp_other_device_ping", declared = setOf(canonical)).rejection?.code)
        assertEquals("UNKNOWN_TOOL", route(name = "${alias}_00000000", declared = setOf(canonical)).rejection?.code)
        assertEquals("TOOL_NOT_AVAILABLE", AgentToolGroupCatalog.resolveRoundEntry(alias, setOf(canonical)).rejection?.code)
    }

    @Test
    fun forwardedMcpCallWithRawNameResolvesToTheReceiptName() {
        val resolved = AgentToolGroupCatalog.resolve(
            toolCall(AgentToolGroupCatalog.CALL, """{"tool":"device_ping","arguments":"{}"}"""),
            openedGroups = setOf("mcp:a8c4c85c"),
            view = mcpView(),
        )
        assertTrue(resolved is AgentToolGroupCatalog.EffectiveCall.Forwarded)
        resolved as AgentToolGroupCatalog.EffectiveCall.Forwarded
        assertEquals("mcp_a8c4c85c_device_ping_ab12cd34", resolved.inner.name)
        assertEquals("mcp:a8c4c85c", resolved.group)
    }

    @Test
    fun closedMcpGroupForwardWithRawNameTellsWhichGroupToOpen() {
        val resolved = AgentToolGroupCatalog.resolve(
            toolCall(AgentToolGroupCatalog.CALL, """{"tool":"device_ping","arguments":"{}"}"""),
            openedGroups = emptySet(),
            view = mcpView(),
        )
        assertTrue(resolved is AgentToolGroupCatalog.EffectiveCall.Rejected)
        val rejected = resolved as AgentToolGroupCatalog.EffectiveCall.Rejected
        assertEquals("TOOL_GROUP_NOT_OPEN", rejected.code)
        assertTrue(rejected.message.contains("mcp:a8c4c85c"))
        assertTrue(rejected.message.contains("mcp_a8c4c85c_device_ping_ab12cd34"))
    }

    @Test
    fun unknownMcpToolMessageListsTheServersRealNames() {
        val resolved = AgentToolGroupCatalog.resolve(
            toolCall(
                AgentToolGroupCatalog.CALL,
                """{"tool":"mcp_a8c4c85c_device_pang_deadbeef","arguments":"{}"}""",
            ),
            openedGroups = setOf("mcp:a8c4c85c"),
            view = mcpView(),
        )
        assertTrue(resolved is AgentToolGroupCatalog.EffectiveCall.Rejected)
        val rejected = resolved as AgentToolGroupCatalog.EffectiveCall.Rejected
        assertEquals("UNKNOWN_TOOL", rejected.code)
        // 纠正文案列出该 server 登记的真名，模型可以直接照抄。
        assertTrue(rejected.message.contains("mcp_a8c4c85c_device_ping_ab12cd34"))
        assertTrue(rejected.message.contains("mcp_a8c4c85c_script_run_ef56ab78"))
    }

    @Test
    fun unknownLocalToolMessageStaysGeneric() {
        val resolved = AgentToolGroupCatalog.resolve(
            toolCall(AgentToolGroupCatalog.CALL, """{"tool":"make_coffee","arguments":"{}"}"""),
            openedGroups = setOf("screen"),
        )
        assertTrue(resolved is AgentToolGroupCatalog.EffectiveCall.Rejected)
        val rejected = resolved as AgentToolGroupCatalog.EffectiveCall.Rejected
        assertEquals("UNKNOWN_TOOL", rejected.code)
        // 非 MCP 未知工具仍走通用文案（不列任何 server 的成员名），
        // 但校验器轮次后带上了纠正提示，不再是光秃秃一句「未知工具」。
        assertTrue(rejected.message.startsWith("未知工具：make_coffee"))
        assertTrue(
            rejected.message.contains("请改用本轮目录已声明的工具名") ||
                rejected.message.contains("相近的工具名"),
        )
        assertFalse(rejected.message.contains("mcp_"))
    }

    @Test
    fun planGoalCrossModeCallsGetModeGuidanceInsteadOfGenericNotAvailable() {
        // 目标/普通模式目录声明 update_goal：调 update_plan 必须指路回 update_goal。
        val planInGoal = AgentToolGroupCatalog.resolveRoundEntry(
            "update_plan", declaredNames = setOf("update_goal", "ask_user"),
        ).rejection!!
        assertEquals("PLAN_MODE_OFF", planInGoal.code)
        assertTrue(planInGoal.message.contains("update_goal"))
        assertTrue(planInGoal.message.contains("不要再调 update_plan"))

        // 计划模式目录声明 update_plan：调 update_goal 必须指路回 update_plan。
        val goalInPlan = AgentToolGroupCatalog.resolveRoundEntry(
            "update_goal", declaredNames = setOf("update_plan", "ask_user"),
        ).rejection!!
        assertEquals("GOAL_MODE_OFF", goalInPlan.code)
        assertTrue(goalInPlan.message.contains("update_plan"))
        assertTrue(goalInPlan.message.contains("不要再调 update_goal"))

        // 组加载档（带 session）同一套说法，不能退回通用「不在目录里」。
        val session = AgentToolGroupSession()
        val withSession = AgentToolGroupCatalog.resolveRoundEntry(
            "update_plan", declaredNames = setOf("update_goal"), session = session,
        ).rejection!!
        assertEquals("PLAN_MODE_OFF", withSession.code)
        assertTrue(withSession.message.contains("update_goal"))

        // 两个都没声明（子代理等禁用清单工具的入口）：直接推进，不输出清单。
        val neither = AgentToolGroupCatalog.resolveRoundEntry(
            "update_plan", declaredNames = setOf("ask_user"),
        ).rejection!!
        assertEquals("PLAN_MODE_OFF", neither.code)
        assertTrue(neither.message.contains("不要输出计划清单"))

        // 经 tool_call 转发计划/目标工具：不能说「直接调用即可」
        // （对方模式下目录里没有它），要指路到目录里声明的另一个。
        val forwarded = AgentToolGroupCatalog.resolve(
            toolCall(AgentToolGroupCatalog.CALL, """{"tool":"update_plan","arguments":"{}"}"""),
            openedGroups = setOf("screen"),
        ) as AgentToolGroupCatalog.EffectiveCall.Rejected
        assertEquals("TOOL_NOT_DEFERRED", forwarded.code)
        assertTrue(forwarded.message.contains("update_goal"))
    }

    @Test
    fun closedGroupForwardRejectionCarriesTargetForAutoOpen() {
        // 自动开组回路靠 targetTool/targetGroup 定位目标；其余拒绝不得带目标，
        // 否则未知/常驻工具也会触发开组尝试。
        val closed = AgentToolGroupCatalog.resolve(
            toolCall(AgentToolGroupCatalog.CALL, """{"tool":"tap","arguments":"{}"}"""),
            openedGroups = emptySet(),
        ) as AgentToolGroupCatalog.EffectiveCall.Rejected
        assertEquals("TOOL_GROUP_NOT_OPEN", closed.code)
        assertEquals("tap", closed.targetTool)
        assertEquals("screen", closed.targetGroup)

        val unknown = AgentToolGroupCatalog.resolve(
            toolCall(AgentToolGroupCatalog.CALL, """{"tool":"make_coffee","arguments":"{}"}"""),
            openedGroups = emptySet(),
        ) as AgentToolGroupCatalog.EffectiveCall.Rejected
        assertNull(unknown.targetTool)
        assertNull(unknown.targetGroup)
    }

    @Test
    fun callSchemaTeachesReceiptNamesAndMcpFullName() {
        val tools = JSONArray()
        AgentToolGroupCatalog.appendSchemas(
            tools,
            includeUseGroup = false,
            includeCall = true,
            includeSearch = false,
        )
        val description = tools.getJSONObject(0).getJSONObject("function").getString("description")
        assertTrue("必须教「名字取自回执」：$description", description.contains("回执 tools 列表"))
        assertTrue("必须教 MCP 完整名口径：$description", description.contains("mcp_ 前缀"))
        assertTrue("必须给出 MCP 完整名示例：$description", description.contains("mcp_a8c4c85c_device_ping_ab12cd34"))
    }

    @Test
    fun openedMcpGroupsPromoteSchemasAndClosedOnesStayHeld() {
        val local = toolSchema("terminal")
        val ping = toolSchema("mcp_a8c4c85c_device_ping_ab12cd34")
        val script = toolSchema("mcp_a8c4c85c_script_run_ef56ab78")
        val other = toolSchema("mcp_1234abcd_other_tool_00112233")
        val additional = JSONArray().put(local).put(ping).put(script).put(other)

        val merged = AgentToolDirectory.appendOpenedMcpTools(
            JSONArray().put(local), additional, setOf("mcp:a8c4c85c"),
        )
        val names = merged.names()
        assertTrue("已开组的 MCP 工具必须转正下发", "mcp_a8c4c85c_device_ping_ab12cd34" in names)
        assertTrue("mcp_a8c4c85c_script_run_ef56ab78" in names)
        assertTrue("本地工具照旧保留", "terminal" in names)
        assertFalse("未开 server 的工具不得随之下发", "mcp_1234abcd_other_tool_00112233" in names)

        // 未开任何 MCP 组：一个字节都不动（OFF/冷启动口径）。
        val untouched = AgentToolDirectory.appendOpenedMcpTools(
            JSONArray().put(local), additional, emptySet(),
        )
        assertEquals(setOf("terminal"), untouched.names())
    }

    @Test
    fun openedMcpPromotionHonorsPerToolSwitch() {
        val ping = toolSchema("mcp_a8c4c85c_device_ping_ab12cd34")
        val script = toolSchema("mcp_a8c4c85c_script_run_ef56ab78")
        val additional = JSONArray().put(ping).put(script)
        val merged = AgentToolDirectory.appendOpenedMcpTools(
            JSONArray(), additional, setOf("mcp:a8c4c85c"),
            disabledTools = setOf("mcp_a8c4c85c_script_run_ef56ab78"),
        )
        assertTrue("mcp_a8c4c85c_device_ping_ab12cd34" in merged.names())
        assertFalse("能力页关掉的 MCP 工具不得转正", "mcp_a8c4c85c_script_run_ef56ab78" in merged.names())
    }

    // —— 开组状态 ——

    @Test
    fun openingIsIdempotentAndUncappedPerRun() {
        val session = AgentToolGroupSession()
        assertNull(session.open("screen"))
        assertNull("重复打开同一组幂等，不占配额", session.open("screen"))
        assertNull(session.open("file"))
        assertNull(session.open("terminal"))
        assertTrue(session.openedGroups().containsAll(setOf("screen", "file", "terminal")))

        // P0-1：run 级开组上限已移除（对齐 expressive）。开多少组由模型按需决定，
        // 准入由组开关／专家白名单／逐工具开关把关；同一 run 里第 4 组起照常打开。
        assertNull(session.open("device"))
        assertNull(session.open("browser"))
        assertTrue(
            "开组不再受写死上限约束",
            session.openedGroups().containsAll(setOf("screen", "file", "terminal", "device", "browser")),
        )
    }

    @Test
    fun openingRejectsUnknownAndResidentGroups() {
        val session = AgentToolGroupSession()
        assertTrue(session.open("no_such_group")!!.contains("UNKNOWN_TOOL_GROUP"))
        assertTrue(session.open(AgentToolGroups.BASIC)!!.contains("UNKNOWN_TOOL_GROUP"))
        assertTrue(session.openedGroups().isEmpty())
    }

    @Test
    fun openingReceiptListsMembersAndCallVia() {
        val receipt = JSONObject(AgentToolGroupCatalog.openedReceipt("terminal", setOf("terminal", "get_logcat")))
        assertTrue(receipt.getBoolean("ok"))
        assertEquals("terminal", receipt.getString("group"))
        assertEquals(listOf("get_logcat", "terminal"), receipt.getJSONArray("tools").toStringList())
        assertEquals(AgentToolGroupCatalog.CALL, receipt.getString("call_via"))
    }

    @Test
    fun directCallToADeferredToolTellsTheModelWhichGroupToOpen() {
        val (code, message) = AgentToolGroupCatalog.notAvailableMessage("tap")
        assertEquals("TOOL_GROUP_NOT_OPEN", code)
        assertTrue(message.contains(AgentToolGroupCatalog.USE_GROUP))
        assertTrue(message.contains(AgentToolGroupCatalog.CALL))
        assertTrue(message.contains("screen"))

        // 常驻或未登记的工具仍走原来的通用文案。
        assertEquals(
            "TOOL_NOT_AVAILABLE",
            AgentToolGroupCatalog.notAvailableMessage("update_plan").first,
        )
        assertEquals(
            "TOOL_NOT_AVAILABLE",
            AgentToolGroupCatalog.notAvailableMessage("make_coffee").first,
        )
    }

    @Test
    fun indexMessageListsOnlyDeferredGroups() {
        val index = AgentToolGroups.indexMessage()
        AgentToolGroups.deferredGroups.forEach { group ->
            assertTrue("索引缺少组 ${group.id}", index.contains(group.id))
        }
        // 常驻组不该出现在索引里：它没有「需要打开」这一步。
        assertFalse(index.contains("- ${AgentToolGroups.BASIC}："))
        assertTrue(index.contains(AgentToolGroupCatalog.USE_GROUP))
        assertTrue(index.contains(AgentToolGroupCatalog.CALL))
    }

    @Test
    fun loadingPolicyFallsBackToProviderGrayscale() {
        assertEquals(
            false,
            AgentToolGroupLoadingPolicy.enabled("anthropic", io.github.mangi.eta.config.Prefs.Keys.TOOL_GROUP_LOADING_OFF),
        )
        assertEquals(
            true,
            AgentToolGroupLoadingPolicy.enabled("custom", io.github.mangi.eta.config.Prefs.Keys.TOOL_GROUP_LOADING_GROUP),
        )
        // 未写配置时按 providerType 灰度：custom 覆盖各类自建中转，先不纳入。
        assertEquals(false, AgentToolGroupLoadingPolicy.enabled("custom", "unknown-mode"))
        assertEquals(true, AgentToolGroupLoadingPolicy.enabled("anthropic", "unknown-mode"))
    }

    // —— 工具构造 ——

    private fun groupsContaining(name: String): List<String> = AgentToolGroups.deferredGroups
        .filter { name in it.toolNames }
        .map { it.id } + listOfNotNull(
        AgentToolGroups.members(AgentToolGroups.BASIC)?.takeIf { name in it }?.let { AgentToolGroups.BASIC },
    )

    private fun JSONArray.names(): Set<String> = (0 until length()).mapTo(linkedSetOf()) {
        getJSONObject(it).getJSONObject("function").getString("name")
    }

    private fun JSONArray.toStringList(): List<String> = (0 until length()).map { optString(it) }

    /** 单测用的 MCP 动态组视图：一个 server、两个工具（名字含 8 位十六进制摘要，与 modelToolName 同形）。 */
    private fun mcpView() = AgentToolGroupView.of(
        serverGroups = mapOf(
            "mcp:a8c4c85c" to setOf(
                "mcp_a8c4c85c_device_ping_ab12cd34",
                "mcp_a8c4c85c_script_run_ef56ab78",
            ),
        ),
        summaries = mapOf("mcp:a8c4c85c" to "MCP 服务器「dev」：device_ping、script_run"),
        originalMcpNames = mapOf(
            "mcp_a8c4c85c_device_ping_ab12cd34" to "device_ping",
            "mcp_a8c4c85c_script_run_ef56ab78" to "script/run/original_action_name_longer_than_thirty_chars",
        ),
    )

    private fun toolCall(name: String, arguments: String) = AgentModelClient.ToolCall(
        id = "call-$name",
        name = name,
        argumentsJson = arguments,
    )

    private fun toolSchema(name: String) = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put("description", name)
                .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject())),
        )

    private fun fullDirectory(): JSONArray = directory()

    private fun directory(
        disabledTools: Set<String> = emptySet(),
        additionalTools: JSONArray? = null,
    ): JSONArray = AgentToolDirectory
        .build(
            terminalTools = true,
            browserTools = true,
            deviceDirectTools = true,
            deviceSensitiveReadTools = true,
            deviceSensitiveActionTools = true,
            skillGitHubDiscovery = true,
            skillGitHubInstall = true,
            memoryTools = true,
            memoryWritable = true,
            capabilities = AgentToolCapabilities(rootAvailable = true),
            localWebSearch = true,
            localProfile = LocalToolProfile.FULL,
            policy = AgentToolPolicy(),
            additionalTools = additionalTools,
            disabledTools = disabledTools,
        )
        .also { tools ->
            // 子智能体与角色记忆工具由 Runtime 侧追加（不在 AgentToolCatalog 里），
            // 分组表覆盖断言必须把它们算进去，否则它俩永远是「未分组」。
            CharacterMemoryTools.appendSchemas(tools)
            AgentSubagentToolCatalog.appendSchemas(tools)
        }
}
