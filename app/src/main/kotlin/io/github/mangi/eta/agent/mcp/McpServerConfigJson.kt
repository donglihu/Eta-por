package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.data.model.McpAuthorizationType
import org.json.JSONObject

/**
 * 一条从外部 JSON 配置解析出来的 MCP 服务器草稿。
 *
 * 与 [io.github.mangi.eta.data.model.McpServerSetting] 的区别：这里只携带连接参数，
 * 工具目录、协议版本、TTL 这些 discovery 产物都不在配置里出现，导入后统一由
 * [McpServerManager.discover] 现算，避免把别人的缓存当成自己的事实。
 */
internal data class McpServerConfigEntry(
    val name: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val bearerToken: String? = null,
    val enabled: Boolean = true,
) {
    val authorizationType: String
        get() = if (bearerToken.isNullOrBlank()) {
            McpAuthorizationType.NONE
        } else {
            McpAuthorizationType.BEARER
        }
}

/** 单条被跳过的配置及原因；导入结果原样回显给用户，不静默吞条目。 */
internal data class McpServerConfigSkip(val name: String, val reason: String)

internal sealed interface McpServerConfigParseResult {
    data class Success(
        val entries: List<McpServerConfigEntry>,
        val skipped: List<McpServerConfigSkip> = emptyList(),
    ) : McpServerConfigParseResult

    data class Failure(val message: String) : McpServerConfigParseResult
}

/**
 * 解析 Claude Desktop / Cursor / VSCode 风格的 `mcpServers` JSON。
 *
 * 支持的形态：
 * ```json
 * { "mcpServers": { "name": { "url": "https://host/mcp", "headers": { "Authorization": "Basic xxx" } } } }
 * ```
 * - 包装键：`mcpServers` / `mcp_servers` / `servers` / `mcp`，无包装时把根对象当映射表；
 * - 地址键：`url` / `serverUrl` / `httpUrl` / `endpoint` / `baseUrl` / `server`；
 * - 请求头键：`headers` / `httpHeaders` / `requestHeaders`；
 * - `Authorization: Bearer xxx` 提升为独立凭据槽（Keystore 加密），其它 Authorization 原样作为请求头；
 * - `disabled: true` 或 `enabled: false` 落地为停用状态；
 * - `type: "stdio"` 或只给 `command` 的条目跳过并记原因——设备内没有可托管的 stdio 子进程。
 */
internal object McpServerConfigJson {
    /** 单次导入条数上限：防止一次粘进上千条把 discovery 队列打满。 */
    const val MAX_ENTRIES = 50

    /** 单个服务器可携带的自定义请求头上限。 */
    const val MAX_HEADERS = 24

    private val WRAPPER_KEYS = listOf("mcpServers", "mcp_servers", "servers", "mcp")
    private val URL_KEYS = listOf("url", "serverUrl", "httpUrl", "endpoint", "baseUrl", "server")
    private val HEADER_KEYS = listOf("headers", "httpHeaders", "requestHeaders")

    private val HEADER_NAME_PATTERN = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")

    /**
     * 客户端自己写的请求头：用户配同名头会直接破坏协议握手（Accept 决定 SSE 协商、
     * Mcp-Session-Id 决定会话归属），所以静默丢弃而不是带病发出去。
     */
    private val RESERVED_HEADERS = setOf(
        "host",
        "content-length",
        "transfer-encoding",
        "connection",
        "upgrade",
        "keep-alive",
        "expect",
        "te",
        "trailer",
        "accept",
        "content-type",
        "mcp-session-id",
        "mcp-protocol-version",
        "mcp-method",
        "mcp-name",
    )

    fun parse(raw: String): McpServerConfigParseResult {
        val text = raw.trim().removePrefix("\uFEFF").trim()
        if (text.isEmpty()) return McpServerConfigParseResult.Failure("配置内容为空")
        val root = runCatching { JSONObject(text) }.getOrElse { failure ->
            return McpServerConfigParseResult.Failure("JSON 解析失败：${failure.message ?: "格式无效"}")
        }
        val servers = locateServers(root)
        val keys = servers.keys().asSequence().toList().sorted()
        if (keys.isEmpty()) return McpServerConfigParseResult.Failure("没有找到任何 MCP 服务器条目")

        val entries = mutableListOf<McpServerConfigEntry>()
        val skipped = mutableListOf<McpServerConfigSkip>()
        val usedNames = mutableSetOf<String>()
        keys.forEach { key ->
            if (entries.size >= MAX_ENTRIES) {
                skipped += McpServerConfigSkip(key, "超过单次导入 $MAX_ENTRIES 条上限")
                return@forEach
            }
            val value = servers.optJSONObject(key)
            if (value == null) {
                skipped += McpServerConfigSkip(key, "条目不是一个对象")
                return@forEach
            }
            when (val parsed = parseEntry(key, value)) {
                is EntryResult.Ok -> entries += parsed.entry.copy(
                    name = uniqueName(parsed.entry.name, usedNames),
                )

                is EntryResult.Skip -> skipped += McpServerConfigSkip(key, parsed.reason)
            }
        }
        if (entries.isEmpty()) {
            val detail = skipped.joinToString("；") { "${it.name}：${it.reason}" }
            return McpServerConfigParseResult.Failure("没有可导入的 HTTP 服务器（$detail）")
        }
        return McpServerConfigParseResult.Success(entries = entries, skipped = skipped)
    }

