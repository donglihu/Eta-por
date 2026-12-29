package io.github.mangi.eta.agent.mcp

import android.util.Base64
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.agent.model.AgentToolGroups
import io.github.mangi.eta.agent.model.McpToolProjection
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.repository.McpServerRepository
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import io.github.mangi.eta.agent.tool.AgentToolGuard
import io.github.mangi.eta.core.EtaTrace
import org.json.JSONArray
import org.json.JSONObject

internal class McpRunTool(
    val modelName: String,
    val server: McpServerSetting,
    val definition: McpToolDefinition,
    val bearerToken: String?,
)

/**
 * 一次 run 使用冻结的 MCP 工具目录，设置变更从下一次 run 生效。
 *
 * 启用工具数在 [DIRECT_TOOL_LIMIT] 以内时直接展开到模型工具数组；
 * 超出时自动切入 [McpCatalogTools] 目录模式（只占 2 个工具槽位），
 * 兼顾 Provider 的工具数组上限与全量可达性。
 */
internal class McpRunSnapshot(
    val tools: List<McpRunTool>,
    /** 超出 [MAX_RUN_TOOLS] 被截断的工具数，按 serverId 记录；空 map 表示无截断。 */
    val omittedToolsByServer: Map<String, Int> = emptyMap(),
    /** 名称索引只用于识别超限目标与歧义；没有 schema、凭据或执行入口。 */
    val omittedToolNames: Map<String, String> = emptyMap(),
    /** 本轮令牌解析失败被隔离的 server（unavailable 上报）；健康 server 不受影响。 */
    val unavailableServers: List<UnavailableServer> = emptyList(),
    /** 投影时去重丢弃的重名/空名工具，按 server 展示名记录（同名保留首个）。 */
    val droppedDuplicateToolsByServer: Map<String, List<String>> = emptyMap(),
) : McpToolProjection {

    /** 一台本轮不可用的 server：只带展示名与净化后的原因码，不带异常正文（可能含凭据/URL）。 */
    data class UnavailableServer(
        val serverName: String,
        val reasonCode: String,
        val requiresReauthorization: Boolean = false,
    )

    private val byModelName = tools.associateBy(McpRunTool::modelName)

    fun resolve(modelName: String): McpRunTool? = byModelName[modelName]

    /** 启用工具数超过直出上限：模型侧改用 [McpCatalogTools] 的检索 + 调用两个元工具。 */
    val usesCatalogMode: Boolean get() = tools.size > DIRECT_TOOL_LIMIT

    /** 目录模式描述里用的服务器概览：展示名 → 本 run 该服务器的工具数。 */
    fun serverSummaries(): List<Pair<String, Int>> {
        val counts = LinkedHashMap<String, Int>()
        tools.forEach { tool ->
            counts[tool.server.name] = (counts[tool.server.name] ?: 0) + 1
        }
        return counts.entries.map { it.key to it.value }
    }

    fun originalToolNames(): Map<String, String> = tools.associate { it.modelName to it.definition.name }

    /**
     * 下发 description 的唯一构造点。
     *
     * `tools_search` 的语料必须与这里同源：早前搜索侧直接拿裸 `description`，
     * 模型按「服务器名 + 工具说明」搜时命中率与下发文本不一致，会出现
     * 「目录里有、搜不到」或反之。
     */
    private fun descriptionOf(tool: McpRunTool): String = buildString {
        append("MCP 服务器「").append(tool.server.name).append("」提供的工具")
        tool.definition.description.trim().takeIf { it.isNotBlank() }?.let {
            append("。 ").append(it)
        }
    }

    fun appendModelTools(destination: JSONArray, openedGroupIds: Set<String>? = null) {
        // 目录模式：超限时只下发「检索 + 调用」两个元工具。
        // 按需加载投影（openedGroupIds != null）本身已经把工具数压小，走原分组路径，两者不叠加。
        if (usesCatalogMode && openedGroupIds == null) {
            McpCatalogTools.appendSchemas(this, destination)
            return
        }
        tools.forEach { tool ->
            // 按需加载投影：openedGroupIds 为 null 表示全量下发（OFF 档兼容旧调用）；
            // 非 null 时只下发「所属 server 组已打开」的工具，未打开的 server 整组不下发。
            // 裁剪只发生在 append 阶段：resolve/contains 仍走全量 tools 列表，执行不受影响。
            if (openedGroupIds != null && tool.groupId() !in openedGroupIds) return@forEach
            val description = descriptionOf(tool)
            destination.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", tool.modelName)
                            .put("description", description)
                            .put("parameters", JSONObject(tool.definition.inputSchemaJson)),
                    ),
            )
        }
    }

    /** MCP 工具所属的动态组 id：`mcp:<serverPart8>`。派生与 [companion.modelToolName] 的 serverPart 完全一致。 */
    fun McpRunTool.groupId(): String = "$MCP_GROUP_PREFIX${serverGroupPart(server.id)}"

    /**
     * 每个已连接 server 一个动态组：id=`mcp:<serverId>` → 该 server 的模型侧工具名集合。
     * 供 `AgentToolGroups` 的动态组判定与 `tools_use_group` 开组回执使用。
     */
    private val serverGroupsInternal: Map<String, Set<String>> by lazy {
        tools.groupBy { it.groupId() }
            .mapValues { (_, members) -> members.mapTo(LinkedHashSet()) { it.modelName } }
    }

    /** 每个动态组的一行摘要：server 展示名 + 前 6 个工具名（供组索引与开组回执）。 */
    fun serverGroupSummaries(): Map<String, String> = buildMap {
        tools.groupBy(McpRunTool::server).forEach { (server, members) ->
            val names = members.take(MCP_SUMMARY_TOOL_LIMIT).joinToString("、") { it.definition.name }
            // 报**服务器真实工具总数**，不是本 run 注册数。
            // 早前用 members.size（= 已注册的 7 个），摘要会写成「autojs 等 7 个工具」
            // 而它实际有 36 个，模型据此判定「没有 ui_click」，转去用别的服务器的相近工具。
            // 取两者较大值：直接构造快照时 server 可能没带 tools，
            // 此时 members.size 才是这台服务器在本 run 里的真实工具数。
            val total = maxOf(server.activeTools.size, members.size)
            val tail = when {
                total > members.size -> " 等 $total 个工具（本次注册 ${members.size} 个）"
                total > MCP_SUMMARY_TOOL_LIMIT -> " 等 $total 个工具"
                else -> ""
            }
            put("$MCP_GROUP_PREFIX${serverGroupPart(server.id)}", "MCP 服务器「${server.name}」：$names$tail")
        }
    }

    /**
     * 本 run 可延迟的 MCP 组（一台 server 一个）。
     *
     * 用 [serverGroups] 派生而不是用 `tools` 里的 server 集合：两者同源，
     * 但前者已经按 `mcp:<serverPart>` 归一，组 id 与开组状态、目录裁剪完全一致。
     */
    override fun deferredGroups(): List<AgentToolGroups.Group> {
        val summaries = serverGroupSummaries()
        return serverGroups().map { (id, names) ->
            AgentToolGroups.Group(
                id = id,
                summary = summaries[id] ?: "MCP 服务器动态组（${names.size} 个工具）",
                toolNames = names,
            )
        }
    }

    override fun serverGroups(): Map<String, Set<String>> = serverGroupsInternal

    override fun appendTools(destination: JSONArray, openedGroupIds: Set<String>?) =
        appendModelTools(destination, openedGroupIds)

    override fun toolDescriptions(): Map<String, String> =
        byModelName.mapValues { (_, tool) -> descriptionOf(tool) }

    override fun openedGroupIdsFrom(toolNames: Collection<String>): Set<String> =
        toolNames.mapNotNull { name -> byModelName[name]?.groupId() }.toSet()

    /**
     * 模型侧上报正文（经组索引下发）：截断、unavailable、去重任一发生时返回说明，否则 null。
     *
     * unavailable 必须显式讲：否则模型只看到健康 server 的工具，会把失效台的活
     * 改投到其它服务器的相近工具上冒充完成。
     */
    fun truncationNotice(): String? {
        val lines = mutableListOf<String>()
        omittedToolsByServer.forEach { (serverId, count) ->
            lines += "服务器 $serverId 有 $count 个工具超出单 run 上限未加载"
        }
        unavailableServers.forEach { unavailable ->
            lines += "MCP 服务器「${unavailable.serverName}」本轮 unavailable" +
                "（${unavailable.reasonCode}），其工具未加载；不要改用其它服务器的相近工具冒充，" +
                if (unavailable.requiresReauthorization) {
                    "请提示用户在 MCP 设置里重新授权该服务器"
                } else {
                    "请提示用户检查该服务器的令牌/授权配置"
                }
        }
        droppedDuplicateToolsByServer.forEach { (serverName, dropped) ->
            val shown = dropped.take(6).joinToString("、") { it.ifBlank { "(空名)" } }
            val tail = if (dropped.size > 6) " 等 ${dropped.size} 个" else ""
            lines += "MCP 服务器「$serverName」有重名/空名工具已去重（同名保留首个）：$shown$tail"
        }
        return lines.takeIf { it.isNotEmpty() }?.joinToString("；")
    }

    companion object {
        val EMPTY = McpRunSnapshot(emptyList())

        /**
         * 载入本次 run 的 MCP 快照：三档分流 + 并发发现 + SWR。
         *
         * 三档（对应 `server.tools` 当缓存的三件套）：
         * 1. 需刷新且 `tools` 为空 → 本 run **并发**发现，拿不到就本轮缺席（与改动前一致，不凭空造）；
         * 2. 需刷新且 `tools` 非空 → 本 run **直接用过期缓存**，后台单飞去刷新（SWR）——
         *    这条是「开工慢」的主因：早前每台 server 串行 discover，任一台慢就整条准备链卡住；
         * 3. 不需刷新 → 直接用。
         *
         * 并发必须显式 `async(Dispatchers.IO)`：裸 `async {}` 继承调用方上下文，
         * 在单线程调度器上等于伪并发，`tools/list` 的分页 IO 仍会一个接一个排队。
         *
         * 整体 `withTimeoutOrNull`：任何一台 server 卡住都不能拖死整个 run，
         * 超时降级成「本轮没有新发现」，已有缓存照常使用。
         */
        suspend fun load(): McpRunSnapshot {
            // 逐 server 隔离令牌解析：一台 OAuth 失效/刷新失败只让该台本轮 unavailable，
            // 健康 server 照常加载。早前整表 map 任一台抛错就拖垮全部 MCP 工具，
            // 上层只能降级成空快照，模型连健康台也用不了。
            val (configured, unavailable) = resolveServerTokens(
                McpServerRepository.enabledServers(),
            ) { server ->
                // OAuth 与 Bearer 统一走管理器：OAuth 侧负责过期/401 单飞刷新与撤销。
                McpOAuthManager.resolveAccessToken(server)
            }
            val now = System.currentTimeMillis()
            val discover = configured.filter { (server, _) ->
                needsRefresh(server, now) && server.tools.isEmpty()
            }
            val background = configured.filter { (server, _) ->
                needsRefresh(server, now) && server.tools.isNotEmpty()
            }

            // 超时必须能**提前返回**，所以刻意不用 coroutineScope/awaitAll。
            //
            // 结构化并发要求 coroutineScope 等所有子协程结束；而 discover 卡在阻塞 socket 读上，
            // 经典 java.net IO 不响应 Thread.interrupt，取消打不断它。用 coroutineScope 包
            // withTimeoutOrNull，超时只是「取消子协程」，实际仍要等到 callTimeout（60s，见 AgentHttpClient.mcpClient），
            // 15s 预算名不副实。
            //
            // 改为：任务派到独立 scope，主流程用 Channel 逐个收结果，超时就停止等待。
            // 已完成的结果保留在 map 里（不因一台卡住而丢弃其它台的成功发现）；
            // 未完成的任务在后台自然结束，结果无人消费，无害。
            val refreshed: Map<String, McpServerSetting> = if (discover.isEmpty()) {
                emptyMap()
            } else {
                val channel = Channel<Pair<String, McpServerSetting?>>(Channel.UNLIMITED)
                discover.forEach { (server, token) ->
                    refreshScope.launch {
                        val discovered = discoverInterruptibly(server, token)
                        // 无论本 run 是否还在等，都把结果落库。
                        // 否则「首次发现超过 15s」的 server 会因为超时后无人消费 channel
                        // 而永远落不了库，且它的 tools 为空 → 每次都要重新发现 →
                        // 在 agent 路径上永不出现（只能靠设置页手动刷新救）。
                        if (discovered != null) {
                            runCatching { McpServerRepository.updateDiscovery(discovered) }
                        }
                        // send 在 channel 已被取消时会抛 CancellationException；
                        // 那是正常竞态（本 run 已经不等了），吞掉即可。
                        runCatching { channel.send(server.id to discovered) }
                    }
                }
                buildMap {
                    withTimeoutOrNull(LOAD_TIMEOUT_MS) {
                        repeat(discover.size) {
                            val (id, discovered) = channel.receive()
                            if (discovered != null) put(id, discovered)
                        }
                    }
                    // 超时后不再等待；已经收到的条目已经写进这个 map。
                    channel.cancel()
                }
            }

            // 回写不需要额外的「写调度器」：一致性由 Room 的 @Transaction
            // （updateDiscoveryInTransaction）保证，它是真正的串行化点。
            // 曾经用 Dispatchers.IO.limitedParallelism(1) 包一层，但那个东西只在
            // 「同一时刻一个 worker 在执行」意义上串行，协程一挂起就释放许可，
            // 给不出互斥；反而把网络 I/O 关进唯一许可，让 load() 的回写被 SWR 阻塞。
            refreshed.values.forEach { server ->
                runCatching { McpServerRepository.updateDiscovery(server) }
            }
            background.forEach { (server, _) -> scheduleRefresh(server.id) }

            val merged = configured.map { (server, token) -> (refreshed[server.id] ?: server) to token }
            // 刻意不加 sortedBy：project() 的分配额度与省略名单对顺序敏感，
            // 排序会改变「哪台服务器拿到保底份额」并让既有投影测试的断言失效。
            return project(merged, unavailable)
        }

        /**
         * 单台 server 的发现调用：异常归一为 null，取消原样抛出。
         *
         * **它不负责让超时提前返回**——那由调用方「不等子协程、只等到期」的结构保证。
         * 这里曾声称 `runInterruptible` 的中断能让 OkHttp 阻塞读立刻退出，这是错的：
         * `mcpClient` 走经典 `java.net.Socket`（非 `InterruptibleChannel`），
         * 阻塞读不响应 `Thread.interrupt`，真正关掉 socket 的是 `callTimeout`。
         *
         * 保留 `runInterruptible` 只为两点：让取消时线程中断标志被正确清理，
         * 以及把 `CancellationException` 与普通失败分开（前者必须上抛，
         * 否则 `runCatching` 会把取消信号当成「发现失败」静默转成 null）。
         */
        private suspend fun discoverInterruptibly(
            server: McpServerSetting,
            token: String?,
        ): McpServerSetting? = runInterruptible(Dispatchers.IO) {
            try {
                McpServerManager.discover(
                    server = server,
                    bearerToken = token,
                    // 自定义请求头（Basic、API-Key 之类）不走 Bearer 槽，必须在这里补上，
                    // 否则导入的服务器在发现阶段就被 401 拦下。
                    headers = McpServerRepository.customHeaders(server.id),
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                // 单台失败不影响其它台：返回 null，由调用方过滤掉。
                null
            }
        }

        /** 是否需要刷新工具列表：未发现过，或 LATEST 协议的缓存已过期。 */
        private fun needsRefresh(server: McpServerSetting, now: Long): Boolean =
            server.lastProtocolVersion == null ||
                server.lastProtocolVersion == McpProtocolMode.LATEST &&
                (server.toolsExpireAt == null || server.toolsExpireAt <= now)

        /** 后台单飞刷新：同一 server 同时只允许一个刷新任务，避免 SWR 叠加成多跑。 */
        private fun scheduleRefresh(serverId: String) {
            if (!refreshing.add(serverId)) return
            refreshScope.launch {
                try {
                    // 不把网络塞进任何「写锁」：refresh 内部先 discover（阻塞网络）、
                    // 再 updateDiscovery（Room 事务）。分块一致性由那个 @Transaction 保证，
                    // 把整段包进单许可调度器只会让 load() 的回写被一次网络刷新阻塞。
                    runCatching { McpServerManager.refresh(serverId) }
                } finally {
                    refreshing.remove(serverId)
                }
            }
        }

        /**
         * 逐台解析令牌并隔离失败：成功台进 configured，失败台进 unavailable 上报。
         *
         * 原因只保留净化后的原因码（OAuth 异常码 / 异常类型名），不透传异常正文——
         * 刷新失败信息可能带 token 端点 URL 或服务端原文。取消信号原样上抛，不算单台失效。
         */
        internal fun resolveServerTokens(
            servers: List<McpServerSetting>,
            resolver: (McpServerSetting) -> String?,
        ): Pair<List<Pair<McpServerSetting, String?>>, List<UnavailableServer>> {
            val configured = mutableListOf<Pair<McpServerSetting, String?>>()
            val unavailable = mutableListOf<UnavailableServer>()
            servers.forEach { server ->
                try {
                    configured += server to resolver(server)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    val oauth = failure as? McpOAuthException
                    unavailable += UnavailableServer(
                        serverName = server.name,
                        reasonCode = oauth?.code ?: failure.javaClass.simpleName,
                        requiresReauthorization = oauth?.requiresReauthorization == true,
                    )
                    EtaTrace.log(
                        "mcp.load.unavailable",
                        "server=${server.id} reason=${unavailable.last().reasonCode}",
                    )
                }
            }
            return configured to unavailable
        }

        /** 只从已选目录做投影：与发现/联网分开，便于锁定注册上限及执行边界。 */
        fun project(
            servers: List<Pair<McpServerSetting, String?>>,
            unavailableServers: List<UnavailableServer> = emptyList(),
        ): McpRunSnapshot {
            val projected = mutableListOf<McpRunTool>()
            val omittedToolsByServer = linkedMapOf<String, Int>()
            val omittedToolNames = linkedMapOf<String, String>()
            // 重名/空名去重（缓存里可能有旧发现留下的重名）：同名保留首个并记录。
            // 模型名由 serverId+工具名派生，重名不去重会在 byModelName 里互相覆盖，
            // 调用可能落到后一个定义上。两轮分配都走去重后的名单，口径一致。
            val droppedDuplicateToolsByServer = linkedMapOf<String, List<String>>()
            val dedupedServers = servers.map { (server, bearerToken) ->
                val seen = hashSetOf<String>()
                val kept = mutableListOf<McpToolDefinition>()
                val dropped = mutableListOf<String>()
                server.activeTools.forEach { tool ->
                    if (tool.name.isBlank() || !seen.add(tool.name)) {
                        dropped += tool.name
                    } else {
                        kept += tool
                    }
                }
                if (dropped.isNotEmpty()) {
                    droppedDuplicateToolsByServer[server.name] =
                        droppedDuplicateToolsByServer.getOrDefault(server.name, emptyList()) + dropped
                }
                Triple(server, bearerToken, kept)
            }
            // 按服务器公平分配注册额度，而不是「按顺序吃满」。
            //
            // 早前是纯顺序贪心：排在第一的服务器（本地是「清风」，60 个工具）直接吃掉
            // 全部 64 个名额，后面 autojs 之类的服务器一个工具都没注册。模型想调 autojs
            // 时目录里根本没有它的工具，只能改用清风的同名/相近工具 —— 用户看到的就是
            // 「引用 autojs MCP，中途却变成清风 MCP」。
            //
            // 现在先给每台有工具的服务器保底 floorShare 个名额，再按原顺序填剩余额度；
            // 保底不足以覆盖时至少保证每台 1 个，仍超限的部分照旧计入 omitted 上报。
            val serversWithTools = dedupedServers.filter { (_, _, tools) -> tools.isNotEmpty() }
            val floorShare = if (serversWithTools.isEmpty()) {
                0
            } else {
                (DIRECT_TOOL_LIMIT / serversWithTools.size).coerceAtLeast(1)
            }
            val takenByServer = linkedMapOf<String, Int>()
            // 第一轮：每台服务器拿保底份额。
            // 必须有硬上限：服务器数 ≥ 65 时 floorShare 被 coerceAtLeast(1) 拉成 1，
            // 无上限会让 projected 直接超过 MAX_SNAPSHOT_TOOLS，且超额部分静默不上报。
            serversWithTools.forEach { (server, bearerToken, activeTools) ->
                var taken = 0
                var skipped = 0
                activeTools.forEach { tool ->
                    if (taken >= floorShare) return@forEach
                    val modelName = modelToolName(server.id, tool.name)
                    if (projected.size >= MAX_SNAPSHOT_TOOLS) {
                        skipped += 1
                        omittedToolNames[modelName] = tool.name
                        return@forEach
                    }
                    projected += McpRunTool(
                        modelName = modelName,
                        server = server,
                        definition = tool,
                        bearerToken = bearerToken,
                    )
                    taken += 1
                }
                takenByServer[server.id] = taken
                if (skipped > 0) {
                    val serverPart = serverGroupPart(server.id)
                    omittedToolsByServer[serverPart] = omittedToolsByServer.getOrDefault(serverPart, 0) + skipped
                }
            }
            // 第二轮：按原顺序把剩余额度补给还有工具的服务器。
            dedupedServers.forEach { (server, bearerToken, activeTools) ->
                val already = takenByServer[server.id] ?: 0
                var omitted = 0
                activeTools.drop(already).forEach toolLoop@ { tool ->
                    val modelName = modelToolName(server.id, tool.name)
                    // 超限不再静默丢弃：计数并记进 snapshot，让组摘要/回执显式上报截断。
                    if (projected.size >= MAX_SNAPSHOT_TOOLS) {
                        omitted += 1
                        omittedToolNames[modelName] = tool.name
                        return@toolLoop
                    }
                    projected += McpRunTool(
                        modelName = modelName,
                        server = server,
                        definition = tool,
                        bearerToken = bearerToken,
                    )
                }
                if (omitted > 0) {
                    val serverPart = serverGroupPart(server.id)
                    omittedToolsByServer[serverPart] = omittedToolsByServer.getOrDefault(serverPart, 0) + omitted
                }
            }
            return McpRunSnapshot(
                projected,
                omittedToolsByServer,
                omittedToolNames,
                unavailableServers,
                droppedDuplicateToolsByServer,
            )
        }

        /** 目录模式返回的 input_schema：非法 JSON 退化成空 object，不让检索因为一条脏 schema 失败。 */
        internal fun parseSchemaObject(rawSchema: String): JSONObject =
            runCatching { JSONObject(rawSchema) }.getOrElse { JSONObject().put("type", "object") }

        /** 组 id 与截断统计共用的 serverPart：字母数字前 8 位，空则 server。与 modelToolName 同源。 */
        fun serverGroupPart(serverId: String): String =
            serverId.filter(Char::isLetterOrDigit).take(8).ifBlank { "server" }

        private fun modelToolName(serverId: String, toolName: String): String {
            val serverPart = serverGroupPart(serverId)
            val normalized = toolName
                .replace(Regex("[^A-Za-z0-9_-]"), "_")
                .trim('_')
                .take(30)
                .ifBlank { "tool" }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$serverId\u0000$toolName".toByteArray())
                .take(4)
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
            return "mcp_${serverPart}_${normalized}_$digest"
        }

        /** 直出上限：超过即切目录模式（Provider 工具数组硬上限之下留余量）。 */
        const val DIRECT_TOOL_LIMIT = 64

        /** 快照安全上界：目录模式下仍能全部检索到，4096 足够覆盖现实配置。 */
        const val MAX_SNAPSHOT_TOOLS = 4_096

        /** 并发发现的总预算：超时后本轮降级为「没有新发现」，已有缓存照常可用。 */
        private const val LOAD_TIMEOUT_MS = 15_000L

        /** SWR 后台刷新作用域：SupervisorJob 保证一台失败不牵连其它。 */
        private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** 正在后台刷新的 server id（单飞标记）。 */
        private val refreshing: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** MCP 动态组 id 前缀：`mcp:<serverId>`。与 `AgentToolGroups.MCP_GROUP_PREFIX` 保持一致。 */
        const val MCP_GROUP_PREFIX = "mcp:"

        /** 组摘要里最多列出的工具名数，超出以「等 N 个工具」收尾。 */
        const val MCP_SUMMARY_TOOL_LIMIT = 6
    }
}

