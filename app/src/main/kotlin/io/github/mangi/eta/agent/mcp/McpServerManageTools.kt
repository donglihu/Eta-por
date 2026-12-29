package io.github.mangi.eta.agent.mcp

import android.content.Context
import io.github.mangi.eta.agent.display.dashboard.AgentConfirmGuard
import io.github.mangi.eta.agent.display.dashboard.ApprovalVerdictPolicy
import io.github.mangi.eta.agent.display.dashboard.ConfirmDraft
import io.github.mangi.eta.agent.display.dashboard.ConfirmField
import io.github.mangi.eta.agent.display.dashboard.ConfirmRisk
import io.github.mangi.eta.agent.tool.ToolReviewMode
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.repository.McpServerRepository
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * `list_mcp_servers` / `manage_mcp_servers` 的执行侧（声明见 [McpServerManageToolCatalog]）。
 *
 * 与设置页 UI 共用同一套落库路径（[McpServerRepository] + [McpServerManager.discover]），
 * 差别只在入口约束：
 * - endpoint 先过 [McpEndpointPolicy]（公网强制 https、元数据/链路本地拒绝），UI 的宽松
 *   校验不适用于模型入参；
 * - 写操作（add/import/update/remove/enable）先弹确认卡，用户批准后才探活/落库——
 *   探活本身会带着令牌发请求，必须排在批准之后，否则等于未经同意先把凭据发出去。
 *   审查档为 AUTO 时不弹（用户已选全自动）；STRICT 档已在审查层弹过卡时不重复弹
 *   （[approvalGranted]）；READ_ONLY 档由审查层整工具拒绝，本类不会被调到。
 * - 令牌/请求头值只进 [McpServerRepository] 的加密存储；结果、确认卡、错误消息
 *   一律脱敏（地址去 query、异常消息 scrub 掉本次凭据）。
 */
