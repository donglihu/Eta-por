package io.github.mangi.eta.agent.model

import io.github.mangi.eta.core.safeLogType
import java.math.BigDecimal
import org.json.JSONArray
import org.json.JSONObject

/**
 * 在工具执行前校验模型参数；这里只检查调用合同，不承担权限审批或安全策略。
 *
 * 报错口径（给模型一次改对的机会）：
 * - 一次收集全部参数错误再返回，不在第一个错误处停下；
 * - enum 带允许值、额外字段带允许清单与相近字段建议、未知工具带相近工具名；
 * - 无歧义的类型错位做安全强转（`"123"`→integer、`"true"`→boolean 等），
 *   强转后的参数经 [ValidationResult.call] 真正传给执行层，并在
 *   [ValidationResult.coercions] 里注明；有歧义的一律不转、按错误报。
 */
internal class AgentToolCallValidator(
    tools: JSONArray,
    /**
     * 额外 schema：按需加载时被摘下的延迟工具。
     *
     * 目录里没有它们（`tool_call` 转发过来的真名必须能校验参数），但也不能因此放宽——
     * 只有 [AgentToolDirectory.heldSchemas] 里真实存在、且所属组已打开的才会走到这里，
     * 判定在 [AgentToolGroupCatalog.resolve]。
     */
    extraSchemas: Map<String, JSONObject> = emptyMap(),
) {
    private data class ToolSchema(
        val parameters: JSONObject,
        val root: JSONObject,
    )

    /**
     * 一次校验的结果。
     *
     * [error] 为 null 表示通过，此时执行层必须用 [call]（可能已强转参数），
     * 不能再用模型原始调用；[coercions] 逐条说明强转了什么，供回执/日志注明。
     * [errors] 是全部错误清单，[error] 是拼给模型看的一段文本。
     */
    internal data class ValidationResult(
        val error: String?,
        val call: AgentModelClient.ToolCall,
        val coercions: List<String> = emptyList(),
        val errors: List<String> = emptyList(),
        /** 错误信封字段：[error] 非空时三者齐全，供回执直接组装。 */
        val code: String = "INVALID_TOOL_ARGUMENTS",
        val retryable: Boolean = true,
        val nextStep: String = "按 message 逐项修正参数后重新调用同一工具；不要原样重发。",
    )

    /** 一次校验的收集器：错误与强转说明都往里攒，试探性分支用独立实例丢弃。 */
    private class Collector(
        /** 全局校验步数预算（试探分支共享同一计数，防组合分支指数爆炸挂死）。 */
        val budget: IntArray = intArrayOf(MAX_VALIDATION_STEPS),
    ) {
        val errors = mutableListOf<String>()
        val coercions = mutableListOf<String>()
        var truncated = false

        /** 消耗一步预算；耗尽抛 [BudgetExceeded] 短路整次校验，防上层继续组合调用。 */
        fun step() {
            if (budget[0] <= 0) throw BudgetExceeded()
            budget[0] -= 1
        }

        class BudgetExceeded : RuntimeException()

        fun error(message: String) {
            if (errors.size < AgentToolCallValidator.MAX_REPORTED_ERRORS) {
                errors += message
            } else {
                truncated = true
            }
        }
    }

    private val schemasByName: Map<String, ToolSchema> = buildMap {
        for (index in 0 until tools.length()) {
            val function = tools.optJSONObject(index)?.optJSONObject("function") ?: continue
            val name = function.optString("name").trim()
            val parameters = function.optJSONObject("parameters") ?: continue
            if (name.isNotBlank()) put(name, ToolSchema(parameters, parameters))
        }
        extraSchemas.forEach { (name, parameters) ->
            if (name.isNotBlank() && name !in this) put(name, ToolSchema(parameters, parameters))
        }
    }

    /** 兼容旧接口：只取错误文本。需要强转后参数的调用方用 [validateAndCoerce]。 */
    fun validate(call: AgentModelClient.ToolCall): String? = validateAndCoerce(call).error

    fun validateAndCoerce(call: AgentModelClient.ToolCall): ValidationResult {
        val toolSchema = schemasByName[call.name]
            ?: unknownToolMessage(call.name).let { message ->
                return ValidationResult(
                    error = message,
                    call = call,
                    errors = listOf(message),
                    nextStep = "改用本轮目录已声明的工具名（message 里的相近名可参考）后重试；" +
                        "不要猜名字，也不要为此切换工具档。",
                )
            }
        val arguments = runCatching { JSONObject(call.argumentsJson.ifBlank { "{}" }) }
            .getOrElse {
                val message = "参数不是有效的 JSON object"
                return ValidationResult(
                    error = message,
                    call = call,
                    errors = listOf(message),
                    nextStep = "把 arguments 改成合法的 JSON object 字符串后重新调用；不要原样重发。",
                )
            }
        val collector = Collector()
        try {
            validateValue(
                value = arguments,
                schema = toolSchema.parameters,
                root = toolSchema.root,
                path = "arguments",
                depth = 0,
                collector = collector,
            )
        } catch (exceeded: Collector.BudgetExceeded) {
            collector.error("arguments 的 Schema 校验步数超预算（组合分支过多），已停止深入校验")
        }
        if (collector.errors.isNotEmpty()) {
            return ValidationResult(
                error = formatErrors(collector),
                call = call,
                coercions = collector.coercions.toList(),
                errors = collector.errors.toList(),
            )
        }
        // 强转是就地改的这份新解析的参数对象；没强转时原样透传模型给的字符串，
        // 免得重新序列化改变键序/数字写法，惊动下游按原文做的比对。
        val effectiveCall = if (collector.coercions.isEmpty()) {
            call
        } else {
            call.copy(argumentsJson = arguments.toString())
        }
        return ValidationResult(
            error = null,
            call = effectiveCall,
            coercions = collector.coercions.toList(),
        )
    }

    /**
     * 目录外工具的说明：只说「不在本轮目录」这一事实并给相近名，
     * 不再误导模型去切工具档——工具不在目录的原因很多（未开组、被关、专家裁剪、
     * 名字写错），切档未必能解决；开组/开关的准确说法由目录层在更早处给出。
     */
    private fun unknownToolMessage(name: String): String {
        val suggestions = similarNames(name, schemasByName.keys)
        val hint = if (suggestions.isEmpty()) {
            "请改用本轮目录里已声明的工具名，不要换成别的工具硬凑"
        } else {
            "相近的已声明工具：" + suggestions.joinToString("、") + "；请确认是否写错了名字"
        }
        return "工具「$name」不在本轮工具目录里（未声明或未开放），本次未执行。$hint"
    }

    private fun formatErrors(collector: Collector): String {
        val errors = collector.errors
        val body = if (errors.size == 1) {
            errors.single()
        } else {
            buildString {
                append("参数有 ${errors.size} 处问题，请一次全部修正：")
                errors.forEachIndexed { index, message ->
                    append("\n${index + 1}. ").append(message)
                }
            }
        }
        return if (collector.truncated) {
            body + "\n（错误过多，仅列前 $MAX_REPORTED_ERRORS 处）"
        } else {
            body
        }
    }

    /**
     * 校验一个值并返回（可能强转后的）值；父级负责把返回值写回容器。
     * 错误与强转说明都进 [collector]，不在第一处停下。
     */
    private fun validateValue(
        value: Any?,
        schema: JSONObject,
        root: JSONObject,
        path: String,
        depth: Int,
        collector: Collector,
    ): Any? {
        if (depth > MAX_SCHEMA_DEPTH) {
            collector.error("$path 的 Schema 引用层级过深")
            return value
        }
        collector.step()

        schema.optString("\$ref").takeIf { it.isNotBlank() }?.let { reference ->
            val referenced = resolveReference(root, reference)
            if (referenced == null) {
                collector.error("$path 的 Schema 引用无法解析：$reference")
            } else {
                // $ref 指向的 schema 与同级关键字是「且」关系；两段强转结果都要写回，
                // 以同级关键字处理完的最终值为准。
                val referencedCoerced =
                    validateSchema(value, referenced, root, path, depth + 1, collector)
                return validateRest(referencedCoerced, schema, root, path, depth, collector)
            }
        }
        return validateRest(value, schema, root, path, depth, collector)
    }

    private fun validateRest(
        value: Any?,
        schema: JSONObject,
        root: JSONObject,
        path: String,
        depth: Int,
        collector: Collector,
    ): Any? {
        var current = validateComposition(value, schema, root, path, depth, collector)

        if (schema.optBoolean("nullable", false) && isJsonNull(current)) return current

        // 类型检查与安全强转：强转成功后继续按强转值查 enum/范围等其余约束；
        // 强转不了才报类型错误，且不再拿错类型的值去查后续约束（只会刷屏假错误）。
        val type = schema.opt("type")
        if (type != null && type != JSONObject.NULL && !matchesType(current, type)) {
            val coerced = tryCoerce(current, type, schema)
            if (coerced == null) {
                collector.error(
                    "$path 类型应为 ${describeType(type)}，实际为 ${describeValue(current)}" +
                        enumHint(schema),
                )
                return current
            }
            collector.coercions += "$path 已由 ${describeValue(current)} 强转为 ${describeValue(coerced)}"
            current = coerced
        }

        if (schema.has("const") && !jsonEquals(schema.opt("const"), current)) {
            collector.error("$path 必须等于 ${describeJson(schema.opt("const"))}")
        }
        val enum = schema.optJSONArray("enum")
        if (enum != null && (0 until enum.length()).none { jsonEquals(enum.opt(it), current) }) {
            collector.error(
                "$path 的值 ${describeJson(current)} 不在允许值集合中，允许值：" +
                    describeEnumValues(enum),
            )
        }

        when (current) {
            is JSONObject -> validateObject(current, schema, root, path, depth, collector)
            is JSONArray -> validateArray(current, schema, root, path, depth, collector)
            is String -> validateString(current, schema, path, collector)
            is Number -> validateNumber(current, schema, path, collector)
            else -> Unit
        }
        return current
    }

    /** 组合分支的试探结果：错误与强转都先关在试探收集器里，确认采用才合并。 */
    private class BranchOutcome(val coerced: Any?, val trial: Collector)

    private fun trialBranch(
        value: Any?,
        branch: Any?,
        root: JSONObject,
        path: String,
        depth: Int,
        budget: IntArray,
    ): BranchOutcome {
        val trial = Collector(budget)
        val coerced = validateSchema(value, branch, root, path, depth + 1, trial)
        return BranchOutcome(coerced, trial)
    }

    /**
     * 组合关键字校验，返回（可能强转后的）值。
     *
     * 强转只在结果无歧义时应用：anyOf 只有一个分支命中、oneOf 恰好一个、
     * allOf 各分支强转结果一致且强转值能干净地通过全部支。`not`/`if` 的
     * 判定按原值字面语义（靠强转才命中的不算命中），contains 同理在
     * [validateArray] 里只数干净命中——否则会出现「校验靠强转通过、
     * 执行层却拿到原值」的假通过。
     */
    private fun validateComposition(
        value: Any?,
        schema: JSONObject,
        root: JSONObject,
        path: String,
        depth: Int,
        collector: Collector,
    ): Any? {
        var current = value
        schema.optJSONArray("allOf")?.let { branches ->
            val outcomes = (0 until branches.length()).map { index ->
                trialBranch(current, branches.opt(index), root, path, depth, collector.budget)
            }
            outcomes.forEach { outcome -> outcome.trial.errors.forEach(collector::error) }
            val candidates = outcomes.filter { it.trial.errors.isEmpty() && it.coerced !== current }
            if (candidates.isNotEmpty() && outcomes.all { it.trial.errors.isEmpty() }) {
                val distinct = candidates.distinctBy { canonicalJson(it.coerced).toString() }
                val proposed = distinct.singleOrNull()?.coerced
                val revalidates = proposed != null && (0 until branches.length()).all { index ->
                    val trial = Collector(collector.budget)
                    validateSchema(proposed, branches.opt(index), root, path, depth + 1, trial)
                    trial.errors.isEmpty() && trial.coercions.isEmpty()
                }
                if (revalidates) {
                    candidates.flatMap { it.trial.coercions }.distinct().forEach { collector.coercions += it }
                    current = proposed
                } else {
                    collector.error("$path 的 allOf 分支对类型要求不一致，无法安全强转，请按声明类型传值")
                }
            }
        }
        schema.optJSONArray("anyOf")?.let { branches ->
            val outcomes = (0 until branches.length()).map { index ->
                trialBranch(current, branches.opt(index), root, path, depth, collector.budget)
            }
            val matches = outcomes.filter { it.trial.errors.isEmpty() }
            if (matches.isEmpty()) {
                collector.error("$path 不符合 anyOf 中的任何 Schema" + branchHint(branches))
            } else {
                val distinct = matches.distinctBy { canonicalJson(it.coerced).toString() }
                if (distinct.size == 1 && distinct.single().coerced !== current) {
                    matches.flatMap { it.trial.coercions }.distinct().forEach { collector.coercions += it }
                    current = distinct.single().coerced
                }
            }
        }
        schema.optJSONArray("oneOf")?.let { branches ->
            val outcomes = (0 until branches.length()).map { index ->
                trialBranch(current, branches.opt(index), root, path, depth, collector.budget)
            }
            val matches = outcomes.filter { it.trial.errors.isEmpty() }
            if (matches.size != 1) {
                collector.error("$path 必须且只能符合 oneOf 中的一个 Schema" + branchHint(branches))
            } else if (matches.single().coerced !== current) {
                collector.coercions += matches.single().trial.coercions
                current = matches.single().coerced
            }
        }
        schema.opt("not").takeUnless { it == null || it == JSONObject.NULL }?.let { rejected ->
            val outcome = trialBranch(current, rejected, root, path, depth, collector.budget)
            if (outcome.trial.errors.isEmpty() && outcome.trial.coercions.isEmpty()) {
                collector.error("$path 符合了 not 禁止的 Schema")
            }
        }
        schema.opt("if").takeUnless { it == null || it == JSONObject.NULL }?.let { condition ->
            val conditionOutcome = trialBranch(current, condition, root, path, depth, collector.budget)
            val cleanMatch = conditionOutcome.trial.errors.isEmpty() &&
                conditionOutcome.trial.coercions.isEmpty()
            val branch = if (cleanMatch) schema.opt("then") else schema.opt("else")
            if (branch != null && branch != JSONObject.NULL) {
                val outcome = trialBranch(current, branch, root, path, depth, collector.budget)
                outcome.trial.errors.forEach(collector::error)
                if (outcome.trial.errors.isEmpty() && outcome.coerced !== current) {
                    collector.coercions += outcome.trial.coercions
                    current = outcome.coerced
                }
            }
        }
        return current
    }

    /** anyOf/oneOf 报错时把各分支的必填字段列出来，模型才知道该怎么改。 */
    private fun branchHint(branches: JSONArray): String {
        val hints = (0 until branches.length()).mapNotNull { index ->
            val required = branches.optJSONObject(index)?.optJSONArray("required") ?: return@mapNotNull null
            val fields = (0 until required.length()).map { required.optString(it) }.filter { it.isNotBlank() }
            if (fields.isEmpty()) null else "必填 " + fields.joinToString("+")
        }
        return if (hints.isEmpty()) "" else "（分支要求：" + hints.joinToString("；") + "）"
    }

    private fun validateObject(
        value: JSONObject,
        schema: JSONObject,
        root: JSONObject,
        path: String,
        depth: Int,
        collector: Collector,
    ) {
        val size = value.length()
        schema.optInteger("minProperties")?.let { if (size < it) collector.error("$path 的字段数不能少于 $it") }
        schema.optInteger("maxProperties")?.let { if (size > it) collector.error("$path 的字段数不能超过 $it") }

        schema.optJSONArray("required")?.let { required ->
            for (index in 0 until required.length()) {
                val key = required.optString(index)
                if (key.isNotBlank() && !value.has(key)) {
                    collector.error("$path 缺少必填字段 $key")
                }
            }
        }

        schema.optJSONObject("dependentRequired")?.let { dependencies ->
            for (key in dependencies.keys()) {
                if (!value.has(key)) continue
                val required = dependencies.optJSONArray(key) ?: continue
                for (index in 0 until required.length()) {
                    val dependent = required.optString(index)
                    if (!value.has(dependent)) {
                        collector.error("$path.$key 要求同时提供字段 $dependent")
                    }
                }
            }
        }

        val properties = schema.optJSONObject("properties")
        val patternProperties = schema.optJSONObject("patternProperties")
        val additionalProperties = schema.opt("additionalProperties")
        // 允许清单：声明过的字段名。额外字段报错时整表给出，模型不用猜。
        val allowedFields = properties?.keys()?.asSequence()?.toList().orEmpty()
        for (key in value.keys().asSequence().toList()) {
            val childPath = "$path.$key"
            val childValue = value.opt(key)
            var matched = false
            var coercedChild = childValue
            properties?.opt(key)?.takeUnless { it == JSONObject.NULL }?.let { childSchema ->
                matched = true
                coercedChild = validateSchema(childValue, childSchema, root, childPath, depth + 1, collector)
            }
            if (patternProperties != null) {
                for (pattern in patternProperties.keys()) {
                    val regex = runCatching { Regex(pattern) }.getOrNull() ?: continue
                    if (!regex.containsMatchIn(key)) continue
                    matched = true
                    val childSchema = patternProperties.opt(pattern) ?: continue
                    coercedChild = validateSchema(coercedChild, childSchema, root, childPath, depth + 1, collector)
                }
            }
            if (!matched) {
                when (additionalProperties) {
                    false -> collector.error(extraFieldMessage(path, key, allowedFields))
                    is JSONObject, is Boolean ->
                        coercedChild = validateSchema(
                            childValue, additionalProperties, root, childPath, depth + 1, collector,
                        )
                    // 未声明 additionalProperties：按 JSON Schema 默认放行。
                    // 本地工具的顶层 schema 由 AgentToolSchema.function 中央注入 false，
                    // 这里不擅自收紧第三方/自由对象 schema。
                    else -> Unit
                }
            }
            if (coercedChild !== childValue && coercedChild != null) value.put(key, coercedChild)
        }

        schema.opt("propertyNames").takeUnless { it == null || it == JSONObject.NULL }?.let { nameSchema ->
            for (key in value.keys().asSequence().toList()) {
                val trial = Collector(collector.budget)
                validateSchema(key, nameSchema, root, "$path 的字段名 $key", depth + 1, trial)
                trial.errors.forEach(collector::error)
                if (trial.errors.isEmpty() && trial.coercions.isNotEmpty()) {
                    collector.error("$path 的字段名 $key 不符合 propertyNames 声明的类型")
                }
            }
        }
    }

    private fun extraFieldMessage(path: String, key: String, allowedFields: List<String>): String {
        val allowed = if (allowedFields.isEmpty()) {
            "该对象不接受任何字段"
        } else {
            "允许字段：" + allowedFields.sorted().joinToString("、")
        }
        val suggestions = similarNames(key, allowedFields)
        val hint = if (suggestions.isEmpty()) {
            ""
        } else {
            "；是否想写 " + suggestions.joinToString("、") + "？"
        }
        return "$path 不允许额外字段 $key（$allowed）$hint"
    }

    private fun validateArray(
        value: JSONArray,
        schema: JSONObject,
        root: JSONObject,
        path: String,
        depth: Int,
        collector: Collector,
    ) {
        schema.optInteger("minItems")?.let { if (value.length() < it) collector.error("$path 项目数不能少于 $it") }
        schema.optInteger("maxItems")?.let { if (value.length() > it) collector.error("$path 项目数不能超过 $it") }
        // 元素数上限：模型可以构造任意长的数组，后续每项还要走一遍 schema 校验。
        // 没有这道闸门时，一个 10 万元素的数组足以把工具调用校验拖成秒级阻塞。
        if (value.length() > MAX_ARRAY_ITEMS) {
            collector.error("$path 项目数超过校验上限 $MAX_ARRAY_ITEMS")
            return
        }
        if (schema.optBoolean("uniqueItems", false)) {
            // 用规范化 JSON 串做哈希判重：早先是 O(n²) 两两 jsonEquals 比较。
            // 键必须走 [canonicalJson]，与 jsonEquals 保持同一套对象键序语义，
            // 否则 {"a":1,"b":2} 与 {"b":2,"a":1} 会被判成两个不同元素。
            val seen = HashSet<String>(value.length() * 2)
            for (index in 0 until value.length()) {
                val key = canonicalJson(value.opt(index)).toString()
                if (!seen.add(key)) {
                    collector.error("$path 不允许重复项目")
                    break
                }
            }
        }

        val prefixItems = schema.optJSONArray("prefixItems")
        if (prefixItems != null) {
            for (index in 0 until minOf(prefixItems.length(), value.length())) {
                val coerced = validateSchema(
                    value.opt(index), prefixItems.opt(index), root, "$path[$index]", depth + 1, collector,
                )
                if (coerced !== value.opt(index) && coerced != null) value.put(index, coerced)
            }
        }
        when (val items = schema.opt("items")) {
            is JSONObject -> {
                val start = prefixItems?.length() ?: 0
                for (index in start until value.length()) {
                    val original = value.opt(index)
                    val coerced = validateValue(original, items, root, "$path[$index]", depth + 1, collector)
                    if (coerced !== original && coerced != null) value.put(index, coerced)
                }
            }
            is JSONArray -> {
                for (index in 0 until minOf(items.length(), value.length())) {
                    val original = value.opt(index)
                    val coerced = validateSchema(original, items.opt(index), root, "$path[$index]", depth + 1, collector)
                    if (coerced !== original && coerced != null) value.put(index, coerced)
                }
            }
            false -> if (value.length() > (prefixItems?.length() ?: 0)) {
                collector.error("$path 不允许更多项目")
            }
        }

        schema.opt("contains").takeUnless { it == null || it == JSONObject.NULL }?.let { contains ->
            val matches = (0 until value.length()).count { index ->
                val trial = Collector(collector.budget)
                validateSchema(value.opt(index), contains, root, "$path[$index]", depth + 1, trial)
                // contains 只判定不改值：靠强转才命中的不算命中，免得假通过。
                trial.errors.isEmpty() && trial.coercions.isEmpty()
            }
            val minimum = schema.optInteger("minContains") ?: 1
            val maximum = schema.optInteger("maxContains") ?: Int.MAX_VALUE
            if (matches !in minimum..maximum) {
                collector.error("$path 中符合 contains 的项目数必须在 $minimum..$maximum 之间")
            }
        }
    }

    private fun validateString(value: String, schema: JSONObject, path: String, collector: Collector) {
        schema.optInteger("minLength")?.let {
            if (value.codePointCount(0, value.length) < it) collector.error("$path 长度不能少于 $it")
        }
        schema.optInteger("maxLength")?.let {
            if (value.codePointCount(0, value.length) > it) collector.error("$path 长度不能超过 $it")
        }
        schema.optString("pattern").takeIf { it.isNotBlank() }?.let { pattern ->
            val regex = runCatching { Regex(pattern) }.getOrNull()
            if (regex == null) {
                collector.error("$path 的 Schema pattern 无效")
            } else if (!regex.containsMatchIn(value)) {
                collector.error("$path 不符合 pattern $pattern")
            }
        }
    }

    private fun validateNumber(value: Number, schema: JSONObject, path: String, collector: Collector) {
        val number = value.toBigDecimal()
        if (number == null) {
            collector.error("$path 不是有效数字")
            return
        }
        schema.optBigDecimal("minimum")?.let { if (number < it) collector.error("$path 不能小于 $it") }
        schema.optBigDecimal("maximum")?.let { if (number > it) collector.error("$path 不能大于 $it") }
        schema.optBigDecimal("exclusiveMinimum")?.let { if (number <= it) collector.error("$path 必须大于 $it") }
        schema.optBigDecimal("exclusiveMaximum")?.let { if (number >= it) collector.error("$path 必须小于 $it") }
        schema.optBigDecimal("multipleOf")?.takeIf { it.signum() != 0 }?.let { divisor ->
            if (number.remainder(divisor).compareTo(BigDecimal.ZERO) != 0) {
                collector.error("$path 必须是 $divisor 的倍数")
            }
        }
    }

    /**
     * 无歧义类型错位的安全强转。只认写法唯一、丢不了信息的情形：
     *
     * - 字符串 → integer：`^-?\d+$` 且不超 Long（`"0123"` 这类前导零也唯一，不猜进制）；
     * - 字符串 → number：标准十进制/科学计数法，且有限；
     * - 字符串 → boolean：仅 `"true"` / `"false"`（大小写不敏感）；
     * - 字符串 → array/object：整串恰好是一个 JSON array/object；
     * - 数字/布尔 → string：其 JSON 字面量写法；
     * - 整数值数字 → integer 由 [matchesType] 直接认，不走这里。
     *
     * 其余（`"1.5"`→integer、`"yes"`→boolean、`""`、带空格的数字串、单元素包数组等）
     * 都有歧义或丢信息，返回 null 按类型错误报。声明了多个 type 时，只有恰好一种
     * 目标类型能转才转；enum/const 在场时，强转结果必须落在允许集合里才转，
     * 否则保留原值让 enum 报错带允许值（例如 `"1"` 对 enum [1,2] 可转，
     * 对 enum ["a"] 不转）。
     */
    private fun tryCoerce(value: Any?, declaredType: Any, schema: JSONObject): Any? {
        val targets = when (declaredType) {
            is JSONArray -> (0 until declaredType.length()).map { declaredType.optString(it) }
            is String -> listOf(declaredType)
            else -> return null
        }.filter { it.isNotBlank() && it != "null" }
        if (targets.isEmpty()) return null
        val candidates = targets.mapNotNull { target -> coerceTo(value, target) }
            .distinctBy { canonicalJson(it).toString() }
        if (candidates.size != 1) return null
        val coerced = candidates.single()
        schema.optJSONArray("enum")?.let { enum ->
            if ((0 until enum.length()).none { jsonEquals(enum.opt(it), coerced) }) return null
        }
        if (schema.has("const") && !jsonEquals(schema.opt("const"), coerced)) return null
        return coerced
    }

    private fun coerceTo(value: Any?, target: String): Any? = when (target) {
        "integer" -> (value as? String)?.let { text ->
            if (!INTEGER_TEXT.matches(text)) {
                null
            } else {
                text.toLongOrNull()?.let { number ->
                    if (number in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
                        number.toInt()
                    } else {
                        number
                    }
                }
            }
        }
        "number" -> (value as? String)?.let { text ->
            if (!NUMBER_TEXT.matches(text)) {
                null
            } else {
                text.toDoubleOrNull()?.takeIf { it.isFinite() }
            }
        }
        "boolean" -> (value as? String)?.let { text ->
            when {
                text.equals("true", ignoreCase = true) -> true
                text.equals("false", ignoreCase = true) -> false
                else -> null
            }
        }
        "string" -> when (value) {
            is Number -> value.toBigDecimal()?.stripTrailingZeros()?.toPlainString()
            is Boolean -> value.toString()
            else -> null
        }
        "array" -> (value as? String)?.trim()?.takeIf { it.startsWith("[") }?.let { text ->
            parseJsonTextStrict(text) as? JSONArray
        }
        "object" -> (value as? String)?.trim()?.takeIf { it.startsWith("{") }?.let { text ->
            parseJsonTextStrict(text) as? JSONObject
        }
        else -> null
    }

    /** 整串恰好是一个 JSON 值才算数：`[1] 垃圾` 这种带尾巴的不转，免得静默丢内容。 */
    private fun parseJsonTextStrict(text: String): Any? = runCatching {
        val tokener = org.json.JSONTokener(text)
        val parsed = tokener.nextValue()
        if (tokener.nextClean() != '\u0000') null else parsed
    }.getOrNull()

    private fun matchesType(value: Any?, declared: Any): Boolean {
        if (declared is JSONArray) {
            return (0 until declared.length()).any { matchesType(value, declared.optString(it)) }
        }
        val type = declared as? String ?: return true
        return when (type) {
            "object" -> value is JSONObject
            "array" -> value is JSONArray
            "string" -> value is String
            "boolean" -> value is Boolean
            "number" -> value is Number
            "integer" -> value is Number && value.toBigDecimal()?.stripTrailingZeros()?.scale()?.let { it <= 0 } == true
            "null" -> isJsonNull(value)
            else -> true
        }
    }

    private fun validateSchema(
        value: Any?,
        schema: Any?,
        root: JSONObject,
        path: String,
        depth: Int,
        collector: Collector,
    ): Any? = when (schema) {
        true -> value
        false -> {
            collector.error("$path 被 false Schema 拒绝")
            value
        }
        is JSONObject -> validateValue(value, schema, root, path, depth, collector)
        else -> {
            collector.error("$path 的 Schema 节点无效")
            value
        }
    }

    private fun resolveReference(root: JSONObject, reference: String): Any? {
        if (!reference.startsWith("#")) return null
        if (reference == "#") return root
        if (!reference.startsWith("#/")) return null
        var current: Any? = root
        for (rawToken in reference.removePrefix("#/").split('/')) {
            val token = rawToken.replace("~1", "/").replace("~0", "~")
            current = when (current) {
                is JSONObject -> if (current.has(token)) current.opt(token) else return null
                is JSONArray -> token.toIntOrNull()?.let { current.opt(it) } ?: return null
                else -> return null
            }
        }
        return current
    }

    private fun jsonEquals(left: Any?, right: Any?): Boolean = canonicalJson(left) == canonicalJson(right)

    private fun canonicalJson(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> value.keys().asSequence().sorted().associateWith { canonicalJson(value.opt(it)) }
        is JSONArray -> (0 until value.length()).map { canonicalJson(value.opt(it)) }
        is Number -> value.toBigDecimal()?.stripTrailingZeros()
        else -> value
    }

    private fun Number.toBigDecimal(): BigDecimal? = runCatching { BigDecimal(toString()) }.getOrNull()

    private fun JSONObject.optInteger(name: String): Int? =
        opt(name).takeIf { it is Number }?.let { (it as Number).toInt() }

    private fun JSONObject.optBigDecimal(name: String): BigDecimal? =
        (opt(name) as? Number)?.toBigDecimal()

    private fun describeType(type: Any): String = when (type) {
        is JSONArray -> (0 until type.length()).joinToString(" 或 ") { type.optString(it) }
        else -> type.toString()
    }

    /** 实际值的简短描述：类型 + 字面量（截断），让模型一眼看到自己写错了什么。 */
    private fun describeValue(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is String -> "字符串 ${describeJson(value)}"
        is Boolean -> "布尔值 $value"
        is Number -> "数字 $value"
        is JSONObject -> "object"
        is JSONArray -> "array"
        else -> value.javaClass.simpleName
    }

    private fun describeJson(value: Any?): String {
        val text = when (value) {
            null, JSONObject.NULL -> "null"
            is String -> JSONObject.quote(value)
            else -> value.toString()
        }
        return if (text.length <= MAX_DESCRIBED_VALUE_CHARS) {
            text
        } else {
            text.take(MAX_DESCRIBED_VALUE_CHARS) + "…"
        }
    }

    private fun enumHint(schema: JSONObject): String {
        val enum = schema.optJSONArray("enum") ?: return ""
        return "，允许值：" + describeEnumValues(enum)
    }

    /** 允许值清单封顶展示，超长 enum 不刷屏（总数仍报清）。 */
    private fun describeEnumValues(enum: JSONArray): String {
        val shown = (0 until minOf(enum.length(), MAX_ENUM_VALUES_SHOWN))
            .joinToString("、") { describeJson(enum.opt(it)) }
        return if (enum.length() > MAX_ENUM_VALUES_SHOWN) {
            shown + "…（共 ${enum.length()} 个）"
        } else {
            shown
        }
    }

    private fun isJsonNull(value: Any?): Boolean = value == null || value == JSONObject.NULL

    private companion object {
        const val MAX_SCHEMA_DEPTH = 256

        /** 一次校验的全局步数预算：组合分支试探共享，超限报错而非指数爆炸挂死。 */
        const val MAX_VALIDATION_STEPS = 20_000

        /**
         * 单个数组参数的元素上限。
         *
         * 模型可以构造任意长的数组，每一项后面还要走一遍 schema 校验；不设上限时
         * 一个几万元素的数组就能把校验拖成秒级阻塞（2026-11-26 审核）。
         */
        const val MAX_ARRAY_ITEMS = 10_000

        /** 一次最多回报的错误数：全量收集，但不把几千个同类错误刷进上下文。 */
        const val MAX_REPORTED_ERRORS = 20

        const val MAX_DESCRIBED_VALUE_CHARS = 60

        const val MAX_ENUM_VALUES_SHOWN = 40

        val INTEGER_TEXT = Regex("-?\\d+")
        val NUMBER_TEXT = Regex("-?(\\d+\\.\\d+|\\d+)([eE][+-]?\\d+)?")
    }
}

