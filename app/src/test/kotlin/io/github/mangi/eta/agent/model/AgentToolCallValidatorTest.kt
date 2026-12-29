package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具校验优化：全量报错、enum 允许值、额外字段建议、未知工具相近名、
 * 无歧义强转（且强转值真正到达执行层）、additionalProperties 中央注入、
 * 错误信封四字段与异常净化。
 *
 * 纯 JVM 用例（不引 Robolectric）：arm64 上 Robolectric 会被静默跳过，等于没写。
 */
class AgentToolCallValidatorTest {

    @Test
    fun multipleErrorsAreReportedAtOnce() {
        val result = validator().validateAndCoerce(
            call("demo", """{"count":-5,"mode":"quick","bogus":1}"""),
        )
        assertNotNull(result.error)
        assertEquals(3, result.errors.size)
        assertTrue(result.error!!.contains("3 处问题"))
        assertTrue(result.error.contains("不能小于"))
        assertTrue(result.error.contains("允许值"))
        assertTrue(result.error.contains("不允许额外字段 bogus"))
        // 参数可修正：信封语义 retryable=true，next_step 说明怎么改。
        assertTrue(result.retryable)
        assertTrue(result.nextStep.contains("修正参数"))
        assertEquals("INVALID_TOOL_ARGUMENTS", result.code)
    }

    @Test
    fun enumErrorListsAllowedValues() {
        val error = validator().validate(call("demo", """{"count":1,"mode":"quick"}"""))
        assertNotNull(error)
        assertTrue(error!!.contains("fast"))
        assertTrue(error.contains("slow"))
    }

    @Test
    fun extraFieldErrorListsAllowedFieldsAndSimilarSuggestion() {
        val error = validator().validate(
            call("demo", """{"count":1,"mode":"fast","cuont":2}"""),
        )
        assertNotNull(error)
        assertTrue(error!!.contains("不允许额外字段 cuont"))
        assertTrue(error.contains("允许字段"))
        assertTrue(error.contains("是否想写 count"))
    }

    @Test
    fun unknownToolSuggestsSimilarNamesWithoutProfileAdvice() {
        val validator = AgentToolCallValidator(
            JSONArray()
                .put(AgentToolSchema.function("terminal", "终端", objectParams()))
                .put(AgentToolSchema.function("tap", "点击", objectParams()))
                .put(AgentToolSchema.function("read_file", "读文件", objectParams())),
        )
        val result = validator.validateAndCoerce(call("terminl", "{}"))
        assertNotNull(result.error)
        assertTrue(result.error!!.contains("不在本轮工具目录里"))
        assertTrue(result.error.contains("terminal"))
        assertFalse(result.error.contains("全部工具"))
        assertTrue(result.retryable)
        assertTrue(result.nextStep.contains("相近名"))

        // 相近名最多 top-3。
        val many = similarNames(
            "read_filx",
            listOf("read_file", "read_files", "read_fil", "read_file2", "read_fil3"),
        )
        assertTrue(many.size <= 3)
        assertTrue(many.isNotEmpty())
    }

    @Test
    fun unknownToolInGroupCatalogAlsoSuggestsSimilarNames() {
        val (code, message) = AgentToolGroupCatalog.notAvailableMessage("terminl")
        assertEquals("TOOL_NOT_AVAILABLE", code)
        assertTrue(message.contains("不在本轮工具目录里"))
        assertTrue(message.contains("terminal"))
        assertFalse(message.contains("全部工具"))
    }

    @Test
    fun stringCoercionSucceedsAndExecutorReceivesCoercedValues() {
        val result = validator().validateAndCoerce(
            call(
                "demo",
                """{"count":"42","enabled":"true","mode":"fast","ratio":"1.5",""" +
                    """"name":123,"tags":["1","2"],"nested":{"x":"7"}}""",
            ),
        )
        assertNull(result.error)
        assertTrue(result.coercions.isNotEmpty())
        assertTrue(result.coercions.any { it.contains("arguments.count") })

        // 模拟 AgentLoop 把 validation.call 交给执行层：拿到的是强转值而非原串。
        var executed: AgentModelClient.ToolCall? = null
        val executor = AgentModelClient.ToolExecutor { executed = it; AgentModelClient.ToolResult("{}") }
        executor.execute(result.call)
        val args = JSONObject(executed!!.argumentsJson)
        assertEquals(42, args.getInt("count"))
        assertTrue(args.get("count") is Number)
        assertEquals(true, args.getBoolean("enabled"))
        assertEquals(1.5, args.getDouble("ratio"), 0.0)
        assertEquals("123", args.getString("name"))
        assertEquals(1, args.getJSONArray("tags").getInt(0))
        assertEquals(7, args.getJSONObject("nested").getInt("x"))
    }

