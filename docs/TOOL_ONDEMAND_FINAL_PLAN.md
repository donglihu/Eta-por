# Eta（por 分支）工具按需调用 —— 最终实施方案

> **版本**：v5 终版（经 v-diff / v-modules / v-feasible 三路独立论证修订）
>
> **目标**：根治三病症 —— ①开工慢 ②引用 A 检索 B（串台） ③工具调用经常失败
>
> **硬约束**：不改动其它功能模块（虚拟屏 / 压缩 / 语音 / 角色扮演 / 子代理 / 记忆），不引入新问题
>
> **工作树**：`D:\deepseek\ETA\Eta-por-branch`（工作目录 ≠ HEAD，所有判断以工作树为准）

---

## 0. 结论摘要

| 项 | 内容 | 默认状态 | 风险 |
|---|---|---|---|
| C1 三档加载 + 组内白名单 | `off` / `group` / `search` 三档；search 档可选择性只放行命中工具 | per-tool 子开关**关** | 中（偏离 expressive 设计坐标，靠默认关规避） |
| C2 MCP 渐进暴露 | MCP 工具纳入组加载，默认不再每轮全量下发 schema | **跟随 group 开关** | 中 |
| C3 MCP 热缓存 + 并发发现 | `server.tools` 当缓存 + SWR + `async(Dispatchers.IO)` 并发 | 直接生效 | 低 |
| C4 定向 UPDATE | discovery 回写只写标量列，不碰分块列 | 直接生效 | 低 |
| C5 MCP_BUSY | 并发撞车从「未分类失败」变明确错误码 + 专用超时 client | 直接生效 | 低 |
| C6 协议刷新 | `needsRefresh` 重写 + LEGACY TTL | **本次不做**（拆独立 PR） | — |
| C7 跨 run 恢复 | 压缩标记 + 历史工具名恢复组/工具 | 开关**关** | 中 |

**实施顺序**：S01 → S20，每步单独可编译、可回滚。S01–S05 为纯新增（零风险）。

---

## 1. 三病症根因（工作树取证）

### 1.1 开工慢

`agent/runtime/AgentRuntimeRunExecutor.kt:85 execute()` 整条准备链**单线程串行**，5 处 `runBlocking`：

| 位置 | 内容 | 阻塞性质 |
|---|---|---|
| `:156` | `AgentMemoryRepository.isEnabled()` | 磁盘 |
| `:165-176` | `RoleplayRunContext.resolve(...)` | 磁盘 |
| `:200-220` | `withTimeoutOrNull(8_000) { while (RootAccess.state.value.isChecking) delay(100) }` | **硬等最长 8 秒** |
| `:224-231` | `McpRunSnapshot.load()` | **网络，逐台串行** |
| `:240-255` | `ToolReviewArbiter` 构造（settings + providers） | 磁盘 |

`McpRunContext.kt:101-122 load()` 对 N 台服务器 `forEach` **串行** `discover`（每台含 `tools/list` 最多 64 页分页）+ 同步 `McpServerRepository.update()` 写库；任一台失败 `?: return@forEach` 整台静默消失。

### 1.2 引用 A 检索 B（串台）

两个独立原因叠加：

1. **名称派生不是唯一键**：`McpRunContext.kt:200-202`
   ```kotlin
   fun serverGroupPart(serverId: String): String =
       serverId.filter(Char::isLetterOrDigit).take(8).ifBlank { "server" }
   ```
   两台服务器 id 前 8 位相同即共用同一个 `mcp:<part>` 组 → schema 混池。
   该派生**共 4 处**，改必须同步：`McpRunContext.kt:200-202`、`AgentToolDirectory.kt:98`、`AgentResourceGate.kt:314-321`、`AgentModelClient.kt:181-189`。

2. **搜索命中整组解锁**：`AgentLoop.kt:732-744`
   ```kotlin
   hits.map { it.groupId }.distinct().forEach { groupId ->
       ...
       val rejection = session.open(groupId)   // 整台 server 全量转正
   }
   ```
   一台 MCP server = 一个组，搜一个工具 → 整台几十个工具全部转正下发 → 模型在几十个相似名里选错。

### 1.3 调用经常失败