/**
 * 按编辑距离挑相近名（最多 3 个）：未知工具与额外字段的纠正建议共用。
 *
 * 阈值随名字长度放宽（短名只容 1 处改动，长名容 3 处），并把包含关系
 * （如 `terminal` 之于 `terminal_exec`）也算相近；距离相同按名字排序，
 * 保证同一输入每次给同一份建议。
 */
internal fun similarNames(candidate: String, known: Collection<String>, limit: Int = 3): List<String> {
    if (candidate.isBlank() || known.isEmpty()) return emptyList()
    val threshold = when {
        candidate.length <= 4 -> 1
        candidate.length <= 8 -> 2
        else -> 3
    }
    return known.asSequence()
        .filter { it != candidate }
        .map { name -> name to nameDistance(candidate, name) }
        .filter { (name, distance) ->
            distance <= threshold ||
                (minOf(name.length, candidate.length) >= 3 &&
                    (name.contains(candidate, ignoreCase = true) ||
                        candidate.contains(name, ignoreCase = true)))
        }
        .sortedWith(compareBy({ it.second }, { it.first }))
        .take(limit)
        .map { it.first }
        .toList()
}

private fun nameDistance(left: String, right: String): Int {
    val a = left.lowercase()
    val b = right.lowercase()
    if (a == b) return 0
    var previous = IntArray(b.length + 1) { it }
    for (i in 1..a.length) {
        val current = IntArray(b.length + 1)
        current[0] = i
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            current[j] = minOf(
                previous[j] + 1,
                current[j - 1] + 1,
                previous[j - 1] + cost,
            )
        }
        previous = current
    }
    return previous[b.length]
}