internal class McpServerManageTools(
    private val context: Context,
    private val runId: String,
    /** 角色会话（memoryWritable=false）连查看都不允许，与 expert_manage 同口径。 */
    private val writable: Boolean,
    private val isCancelled: () -> Boolean = { false },
) {
    init {
        McpServerRepository.init(context)
    }

    fun list(args: JSONObject): String {
        if (!writable) return errorResult(CODE_READ_ONLY, READ_ONLY_MESSAGE)
        val includeTools = args.optBoolean("include_tools", true)
        val servers = runBlocking { McpServerRepository.servers() }
        val items = JSONArray()
        servers.forEach { server -> items.put(serverSummary(server, includeTools)) }
        return JSONObject()
            .put("ok", true)
            .put("count", servers.size)
            .put("servers", items)
            .put("note", "令牌与请求头的值永不返回；has_bearer_token/header_names 只表示是否已配置。")
            .toString()
    }

    fun manage(args: JSONObject, approvalGranted: Boolean, reviewMode: ToolReviewMode): String {
        if (!writable) return errorResult(CODE_READ_ONLY, READ_ONLY_MESSAGE)
        val action = args.optString("action").trim().lowercase(Locale.ROOT)
        return try {
            when (action) {
                "add" -> add(args, approvalGranted, reviewMode)
                "import" -> import(args, approvalGranted, reviewMode)
                "update" -> update(args, approvalGranted, reviewMode)
                "remove" -> remove(args, approvalGranted, reviewMode)
                "enable" -> setEnabled(args, enabled = true, approvalGranted, reviewMode)
                "disable" -> setEnabled(args, enabled = false, approvalGranted, reviewMode)
                "test" -> test(args)
                else -> errorResult(
                    "MCP_ACTION_INVALID",
                    "action 只支持 add / import / update / remove / enable / disable / test；" +
                        "列举请用 ${McpServerManageToolCatalog.LIST_TOOL_NAME}",
                )
            }
        } catch (failure: ManageFailure) {
            errorResult(failure.code, failure.message ?: "MCP 服务器管理失败")
        }
    }

    // ==================== add / import ====================

    private fun add(args: JSONObject, approvalGranted: Boolean, reviewMode: ToolReviewMode): String {
        val draft = parseNewServer(args)
        val existing = runBlocking { McpServerRepository.servers() }
        existing.firstOrNull { it.name.equals(draft.server.name, ignoreCase = true) }?.let { clash ->
            throw ManageFailure(
                "MCP_SERVER_EXISTS",
                "已存在名为「${clash.name}」的 MCP 服务器（id=${clash.id}）；" +
                    "要改它请用 action=update，要新增请换个名称",
            )
        }
        val warnings = draft.warnings + duplicateEndpointWarning(existing, draft.server.url)
        confirmWrite(
            approvalGranted = approvalGranted,
            reviewMode = reviewMode,
            title = "确认添加 MCP 服务器",
            target = "add|${draft.server.name}|${McpEndpointPolicy.redactForDisplay(draft.server.url)}",
            fields = confirmFields(draft.server, draft.credentialDescription, warnings),
            args = args,
        )?.let { return it }

        val toStore = if (draft.probe) {
            probeOrFail(draft.server, draft.bearerToken, draft.headers)
        } else {
            draft.server
        }
        val added = runBlocking {
            McpServerRepository.add(toStore, draft.bearerToken.orEmpty(), draft.headers)
        }
        return successResult(
            action = "add",
            server = added,
            warnings = warnings,
            message = "已添加 MCP 服务器「${added.name}」" +
                if (draft.probe) "，发现 ${added.tools.size} 个工具；从下一轮对话起可用。"
                else "（未探活，工具列表为空；可用 action=test 探活刷新）。",
        )
    }

    private fun import(args: JSONObject, approvalGranted: Boolean, reviewMode: ToolReviewMode): String {
        val raw = args.optString("config_json")
        if (raw.isBlank()) {
            throw ManageFailure("MCP_CONFIG_REQUIRED", "action=import 需要 config_json（mcpServers JSON 全文）")
        }
        val parsed = when (val result = McpServerConfigJson.parse(raw)) {
            is McpServerConfigParseResult.Failure ->
                throw ManageFailure("MCP_CONFIG_INVALID", result.message)
            is McpServerConfigParseResult.Success -> result
        }
        val probe = args.optBoolean("probe", true)
        val existingNames = runBlocking { McpServerRepository.servers() }
            .mapTo(mutableSetOf()) { it.name.lowercase(Locale.ROOT) }
        val skipped = parsed.skipped.map { JSONObject().put("name", it.name).put("reason", it.reason) }
            .toMutableList()
        val candidates = mutableListOf<NewServerDraft>()
        parsed.entries.forEach { entry ->
            when {
                candidates.size >= MAX_IMPORT_ENTRIES ->
                    skipped += skipJson(entry.name, "超过单次导入 $MAX_IMPORT_ENTRIES 条上限（工具路径）")
                entry.name.lowercase(Locale.ROOT) in existingNames ->
                    skipped += skipJson(entry.name, "已存在同名服务器，未覆盖；要改请用 action=update")
                else -> when (val endpoint = McpEndpointPolicy.evaluate(entry.url)) {
                    is McpEndpointPolicy.Result.Rejected ->
                        skipped += skipJson(entry.name, endpoint.reason)
                    is McpEndpointPolicy.Result.Allowed -> candidates += NewServerDraft(
                        server = McpServerSetting(
                            id = "",
                            name = entry.name,
                            url = endpoint.url,
                            enabled = entry.enabled,
                            protocolMode = McpProtocolMode.AUTO,
                            authorizationType = entry.authorizationType,
                        ),
                        bearerToken = entry.bearerToken,
                        headers = entry.headers,
                        probe = probe,
                        warnings = endpoint.warnings,
                    )
                }
            }
        }
        if (candidates.isEmpty()) {
            return JSONObject()
                .put("ok", false)
                .put("code", "MCP_IMPORT_EMPTY")
                .put("message", "没有可导入的服务器（原因见 skipped）")
                .put("imported", JSONArray())
                .put("skipped", JSONArray(skipped))
                .toString()
        }
        val warnings = candidates.flatMap { it.warnings }.distinct()
        confirmWrite(
            approvalGranted = approvalGranted,
            reviewMode = reviewMode,
            title = "确认导入 MCP 服务器",
            target = "import|" + candidates.joinToString(",") {
                "${it.server.name}@${McpEndpointPolicy.redactForDisplay(it.server.url)}"
            },
            fields = buildList {
                add(ConfirmField("条数", candidates.size.toString()))
                add(ConfirmField("服务器", candidates.joinToString("、") { it.server.name }.take(200)))
                add(
                    ConfirmField(
                        "地址",
                        candidates.joinToString("\n") { McpEndpointPolicy.redactForDisplay(it.server.url) }
                            .take(400),
                    ),
                )
                warnings.forEach { add(ConfirmField("警告", it)) }
            },
            args = args,
        )?.let { return it }

        val imported = JSONArray()
        var cancelled = false
        candidates.forEach { candidate ->
            if (isCancelled()) {
                cancelled = true
                skipped += skipJson(candidate.server.name, "任务已取消，未导入")
                return@forEach
            }
            runCatching {
                val toStore = if (candidate.probe) {
                    probeOrFail(candidate.server, candidate.bearerToken, candidate.headers)
                } else {
                    candidate.server
                }
                runBlocking {
                    McpServerRepository.add(toStore, candidate.bearerToken.orEmpty(), candidate.headers)
                }
            }.onSuccess { added ->
                imported.put(serverSummary(added, includeTools = false))
            }.onFailure { failure ->
                skipped += skipJson(
                    candidate.server.name,
                    scrub(failure.message ?: "连接失败", candidate.secrets()),
                )
            }
        }
        return JSONObject()
            .put("ok", imported.length() > 0)
            .put("action", "import")
            .put("imported_count", imported.length())
            .put("imported", imported)
            .put("skipped", JSONArray(skipped))
            .put("warnings", JSONArray(warnings))
            .put(
                "message",
                when {
                    cancelled -> "导入被取消：已导入 ${imported.length()} 台，其余未处理。"
                    imported.length() > 0 ->
                        "已导入 ${imported.length()} 台 MCP 服务器" +
                            (if (skipped.isEmpty()) "" else "，跳过 ${skipped.size} 条（见 skipped）") +
                            "；从下一轮对话起可用。"
                    else -> "导入失败：没有一台成功（原因见 skipped）。"
                },
            )
            .toString()
    }

    // ==================== update / remove / enable / disable / test ====================

    private fun update(args: JSONObject, approvalGranted: Boolean, reviewMode: ToolReviewMode): String {
        val existing = resolveTarget(args)
        val change = parseUpdate(existing, args)
        val all = runBlocking { McpServerRepository.servers() }
        all.firstOrNull {
            it.id != existing.id && it.name.equals(change.server.name, ignoreCase = true)
        }?.let { clash ->
            throw ManageFailure(
                "MCP_SERVER_EXISTS",
                "已存在名为「${clash.name}」的 MCP 服务器（id=${clash.id}），不能改成同名",
            )
        }
        confirmWrite(
            approvalGranted = approvalGranted,
            reviewMode = reviewMode,
            title = "确认修改 MCP 服务器",
            target = "update|${existing.id}|${McpEndpointPolicy.redactForDisplay(existing.url)}" +
                "->${McpEndpointPolicy.redactForDisplay(change.server.url)}|${change.server.name}",
            fields = confirmFields(change.server, change.credentialDescription, change.warnings),
            args = args,
        )?.let { return it }

        // 探活在落库前用新配置试：连不上就不改，旧配置原样保留。
        val discovered = if (change.probe) {
            probeOrFail(
                change.server,
                change.effectiveBearerToken(existing),
                change.effectiveHeaders(existing),
            )
        } else {
            null
        }
        runBlocking {
            McpServerRepository.update(
                change.server,
                bearerToken = change.bearerTokenArg,
                headers = change.headersArg,
            )
            if (change.clearOAuthCredential) {
                McpServerRepository.clearOAuthCredential(existing.id)
            }
            if (discovered != null) McpServerRepository.updateDiscovery(discovered)
        }
        val updated = runBlocking { McpServerRepository.serverById(existing.id) } ?: change.server
        return successResult(
            action = "update",
            server = updated,
            warnings = change.warnings,
            message = "已更新 MCP 服务器「${updated.name}」" +
                if (change.probe) "，探活发现 ${updated.tools.size} 个工具。"
                else "（未探活；地址/凭据变了建议 action=test 刷新工具列表）。",
        )
    }

    private fun remove(args: JSONObject, approvalGranted: Boolean, reviewMode: ToolReviewMode): String {
        val existing = resolveTarget(args)
        confirmWrite(
            approvalGranted = approvalGranted,
            reviewMode = reviewMode,
            title = "确认删除 MCP 服务器",
            target = "remove|${existing.id}|${McpEndpointPolicy.redactForDisplay(existing.url)}",
            fields = listOf(
                ConfirmField("名称", existing.name),
                ConfirmField("地址", McpEndpointPolicy.redactForDisplay(existing.url)),
                ConfirmField("说明", "配置与加密保存的令牌/请求头/OAuth 凭据将一并删除，不可恢复"),
            ),
            args = args,
        )?.let { return it }
        runBlocking { McpServerRepository.delete(existing.id) }
        return JSONObject()
            .put("ok", true)
            .put("action", "remove")
            .put("server_id", existing.id)
            .put("name", existing.name)
            .put("message", "已删除 MCP 服务器「${existing.name}」及其加密凭据。")
            .toString()
    }

    private fun setEnabled(
        args: JSONObject,
        enabled: Boolean,
        approvalGranted: Boolean,
        reviewMode: ToolReviewMode,
    ): String {
        val existing = resolveTarget(args)
        if (existing.enabled == enabled) {
            return successResult(
                action = if (enabled) "enable" else "disable",
                server = existing,
                warnings = emptyList(),
                message = "MCP 服务器「${existing.name}」已经是${if (enabled) "启用" else "停用"}状态，未做改动。",
            )
        }
        if (enabled) {
            // 启用等于把这台服务器的工具开放给 agent，值得确认；停用是收权限，不拦。
            confirmWrite(
                approvalGranted = approvalGranted,
                reviewMode = reviewMode,
                title = "确认启用 MCP 服务器",
                target = "enable|${existing.id}|${McpEndpointPolicy.redactForDisplay(existing.url)}",
                fields = listOf(
                    ConfirmField("名称", existing.name),
                    ConfirmField("地址", McpEndpointPolicy.redactForDisplay(existing.url)),
                    ConfirmField("说明", "启用后其工具从下一轮对话起对 agent 可用"),
                ),
                args = args,
            )?.let { return it }
        }
        runBlocking { McpServerRepository.update(existing.copy(enabled = enabled)) }
        val updated = existing.copy(enabled = enabled)
        return successResult(
            action = if (enabled) "enable" else "disable",
            server = updated,
            warnings = emptyList(),
            message = "已${if (enabled) "启用" else "停用"} MCP 服务器「${existing.name}」" +
                if (enabled && updated.tools.isEmpty()) "；工具列表为空，建议 action=test 探活刷新。"
                else "。",
        )
    }

    private fun test(args: JSONObject): String {
        val existing = resolveTarget(args)
        // 探活会真发请求：即便是设置页里已有的配置，也先过端点策略，
        // 免得一条被导入的元数据地址借 test 变成 SSRF 探针。
        val endpoint = when (val result = McpEndpointPolicy.evaluate(existing.url)) {
            is McpEndpointPolicy.Result.Rejected -> throw ManageFailure(
                "MCP_ENDPOINT_REJECTED",
                "「${existing.name}」的地址未通过安全校验，未探活：${result.reason}。" +
                    "如确需使用，请在设置页核对地址后改用 https/内网地址",
            )
            is McpEndpointPolicy.Result.Allowed -> result
        }
        val headers = McpServerRepository.customHeaders(existing.id)
        val token = try {
            // OAuth 与 Bearer 统一解析（过期自动刷新）；不用 McpServerManager.refresh，
            // 它只带 Bearer 令牌，OAuth 服务器在那里必然探活失败。
            McpOAuthManager.resolveAccessToken(existing)
        } catch (failure: McpOAuthException) {
            throw ManageFailure(
                "MCP_OAUTH_REAUTH_REQUIRED",
                "「${existing.name}」的 OAuth 授权不可用：${failure.message}。请在设置页重新授权",
            )
        }
        val refreshed = try {
            McpServerManager.discover(existing.copy(url = endpoint.url), token, headers)
        } catch (failure: Throwable) {
            throw ManageFailure(
                "MCP_TEST_FAILED",
                "探活「${existing.name}」失败：${scrub(failure.message ?: failure.javaClass.simpleName, listOfNotNull(token) + headers.values)}",
            )
        }
        runBlocking { McpServerRepository.updateDiscovery(refreshed) }
        return successResult(
            action = "test",
            server = refreshed,
            warnings = endpoint.warnings,
            message = "探活成功：「${existing.name}」返回 ${refreshed.tools.size} 个工具，工具列表已刷新" +
                if (!existing.enabled) "（服务器当前停用，启用后才对 agent 可用）。" else "。",
        )
    }

    // ==================== 入参解析 ====================

    private data class NewServerDraft(
        val server: McpServerSetting,
        val bearerToken: String?,
        val headers: Map<String, String>,
        val probe: Boolean,
        val warnings: List<String>,
    ) {
        val credentialDescription: String
            get() = describeCredentials(server.authorizationType, bearerToken != null, headers.keys)

        fun secrets(): List<String> = listOfNotNull(bearerToken) + headers.values
    }

    private fun parseNewServer(args: JSONObject): NewServerDraft {
        checkTransport(args)
        val name = parseName(args.optString("name"))
        val rawUrl = args.optString("url").trim()
        if (rawUrl.isEmpty()) throw ManageFailure("MCP_URL_REQUIRED", "action=add 需要 url（MCP 服务器地址）")
        val endpoint = evaluateEndpoint(rawUrl)
        val headersArg = parseHeadersArg(args)
        val token = parseBearerToken(args) ?: headersArg.extractedBearer
        val authorizationType = resolveAuthorizationType(
            explicit = args.optString("authorization_type").trim().lowercase(Locale.ROOT),
            hasToken = token != null,
        )
        return NewServerDraft(
            server = McpServerSetting(
                id = "",
                name = name,
                url = endpoint.url,
                enabled = args.optBoolean("enabled", true),
                protocolMode = parseProtocolMode(args, McpProtocolMode.AUTO),
                authorizationType = authorizationType,
            ),
            bearerToken = token,
            headers = headersArg.headers,
            probe = args.optBoolean("probe", true),
            warnings = endpoint.warnings,
        )
    }

    private data class UpdateChange(
        val server: McpServerSetting,
        /** 传给 repository.update 的 bearerToken：null=不动，""=清空，其余=新令牌。 */
        val bearerTokenArg: String?,
        /** 传给 repository.update 的 headers：null=不动，其余=整体替换。 */
        val headersArg: Map<String, String>?,
        val clearOAuthCredential: Boolean,
        val probe: Boolean,
        val warnings: List<String>,
        val credentialDescription: String,
    ) {
        fun effectiveBearerToken(existing: McpServerSetting): String? = when {
            bearerTokenArg != null -> bearerTokenArg.takeIf(String::isNotBlank)
            server.authorizationType == McpAuthorizationType.OAUTH ->
                runCatching { McpOAuthManager.resolveAccessToken(existing) }.getOrNull()
            else -> McpServerRepository.bearerToken(existing.id)
        }

        fun effectiveHeaders(existing: McpServerSetting): Map<String, String> =
            headersArg ?: McpServerRepository.customHeaders(existing.id)
    }

    private fun parseUpdate(existing: McpServerSetting, args: JSONObject): UpdateChange {
        checkTransport(args)
        val warnings = mutableListOf<String>()
        val newName = if (args.has("name")) parseName(args.optString("name")) else existing.name
        val newUrl = if (args.has("url")) {
            val endpoint = evaluateEndpoint(args.optString("url"))
            warnings += endpoint.warnings
            endpoint.url
        } else {
            existing.url
        }
        val headersArg = if (args.has("headers")) parseHeadersArg(args) else null
        val tokenProvided = args.has("bearer_token") || headersArg?.extractedBearer != null
        val tokenValue = parseBearerToken(args) ?: headersArg?.extractedBearer
        val explicitType = args.optString("authorization_type").trim().lowercase(Locale.ROOT)
        if (explicitType == McpAuthorizationType.OAUTH &&
            existing.authorizationType != McpAuthorizationType.OAUTH
        ) {
            throw ManageFailure(
                "MCP_OAUTH_UI_REQUIRED",
                "OAuth 授权需要在设置页走浏览器授权流程，本工具不能代办；" +
                    "请先在设置页为「${existing.name}」完成授权",
            )
        }
        if (explicitType.isNotEmpty() &&
            explicitType !in setOf(McpAuthorizationType.NONE, McpAuthorizationType.BEARER, McpAuthorizationType.OAUTH)
        ) {
            throw ManageFailure("MCP_AUTH_INVALID", "authorization_type 只支持 none / bearer / oauth")
        }
        if (explicitType == McpAuthorizationType.NONE && !tokenValue.isNullOrBlank()) {
            throw ManageFailure("MCP_AUTH_INVALID", "authorization_type=none 与 bearer_token 不能同时给")
        }

        var authorizationType = existing.authorizationType
        var bearerTokenArg: String? = null
        when {
            tokenProvided && tokenValue.isNullOrBlank() -> {
                // 显式传空串 = 清空令牌并切到无认证（与设置页改令牌弹窗同语义）。
                authorizationType = McpAuthorizationType.NONE
                bearerTokenArg = ""
            }
            tokenProvided -> {
                authorizationType = McpAuthorizationType.BEARER
                bearerTokenArg = tokenValue
            }
            explicitType == McpAuthorizationType.NONE -> {
                authorizationType = McpAuthorizationType.NONE
                bearerTokenArg = ""
            }
            explicitType == McpAuthorizationType.BEARER -> {
                val hasExisting = !McpServerRepository.bearerToken(existing.id).isNullOrBlank()
                if (!hasExisting) {
                    throw ManageFailure(
                        "MCP_TOKEN_REQUIRED",
                        "切到 bearer 认证需要同时提供 bearer_token（现有配置里没有可用令牌）",
                    )
                }
                authorizationType = McpAuthorizationType.BEARER
            }
        }
        val clearOAuth = existing.authorizationType == McpAuthorizationType.OAUTH &&
            authorizationType != McpAuthorizationType.OAUTH
        val server = existing.copy(
            name = newName,
            url = newUrl,
            enabled = if (args.has("enabled")) args.optBoolean("enabled") else existing.enabled,
            protocolMode = parseProtocolMode(args, existing.protocolMode),
            authorizationType = authorizationType,
        )
        val summary = McpServerRepository.credentialSummary(existing.id)
        return UpdateChange(
            server = server,
            bearerTokenArg = bearerTokenArg,
            headersArg = headersArg?.headers,
            clearOAuthCredential = clearOAuth,
            probe = args.optBoolean("probe", false),
            warnings = warnings,
            credentialDescription = describeCredentials(
                authorizationType = authorizationType,
                hasToken = when {
                    bearerTokenArg == null -> summary.hasBearerToken
                    else -> bearerTokenArg.isNotBlank()
                },
                headerNames = headersArg?.headers?.keys ?: summary.headerNames,
            ),
        )
    }

    private fun resolveTarget(args: JSONObject): McpServerSetting {
        val servers = runBlocking { McpServerRepository.servers() }
        val serverId = args.optString("server_id").trim()
        if (serverId.isNotEmpty()) {
            return servers.firstOrNull { it.id == serverId }
                ?: throw ManageFailure(
                    "MCP_SERVER_NOT_FOUND",
                    "没有 id=$serverId 的 MCP 服务器；先用 ${McpServerManageToolCatalog.LIST_TOOL_NAME} 核对",
                )
        }
        val name = args.optString("name").trim()
        if (name.isEmpty()) {
            throw ManageFailure("MCP_TARGET_REQUIRED", "需要 server_id 或 name 定位目标服务器")
        }
        val matches = servers.filter { it.name.equals(name, ignoreCase = true) }
        return when {
            matches.isEmpty() -> throw ManageFailure(
                "MCP_SERVER_NOT_FOUND",
                "没有名为「$name」的 MCP 服务器；先用 ${McpServerManageToolCatalog.LIST_TOOL_NAME} 核对",
            )
            matches.size > 1 -> throw ManageFailure(
                "MCP_SERVER_AMBIGUOUS",
                "有 ${matches.size} 台同名服务器「$name」，请改用 server_id 定位：" +
                    matches.joinToString("、") { it.id },
            )
            else -> matches.single()
        }
    }

    private fun checkTransport(args: JSONObject) {
        val transport = args.optString("transport").trim().lowercase(Locale.ROOT)
        when (transport) {
            "", "http" -> Unit
            "stdio", "command" -> throw ManageFailure(
                "MCP_TRANSPORT_UNSUPPORTED",
                "仅支持 HTTP 传输：stdio/command 型服务器需先自建 HTTP 桥接，再把桥接地址加进来",
            )
            else -> throw ManageFailure("MCP_TRANSPORT_UNSUPPORTED", "transport 只支持 http")
        }
    }

    private fun parseName(raw: String): String {
        val name = raw.trim()
        if (name.isEmpty()) throw ManageFailure("MCP_NAME_REQUIRED", "需要 name（服务器名称）")
        if (name.length > MAX_NAME_CHARS || name.any { it.isISOControl() }) {
            throw ManageFailure("MCP_NAME_INVALID", "name 长度需在 $MAX_NAME_CHARS 字符内且不能含控制字符")
        }
        return name
    }

    private fun evaluateEndpoint(raw: String): McpEndpointPolicy.Result.Allowed =
        when (val result = McpEndpointPolicy.evaluate(raw)) {
            is McpEndpointPolicy.Result.Rejected ->
                throw ManageFailure("MCP_ENDPOINT_REJECTED", result.reason)
            is McpEndpointPolicy.Result.Allowed -> result
        }

    private fun parseProtocolMode(args: JSONObject, fallback: String): String =
        when (val mode = args.optString("protocol_mode").trim().lowercase(Locale.ROOT)) {
            "" -> fallback
            "auto" -> McpProtocolMode.AUTO
            "latest", McpProtocolMode.LATEST -> McpProtocolMode.LATEST
            "legacy", McpProtocolMode.LEGACY -> McpProtocolMode.LEGACY
            else -> throw ManageFailure(
                "MCP_PROTOCOL_INVALID",
                "protocol_mode 只支持 auto / latest / legacy，收到：$mode",
            )
        }

    /** 返回 null 表示没给令牌；显式空串也归一为 null，由调用方结合 has() 判断「清空」意图。 */
    private fun parseBearerToken(args: JSONObject): String? {
        if (!args.has("bearer_token")) return null
        val token = args.optString("bearer_token").trim()
        if (token.length > MAX_TOKEN_CHARS || token.any { it == '\r' || it == '\n' }) {
            throw ManageFailure("MCP_TOKEN_INVALID", "bearer_token 过长或含换行，已拒绝")
        }
        return token.takeIf(String::isNotBlank)
    }

    private data class HeadersArg(
        val headers: Map<String, String>,
        val extractedBearer: String?,
    )

    /**
     * 解析 headers 对象。与 JSON 导入同一套规则：保留头过滤、名字校验、数量上限
     * （复用 [McpServerConfigJson.parseHeaderLines]），Authorization: Bearer 提升为令牌槽。
     */
    private fun parseHeadersArg(args: JSONObject): HeadersArg {
        if (!args.has("headers") || args.isNull("headers")) return HeadersArg(emptyMap(), null)
        val raw = args.optJSONObject("headers")
            ?: throw ManageFailure("MCP_HEADERS_INVALID", "headers 需要是对象，如 {\"X-Api-Key\":\"...\"}")
        val lines = StringBuilder()
        var extractedBearer: String? = null
        raw.keys().forEach { name ->
            val value = when (val item = raw.opt(name)) {
                is String -> item.trim()
                is Number, is Boolean -> item.toString()
                else -> throw ManageFailure("MCP_HEADERS_INVALID", "请求头 $name 的值需要是字符串")
            }
            if (value.isEmpty()) return@forEach
            if (value.length > MAX_HEADER_VALUE_CHARS || value.any { it == '\r' || it == '\n' } ||
                name.any { it == '\r' || it == '\n' || it == ':' }
            ) {
                throw ManageFailure("MCP_HEADERS_INVALID", "请求头 $name 的名字或值非法（过长/含换行）")
            }
            if (name.equals("Authorization", ignoreCase = true) &&
                value.startsWith(BEARER_PREFIX, ignoreCase = true)
            ) {
                extractedBearer = value.substring(BEARER_PREFIX.length).trim()
                    .takeIf(String::isNotBlank)
                return@forEach
            }
            lines.append(name.trim()).append(": ").append(value).append('\n')
        }
        val headers = try {
            McpServerConfigJson.parseHeaderLines(lines.toString())
        } catch (failure: IllegalArgumentException) {
            throw ManageFailure("MCP_HEADERS_INVALID", failure.message ?: "自定义请求头无效")
        }
        return HeadersArg(headers, extractedBearer)
    }

    private fun resolveAuthorizationType(explicit: String, hasToken: Boolean): String = when (explicit) {
        "" -> if (hasToken) McpAuthorizationType.BEARER else McpAuthorizationType.NONE
        McpAuthorizationType.NONE -> {
            if (hasToken) {
                throw ManageFailure("MCP_AUTH_INVALID", "authorization_type=none 与 bearer_token 不能同时给")
            }
            McpAuthorizationType.NONE
        }
        McpAuthorizationType.BEARER -> {
            if (!hasToken) {
                throw ManageFailure("MCP_TOKEN_REQUIRED", "authorization_type=bearer 需要同时提供 bearer_token")
            }
            McpAuthorizationType.BEARER
        }
        McpAuthorizationType.OAUTH -> throw ManageFailure(
            "MCP_OAUTH_UI_REQUIRED",
            "OAuth 授权需要在设置页走浏览器授权流程，本工具不能代办；" +
                "可先以无认证添加，再去设置页完成授权",
        )
        else -> throw ManageFailure("MCP_AUTH_INVALID", "authorization_type 只支持 none / bearer / oauth")
    }

    // ==================== 确认 / 探活 / 结果 ====================

    /**
     * 写操作确认闸门。返回 null 表示放行；返回字符串表示以该结果收尾（拒绝/超时）。
     * AUTO 档不弹卡；审查层已批准（STRICT）不重复弹；登记命中宽限期/记住批准时
     * registerDraft 返回 null，同样放行——[target] 含动作+服务器+地址，记住的批准
     * 只覆盖同一台同一地址，不会变成对所有 MCP 写操作的 blanket 放行。
     */
    private fun confirmWrite(
        approvalGranted: Boolean,
        reviewMode: ToolReviewMode,
        title: String,
        target: String,
        fields: List<ConfirmField>,
        args: JSONObject,
    ): String? {
        if (approvalGranted || reviewMode == ToolReviewMode.AUTO) return null
        val registered = AgentConfirmGuard.registerDraft(
            context = context,
            draft = ConfirmDraft(risk = ConfirmRisk.IRREVERSIBLE, title = title, fields = fields),
            target = target,
            action = McpServerManageToolCatalog.MANAGE_TOOL_NAME,
            runId = runId,
            toolName = McpServerManageToolCatalog.MANAGE_TOOL_NAME,
            // 卡片会落盘等待裁决：只存脱敏副本，令牌/请求头值/config_json 永不进卡。
            toolArgs = McpServerManageToolCatalog.redactArgs(args).toString(),
        ) ?: return null
        val outcome = AgentConfirmGuard.awaitVerdict(registered.token, isCancelled = isCancelled)
        return when (ApprovalVerdictPolicy.dispositionOf(outcome)) {
            ApprovalVerdictPolicy.Disposition.EXECUTE -> null
            ApprovalVerdictPolicy.Disposition.REJECTED ->
                AgentConfirmGuard.verdictResult(outcome?.reply.orEmpty(), registered, rejected = true)
            ApprovalVerdictPolicy.Disposition.NO_VERDICT ->
                AgentConfirmGuard.blockedResult(registered)
        }
    }

    private fun probeOrFail(
        server: McpServerSetting,
        bearerToken: String?,
        headers: Map<String, String>,
    ): McpServerSetting = try {
        McpServerManager.discover(server, bearerToken, headers)
    } catch (failure: Throwable) {
        throw ManageFailure(
            "MCP_PROBE_FAILED",
            "探活「${server.name}」失败，未落库：" +
                scrub(failure.message ?: failure.javaClass.simpleName, listOfNotNull(bearerToken) + headers.values) +
                "。确认地址/令牌无误，或传 probe=false 先保存再用 action=test 重试",
        )
    }

    private fun confirmFields(
        server: McpServerSetting,
        credentialDescription: String,
        warnings: List<String>,
    ): List<ConfirmField> = buildList {
        add(ConfirmField("名称", server.name))
        add(ConfirmField("地址", McpEndpointPolicy.redactForDisplay(server.url)))
        add(ConfirmField("认证", credentialDescription))
        add(ConfirmField("启用", if (server.enabled) "是" else "否"))
        warnings.forEach { add(ConfirmField("警告", it)) }
    }


    private fun duplicateEndpointWarning(
        existing: List<McpServerSetting>,
        url: String,
    ): List<String> {
        val clash = existing.firstOrNull { it.url == url } ?: return emptyList()
        return listOf("已有服务器「${clash.name}」使用相同地址，确认不是重复添加")
    }

    private fun serverSummary(server: McpServerSetting, includeTools: Boolean): JSONObject {
        val summary = McpServerRepository.credentialSummary(server.id)
        val json = JSONObject()
            .put("server_id", server.id)
            .put("name", server.name)
            .put("url", McpEndpointPolicy.redactForDisplay(server.url))
            .put("enabled", server.enabled)
            .put("protocol_mode", server.protocolMode)
            .put("authorization_type", server.authorizationType)
            .put("has_bearer_token", summary.hasBearerToken)
            .put("header_names", JSONArray(summary.headerNames))
            .put("tool_count", server.tools.size)
            .put("active_tool_count", server.activeTools.size)
            .put("last_refreshed_at", server.lastRefreshedAt ?: JSONObject.NULL)
            .put("last_protocol_version", server.lastProtocolVersion ?: JSONObject.NULL)
        if (server.authorizationType == McpAuthorizationType.OAUTH) {
            json.put("oauth_authorized", summary.oauthAuthorized)
                .put("oauth_needs_reauthorization", summary.oauthNeedsReauthorization)
        }
        if (includeTools) {
            json.put(
                "tools",
                JSONArray(server.tools.take(MAX_LISTED_TOOLS).map { it.name }),
            )
            if (server.tools.size > MAX_LISTED_TOOLS) {
                json.put("tools_truncated", server.tools.size - MAX_LISTED_TOOLS)
            }
        }
        return json
    }

    private fun successResult(
        action: String,
        server: McpServerSetting,
        warnings: List<String>,
        message: String,
    ): String = JSONObject()
        .put("ok", true)
        .put("action", action)
        .put("server", serverSummary(server, includeTools = true))
        .put("warnings", JSONArray(warnings))
        .put("message", message)
        .toString()

    private fun skipJson(name: String, reason: String): JSONObject =
        JSONObject().put("name", name).put("reason", reason)

    /** 异常消息回给模型前 scrub 本次凭据：服务端错误摘要理论上不含令牌，但不赌。 */
    private fun scrub(message: String, secrets: Collection<String>): String {
        var result = message
        secrets.filter { it.length >= MIN_SCRUB_SECRET_CHARS }.forEach { secret ->
            result = result.replace(secret, "***")
        }
        return result.take(MAX_ERROR_CHARS)
    }

    private fun errorResult(code: String, message: String): String = JSONObject()
        .put("ok", false)
        .put("code", code)
        .put("message", message)
        .toString()

    private class ManageFailure(val code: String, message: String) : Exception(message)

    private companion object {
        const val CODE_READ_ONLY = "MCP_READ_ONLY"
        const val READ_ONLY_MESSAGE = "角色会话不能查看或改写 MCP 服务器配置"
        const val BEARER_PREFIX = "Bearer "
        const val MAX_NAME_CHARS = 64
        const val MAX_TOKEN_CHARS = 8_192
        const val MAX_HEADER_VALUE_CHARS = 4_096
        const val MAX_IMPORT_ENTRIES = 20
        const val MAX_LISTED_TOOLS = 100
        const val MAX_ERROR_CHARS = 400
        const val MIN_SCRUB_SECRET_CHARS = 6

        fun describeCredentials(
            authorizationType: String,
            hasToken: Boolean,
            headerNames: Collection<String>,
        ): String {
            val auth = when (authorizationType) {
                McpAuthorizationType.BEARER -> if (hasToken) "Bearer 令牌（加密保存）" else "Bearer（未配令牌）"
                McpAuthorizationType.OAUTH -> "OAuth（设置页授权）"
                else -> "无认证"
            }
            return if (headerNames.isEmpty()) auth
            else "$auth；自定义请求头：${headerNames.sorted().joinToString("、")}"
        }
    }
}