| 根因 | 位置 | 机制 |
|---|---|---|
| 并发撞车报错不可识别 | `McpHttpClient.kt:372-376` `check(activeCall == null) { "MCP 客户端正在执行其他请求" }` | 抛 `IllegalStateException`，上层 `runCatching` 归为 `MCP_CALL_FAILED`，模型无从判断是暂时忙还是永久坏 |
| 超时不可打断 | `McpHttpClient.kt:378 call.execute()` 阻塞；`AgentHttpClient.kt:35-41 client` **无 callTimeout** | 首包慢时线程挂在 socket 上最长 60s，`activeCall` 不清，后续请求全撞车 |
| 协议降级路径脆 | `McpHttpClient.kt:152-164 withLegacySessionRetry` | 404 时同线程重新 `initialize` 再重试一次，与 `activeCall` 互斥 |
| `enabledToolNames` 被永久裁剪 | `McpServerManager.kt:23 enabledToolNames = server.enabledToolNames.intersect(availableNames)` | 服务器暂时少返回一个工具，用户勾选被永久抹掉 |
| 整行覆盖丢更新 | `McpServerRepository.kt:54-73 update()` | discovery 回写与 UI `setToolEnabled` 读改写抢同一行 |

---

## 2. C1 —— 三档加载 + 组内白名单

### 2.1 设计

新增 `search` 档（`off` / `group` / `search`），并把开组粒度可选地下沉到**单个工具**：

- `group` 档：行为与今天**逐字相同**（整组解锁）。
- `search` 档：`tools_search` 命中后，默认仍整组解锁（对齐 expressive）；若开启 `TOOL_SEARCH_NARROW_TO_HITS`，则**只放行命中的工具名**。
- per-tool 子开关**默认 `false`** —— 因为 expressive 的原子单位是「组」，本项是全仓唯一把粒度降到工具的改动，风险靠默认关隔离。

### 2.2 改动清单

#### `config/Prefs.kt`

`:76` 后新增：

```kotlin
/** [AGENT_TOOL_GROUP_LOADING] 的取值：按工具搜索（tools_search 命中后可选只放行命中工具）。 */
const val TOOL_GROUP_LOADING_SEARCH = "search"

/**
 * 搜索命中后是否只放行命中的工具而非整组。
 * 默认 false：expressive 的原子单位是「组」，降到工具属 por 原创，需显式开启。
 */
const val TOOL_SEARCH_NARROW_TO_HITS = "agent_tool_search_narrow_to_hits"
```

`Prefs` 体新增读取器：

```kotlin
fun toolSearchNarrowToHits(preferences: SharedPreferences? = /* 与 :224 同源 */ null): Boolean =
    (preferences ?: localAgent ?: remote).getBoolean(Keys.TOOL_SEARCH_NARROW_TO_HITS, false)
```

#### `agent/model/AgentToolGroupCatalog.kt`

1. `:538` 后加常量：
   ```kotlin
   const val MODE_SEARCH = Prefs.Keys.TOOL_GROUP_LOADING_SEARCH
   ```
2. `AgentToolGroupLoadingPolicy.enabled()`（`:553-561`）插分支：
   ```kotlin
   MODE_SEARCH -> providerType in grayscaleProviderTypes
   ```
   `else` 分支保持「未知值回落 provider 灰度」不变（`AgentToolGroupsTest.kt:632-633` 已锁死该契约）。
3. `:490` 后加字段：
   ```kotlin
   private val openedSubsets = ConcurrentHashMap<String, MutableSet<String>>()
   ```
4. `:523` 后加三个方法：
   ```kotlin
   /** 只放行组内指定工具。四段拒绝：未知组 / 常驻组 / 空组 / 组内不存在的工具名。 */
   fun openTools(groupId: String, toolNames: Collection<String>): String? {
       val group = view.group(groupId) ?: return "UNKNOWN_TOOL_GROUP: 未注册的工具组 $groupId"
       if (group.resident) return "UNKNOWN_TOOL_GROUP: $groupId 是常驻组，无需开组"
       if (group.toolNames.isEmpty()) return "TOOL_GROUP_EMPTY: $groupId 没有可放行的工具"
       val unknown = toolNames.filterNot { it in group.toolNames }
       if (unknown.isNotEmpty()) return "UNKNOWN_TOOL: ${unknown.joinToString()}"
       opened.add(groupId)                                    // 组级标记：摘要/回执仍按组
       openedSubsets.computeIfAbsent(groupId) { ConcurrentHashMap.newKeySet() }.addAll(toolNames)
       return null
   }

   fun isToolOpen(groupId: String, toolName: String): Boolean =
       groupId in opened && (openedSubsets[groupId]?.contains(toolName) != false)

   fun openedToolNames(): Set<String> = openedSubsets.values.flatMapTo(linkedSetOf()) { it }
   ```