    /** 请求头编辑框的文本表示：每行 `Name: Value`。 */
    fun renderHeaderLines(headers: Map<String, String>): String =
        headers.entries
            .sortedBy { it.key.lowercase() }
            .joinToString("\n") { (name, value) -> "$name: $value" }

    /**
     * 解析请求头编辑框。与 JSON 导入共用同一套名字校验和保留头过滤，避免两个入口
     * 对「什么算合法请求头」给出不同答案。
     *
     * @throws IllegalArgumentException 名字非法、缺少冒号或超出上限时抛出，消息可直接展示。
     */
    fun parseHeaderLines(raw: String): Map<String, String> {
        val headers = linkedMapOf<String, String>()
        raw.lineSequence().forEachIndexed { index, source ->
            val line = source.trim()
            if (line.isEmpty()) return@forEachIndexed
            val separator = line.indexOf(':')
            require(separator > 0) { "第 ${index + 1} 行缺少 Name: Value 分隔冒号" }
            val name = line.substring(0, separator).trim()
            val value = line.substring(separator + 1).trim()
            require(HEADER_NAME_PATTERN.matches(name)) { "第 ${index + 1} 行请求头名 $name 含非法字符" }
            require(name.lowercase() !in RESERVED_HEADERS) { "第 ${index + 1} 行 $name 由客户端托管，不能自定义" }
            if (value.isEmpty()) return@forEachIndexed
            headers[name] = value
        }
        require(headers.size <= MAX_HEADERS) { "自定义请求头最多 $MAX_HEADERS 个" }
        return headers
    }

    private fun locateServers(root: JSONObject): JSONObject {
        WRAPPER_KEYS.forEach { key ->
            root.optJSONObject(key)?.let { return it }
        }
        val looksLikeServer = URL_KEYS.any(root::has) || root.has("command")
        if (looksLikeServer) {
            val name = root.optString("name").trim().ifBlank { "MCP 服务器" }
            return JSONObject().put(name, root)
        }
        return root
    }

    private sealed interface EntryResult {
        data class Ok(val entry: McpServerConfigEntry) : EntryResult
        data class Skip(val reason: String) : EntryResult
    }

    private fun parseEntry(key: String, value: JSONObject): EntryResult {
        val type = (value.opt("type") as? String)?.trim()?.lowercase().orEmpty()
        if (type == "stdio" || type == "command") {
            return EntryResult.Skip("stdio 传输无法在设备内托管，需先自建 HTTP 桥接")
        }
        val rawUrl = URL_KEYS.asSequence()
            .mapNotNull { value.opt(it) as? String }
            .map(String::trim)
            .firstOrNull(String::isNotEmpty)
            ?: return EntryResult.Skip(
                if (value.has("command")) {
                    "仅支持 HTTP 传输，command/stdio 型条目需要 HTTP 桥接"
                } else {
                    "缺少服务器地址（url）"
                }
            )
        val endpoint = runCatching { validateMcpEndpoint(rawUrl) }.getOrNull()
            ?: return EntryResult.Skip("服务器地址无效：$rawUrl")
        if (endpoint.scheme !in SUPPORTED_SCHEMES) {
            return EntryResult.Skip("仅支持 http(s) 地址：$rawUrl")
        }

        val headers = linkedMapOf<String, String>()
        var bearerToken: String? = null
        HEADER_KEYS.forEach { headerKey ->
            val block = value.optJSONObject(headerKey) ?: return@forEach
            block.keys().forEach { rawName ->
                val name = rawName.trim()
                if (!HEADER_NAME_PATTERN.matches(name)) return@forEach
                if (name.lowercase() in RESERVED_HEADERS) return@forEach
                if (headers.size >= MAX_HEADERS) return@forEach
                val headerValue = when (val rawValue = block.opt(rawName)) {
                    is String -> rawValue
                    is Number, is Boolean -> rawValue.toString()
                    else -> null
                }?.trim() ?: return@forEach
                if (headerValue.isEmpty()) return@forEach
                if (name.equals("Authorization", ignoreCase = true) &&
                    headerValue.startsWith(BEARER_PREFIX, ignoreCase = true)
                ) {
                    bearerToken = headerValue.substring(BEARER_PREFIX.length).trim()
                    return@forEach
                }
                headers[name] = headerValue
            }
        }

        val enabled = !value.optBoolean("disabled", false) &&
            !(value.has("enabled") && !value.optBoolean("enabled", true))
        val name = key.trim().ifBlank { value.optString("name").trim() }.ifBlank { "MCP 服务器" }
        return EntryResult.Ok(
            McpServerConfigEntry(
                name = name,
                url = endpoint.toString(),
                headers = headers,
                bearerToken = bearerToken?.takeIf(String::isNotBlank),
                enabled = enabled,
            )
        )
    }

    private fun uniqueName(base: String, used: MutableSet<String>): String {
        var candidate = base
        var index = 2
        while (!used.add(candidate)) {
            candidate = "$base ($index)"
            index += 1
        }
        return candidate
    }

    private const val BEARER_PREFIX = "Bearer "
    private val SUPPORTED_SCHEMES = setOf("http", "https")
}