    @Test
    fun jsonTextCoercionForArrayAndObject() {
        val result = validator().validateAndCoerce(
            call("demo", """{"count":1,"mode":"fast","tags":"[1,2]","nested":"{\"x\":3}"}"""),
        )
        assertNull(result.error)
        val args = JSONObject(result.call.argumentsJson)
        assertEquals(2, args.getJSONArray("tags").getInt(1))
        assertEquals(3, args.getJSONObject("nested").getInt("x"))
    }

    @Test
    fun ambiguousValuesAreNotCoerced() {
        // "1.5"→integer 会丢小数、"yes"→boolean 语义不定、带空格数字串、
        // JSON 文本带尾巴：都按类型错误报，不强转。
        assertNotNull(validator().validate(call("demo", """{"count":"1.5","mode":"fast"}""")))
        assertNotNull(
            validator().validate(call("demo", """{"count":1,"mode":"fast","enabled":"yes"}""")),
        )
        assertNotNull(validator().validate(call("demo", """{"count":" 42","mode":"fast"}""")))
        assertNotNull(
            validator().validate(call("demo", """{"count":1,"mode":"fast","tags":"[1] garbage"}""")),
        )
        // 大小写不敏感的 true/false 是无歧义的，可以转。
        assertNull(
            validator().validate(call("demo", """{"count":1,"mode":"fast","enabled":"TRUE"}""")),
        )
    }

    @Test
    fun coercedValueStillCheckedAgainstConstraints() {
        val error = validator().validate(call("demo", """{"count":"999","mode":"fast"}"""))
        assertNotNull(error)
        assertTrue(error!!.contains("不能大于"))
    }

    @Test
    fun validCallArgumentsPassThroughUnchanged() {
        val original = """{"count":1,"mode":"fast"}"""
        val result = validator().validateAndCoerce(call("demo", original))
        assertNull(result.error)
        assertTrue(result.coercions.isEmpty())
        assertEquals(original, result.call.argumentsJson)
    }

    @Test
    fun additionalPropertiesInjectedCentrally() {
        val parameters = objectParams()
        val tool = AgentToolSchema.function("demo", "演示", parameters)
        val injected = tool.getJSONObject("function").getJSONObject("parameters")
        assertEquals(false, injected.getBoolean("additionalProperties"))
        // 入参不被就地修改。
        assertFalse(parameters.has("additionalProperties"))
    }

    @Test
    fun additionalPropertiesInjectionPreservesDeclaredAndFreeObjects() {
        // 顶层已声明 true：保留。
        val open = AgentToolSchema.function(
            "open",
            "自由对象",
            JSONObject()
                .put("type", "object")
                .put("properties", JSONObject().put("q", JSONObject().put("type", "string")))
                .put("additionalProperties", true),
        ).getJSONObject("function").getJSONObject("parameters")
        assertEquals(true, open.getBoolean("additionalProperties"))

        // 嵌套自由对象参数（arguments）不受顶层注入影响。
        val nested = AgentToolSchema.function(
            "forward",
            "转发",
            JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject().put(
                        "arguments",
                        JSONObject().put("type", "object").put("additionalProperties", true),
                    ),
                ),
        ).getJSONObject("function").getJSONObject("parameters")
        assertEquals(false, nested.getBoolean("additionalProperties"))
        assertEquals(
            true,
            nested.getJSONObject("properties").getJSONObject("arguments")
                .getBoolean("additionalProperties"),
        )

