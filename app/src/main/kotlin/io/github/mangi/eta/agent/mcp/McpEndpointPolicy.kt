package io.github.mangi.eta.agent.mcp

import okhttp3.HttpUrl

/**
 * Agent 工具路径的 MCP endpoint 安全策略（审核 M4 的工具侧收口）。
 *
 * 为什么单独一层、且比设置页 UI 更严：UI 里填地址的是用户本人，填错了他自己看得见；
 * agent 工具的入参来自模型，模型可能被网页/文件里的注入内容带偏，把 Bearer 令牌
 * 发去任意远程明文地址、或拿探活当 SSRF 探针打云元数据/链路本地服务。所以这里：
 *
 * - 只收 http/https（[validateMcpEndpoint] 的 OkHttp 解析本身也只认这两种 scheme）；
 * - 拒绝 URL 内嵌账号密码与 fragment：凭据走 bearer_token / headers 进加密存储，
 *   不进会落库明文、会回显的 URL；
 * - 云元数据地址（169.254.169.254 等）、链路本地、未指定/组播/保留地址一律拒绝；
 * - 公网地址只许 https：远程明文 http 会把令牌与自定义请求头明文发出去（M4）；
 * - 回环与私有网段（含 Tailscale 的 100.64.0.0/10 与 *.ts.net、局域网域名后缀、
 *   单标签主机名）允许 http，但非回环时给出明文警告，警告会进确认卡与工具结果；
 * - 域名型地址无法在校验时可信地判定解析结果（校验与连接两次解析之间有 TOCTOU，
 *   DNS rebinding 挡不干净），因此域名只按后缀分类：公网域名 http 直接拒绝，
 *   https 即使被重绑定到内网也会先卡在 TLS 证书校验上。残余风险见工具说明。
 *
 * 设置页 UI 与 JSON 导入仍走原有宽松校验（用户本人操作）；本策略只约束 agent 工具
 * 的 add / update（改地址时）/ import / test 四条会真正发出请求的路径。
 */
internal object McpEndpointPolicy {

    enum class HostClass { LOOPBACK, PRIVATE, PUBLIC }

    sealed interface Result {
        data class Allowed(
            /** 规范化后的 endpoint（OkHttp 规范形式），落库与发请求都用它。 */
            val url: String,
            val hostClass: HostClass,
            /** 需展示给用户/模型的警告（如局域网明文 http）；空表示无警告。 */
            val warnings: List<String>,
        ) : Result

        data class Rejected(val reason: String) : Result
    }

    /** endpoint 长度上限：正常 MCP 地址远短于此，超长多半是把整段配置误填进了地址。 */
    const val MAX_URL_CHARS = 2_048

    const val CLEARTEXT_WARNING =
        "明文 http：Bearer 令牌与自定义请求头将以明文发送，仅应在可信局域网/本机使用"

    private val METADATA_HOSTS = setOf(
        "metadata.google.internal",
        "metadata.goog",
        "metadata",
    )

    /** 视为局域网/内网的域名后缀（mDNS、路由器内网域名、Tailscale MagicDNS）。 */
    private val PRIVATE_SUFFIXES = listOf(
        ".local", ".lan", ".home", ".internal", ".intranet", ".ts.net",
    )

    fun evaluate(raw: String): Result {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return Result.Rejected("缺少服务器地址（url）")
        if (trimmed.length > MAX_URL_CHARS) {
            return Result.Rejected("服务器地址过长（上限 $MAX_URL_CHARS 字符）")
        }
        val endpoint = runCatching { validateMcpEndpoint(trimmed) }.getOrElse {
            return Result.Rejected("服务器地址无效：$trimmed（需要完整的 http(s):// 地址）")
        }
        if (endpoint.username.isNotEmpty() || endpoint.password.isNotEmpty()) {
            return Result.Rejected(
                "地址里不能内嵌账号密码；凭据请用 bearer_token 或 headers 传入（会进加密存储）",
            )
        }
        if (endpoint.fragment != null) {
            return Result.Rejected("服务器地址不能带 #fragment")
        }
        val host = endpoint.host.lowercase()
        if (host in METADATA_HOSTS) {
            return Result.Rejected("拒绝连接云元数据地址：$host")
        }
        val hostClass = classify(host)
            ?: return Result.Rejected("拒绝连接该地址：$host（元数据/链路本地/保留地址不允许作为 MCP 服务器）")
        if (endpoint.scheme == "http" && hostClass == HostClass.PUBLIC) {
            return Result.Rejected(
                "公网地址必须使用 https：明文 http 会把令牌与请求头明文发出去。" +
                    "若这是局域网/本机服务，请改用其内网 IP 或局域网域名",
            )
        }
        val warnings = if (endpoint.scheme == "http" && hostClass == HostClass.PRIVATE) {
            listOf(CLEARTEXT_WARNING)
        } else {
            emptyList()
        }
        return Result.Allowed(url = endpoint.toString(), hostClass = hostClass, warnings = warnings)
    }

