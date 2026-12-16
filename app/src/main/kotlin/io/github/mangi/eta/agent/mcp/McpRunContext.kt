package io.github.mangi.eta.agent.mcp

import android.util.Base64
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.agent.model.AgentToolGroups
import io.github.mangi.eta.agent.model.McpToolProjection
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.repository.McpServerRepository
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
) : McpToolProjection {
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

    /** 截断上报的一行正文：任一 server 有被丢弃的工具时返回说明，否则 null。 */
    fun truncationNotice(): String? =
        omittedToolsByServer.entries.takeIf { it.isNotEmpty() }?.joinToString("；") { (serverId, count) ->
            "服务器 $serverId 有 $count 个工具超出单 run 上限未加载"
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
            val configured = McpServerRepository.enabledServers()
                // OAuth 与 Bearer 统一走管理器：OAuth 侧负责过期/401 单飞刷新与撤销。
                .map { it to McpOAuthManager.resolveAccessToken(it) }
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
            // withTimeoutOrNull，超时只是「取消子协程」，实际仍要等到 callTimeout（120s），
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
            return project(merged)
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

        /** 只从已选目录做投影：与发现/联网分开，便于锁定注册上限及执行边界。 */
        fun project(servers: List<Pair<McpServerSetting, String?>>): McpRunSnapshot {
            val projected = mutableListOf<McpRunTool>()
            val omittedToolsByServer = linkedMapOf<String, Int>()
            val omittedToolNames = linkedMapOf<String, String>()
            // 按服务器公平分配注册额度，而不是「按顺序吃满」。
            //
            // 早前是纯顺序贪心：排在第一的服务器（本地是「清风」，60 个工具）直接吃掉
            // 全部 64 个名额，后面 autojs 之类的服务器一个工具都没注册。模型想调 autojs
            // 时目录里根本没有它的工具，只能改用清风的同名/相近工具 —— 用户看到的就是
            // 「引用 autojs MCP，中途却变成清风 MCP」。
            //
            // 现在先给每台有工具的服务器保底 floorShare 个名额，再按原顺序填剩余额度；
            // 保底不足以覆盖时至少保证每台 1 个，仍超限的部分照旧计入 omitted 上报。
            val serversWithTools = servers.filter { (server, _) -> server.activeTools.isNotEmpty() }
            val floorShare = if (serversWithTools.isEmpty()) {
                0
            } else {
                (DIRECT_TOOL_LIMIT / serversWithTools.size).coerceAtLeast(1)
            }
            val takenByServer = linkedMapOf<String, Int>()
            // 第一轮：每台服务器拿保底份额。
            // 必须有硬上限：服务器数 ≥ 65 时 floorShare 被 coerceAtLeast(1) 拉成 1，
            // 无上限会让 projected 直接超过 MAX_SNAPSHOT_TOOLS，且超额部分静默不上报。
            serversWithTools.forEach { (server, bearerToken) ->
                var taken = 0
                var skipped = 0
                server.activeTools.forEach { tool ->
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
            servers.forEach { (server, bearerToken) ->
                val already = takenByServer[server.id] ?: 0
                var omitted = 0
                server.activeTools.drop(already).forEach toolLoop@ { tool ->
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
            return McpRunSnapshot(projected, omittedToolsByServer, omittedToolNames)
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
        )
        val arguments = runCatching { JSONObject(toolCall.argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return failure("INVALID_ARGUMENT", "MCP 工具参数不是 JSON object") }
        return invokeTool(tool, arguments)
    }

    private fun invokeTool(
        tool: McpRunTool,
        arguments: JSONObject,
    ): AgentModelClient.ToolResult {
        return runCatching {
            val client = synchronized(lifecycleLock) {
                if (closed) return failure("MCP_EXECUTOR_CLOSED", "MCP 工具执行器已关闭")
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
            // 先判「暂时忙」：这是可重试的瞬时状态，必须与「工具真的坏了」分开报。
            // 归到 MCP_CALL_FAILED 时模型会判定该服务器不可用而改用别的服务器的相近工具，
            // 用户看到的就是「引用 A 检索 B」。
            (throwable as? McpBusyException)?.let { busy ->
                EtaTrace.log(
                    "perf.mcp.call.busy",
                    "server=${tool.server.id} tool=${tool.definition.name}",
                )
                return failure(
                    code = "MCP_BUSY",
                    message = "MCP 客户端忙：${busy.message}；稍后重试同一调用即可，不要改用其它服务器的相近工具。",
                )
            }
            // 不能吞异常：底层 McpHttpStatusException/McpJsonRpcException 已带净化后的
            // 状态码与原因，透传才能让模型与用户下一步有法可依（此前只报「调用失败」）。
            val reason = throwable.message?.takeIf { it.isNotBlank() } ?: throwable.javaClass.simpleName
            val unauthorized = (throwable as? McpHttpStatusException)?.code == 401
            EtaTrace.log(
                "perf.mcp.call.failed",
                "server=${tool.server.name} tool=${tool.modelName} reason=${reason.take(200)}",
            )
            failure(
                code = if (unauthorized) "MCP_AUTH_FAILED" else "MCP_CALL_FAILED",
                message = "MCP 工具调用失败（${tool.server.name} / ${tool.definition.name}）：$reason" +
                    if (unauthorized) "；访问令牌可能已轮换，请在 MCP 设置里更新该服务器令牌或重新配对" else "",
            )
        }
    }

    fun contains(toolName: String): Boolean =
        snapshot.resolve(toolName) != null ||
            (snapshot.usesCatalogMode && McpCatalogTools.isMetaTool(toolName))

    private fun executeCatalogSearch(argumentsJson: String): AgentModelClient.ToolResult {
        if (synchronized(lifecycleLock) { closed }) {
            return failure("MCP_EXECUTOR_CLOSED", "MCP 工具执行器已关闭")
        }
        val args = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return failure("INVALID_ARGUMENT", "搜索参数不是 JSON object") }
        return AgentModelClient.ToolResult(content = McpCatalogTools.search(snapshot, args).toString())
    }

    private fun executeCatalogCall(argumentsJson: String): AgentModelClient.ToolResult {
        val args = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return failure("INVALID_ARGUMENT", "调用参数不是 JSON object") }
        val targetName = args.optString("tool").trim()
        if (targetName.isEmpty()) {
            return failure(
                code = "INVALID_ARGUMENT",
                message = "缺少必填参数 tool，请先通过 ${McpCatalogTools.SEARCH_TOOL} 查询",
            )
        }
        val serverFilter = args.optString("server").trim().takeIf(String::isNotEmpty)
        val toolArguments = when (val raw = args.opt("arguments")) {
            null, JSONObject.NULL -> JSONObject()
            is JSONObject -> raw
            else -> return failure("INVALID_ARGUMENT", "参数 arguments 必须是 JSON object")
        }
        return when (val resolution = McpCatalogTools.resolveTarget(snapshot, targetName, serverFilter)) {
            is McpCatalogTools.Resolution.Matched -> invokeTool(resolution.tool, toolArguments)
            is McpCatalogTools.Resolution.Ambiguous -> AgentModelClient.ToolResult(
                content = McpCatalogTools.ambiguousPayload(resolution.candidates).toString(),
            )
            McpCatalogTools.Resolution.NotFound -> failure(
                code = "UNKNOWN_MCP_TOOL",
                message = "未找到已启用的 MCP 工具，请先调用 ${McpCatalogTools.SEARCH_TOOL} 确认名称",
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
            )
        }
        if (tool.server.lastProtocolVersion == McpProtocolMode.LATEST && resultType != "complete") {
            return failure(
                code = "MCP_RESULT_TYPE_UNSUPPORTED",
                message = "MCP 工具返回了不支持的结果类型",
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
            if (encoded.toByteArray().size <= MAX_STRUCTURED_BYTES) {
                payload.put("structured_content", structured)
            } else {
                truncated = true
            }
        }
        if (truncated) payload.put("truncated", true)
        if (omittedItems > 0) payload.put("omitted_items", omittedItems)
        if (result.optBoolean("isError", false)) payload.put("code", "MCP_TOOL_ERROR")
        return AgentModelClient.ToolResult(
            content = payload.toString(),
            images = images,
            sensitive = true,
        )
    }

    private fun failure(code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .toString(),
            sensitive = true,
        )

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
        const val MAX_IMAGE_BYTES = 2 * 1024 * 1024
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