internal class McpToolExecutor(
    private val snapshot: McpRunSnapshot,
) : AgentModelClient.ToolExecutor, AutoCloseable {
    private val lifecycleLock = Any()
    private val clients = mutableMapOf<String, McpHttpClient>()
    private var closed = false

    override fun execute(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        // 目录模式的元工具在快照里没有对应 McpRunTool，必须先分流。
        if (snapshot.usesCatalogMode) {
            when (toolCall.name) {
                McpCatalogTools.SEARCH_TOOL -> return executeCatalogSearch(toolCall.argumentsJson)
                McpCatalogTools.CALL_TOOL -> return executeCatalogCall(toolCall.argumentsJson)
            }
        }
        val tool = snapshot.resolve(toolCall.name) ?: return failure(
            code = "UNKNOWN_MCP_TOOL",
            message = "MCP 工具未在本次运行中启用",
            nextStep = "先确认工具名是否在本轮目录中（目录模式先检索），不要猜名字或改用其它服务器的相近工具冒充",
        )
        val arguments = runCatching { JSONObject(toolCall.argumentsJson.ifBlank { "{}" }) }
            .getOrElse {
                return failure(
                    "INVALID_ARGUMENT",
                    "MCP 工具参数不是 JSON object",
                    nextStep = "把参数改成 JSON object 后再调用",
                )
            }
        return invokeTool(tool, arguments)
    }

    private fun invokeTool(
        tool: McpRunTool,
        arguments: JSONObject,
    ): AgentModelClient.ToolResult {
        val startedAtNanos = System.nanoTime()
        return runCatching {
            val client = synchronized(lifecycleLock) {
                if (closed) return failure("MCP_EXECUTOR_CLOSED", "MCP 工具执行器已关闭", nextStep = "本轮内不要重试，等待下一轮运行再调用")
                clients[tool.server.id] ?: McpHttpClient(
                    server = tool.server,
                    bearerToken = tool.bearerToken,
                    customHeaders = McpServerRepository.customHeaders(tool.server.id),
                    onUnauthorizedRefresh = { rejected ->
                        McpOAuthManager.refreshOnUnauthorized(tool.server, rejected)
                    },
                ).also { clients[tool.server.id] = it }
            }
            adaptResult(tool, client.callTool(tool.definition, arguments))
        }.getOrElse { throwable ->
            // 失败分类与本地工具对齐：code + retryable + next_step（见 classifyMcpFailure）。
            // 「暂时忙/超时/超限」必须与「工具真的坏了」分开报，否则模型会判定该服务器
            // 不可用而改用别的服务器的相近工具，用户看到的就是「引用 A 检索 B」；
            // 超时更是结果未知，盲重试可能把已执行的副作用再做一遍。
            val info = classifyMcpFailure(throwable)
            // 不能吞异常，但异常原文必须净化后才回模型：底层 HTTP/JSON-RPC 摘要已净化，
            // 通用 IOException 仍可能带 URL 查询串里的令牌等，一律再过脱敏 + 截断。
            val reason = redactMcpSecrets(
                throwable.message?.takeIf { it.isNotBlank() } ?: throwable.javaClass.simpleName,
            ).take(300)
            // 日志带工具名/服务器/错误码/耗时；参数只记键名不记值，绝不记令牌。
            val elapsedMs = (System.nanoTime() - startedAtNanos) / 1_000_000L
            val argumentKeys = arguments.keys().asSequence().take(16).joinToString(",")
            EtaTrace.log(
                if (info.code == "MCP_BUSY") "mcp.call.busy" else "mcp.call.failed",
                "server=${tool.server.name} tool=${tool.definition.name} model_tool=${tool.modelName} " +
                    "code=${info.code} elapsed_ms=$elapsedMs args_keys=[$argumentKeys] reason=${reason.take(200)}",
            )
            failure(
                code = info.code,
                message = "MCP 工具调用失败（${tool.server.name} / ${tool.definition.name}）：$reason",
                retryable = info.retryable,
                nextStep = info.nextStep,
                retryAfterMs = info.retryAfterMs,
            )
        }
    }

    fun contains(toolName: String): Boolean =
        snapshot.resolve(toolName) != null ||
            (snapshot.usesCatalogMode && McpCatalogTools.isMetaTool(toolName))

    private fun executeCatalogSearch(argumentsJson: String): AgentModelClient.ToolResult {
        if (synchronized(lifecycleLock) { closed }) {
            return failure(
                "MCP_EXECUTOR_CLOSED",
                "MCP 工具执行器已关闭",
                nextStep = "本轮内不要重试，等待下一轮运行再调用",
            )
        }
        val args = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }
            .getOrElse {
                return failure(
                    "INVALID_ARGUMENT",
                    "搜索参数不是 JSON object",
                    nextStep = "把参数改成 JSON object 后再检索",
                )
            }
        return AgentModelClient.ToolResult(content = McpCatalogTools.search(snapshot, args).toString())
    }

    private fun executeCatalogCall(argumentsJson: String): AgentModelClient.ToolResult {
        val args = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }
            .getOrElse {
                return failure(
                    "INVALID_ARGUMENT",
                    "调用参数不是 JSON object",
                    nextStep = "把参数改成 JSON object 后再调用",
                )
            }
        val targetName = args.optString("tool").trim()
        if (targetName.isEmpty()) {
            return failure(
                code = "INVALID_ARGUMENT",
                message = "缺少必填参数 tool，请先通过 ${McpCatalogTools.SEARCH_TOOL} 查询",
                nextStep = "先用 ${McpCatalogTools.SEARCH_TOOL} 检索拿到工具全名，再带 tool 参数调用",
            )
        }
        val serverFilter = args.optString("server").trim().takeIf(String::isNotEmpty)
        val toolArguments = when (val raw = args.opt("arguments")) {
            null, JSONObject.NULL -> JSONObject()
            is JSONObject -> raw
            else -> return failure("INVALID_ARGUMENT", "参数 arguments 必须是 JSON object", nextStep = "把 arguments 改成 JSON object 后再调用")
        }
        return when (val resolution = McpCatalogTools.resolveTarget(snapshot, targetName, serverFilter)) {
            is McpCatalogTools.Resolution.Matched -> invokeTool(resolution.tool, toolArguments)
            is McpCatalogTools.Resolution.Ambiguous -> AgentModelClient.ToolResult(
                content = McpCatalogTools.ambiguousPayload(resolution.candidates).toString(),
            )
            McpCatalogTools.Resolution.NotFound -> failure(
                code = "UNKNOWN_MCP_TOOL",
                message = "未找到已启用的 MCP 工具，请先调用 ${McpCatalogTools.SEARCH_TOOL} 确认名称",
                nextStep = "先用 ${McpCatalogTools.SEARCH_TOOL} 检索确认名称与所属服务器，不要猜名字",
            )
        }
    }

    override fun close() {
        val closing = synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            clients.values.toList().also { clients.clear() }
        }
        closing.forEach { runCatching { it.close() } }
    }

    private fun adaptResult(tool: McpRunTool, result: JSONObject): AgentModelClient.ToolResult {
        val resultType = result.optString("resultType")
        if (resultType == "input_required") {
            return failure(
                code = "MCP_INPUT_REQUIRED_UNSUPPORTED",
                message = "当前版本暂不支持 MCP 工具在执行中请求补充输入",
                nextStep = "不要同参数重试；把补充输入直接写进参数，或改用不需要中途补充输入的工具/路径",
            )
        }
        if (tool.server.lastProtocolVersion == McpProtocolMode.LATEST && resultType != "complete") {
            return failure(
                code = "MCP_RESULT_TYPE_UNSUPPORTED",
                message = "MCP 工具返回了不支持的结果类型",
                nextStep = "不要同参数重试；该服务器协议与当前客户端不兼容，提示用户检查服务器版本",
            )
        }
        val content = result.optJSONArray("content") ?: JSONArray()
        val textItems = JSONArray()
        val images = mutableListOf<AgentModelClient.ModelImage>()
        var textBytes = 0
        var imageBytes = 0
        var truncated = false
        var omittedItems = 0
        for (index in 0 until content.length()) {
            val item = content.optJSONObject(index) ?: continue
            when (item.optString("type")) {
                "text" -> {
                    val text = item.optString("text")
                    val remaining = MAX_TEXT_BYTES - textBytes
                    if (remaining > 0) {
                        val bounded = text.takeUtf8Bytes(remaining)
                        textItems.put(bounded)
                        textBytes += bounded.toByteArray().size
                        if (bounded.length < text.length) truncated = true
                    } else if (text.isNotEmpty()) {
                        truncated = true
                    }
                }
                "image" -> {
                    val mimeType = item.optString("mimeType")
                    val data = item.optString("data")
                    if (!mimeType.startsWith("image/") || data.isBlank()) {
                        omittedItems += 1
                        continue
                    }
                    val bytes = runCatching { Base64.decode(data, Base64.DEFAULT).size }.getOrNull()
                    if (bytes == null || bytes <= 0 || imageBytes + bytes > MAX_IMAGE_BYTES) {
                        omittedItems += 1
                        continue
                    }
                    images += AgentModelClient.ModelImage(
                        reference = "data:$mimeType;base64,$data",
                        mimeType = mimeType,
                        bytes = bytes,
                        source = "mcp",
                    )
                    imageBytes += bytes
                }
                "resource" -> {
                    val resource = item.optJSONObject("resource")
                    val resourceText = resource?.optString("text").orEmpty()
                    val remaining = MAX_TEXT_BYTES - textBytes
                    if (resourceText.isNotBlank() && remaining > 0) {
                        val bounded = resourceText.takeUtf8Bytes(remaining)
                        textItems.put(bounded)
                        textBytes += bounded.toByteArray().size
                        if (bounded.length < resourceText.length) truncated = true
                    } else if (resource?.has("blob") == true || resourceText.isNotBlank()) {
                        omittedItems += 1
                    }
                }
                "resource_link" -> {
                    val uri = item.optString("uri")
                    if (uri.isNotBlank()) {
                        val label = item.optString("name").ifBlank { item.optString("title") }
                        val rendered = if (label.isBlank()) uri else "$label: $uri"
                        val remaining = MAX_TEXT_BYTES - textBytes
                        if (remaining > 0) {
                            val bounded = rendered.takeUtf8Bytes(remaining)
                            textItems.put(bounded)
                            textBytes += bounded.toByteArray().size
                            if (bounded.length < rendered.length) truncated = true
                        } else {
                            truncated = true
                        }
                    } else {
                        omittedItems += 1
                    }
                }
                "audio" -> omittedItems += 1
                else -> omittedItems += 1
            }
        }
        val payload = JSONObject()
            .put("ok", !result.optBoolean("isError", false))
            .put("server", tool.server.name)
            .put("tool", tool.definition.name)
            .put("content", textItems)
        result.opt("structuredContent")?.takeUnless { it == JSONObject.NULL }?.let { structured ->
            val encoded = structured.toString()
            val totalBytes = encoded.toByteArray().size
            if (totalBytes <= MAX_STRUCTURED_BYTES) {
                payload.put("structured_content", structured)
            } else {
                // 超限不整段丢：给截断预览 + 总字节，模型能判断要缩小/分页到什么程度。
                truncated = true
                payload.put("structured_content_preview", encoded.takeUtf8Bytes(MAX_STRUCTURED_PREVIEW_BYTES))
                payload.put("structured_content_total_bytes", totalBytes)
                payload.put("structured_content_truncated", true)
            }
        }
        if (truncated) {
            payload.put("truncated", true)
            payload.put(
                "next_step",
                "结果已被截断：缩小查询范围或用分页/limit 参数分段取结果，不要同参数重复调用拿全量",
            )
        }
        if (omittedItems > 0) payload.put("omitted_items", omittedItems)
        if (result.optBoolean("isError", false)) {
            // 工具自报错误也走统一信封四字段：code/message/retryable/next_step。
            payload.put("code", "MCP_TOOL_ERROR")
            payload.put("message", "MCP 工具返回了错误结果（${tool.server.name} / ${tool.definition.name}），详情见 content")
            payload.put("retryable", false)
            payload.put(
                "next_step",
                "按 content 里的错误详情修正参数或处理前置条件后再调用，不要同参数盲重试",
            )
        }
        return AgentModelClient.ToolResult(
            content = payload.toString(),
            images = images,
            sensitive = true,
        )
    }

    /**
     * MCP 错误信封与本地工具统一四字段：code/message/retryable/next_step。
     * retryable 只表示「同参数重试可能成功」；需改参数/先处理前置条件/结果未知的为 false。
     * retryAfterMs 存在时同时给 retry_after（秒，HTTP 口径）与 retry_after_ms。
     */
    private fun failure(
        code: String,
        message: String,
        retryable: Boolean = false,
        nextStep: String? = null,
        retryAfterMs: Long? = null,
    ): AgentModelClient.ToolResult {
        val payload = JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message)
            .put("retryable", retryable)
        nextStep?.let { payload.put("next_step", it) }
        retryAfterMs?.let { ms ->
            payload.put("retry_after_ms", ms)
            payload.put("retry_after", (ms + 999L) / 1_000L)
        }
        return AgentModelClient.ToolResult(content = payload.toString(), sensitive = true)
    }

    private fun String.takeUtf8Bytes(maxBytes: Int): String {
        if (toByteArray().size <= maxBytes) return this
        var low = 0
        var high = length
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (substring(0, middle).toByteArray().size <= maxBytes) low = middle else high = middle - 1
        }
        return substring(0, low)
    }

    private companion object {
        const val MAX_TEXT_BYTES = 64 * 1024
        const val MAX_STRUCTURED_BYTES = 64 * 1024
        const val MAX_STRUCTURED_PREVIEW_BYTES = 16 * 1024
        const val MAX_IMAGE_BYTES = 2 * 1024 * 1024
    }
}