/**
 * 工具错误信封的统一出口：`ok/code/message/retryable/next_step` 五字段齐全
 * （其中后四者是给模型的纠正合同）。
 *
 * [retryable] 语义：true = 按 [next_step] 修正/等待后可以再调用（参数可修正
 * 属此类，不要原样重发）；false = 不要重试，先处理前置条件或告知用户。
 * message 一律经 [sanitize] 净化截断；异常原文不进信封，见 [exceptionJson]。
 */
internal object AgentToolErrorEnvelope {

    const val MAX_MESSAGE_CHARS = 2_000

    fun json(
        code: String,
        message: String,
        retryable: Boolean? = null,
        nextStep: String? = null,
        extra: JSONObject? = null,
    ): String {
        val (defaultRetryable, defaultNextStep) = defaultsFor(code)
        val payload = JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", sanitize(message))
            .put("retryable", retryable ?: defaultRetryable)
            .put("next_step", sanitize(nextStep ?: defaultNextStep, MAX_NEXT_STEP_CHARS))
        extra?.keys()?.asSequence()?.toList()?.forEach { key ->
            if (!payload.has(key)) payload.put(key, extra.opt(key))
        }
        return payload.toString()
    }

    /**
     * 未捕获异常的信封：只给异常类型与通用下一步，原文（可能含路径、令牌、
     * 服务端回包）不直达模型；副作用是否已发生未知，故 retryable=false，
     * 先核对状态再决定。原文去向是日志，由调用方按类名记录。
     */
    fun exceptionJson(code: String = "TOOL_ERROR", throwable: Throwable): String = json(
        code = code,
        message = "工具执行失败（${throwable.safeLogType()}），详情已省略；本次结果未知",
        retryable = false,
        nextStep = "不要原样重试：先用只读工具核对当前状态，确认未生效或改好参数后再调用；" +
            "仍失败就如实告知用户。",
    )