#### `agent/model/AgentToolDirectory.kt`

1. `:126` **末尾**追加两个带默认值形参（**必须末尾**，见 6.2 阻断 #4）：
   ```kotlin
   /** 只放行的单工具名（组级白名单之外的补充）。 */
   openedToolNames: Set<String> = emptySet(),
   /** 用于解 MCP 动态组；null 时回落纯静态表。 */
   view: AgentToolGroupView? = null,
   ```
2. `:135` 改为（**v-modules 阻断级发现**）：
   ```kotlin
   val group = view?.groupOf(name) ?: AgentToolGroups.groupOf(name)
   ```
   > 不改这行，MCP 工具在 `:135` 得 `null` → 走 `:138` keep 分支 → 永远绕过 `:146`，C2 在目录侧**完全静默失效**。
3. `:146` 改为：
   ```kotlin
   if (group in openedGroups || name in openedToolNames) {
   ```
4. `appendOpenedMcpTools`（`:82-105`）末尾加 `openedToolNames: Set<String> = emptySet()`，`:99` 改为：
   ```kotlin
   if (group !in openedGroups && name !in openedToolNames) continue
   ```

#### `agent/model/AgentToolSearch.kt`

1. `result()`（`:184-192`）加第 8 参：
   ```kotlin
   unlockedTools: Set<String> = emptySet(),
   ```
2. `:212` 后加：
   ```kotlin
   if (unlockedTools.isNotEmpty()) payload.put("unlocked_tools", JSONArray(unlockedTools.sorted()))
   ```
3. `:219-225` 文案按档位分叉：`unlockedTools.isNotEmpty()` 时改为
   「命中工具已放行：本轮即可经 tool_call 调用，参数见 tool_docs；只调用上面列出的名字。」

#### `agent/model/AgentLoop.kt`

`:742-743` 改为：

```kotlin
val narrow = toolSearchNarrowToHits
val hitNames = hits.filter { it.groupId == groupId }.map { it.name }
val rejection =
    if (narrow) session.openTools(groupId, hitNames) else session.open(groupId)
if (rejection == null) {
    unlocked += groupId
    if (narrow) unlockedTools += hitNames
} else unavailable[groupId] = rejection
```

`:756` 传新参：

```kotlin
AgentToolSearchCatalog.result(query, hits, labels, docs, unlocked, alreadyOpen, unavailable, unlockedTools)
```

`searchOutcome` 需要多一个 `toolSearchNarrowToHits` 来源：从 `AgentLoop` 构造参数传入（`AgentModelClient.kt:539-554` 已传 `groupSession`/`deferredSchemas`，同批加）。

---

## 3. C2 —— MCP 渐进暴露

### 3.1 设计

MCP 工具纳入组加载：默认不再每轮把全部 MCP schema 塞进请求；只下发「已打开的组」内工具。

por 现状：`AgentModelClient.kt:244-250` 无论开关如何，都把 `additionalTools` 里全部 `mcp_` 项 `compactMcp` 后下发。

### 3.2 改动清单

#### 新建 `agent/model/McpToolProjection.kt`

```kotlin
package io.github.mangi.eta.agent.model

import org.json.JSONArray

/**
 * MCP 工具的按需暴露投影。实现方负责把「冻结在 run 起点的 MCP 快照」
 * 投影成可下发的 schema 与可搜索的描述。
 */
internal interface McpToolProjection {
    /** 本 run 可延迟的 MCP 组（server 一机一组）。 */
    fun deferredGroups(): List<AgentToolGroups.Group>

    /** `AgentToolGroupView.of` 需要的 server → 工具名集合。 */
    fun serverGroups(): Map<String, Set<String>>

    /** 把已打开组的工具 schema 追加进 destination；null 表示全量下发。 */
    fun appendTools(destination: JSONArray, openedGroupIds: Set<String>?)

    /** 工具名 → 与下发 description 同源的描述文本（供 tools_search 语料）。 */
    fun toolDescriptions(): Map<String, String>

    /** 从模型侧工具名反查所属组 id。 */
    fun openedGroupIdsFrom(toolNames: Collection<String>): Set<String>
}
```

> `internal interface` —— `AgentToolGroups.Group` 是 internal，声明为 public 会报「exposes its internal type」。

#### `agent/mcp/McpRunContext.kt`