    /**
     * 回显给模型/确认卡的地址：去掉 query（不少服务把 api_key 放在 query 里，
     * 原样回显等于把密钥抄进对话）。path 无法区分路由与路径型令牌，原样保留。
     */
    fun redactForDisplay(raw: String): String {
        val endpoint = runCatching { validateMcpEndpoint(raw.trim()) }.getOrNull()
            ?: return raw.trim().substringBefore('?')
        return displayOf(endpoint)
    }

    private fun displayOf(endpoint: HttpUrl): String = buildString {
        append(endpoint.scheme).append("://").append(endpoint.host)
        val defaultPort = if (endpoint.scheme == "https") 443 else 80
        if (endpoint.port != defaultPort) append(':').append(endpoint.port)
        append(endpoint.encodedPath)
        if (endpoint.query != null) append("?***")
    }

    /** null 表示拒绝（元数据/链路本地/未指定/组播/保留）。 */
    private fun classify(host: String): HostClass? {
        parseIpv4(host)?.let { return classifyIpv4(it) }
        if (host.contains(':')) return parseIpv6(host)?.let(::classifyIpv6)
        return when {
            host == "localhost" || host.endsWith(".localhost") -> HostClass.LOOPBACK
            PRIVATE_SUFFIXES.any(host::endsWith) -> HostClass.PRIVATE
            // 单标签主机名（http://nas:8080）只能靠局域网 DNS/mDNS 解析，按内网处理。
            '.' !in host -> HostClass.PRIVATE
            else -> HostClass.PUBLIC
        }
    }

    private fun classifyIpv4(octets: IntArray): HostClass? {
        val (a, b) = octets[0] to octets[1]
        return when {
            a == 127 -> HostClass.LOOPBACK
            a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) -> HostClass.PRIVATE
            // CGNAT 100.64.0.0/10：Tailscale 等 overlay 网络的地址段，按内网处理。
            a == 100 && b in 64..127 -> HostClass.PRIVATE
            // 169.254.0.0/16 链路本地含云元数据 169.254.169.254；0.0.0.0/8 未指定；
            // 192.0.0.0/24、198.18.0.0/15 基准测试、224+ 组播/保留：一律拒绝。
            a == 169 && b == 254 -> null
            a == 0 || a >= 224 -> null
            a == 192 && b == 0 && octets[2] == 0 -> null
            a == 198 && b in 18..19 -> null
            else -> HostClass.PUBLIC
        }
    }

    private fun classifyIpv6(groups: IntArray): HostClass? {
        val first = groups[0]
        return when {
            groups.all { it == 0 } -> null // :: 未指定
            groups.dropLast(1).all { it == 0 } && groups.last() == 1 -> HostClass.LOOPBACK // ::1
            // IPv4-mapped ::ffff:a.b.c.d 按内嵌 IPv4 分类，防借映射绕过上面的拒绝表。
            groups.take(5).all { it == 0 } && groups[5] == 0xffff -> classifyIpv4(
                intArrayOf(groups[6] shr 8, groups[6] and 0xff, groups[7] shr 8, groups[7] and 0xff),
            )
            // fd00:ec2::254 是 AWS IMDS 的 IPv6 元数据地址，落在唯一本地段内，必须先于 fc00::/7 拒绝。
            groups.contentEquals(intArrayOf(0xfd00, 0x0ec2, 0, 0, 0, 0, 0, 0x254)) -> null
            first and 0xfe00 == 0xfc00 -> HostClass.PRIVATE // fc00::/7 唯一本地
            first and 0xffc0 == 0xfe80 -> null // fe80::/10 链路本地
            first and 0xff00 == 0xff00 -> null // ff00::/8 组播
            else -> HostClass.PUBLIC
        }
    }

    private fun parseIpv4(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        parts.forEachIndexed { index, part ->
            if (part.isEmpty() || part.length > 3 || !part.all(Char::isDigit)) return null
            val value = part.toInt()
            if (value > 255) return null
            octets[index] = value
        }
        return octets
    }

    /** 解析 IPv6 为 8 组 16 位整数；含 zone id（%eth0）或格式非法返回 null（按拒绝处理）。 */
    private fun parseIpv6(host: String): IntArray? {
        if ('%' in host) return null
        val halves = host.split("::")
        if (halves.size > 2) return null
        fun parseSide(side: String): List<Int>? {
            if (side.isEmpty()) return emptyList()
            val groups = mutableListOf<Int>()
            val parts = side.split(':')
            parts.forEachIndexed { index, part ->
                if (part.contains('.')) {
                    // 末尾内嵌 IPv4 占两组，只允许出现在最后一节。
                    if (index != parts.lastIndex) return null
                    val v4 = parseIpv4(part) ?: return null
                    groups += (v4[0] shl 8) or v4[1]
                    groups += (v4[2] shl 8) or v4[3]
                } else {
                    if (part.isEmpty() || part.length > 4) return null
                    groups += part.toIntOrNull(16) ?: return null
                }
            }
            return groups
        }
        val head = parseSide(halves[0]) ?: return null
        if (halves.size == 1) {
            return if (head.size == 8) head.toIntArray() else null
        }
        val tail = parseSide(halves[1]) ?: return null
        if (head.size + tail.size > 7) return null
        return (head + List(8 - head.size - tail.size) { 0 } + tail).toIntArray()
    }
}