    /** 按错误码给默认 retryable/next_step；调用方有更准的说法时显式传入覆盖。 */
    fun defaultsFor(code: String): Pair<Boolean, String> = when (code) {
        "INVALID_TOOL_ARGUMENTS", "INVALID_ARGUMENT", "PLAN_ARGS_INVALID", "GOAL_ARGS_INVALID",
        "PLAN_STEPS_MISSING", "PLAN_STEPS_EMPTY", "GOAL_TEXT_MISSING",
        "GOAL_ACCEPTANCE_CRITERIA_REQUIRED" ->
            true to "按 message 逐项修正参数后重新调用同一工具；不要原样重发。"
        "PLAN_REQUIRED_FIRST" ->
            true to "先调用 update_plan 提交计划清单，再调用其它工具。"
        "GOAL_REQUIRED_FIRST" ->
            true to "先调用目标工具钉住目标与验收条件，再调用其它工具。"
        "UNKNOWN_TOOL", "TOOL_NOT_AVAILABLE", "AMBIGUOUS_MCP_TOOL" ->
            true to "改用本轮目录已声明的工具名（message 里的相近名可参考）后重试；不要猜名字，" +
                "也不要为此切换工具档。"
        "TOOL_GROUP_NOT_OPEN" ->
            true to "先调用 tools_use_group 打开 message 指明的组，再经 tool_call 调用该工具。"
        "UNKNOWN_TOOL_GROUP" ->
            true to "从 message 的可选组里选一个正确的组 id，重新调用 tools_use_group。"
        "NO_MATCHING_TOOLS" ->
            true to "换更宽泛的关键词重新 tools_search，或明确知道组时用 tools_use_group 整组打开。"
        "TRUNCATED_TOOL_CALL" ->
            true to "重新提交完整参数后再调用；不要续写上一次的截断参数。"
        "RESOURCE_BUSY" ->
            true to "等待 retry_after_ms 后同参数重试一次；仍忙就换路径或告知用户。"
        "PLAN_MODE_OFF", "GOAL_MODE_OFF" ->
            true to "按 message 指明的当前模式工具改用 update_goal/update_plan，不要原样重发被拒的那个。"
        "TOOL_DISABLED" ->
            false to "该工具已被关闭，不要重试；告知用户在工具能力页打开，或改用其它可用工具。"
        "TOOL_NOT_ALLOWED_BY_EXPERT", "TOOL_NOT_ALLOWED_BY_POLICY", "REVIEW_TOOL_DENIED",
        "PLAN_TOOL_DISABLED", "GOAL_TOOL_DISABLED" ->
            false to "当前模式/策略不允许该调用，不要重试或换名绕过；改用允许的工具或如实告知用户。"
        "TOOL_GROUP_EMPTY", "MCP_TOOL_LIMIT_REACHED" ->
            false to "打开组或重试不会让该工具出现；换其它可用工具，或如实告知用户。"
        "SUBAGENT_CANCELLED", "TOOL_INTERRUPTED" ->
            false to "调用已被停止，不要自动重试；按用户最新指令决定下一步。"
        else ->
            false to "不要原样重试；按 message 处理前置条件或改用其它路径，仍不行就如实告知用户。"
    }