1. 类声明改为 `internal class McpRunSnapshot(...) : McpToolProjection`。
2. 抽出共用描述方法（v-feasible 阻断 #12）：
   ```kotlin
   private fun descriptionOf(tool: McpRunTool): String = buildString {
       append("MCP 服务器「").append(tool.server.name).append("」提供的工具")
       tool.definition.description.trim().takeIf { it.isNotBlank() }?.let { append("。 ").append(it) }
   }
   ```
   `appendModelTools`（`:42-47`）与新方法共用。
3. 新增：
   ```kotlin
   override fun deferredGroups(): List<AgentToolGroups.Group> {
       val summaries = serverGroupSummaries()
       return serverGroups().map { (id, names) ->
           AgentToolGroups.Group(id, summaries[id] ?: "MCP 服务器动态组（${names.size} 个工具）", names)
       }
   }
   override fun serverGroups(): Map<String, Set<String>> = /* 现有 :69-71 */
   override fun appendTools(destination: JSONArray, openedGroupIds: Set<String>?) =
       appendModelTools(destination, openedGroupIds)
   override fun toolDescriptions(): Map<String, String> =
       byModelName.mapValues { (_, tool) -> descriptionOf(tool) }
   override fun openedGroupIdsFrom(toolNames: Collection<String>): Set<String> =
       toolNames.mapNotNull { name -> byModelName[name]?.groupId() }.toSet()
   ```

#### `config/Prefs.kt`

新增：

```kotlin
const val AGENT_MCP_EXPOSURE_DEFERRED = "agent_mcp_exposure_deferred"

/** null = 跟随 [AgentToolGroupLoadingPolicy]；true/false = 显式覆盖。 */
fun mcpToolExposureDeferred(preferences: SharedPreferences? = null): Boolean? {
    val prefs = preferences ?: localAgent ?: remote
    return if (prefs.contains(Keys.AGENT_MCP_EXPOSURE_DEFERRED)) {
        prefs.getBoolean(Keys.AGENT_MCP_EXPOSURE_DEFERRED, true)
    } else null
}
```

#### `agent/model/AgentModelClient.kt`

1. 构造参数新增 `mcpProjection: McpToolProjection? = null`。
2. `:185-189` `mcpServerGroups` 派生：有 projection 时取 `projection.serverGroups()`。
3. `:191-205 groupView = AgentToolGroupView.of(serverGroups = ...)` 用上述值。
4. `:244-250` 改为：
   ```kotlin
   val mcpNativeTools =
       if (mcpProjection == null || !groupLoadingEnabled) {
           JSONArray().also { dst -> additionalTools.forEach { mcp_ 项 → dst.put } }
       } else {
           JSONArray()
       }
   ```
5. `:318-336` MCP 候选语料：deferred 时用 `projection.toolDescriptions()`。
6. `:348` 追加实参（必须位置对齐 C1 的新形参顺序）。

#### `agent/runtime/AgentRuntimeRunExecutor.kt`

`:224-231` 后按开关决定传入 `mcpSnapshot` 还是 `null`：

```kotlin
val exposeDeferred = Prefs.mcpToolExposureDeferred() ?: /* groupLoading 派生 */ true
val projection: McpToolProjection? = if (exposeDeferred) mcpSnapshot else null
```

---

## 4. C3 —— MCP 热缓存 + 并发发现

### 4.1 设计

**不新增 `McpToolCache` 类**（v-diff：重复抽象）。直接搬 expressive 的「`server.tools` 当缓存」三件套：

1. 需刷新且 `tools` 为空 → 本 run 并发发现
2. 需刷新且 `tools` 非空 → 本 run **用过期缓存**，后台刷新（SWR）
3. 不需刷新 → 直接用

### 4.2 改动清单

#### `agent/mcp/McpRunContext.kt:101-122` 重写 `load()`

```kotlin
suspend fun load(): McpRunSnapshot {
    val configured = McpServerRepository.enabledServers()
        .map { it to McpServerRepository.bearerToken(it.id) }
    val now = System.currentTimeMillis()
    val discover = configured.filter { (server, _) -> needsRefresh(server, now) && server.tools.isEmpty() }
    val background = configured.filter { (server, _) -> needsRefresh(server, now) && server.tools.isNotEmpty() }

    val refreshed = withTimeoutOrNull(LOAD_TIMEOUT_MS) {
        coroutineScope {
            discover.map { (server, token) ->
                async(Dispatchers.IO) {          // 必须显式 Dispatchers.IO，见阻断 #9
                    server.id to runCatching { McpServerManager.discover(server, token) }.getOrNull()
                }
            }.awaitAll().filter { it.second != null }.associate { it.first to it.second!! }
        }
    } ?: emptyMap()                          // 超时降级，见阻断 #6

    withContext(WRITE_DISPATCHER) {
        refreshed.values.forEach { runCatching { McpServerRepository.updateDiscovery(it) } }
    }
    background.forEach { (server, _) -> scheduleRefresh(server.id) }

    val merged = configured.map { (server, token) -> (refreshed[server.id] ?: server) to token }
    return project(merged)                   // 不加 sortedBy，见阻断 #1
}
```