        // 无 properties（可能是自由对象）与 patternProperties：豁免不注入。
        val free = AgentToolSchema.function(
            "free",
            "自由",
            JSONObject().put("type", "object"),
        ).getJSONObject("function").getJSONObject("parameters")
        assertFalse(free.has("additionalProperties"))
        val patterned = AgentToolSchema.function(
            "patterned",
            "模式键",
            JSONObject()
                .put("type", "object")
                .put("properties", JSONObject())
                .put(
                    "patternProperties",
                    JSONObject().put("^x-", JSONObject().put("type", "string")),
                ),
        ).getJSONObject("function").getJSONObject("parameters")
        assertFalse(patterned.has("additionalProperties"))
    }

    @Test
    fun errorEnvelopeCarriesFourFields() {
        val fixable = JSONObject(
            AgentToolErrorEnvelope.json("INVALID_TOOL_ARGUMENTS", "arguments.count 类型应为 integer"),
        )
        assertEquals("INVALID_TOOL_ARGUMENTS", fixable.getString("code"))
        assertTrue(fixable.getString("message").contains("count"))
        assertEquals(true, fixable.getBoolean("retryable"))
        assertTrue(fixable.getString("next_step").contains("修正参数"))

        val disabled = JSONObject(AgentToolErrorEnvelope.json("TOOL_DISABLED", "已关闭"))
        assertEquals(false, disabled.getBoolean("retryable"))
        assertTrue(disabled.getString("next_step").isNotBlank())

        // 组目录拒绝回执同口径。
        val group = JSONObject(
            AgentToolGroupCatalog.rejection("TOOL_GROUP_NOT_OPEN", "先开组 terminal"),
        )
        assertEquals("TOOL_GROUP_NOT_OPEN", group.getString("code"))
        assertEquals(true, group.getBoolean("retryable"))
        assertTrue(group.getString("next_step").contains("tools_use_group"))
    }

    @Test
    fun exceptionRawTextNeverReachesModel() {
        val secret = "token=supersecretvalue123"
        val envelope = JSONObject(
            AgentToolErrorEnvelope.exceptionJson(
                throwable = RuntimeException("boom $secret at /data/private/path"),
            ),
        )
        assertEquals("TOOL_ERROR", envelope.getString("code"))
        assertFalse(envelope.getString("message").contains("supersecretvalue123"))
        assertFalse(envelope.getString("message").contains("/data/private"))
        assertEquals(false, envelope.getBoolean("retryable"))
        assertTrue(envelope.getString("next_step").isNotBlank())

        // 净化：凭据形态遮蔽 + 超长截断。
        val sanitized = AgentToolErrorEnvelope.sanitize(
            "Authorization: Bearer abcdefghijklmnop " + "x".repeat(5_000),
        )
        assertFalse(sanitized.contains("abcdefghijklmnop"))
        assertTrue(sanitized.length <= AgentToolErrorEnvelope.MAX_MESSAGE_CHARS + 10)
        assertTrue(sanitized.contains("已截断"))
    }

    private fun validator(): AgentToolCallValidator = AgentToolCallValidator(
        JSONArray().put(AgentToolSchema.function("demo", "演示工具", demoParameters())),
    )

    private fun demoParameters(): JSONObject = JSONObject()
        .put("type", "object")
        .put(
            "properties",
            JSONObject()
                .put(
                    "count",
                    JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 100),
                )
                .put("enabled", JSONObject().put("type", "boolean"))
                .put("ratio", JSONObject().put("type", "number"))
                .put("name", JSONObject().put("type", "string"))
                .put(
                    "mode",
                    JSONObject().put("type", "string")
                        .put("enum", JSONArray().put("fast").put("slow")),
                )
                .put(
                    "tags",
                    JSONObject().put("type", "array")
                        .put("items", JSONObject().put("type", "integer")),
                )
                .put(
                    "nested",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put("x", JSONObject().put("type", "integer")),
                        )
                        .put("additionalProperties", false),
                ),
        )
        .put("required", JSONArray().put("count").put("mode"))

    private fun objectParams(): JSONObject = JSONObject()
        .put("type", "object")
        .put("properties", JSONObject())

    private fun call(name: String, argumentsJson: String): AgentModelClient.ToolCall =
        AgentModelClient.ToolCall(id = "c-$name", name = name, argumentsJson = argumentsJson)
}