    /**
     * 净化给模型看的文本：去控制字符、遮蔽凭据形态、截断超长。
     * 只遮明确的凭据上下文（Bearer、key/token/secret/password 赋值、sk- 前缀），
     * 不误伤工具名、字段名等正常标识。
     */
    fun sanitize(text: String?, maxChars: Int = MAX_MESSAGE_CHARS): String {
        val raw = text?.takeIf { it.isNotBlank() } ?: return "工具调用失败"
        var cleaned = raw.replace(CONTROL_CHARS, " ")
        cleaned = BEARER_TOKEN.replace(cleaned, "Bearer ***")
        cleaned = CREDENTIAL_ASSIGNMENT.replace(cleaned) { match ->
            match.groupValues[1] + "***"
        }
        cleaned = SK_TOKEN.replace(cleaned, "sk-***")
        cleaned = cleaned.trim()
        return if (cleaned.length <= maxChars) {
            cleaned
        } else {
            cleaned.take(maxChars) + "…（已截断）"
        }
    }

    private const val MAX_NEXT_STEP_CHARS = 500
    private val CONTROL_CHARS = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]")
    private val BEARER_TOKEN = Regex("(?i)Bearer\\s+[A-Za-z0-9._~+/=-]{8,}")
    private val CREDENTIAL_ASSIGNMENT =
        Regex("(?i)((?:api[_-]?key|access[_-]?token|token|secret|password|passwd)\\s*[:=]\\s*)\\S+")
    private val SK_TOKEN = Regex("sk-[A-Za-z0-9_-]{16,}")
}