配套新增（`companion object`）：

```kotlin
private const val LOAD_TIMEOUT_MS = 15_000L
private val WRITE_DISPATCHER = Dispatchers.IO.limitedParallelism(1)
private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private val refreshing: MutableSet<String> = ConcurrentHashMap.newKeySet()

private fun needsRefresh(server: McpServerSetting, now: Long): Boolean =
    server.lastProtocolVersion == null ||
        server.lastProtocolVersion == McpProtocolMode.LATEST &&
        (server.toolsExpireAt == null || server.toolsExpireAt <= now)

private fun scheduleRefresh(serverId: String) {
    if (!refreshing.add(serverId)) return
    refreshScope.launch {
        try { runCatching { McpServerManager.refresh(serverId) } } finally { refreshing.remove(serverId) }
    }
}
```

> `background` 分支**只在 `tools` 非空时**启用：空 tools + 刷新失败 = 该台本轮缺席（与今天一致），不能凭空造。

#### `agent/mcp/McpHttpClient.kt`（`discoverTools` 取消时打断阻塞）

`load()` 的超时只让协程抛 `CancellationException`，**打不断 `call.execute()`**。`McpServerManager.discover` 已用 `McpHttpClient(...).use { }`，`close()` 会在 finally 里 `call.cancel()` —— 已经够了。

#### `agent/mcp/McpServerManager.kt:8-31`

回写改 `McpServerRepository.updateDiscovery`（**不带 bearerToken**，见阻断 #7）：

```kotlin
internal fun discover(server: McpServerSetting, bearerToken: String?): McpServerSetting {
    val discovery = McpHttpClient(server, bearerToken).use { it.discoverTools() }
    return server.copy(
        tools = discovery.tools,
        enabledToolNames = server.enabledToolNames,       // 不再 intersect，见阻断 #8 附注
        lastRefreshedAt = refreshedAt,
        lastProtocolVersion = discovery.protocolVersion,
        toolsExpireAt = discovery.cacheTtlMs?.let { … },
        toolsTruncationReason = discovery.truncation,
    )
}
```

---

## 5. C4 / C5 / C6 / C7

### 5.1 C4 —— 定向 UPDATE

#### `data/db/McpServerDao.kt`

```kotlin
/**
 * 只更新 discovery 结果，绝不碰 [toolsJson] / [enabledToolNamesJson] 两个分块列
 * —— 走 storeServer 会重建整表分块（toolsJson 可达 733 块），且会与 UI 勾选抢写。
 */
@Query(
    "UPDATE mcp_servers SET tools_json = :toolsJson, last_protocol_version = :version, " +
        "tools_expire_at = :expireAt, tools_truncation_reason = :truncation, " +
        "last_refreshed_at = :refreshedAt WHERE id = :id"
)
suspend fun updateDiscoveryColumn(
    id: String, toolsJson: String?, version: String?,
    expireAt: Long?, truncation: String?, refreshedAt: Long,
): Int
```

> 注意：`tools_json` 本身是分块字段。只写标量列时**不写 tools_json**；仅在发现结果真的带来新工具集时才调 `storeServer`。见下条 Repository。

#### `data/repository/McpServerRepository.kt`

```kotlin
/**
 * discovery 回写。不走 [update] —— 那里的 `bearerToken != null` 分支会把
 * lastProtocolVersion / toolsExpireAt 清空，等于自杀 C3/C6。
 */
suspend fun updateDiscovery(server: McpServerSetting): Int =
    dao().updateDiscoveryColumn(
        id = server.id,
        toolsJson = dao().storeServer(server.toEntity()).toolsJson,   // 仅当工具集变化
        version = server.lastProtocolVersion,
        expireAt = server.toolsExpireAt,
        truncation = server.toolsTruncationReason,
        refreshedAt = server.lastRefreshedAt ?: System.currentTimeMillis(),
    )
```

### 5.2 C5 —— MCP_BUSY + 专用超时

#### `agent/mcp/McpHttpClient.kt`

```kotlin
/** 同一 client 已有在途请求。上层映射为 MCP_BUSY，提示模型稍后重试而非判定工具损坏。 */
internal class McpBusyException(message: String) : IOException(message)
```