/** MCP 失败分类结果：与本地工具信封同口径（code/retryable/next_step，retryable=同参数重试可能成功）。 */
internal data class McpFailureInfo(
    val code: String,
    val retryable: Boolean,
    val nextStep: String,
    val retryAfterMs: Long? = null,
)

/**
 * 把 MCP 调用异常分类成模型可行动的错误信封字段。
 *
 * 关键区分：
 * - 超时单独编码 MCP_TIMEOUT 且 retryable=false：服务端可能已执行，结果未知勿盲重试；
 * - BUSY/429 是未执行的瞬时状态，retryable=true 并带 retry_after；
 * - 响应超限同参数重试只会再次超限，须分页/缩小；
 * - 连接未建立（Connect/UnknownHost）请求未送达，稍后同参数重试可能成功；
 * - 其余（HTTP 4xx/5xx、JSON-RPC error、未知异常）一律 retryable=false，
 *   先按净化后的 error 摘要改参数/确认状态，避免非幂等副作用重复执行。
 */
internal fun classifyMcpFailure(throwable: Throwable): McpFailureInfo {
    fun chain(): Sequence<Throwable> = generateSequence(throwable) { it.cause }
    return when {
        throwable is McpBusyException -> McpFailureInfo(
            code = "MCP_BUSY",
            retryable = true,
            nextStep = "同一服务器已有请求在途、本次未执行；等 retry_after 后重试同一调用即可，不要改用其它服务器的相近工具",
            retryAfterMs = throwable.retryAfterMs,
        )
        throwable is McpTimeoutException ||
            chain().any {
                it is SocketTimeoutException ||
                    (it is InterruptedIOException && it.message?.contains("timeout", ignoreCase = true) == true)
            } -> McpFailureInfo(
            code = "MCP_TIMEOUT",
            retryable = false,
            nextStep = "请求超时、结果未知勿盲重试：服务端可能已经执行，先用只读查询确认是否已生效，" +
                "确认未生效后再决定是否重试；有副作用的调用尤其不要直接重发",
        )
        throwable is McpResponseTooLargeException -> McpFailureInfo(
            code = "MCP_RESPONSE_TOO_LARGE",
            retryable = false,
            nextStep = "响应超过大小上限、工具可能已执行：缩小查询范围或用分页/limit 参数分段取结果，不要同参数重试",
        )
        throwable is McpHttpStatusException && throwable.code in setOf(401, 403) -> McpFailureInfo(
            code = "MCP_AUTH_FAILED",
            retryable = false,
            nextStep = "访问令牌可能已轮换或授权失效：请提示用户在 MCP 设置里更新该服务器令牌或重新授权，不要同参数重试",
        )
        throwable is McpHttpStatusException && throwable.code == 429 -> McpFailureInfo(
            code = "MCP_CALL_FAILED",
            retryable = true,
            nextStep = "服务端限流、本次未执行；等 retry_after 后同参数重试一次，仍限流就缩小调用频率/范围",
            retryAfterMs = throwable.retryAfterMs ?: 5_000L,
        )
        throwable is McpHttpStatusException -> McpFailureInfo(
            code = "MCP_CALL_FAILED",
            retryable = false,
            nextStep = "按 message 里的 HTTP 状态与 error 摘要修正参数或确认服务端状态后再调用；" +
                "5xx 时工具可能已执行，先确认是否生效，不要同参数盲重试",
        )
        throwable is McpJsonRpcException -> McpFailureInfo(
            code = "MCP_CALL_FAILED",
            retryable = false,
            nextStep = "按 message 里的 JSON-RPC error 摘要修正参数或处理前置条件后再调用，不要同参数盲重试",
        )
        chain().any { it is ConnectException || it is UnknownHostException } -> McpFailureInfo(
            code = "MCP_CALL_FAILED",
            retryable = true,
            nextStep = "连接未建立、请求未送达：确认服务器地址与网络后同参数重试一次；持续失败提示用户检查该 MCP 服务器是否在线",
        )
        else -> McpFailureInfo(
            code = "MCP_CALL_FAILED",
            retryable = false,
            nextStep = "按 message 里的净化错误摘要判断下一步；结果不确定时先确认是否已生效，不要同参数盲重试",
        )
    }
}

internal class RoutingToolExecutor(
    private val local: AgentModelClient.ToolExecutor,
    private val mcp: McpToolExecutor,
) : AgentModelClient.ToolExecutor, AutoCloseable {
    override fun execute(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        // 直连入口也要过逐工具开关：子智能体的 sub 调用直接落到这里，不经过 AgentLoop，
        // 而且 MCP 工具与本地工具同名时同样要能被能力页关掉。
        AgentToolGuard.rejectionOrNull(toolCall.name)?.let { return it }
        return if (mcp.contains(toolCall.name)) mcp.execute(toolCall) else local.execute(toolCall)
    }

    override fun close() {
        runCatching { mcp.close() }
        (local as? AutoCloseable)?.let { runCatching { it.close() } }
    }
}

/** 按 UTF-8 字节上限截断，不切断多字节字符。目录模式的描述截断与执行器共用。 */
internal fun String.takeUtf8Bytes(maxBytes: Int): String {
    if (toByteArray().size <= maxBytes) return this
    var low = 0
    var high = length
    while (low < high) {
        val middle = (low + high + 1) / 2
        if (substring(0, middle).toByteArray().size <= maxBytes) low = middle else high = middle - 1
    }
    return substring(0, low)
}