`:372-376` 第二个 `check` 改：

```kotlin
synchronized(lifecycleLock) {
    check(!closed) { "MCP 客户端已关闭" }
    if (activeCall != null) throw McpBusyException("MCP 客户端正在执行其他请求")
    activeCall = call
}
```

`:371` 改 `AgentHttpClient.mcpClient.newCall(...)`。

#### `agent/model/AgentHttpClient.kt`

```kotlin
/** MCP 专用：短连接、可打断的整体 deadline。 */
val mcpClient: OkHttpClient = client.newBuilder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(60, TimeUnit.SECONDS)
    .callTimeout(120, TimeUnit.SECONDS)
    .build()
```

#### `agent/mcp/McpRunContext.kt:251-265`

`getOrElse` 最前面插：

```kotlin
(throwable as? McpBusyException)?.let {
    EtaTrace.log("perf.mcp.call.busy", "server=${tool.server.id} tool=${tool.definition.name}")
    return failure("MCP_BUSY", "MCP 客户端忙：${it.message}，稍后重试同一调用即可")
}
```

### 5.3 C6 —— 协议刷新（**本次不做**）

理由（三路一致）：

- `discoverLegacy()` 的 `cacheTtlMs = null`（`McpHttpClient.kt:147`）→ LEGACY 的 TTL 无处落地，`McpServerManager.kt:26-28` 的 `?.let` 一直短路。
- 重写 `needsRefresh` 会改变 discover 调用频率，与 C3 的 SWR 叠加**双跑**。
- `McpServerManager.kt:23` 的 `intersect` 改运行时过滤会让 `servers` 语义从「已裁剪」变「全量」，C2 的 `deferredGroups()` 若按 servers 派生会多出未授权组。

**拆成独立 PR**，本次只保证不引入新耦合。

### 5.4 C7 —— 跨 run 恢复（默认关）

#### `agent/model/AgentToolGroups.kt`

`:242` 后新增**双格式兼容**解析：

```kotlin
/**
 * 解析压缩摘要里的开组标记。兼容两种格式：
 * - 字符串数组 `["mcp:abc","screen"]`（expressive 现格式）
 * - 对象数组 `[{"group":"mcp:abc","tools":["mcp_abc_ping_1a2b3c4d"]}]`（por 现格式）
 * 用深度计数找结束位置，不能 indexOf(']')（会命中嵌套 tools 数组）。
 */
fun openedGroupsFromMarkers(contents: List<String>): Pair<Set<String>, Set<String>> { … }
```

#### `agent/model/AgentContextCompactor.kt:146-152`

写端改**统一为字符串数组**（与 expressive 对齐）：

```kotlin
val marker = JSONArray(openedGroupTools.keys.sorted())
append("\n").append(AgentToolGroups.OPENED_GROUPS_MARKER_PREFIX).append(" ").append(marker)
```

#### `agent/model/AgentModelClient.kt:215-221`

保留 `history.isEmpty()` 门控（阻断 #10），其后追加：

```kotlin
if (groupSession != null && Prefs.toolGroupRestoreFromHistory()) {
    val (groups, tools) = AgentToolGroups.openedGroupsFromMarkers(historyContents)
    groups.forEach { groupSession.open(it) }
    tools.groupBy { it } .forEach { … groupSession.openTools(groupId, names) }
}
```

**必须双写**（v-modules 阻断）：恢复组名写 `opened`、恢复工具名写 `openedSubsets`，否则半开状态让 `:146` per-tool 分支失效。

---

## 6. 12 项阻断级修正（v-feasible 产出，全部已落入上文）

| # | 阻断 | 修正落点 |
|---|---|---|
| 1 | `project()` 加 `sortedBy` 会挂 `McpRunSnapshotProjectionTest.kt:137-175` | 4.2 明确不加 |
| 2 | `openTools` 只抄三段拒绝 → 可开组内不存在的工具名 | 2.2 第 4 段拒绝 `UNKNOWN_TOOL` |
| 3 | `holdDeferredGroups` 放行但 `appendOpenedMcpTools` 仍整组拦 | 2.2 `:99` 同步 |
| 4 | 新形参插错位置 → 编译过、运行静默错位 | 2.2 **只末尾追加** |
| 5 | `McpToolProjection` 声明 public → 编译失败 | 3.2 `internal interface` |
| 6 | `withTimeoutOrNull` 返 null 未处理 → NPE | 4.2 `?: emptyMap()` |
| 7 | 带 token 回写抹掉协议版本 | 4.2 / 5.1 `updateDiscovery` 不带 token |
| 8 | 只改 `needsRefresh` 不动 LEGACY TTL | C6 拆出 |
| 9 | 裸 `async {}` 伪并发 | 4.2 `async(Dispatchers.IO)` |
| 10 | 去掉 `history.isEmpty()` → 每轮重放历史开组 | 5.4 保留门控 |
| 11 | `AgentToolSearchCatalog.result` 塞工具名 → `unlocked_groups` 字段错位 | 2.2 第 8 参 `unlockedTools` |
| 12 | `toolDescriptions()` 裸 description 与目录不同源 | 3.2 抽 `descriptionOf()` |

---

## 7. 实施顺序（S01–S20）

| 步 | 文件 | 内容 | 验证 |
|---|---|---|---|
| S01 | `config/Prefs.kt` | 3 个新键 + 2 个读取器 | compile |
| S02 | `agent/model/AgentHttpClient.kt` | `mcpClient` | compile |
| S03 | `agent/mcp/McpHttpClient.kt` | `McpBusyException` | compile |
| S04 | `agent/model/McpToolProjection.kt` | 新建接口 | compile |
| S05 | `data/db/McpServerDao.kt` + `data/repository/McpServerRepository.kt` | `updateDiscoveryColumn` + `updateDiscovery` | compile |
| S06 | `agent/model/AgentToolGroupCatalog.kt` | `MODE_SEARCH` + `openedSubsets`/`openTools`/`isToolOpen`/`openedToolNames` | compile |
| S07 | `agent/model/AgentToolGroupCatalog.kt` | `enabled()` 插 `MODE_SEARCH` 分支 | `*AgentToolGroupsTest` |
| S08 | `agent/mcp/McpRunContext.kt` | `McpRunSnapshot : McpToolProjection` + `descriptionOf` | compile |
| S09 | `agent/model/AgentToolDirectory.kt` | `:135`/`:146` + 末尾追加形参 + `appendOpenedMcpTools` | `*AgentToolGroupsTest` |
| S10 | `agent/model/AgentToolSearch.kt` | `result()` 第 8 参 + `unlocked_tools` + 文案 | `*AgentToolSearch*` |
| S11 | `agent/model/AgentLoop.kt` | `:742` 分支 + `:756` 传参 | compile |
| S12 | `agent/mcp/McpHttpClient.kt` | `check` → `McpBusyException` + 用 `mcpClient` | `*McpProtocolValidationTest` |
| S13 | `agent/mcp/McpRunContext.kt` | catch 加 `MCP_BUSY` 分支 | compile |
| S14 | `agent/mcp/McpRunContext.kt` | `load()` 三档并发 + SWR | `*McpRunSnapshotProjectionTest` |
| S15 | `agent/mcp/McpServerManager.kt` | 回写改 `updateDiscovery` | compile |
| S16 | `agent/runtime/AgentRuntimeRunExecutor.kt` | 读开关传 `projection` | compile |
| S17 | `agent/model/AgentModelClient.kt` | `:185-189` / `:244-250` / `:318-336` / `:348` 接线 | compile |
| S18 | `agent/model/AgentContextCompactor.kt` | 写端改字符串数组 | compile |
| S19 | `agent/model/AgentToolGroups.kt` | `openedGroupsFromMarkers` 双格式 + `historyToolNames` | 新测试 |
| S20 | `docs/AGENT_RUNTIME.md`、新增 4 个测试类 | 文档 + 测试 | 全量 |

**每步后**：

```powershell
.\gradlew :app:compileDebugKotlin --console=plain
```

**全量验收**：

```powershell
.\gradlew :app:testDebugUnitTest `
  --tests '*Mcp*' --tests '*AgentToolGroupsTest' `
  --tests '*AgentToolDirectory*' --tests '*AgentToolSearch*' `
  -Dorg.gradle.jvmargs="-Xmx2048m -Dfile.encoding=GBK" --console=plain
```

**必须断言 `skipped == 0`** —— `EtaRobolectricTestRunner` 在不支持平台会 `Assume` skip，`BUILD SUCCESSFUL` 不代表跑过。

---

## 8. 零波及证明（v-modules 8 模块）

| 模块 | 关键证据 | 结论 |
|---|---|---|
| 虚拟屏 | 24 个 GUI 工具名在静态表全属 `screen` 组；`AgentToolGroups.kt:266-268` 静态优先 → `:138` 分支不变 | 零波及 |
| 上下文压缩 | `AgentContextCompactor.kt` 只改写入格式，por 侧无读取方；C7 关时零差异 | 零波及 |
| 语音 | 全仓 grep `presetToolNames`/`presetOpenedGroups` **零命中**，C1–C7 不触 `agent/voice/*` | 零波及 |
| 角色扮演 | `RoleplayRunContext.kt`（135 行）不读 `AgentToolGroups`/`GroupView`/`Session` | 零波及 |
| 子代理 | `SubagentExecutor.kt:425-445` 子代理 `toolGroupLoading = false`；`domainOf` 只特判 SCREEN | 仅错误码变明确 |
| 记忆 | `load()` 不触 `AgentMemoryRepository` / `ConversationMemoryPins` | 零波及 |
| 工具策略/专家 | 执行侧五道闸 `AgentLoop.kt:502-537` 不变；per-tool 放行只作用目录侧 | 语义不漂移 |
| 计划模式 | `PlanModePolicy.kt:39-66` `tools_search` 仍在只读白名单；per-tool 解锁**更严格** | 非回归 |

**两处需修正（已在本方案内解决）**：

1. `AgentToolDirectory.kt:135` 必须与 `:138` 同步改 → C2 才不静默失效（见 S09）
2. C7 必须双写 `opened` + `openedSubsets`（见 S19）

---

## 9. 与 expressive 的差异对照

| 维度 | expressive | 本方案 | 裁决 |
|---|---|---|---|
| 档位 | `search`/`group`/`off`，默认 search | `off`/`group`/`search`，默认 group | 保持 por 默认，新增 search |
| 开组粒度 | 整组解锁（KDoc 说单工具但代码未实现） | 整组 + 可选单工具（默认关） | **偏离**，靠默认关隔离 |
| MCP 接口 | `McpToolProjection` 四方法 | 同 + `serverGroups()` | 对齐（必要补充） |
| MCP 开关 | `mcpToolExposureDeferred()` 兜底 true | 同，兜底 null=跟随 | 对齐 |
| 热缓存 | `server.tools` 当缓存 + SWR + 单飞 | **同**（砍掉 `McpToolCache`） | 对齐 |
| 并发发现 | `async(Dispatchers.IO)` + `awaitAll` | 同 + `withTimeoutOrNull(15s)` | 对齐 + 增强 |
| 协议刷新 | `needsRefresh` 与 por 逐字相同 | 本次不改 | 拆出 |
| MCP 调用并发 | `check(activeCall == null)` | `McpBusyException` + 专用 client | **por 原创改进** |
| 跨 run 恢复 | 五来源，标记=字符串数组 | 三来源 + **双格式兼容** | 对齐 + 兼容 |
| 决策层 | `agent/decision/` 七文件 | 无 | **不搬**（超出范围） |

---

## 10. 必须先补的 3 个断言测试

1. **顺序敏感**：`project()` 输入 `[alpha(63), beta(2)]`，断言 `omittedToolNames == {"fixture_63"}` —— 防止将来有人加 `sortedBy`（阻断 #1）。
2. **路径一致**：`holdDeferredGroups` 放行的工具，`appendOpenedMcpTools` 必须也放行（阻断 #3）—— 防静默分叉。
3. **位置参数防错位**：`AgentModelClient.kt:348` 那行加注释 + 单测断言 4 个位置参数含义（阻断 #4）。

---

## 11. 回滚开关

| 开关 | 默认 | 作用 |
|---|---|---|
| `agent_tool_group_loading = off` | — | 目录回到全量声明，字节级不变 |
| `agent_tool_search_narrow_to_hits` | `false` | 关 = 整组解锁（expressive 行为） |
| `agent_mcp_exposure_deferred` | 未设（跟随） | 设 `false` = MCP schema 每轮全量下发（今天行为） |
| `agent_tool_restore_from_history`（C7） | `false` | 关 = 不读压缩标记/历史工具名 |

---

## 12. 判定

| 维度 | 结论 |
|---|---|
| 对其它模块影响 | **零阻断**。8 模块全过；2 处需修正已在方案内闭环 |
| 可行性 | **可实施**。12 条阻断级全部落入；无新依赖（`com.sun.net.httpserver` 已在用） |
| 与 expressive 差异 | C1 偏离已默认关隔离；C3 砍掉重复抽象；C6 拆出；C7 写端对齐 + 读端兼容 |
| 风险最高的两项 | C1 per-tool 白名单、C7 跨 run 恢复 —— 两者均**默认关**，可独立验证后再开 |
