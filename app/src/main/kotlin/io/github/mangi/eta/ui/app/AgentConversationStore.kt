package io.github.mangi.eta.ui.app

import android.content.Context
import androidx.room.withTransaction
import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.agent.model.ConversationTitlePolicy
import io.github.mangi.eta.agent.media.AgentChatImageStore
import io.github.mangi.eta.agent.roleplay.RoleplayBinding
import io.github.mangi.eta.agent.roleplay.RoleplayMessageState
import io.github.mangi.eta.data.db.ConversationCategoryEntity
import io.github.mangi.eta.data.db.ConversationContextCheckpointEntity
import io.github.mangi.eta.data.db.ConversationDao
import io.github.mangi.eta.data.db.ConversationEntity
import io.github.mangi.eta.data.db.ConversationMetadata
import io.github.mangi.eta.data.db.ConversationMessageEntity
import io.github.mangi.eta.data.db.ConversationStateEntity
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.AppLogLevel
import io.github.mangi.eta.core.EtaTrace
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.core.safeStackTrace
import io.github.mangi.eta.ui.model.AGENT_RUN_MODE_NORMAL
import io.github.mangi.eta.ui.model.AGENT_RUN_MODE_PLAN
import io.github.mangi.eta.ui.model.AgentChatHomeUiState
import io.github.mangi.eta.ui.model.AgentChatMessageUi
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.CompactionOutcome
import io.github.mangi.eta.ui.model.ModelRetryInfoUi
import io.github.mangi.eta.ui.model.ThinkingMessageUi
import io.github.mangi.eta.ui.model.SystemNoticeCode
import io.github.mangi.eta.ui.model.SystemNoticeMessageUi
import io.github.mangi.eta.ui.model.TokenUsageUi
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolActivityStatusUi
import io.github.mangi.eta.ui.model.ToolSummaryMessageUi
import io.github.mangi.eta.ui.model.UserMessageUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject

internal object AgentConversationStore {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    data class Snapshot(
        val selectedConversationId: String?,
        val conversationsById: Map<String, AgentChatHomeUiState>,
        val titles: Map<String, String>,
        val updatedAt: Map<String, Long>,
        /** 会话收藏置顶状态（id → pinned）。数据库为唯一真源，仅从加载路径填充。 */
        val pinned: Map<String, Boolean> = emptyMap(),
        /** 用户自建的会话分类；数据库为唯一真源，仅从加载路径填充。 */
        val categories: List<ConversationCategoryEntity> = emptyList(),
        /** 会话归属分类（id → categoryId）；未归属的会话不在表内。 */
        val categoryIds: Map<String, String> = emptyMap(),
        /**
         * 列表下标与 sort_index 不一致，或加载时修复过外部历史的会话。流式占位会留下空洞，
         * 重启后列表被压紧；增量保存按下标截断后缀，这些会话必须先整段重写一次。
         */
        val unalignedConversationIds: Set<String> = emptySet(),
        /**
         * 只有元数据、没把消息与上下文读进内存的会话。
         * 保存路径必须跳过这些会话的 messages / checkpoint，否则内存里的空列表会覆盖库内历史。
         */
        val partiallyLoadedConversationIds: Set<String> = emptySet(),
        /** 会话列表预览（库里最新一条消息的首块，≤256 字符）；占位会话靠它显示摘要。 */
        val previews: Map<String, String> = emptyMap(),
    )

    /** 启动或重载会话快照时的初始选区策略。 */
    sealed interface InitialSelection {
        /** 恢复库中持久化的上次选中会话；无选区记录（如退出前新建了空对话）时保持空白新对话。 */
        data object Persisted : InitialSelection

        /** 直接进入空白新对话，跳过历史会话正文与上下文反序列化。 */
        data object Blank : InitialSelection

        /** 恢复指定会话（用于系统后台回收重建），不存在时回到空白新对话。 */
        data class Specific(val conversationId: String) : InitialSelection
    }

    private val saveMutex = Mutex()

    /** 索引重建语句：只重写索引 B 树，不重建表，也不改写任何业务数据。 */
    private const val SQL_REINDEX = "REINDEX"

    fun load(
        context: Context,
        initialSelection: InitialSelection = InitialSelection.Persisted,
    ): Snapshot =
        runBlocking(Dispatchers.IO) {
            loadSnapshot(context.applicationContext, initialSelection)
        }

    suspend fun save(
        context: Context,
        selectedConversationId: String?,
        conversationsById: Map<String, AgentChatHomeUiState>,
        titles: Map<String, String>,
        updatedAt: Map<String, Long>,
        categoryIds: Map<String, String>? = null,
    ) = AgentConversationPersistence().save(
        context, Snapshot(selectedConversationId, conversationsById, titles, updatedAt), categoryIds,
    )

    /** 收藏置顶写入：直写数据库单列，独立事务，与整段会话保存互不覆盖。 */
    suspend fun setPinned(context: Context, conversationId: String, pinned: Boolean) {
        withContext(Dispatchers.IO) {
            EtaDatabase.get(context.applicationContext).conversationDao()
                .setConversationPinned(conversationId, pinned)
        }
    }

    /** 会话分类归属：直写数据库单列，独立事务，与整段会话保存互不覆盖。 */
    suspend fun setCategory(context: Context, conversationId: String, categoryId: String?) {
        withContext(Dispatchers.IO) {
            EtaDatabase.get(context.applicationContext).conversationDao()
                .setConversationCategory(conversationId, categoryId)
        }
    }

    /** 新建或重命名分类。 */
    suspend fun saveCategory(context: Context, category: ConversationCategoryEntity) {
        withContext(Dispatchers.IO) {
            EtaDatabase.get(context.applicationContext).conversationDao().upsertCategory(category)
        }
    }

    /** 删除分类并解散其下会话归属，会话本身保留。 */
    suspend fun removeCategory(context: Context, categoryId: String) {
        withContext(Dispatchers.IO) {
            val database = EtaDatabase.get(context.applicationContext)
            database.withTransaction {
                val dao = database.conversationDao()
                dao.clearCategoryAssignments(categoryId)
                dao.deleteCategory(categoryId)
            }
        }
    }

    internal suspend fun saveChanges(
        context: Context,
        selectedConversationId: String?,
        current: Map<String, AgentConversationPersistence.Content>,
        previous: Map<String, AgentConversationPersistence.Content>,
        /** 只加载了元数据的会话：这里只写元数据，不碰 messages / checkpoint。 */
        partiallyLoadedConversationIds: Set<String> = emptySet(),
        /**
         * 会话分类归属的权威映射（会话 id → 分类 id）。null 表示本次不参与归属（沿用库内值）。
         *
         * #002：归属必须跟着「会话行落库」一起写。旧实现是新建会话时立刻
         * `UPDATE conversations SET category_id = ? WHERE id = ?`，可那一刻行还没插入，
         * UPDATE 作用在 0 行上，接着持久化又把 null 写进这一列 —— 新会话就掉进未分类。
         */
        categoryIds: Map<String, String>? = null,
    ) {
        val appContext = context.applicationContext
        saveMutex.withLock {
            // 索引 B 树损坏（`database disk image is malformed` / `wrong # of entries in index`）
            // 会让随便一条 UPDATE/INSERT 抛 SQLiteException，表现为「无法保存对话」这种
            // 和真实病因毫不相干的提示。REINDEX 只重建索引不动表数据，是这类故障的
            // 最小修复面，所以先自愈一次再决定是否把异常抛给上层。
            var indexRepaired = false
            while (true) {
                try {
                    saveChangesOnce(
                        appContext = appContext,
                        selectedConversationId = selectedConversationId,
                        current = current,
                        previous = previous,
                        partiallyLoadedConversationIds = partiallyLoadedConversationIds,
                        categoryIds = categoryIds,
                    )
                    return
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    if (indexRepaired || !failure.isDatabaseIndexCorruption()) throw failure
                    indexRepaired = true
                    EtaTrace.log(
                        "persist.heal",
                        "索引一致性异常，重建索引后重试一次：type=${failure.safeLogType()}",
                        AppLogLevel.WARN,
                    )
                    runCatching {
                        EtaDatabase.get(appContext).openHelper.writableDatabase.execSQL(SQL_REINDEX)
                    }.onFailure { healFailure ->
                        EtaTrace.log(
                            "persist.heal",
                            "索引重建失败：type=${healFailure.safeLogType()}",
                            AppLogLevel.WARN,
                        )
                    }
                }
            }
        }
    }

    private suspend fun saveChangesOnce(
        appContext: Context,
        selectedConversationId: String?,
        current: Map<String, AgentConversationPersistence.Content>,
        previous: Map<String, AgentConversationPersistence.Content>,
        partiallyLoadedConversationIds: Set<String>,
        categoryIds: Map<String, String>?,
    ) {
            withContext(Dispatchers.IO) {
                var phase = "read_metadata"
                try {
                    val database = EtaDatabase.get(appContext)
                    val dao = database.conversationDao()
                    database.withTransaction {
                        val stored = dao.conversationMetadataRows().associateBy { it.id }
                        phase = "delete_conversations"
                        // 未加载的会话靠占位状态留在 current 里；真正被删掉的才会从 current 消失。
                        (stored.keys - current.keys - partiallyLoadedConversationIds)
                            .forEach { dao.deleteConversation(it) }
                        for ((id, state) in current) {
                            val old = previous[id].takeIf { id in stored }
                            val isPlaceholder = id in partiallyLoadedConversationIds
                            if (old == null || !state.sameMetadata(old)) {
                                phase = "encode_metadata"
                                val row = ConversationEntity(
                                    id = id, title = state.title,
                                    thinkingEnabled = state.reasoningEffort.enablesReasoning,
                                    reasoningEffort = state.reasoningEffort.wireValue,
                                    appliedRuntimeRunIdsJson = json.encodeToString(state.appliedRuntimeRunIds),
                                    // 旧二态列由 runMode 回填：schema 39 之后 plan_mode 只是冗余镜像，
                                    // 不再从 state.planMode 读，避免派生值与持久化值两份各自漂移。
                                    planMode = state.runMode == AGENT_RUN_MODE_PLAN,
                                    planStepsJson = state.planStepsJson,
                                    runMode = state.runMode,
                                    goalText = state.goalText,
                                    goalStepsJson = state.goalStepsJson,
                                    goalCriteriaJson = state.goalCriteriaJson,
                                    roleplayJson = state.roleplay?.let { json.encodeToString(it) }.orEmpty(),
                                    revisionsJson = if (state.roleplay == null) "" else json.encodeToString(state.roleplayMessages),
                                    lastModelUsageJson = state.lastModelUsage?.let { json.encodeToString(it) }.orEmpty(),
                                    createdAt = stored[id]?.createdAt ?: state.updatedAt.takeIf { it != 0L } ?: System.currentTimeMillis(),
                                    updatedAt = state.updatedAt.takeIf { it != 0L } ?: System.currentTimeMillis(),
                                    modelId = state.modelId,
                                    pinned = stored[id]?.pinned ?: false,
                                    categoryId = if (categoryIds != null) categoryIds[id] else stored[id]?.categoryId,
                                    // 分叉归属只在创建时由 setConversationBranch 写入，普通保存必须沿用库内值，
                                    // 否则一次标题/历史变更就会把「从哪条消息分出」清空。
                                    parentConversationId = stored[id]?.parentConversationId,
                                    parentMessageId = stored[id]?.parentMessageId,
                                    // 新会话（stored 里还没有）默认自己就是一棵树的根，与迁移回填口径一致。
                                    branchRootId = stored[id]?.branchRootId ?: id,
                                )
                                phase = "write_metadata"
                                dao.insertConversations(listOf(row))
                            }
                            // 占位会话的消息与上下文不在内存里，写回等于清空库内历史（#006）。
                            if (isPlaceholder) continue
                            if (old == null || state.history != old.history || state.journal != old.journal) {
                                val missing = dao.contextCheckpointRow(id) == null
                                val needHistory = missing || old == null || state.history != old.history
                                val needJournal = missing || old == null || state.journal != old.journal
                                // 病灶 5：encodeConversationCheckpoint 只是 encodeTranscriptForStorage 的纯委托。
                                // history 与 journal 内容完全相等且都要重编码时只编一次，避免同时多持一份完整 JSON。
                                // 用 == 做 List 结构相等判断：内容不同必须各自编码，不能无条件复用。
                                val sharedCheckpoint = if (needHistory && needJournal && state.history == state.journal) {
                                    phase = "encode_checkpoint"
                                    AgentConversationCodec.encodeConversationCheckpoint(state.history)
                                } else null
                                val history = if (sharedCheckpoint != null) {
                                    sharedCheckpoint
                                } else if (needHistory) {
                                    phase = "encode_history"
                                    AgentConversationCodec.encodeConversationCheckpoint(state.history)
                                } else null
                                val journal = if (sharedCheckpoint != null) {
                                    sharedCheckpoint
                                } else if (needJournal) {
                                    phase = "encode_journal"
                                    AgentConversationCodec.encodeTranscriptForStorage(state.journal)
                                } else null
                                phase = "write_checkpoint"
                                dao.updateContextCheckpoint(id, history, journal)
                            }
                            val oldMessages = old?.messages.orEmpty()
                            var prefix = 0
                            while (prefix < minOf(oldMessages.size, state.messages.size)) {
                                val before = oldMessages[prefix]
                                val after = state.messages[prefix]
                                if (before != after && before.toEntityOrNull(id, prefix, appContext) != after.toEntityOrNull(id, prefix, appContext)) break
                                prefix++
                            }
                            if (old == null || prefix != oldMessages.size || prefix != state.messages.size) {
                                phase = "delete_message_suffix"
                                dao.deleteMessagesFrom(id, prefix)
                                for (index in prefix until state.messages.size) {
                                    phase = "encode_message"
                                    val row = state.messages[index].toEntityOrNull(id, index, appContext, materializeImages = true) ?: continue
                                    phase = "write_message"
                                    dao.insertMessages(listOf(row))
                                }
                            }
                        }
                        phase = "write_selection"
                        // selectedConversationId == null 代表用户主动停在未落盘的新建空对话：
                        // 清空 conversation_state 而非回写最近历史会话，既能记住空对话，
                        // 也不会让「上次对话」模式在下次冷启动时跳回历史。
                        val selected = selectedConversationId?.takeIf { it in current }
                        if (selected == null) dao.deleteState()
                        else dao.insertState(ConversationStateEntity(selectedConversationId = selected))
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    AndroidAgentLogger.error(
                        "Agent conversation persistence failed: phase=$phase type=${failure.safeLogType()}\n${failure.safeStackTrace()}",
                    )
                    // logcat 是环形缓冲区，用户回头报「无法保存对话」时现场早已被冲掉；
                    // 同一句话必须落到按天日志文件里，否则这条失败等于不可追溯。
                    EtaTrace.log(
                        "persist.fail",
                        "phase=$phase type=${failure.safeLogType()}",
                        AppLogLevel.ERROR,
                    )
                    throw failure
                }
            }
    }

    private fun Throwable.isDatabaseIndexCorruption(): Boolean {
        var current: Throwable? = this
        while (current != null) {
            val name = current.javaClass.name
            val message = current.message.orEmpty().lowercase()
            val sqliteLike = name.startsWith("android.database") || name.startsWith("androidx.sqlite")
            if (sqliteLike && (message.contains("malformed") || message.contains("corrupt"))) return true
            current = current.cause
        }
        return false
    }

    /**
     * 启动快照：只把**选中会话**的消息与上下文读进内存，其余会话留占位状态。
     *
     * #006：旧实现把 46 个会话的 19963 条消息与全部 checkpoint 一次性还原（实测 96M 字符，
     * 常驻堆 192MB 并持续爬升），进程跑 40 分钟后任意一次大分配就 OOM。
     * 占位会话在用户切过去时由 [loadConversation] 按需补齐。
     */
    private suspend fun loadSnapshot(
        context: Context,
        initialSelection: InitialSelection,
    ): Snapshot {
        val dao = EtaDatabase.get(context).conversationDao()
        val conversations = dao.conversations()
        if (conversations.isEmpty()) {
            return Snapshot(
                selectedConversationId = null,
                conversationsById = emptyMap(),
                titles = emptyMap(),
                updatedAt = emptyMap(),
            )
        }

        val knownIds = conversations.mapTo(mutableSetOf()) { it.id }
        val selected = when (initialSelection) {
            // 进新对话时不读任何历史正文；缺选区记录也停在新对话，不再兜底到最近会话，
            // 否则「退出前新建的空对话」会被历史会话盖掉。
            InitialSelection.Blank -> null
            InitialSelection.Persisted -> dao.state()?.selectedConversationId?.takeIf { it in knownIds }
            is InitialSelection.Specific -> initialSelection.conversationId.takeIf { it in knownIds }
        }
        // 空洞会话（流式占位留下的 sort_index 不连续）必须整段读：保存时才会整段重写修好。
        // 与初始选区无关，仍然照读——它们是量少且必须修复的会话。
        val misalignedIds = runCatching { dao.misalignedConversationIds() }.getOrDefault(emptyList()).toSet()
        val fullyLoadedIds = if (selected == null) misalignedIds else misalignedIds + selected

        val states = linkedMapOf<String, AgentChatHomeUiState>()
        val titles = mutableMapOf<String, String>()
        val updatedAt = mutableMapOf<String, Long>()
        val pinned = mutableMapOf<String, Boolean>()
        val categoryIds = mutableMapOf<String, String>()
        val unaligned = mutableSetOf<String>()
        val partiallyLoaded = mutableSetOf<String>()
        // 占位会话没有 messages，会话列表的预览改取库里最新一条消息的首块（≤256 字符）。
        val previews = dao.conversationIndex()
            .mapNotNull { row ->
                row.messagePreview?.takeIf(String::isNotBlank)?.let { preview -> row.id to preview }
            }
            .toMap()

        conversations.forEach { conversation ->
            if (conversation.id in fullyLoadedIds) {
                states[conversation.id] = buildLoadedState(context, dao, conversation, unaligned)
            } else {
                states[conversation.id] = buildPlaceholderState(conversation)
                partiallyLoaded += conversation.id
            }
            titles[conversation.id] = conversation.title.takeUnless { it == LEGACY_UNNAMED_TITLE }.orEmpty()
            updatedAt[conversation.id] = conversation.updatedAt
            if (conversation.pinned) pinned[conversation.id] = true
            conversation.categoryId?.let { cid -> categoryIds[conversation.id] = cid }
        }

        repairInjectedTitles(dao, conversations, titles)

        return Snapshot(
            selectedConversationId = selected,
            conversationsById = states,
            titles = titles,
            updatedAt = updatedAt,
            pinned = pinned,
            categories = dao.categories(),
            categoryIds = categoryIds,
            unalignedConversationIds = unaligned,
            partiallyLoadedConversationIds = partiallyLoaded,
            previews = previews,
        )
    }

    /**
     * 旧库脏标题自愈：把历史里已经落成 `<skill_command id="pua"` 这类注入块残片的标题重算一次。
     *
     * 为什么必须做：本轮只修好了「新消息怎么命名」，而真机上脏标题已经写进 `conversations.title`，
     * 列表每次启动都从库里读回来，不修就永远显示那串标签。这里按首条用户消息重算并回写，
     * 只改标题、不动 `updated_at`，避免修一次标题就让整个会话列表顺序乱掉。
     *
     * 重算不出内容（比如首条消息只有技能块、没有任务描述）时保留原样，宁可留着旧标题也不写空。
     */
    private suspend fun repairInjectedTitles(
        dao: ConversationDao,
        conversations: List<ConversationMetadata>,
        titles: MutableMap<String, String>,
    ) {
        val dirty = conversations.filter { conversation ->
            ConversationTitlePolicy.looksLikeInjectedTitle(
                conversation.title.takeUnless { it == LEGACY_UNNAMED_TITLE }.orEmpty(),
            )
        }
        if (dirty.isEmpty()) return
        val repaired = runCatching {
            val rows = dao.firstUserMessages(dirty.map { it.id })
            val contents = rows.associate { row ->
                row.conversationId to dao.restoreText(
                    "conversation_messages", row.id, "content", row.content,
                )
            }
            dirty.mapNotNull { conversation ->
                val content = contents[conversation.id] ?: return@mapNotNull null
                val title = ConversationTitlePolicy.fromMessage(content)
                title.takeIf(String::isNotBlank)?.let { conversation.id to it }
            }
        }.getOrElse { failure ->
            AndroidAgentLogger.warn(
                "Conversation title repair skipped: type=${failure.safeLogType()}",
            )
            emptyList()
        }
        if (repaired.isEmpty()) return
        runCatching {
            // 逐条回写：标题自愈不是关键路径，单条失败不影响其它会话，也不需要显式事务。
            repaired.forEach { (id, title) ->
                dao.updateConversationTitleOnly(id, title)
                titles[id] = title
            }
        }.onFailure { failure ->
            // 回写失败不能影响启动：内存里已经改好，下次启动再试一次即可。
            AndroidAgentLogger.warn(
                "Conversation title repair write failed: type=${failure.safeLogType()}",
            )
        }
    }

    /** 把一个会话的消息与上下文完整读进内存；口径与原启动加载完全一致。 */
    suspend fun loadConversation(context: Context, conversationId: String): AgentChatHomeUiState? =
        withContext(Dispatchers.IO) {
            val dao = EtaDatabase.get(context.applicationContext).conversationDao()
            val conversation = dao.conversation(conversationId) ?: return@withContext null
            buildLoadedState(context.applicationContext, dao, conversation, mutableSetOf())
        }

    private suspend fun buildLoadedState(
        appContext: Context,
        dao: ConversationDao,
        conversation: ConversationMetadata,
        unaligned: MutableSet<String>,
    ): AgentChatHomeUiState {
        val messages = buildList {
            var offset = 0
            while (true) {
                val page = dao.messagesPage(conversation.id, MESSAGE_LOAD_PAGE_SIZE, offset)
                addAll(page)
                if (page.size < MESSAGE_LOAD_PAGE_SIZE) break
                offset += page.size
            }
        }
        val restored = restoreMessagesWithImageMigration(appContext, dao, conversation.id, messages)
        if (restored.size != messages.size || messages.withIndex().any { (index, row) -> row.sortIndex != index }) {
            unaligned += conversation.id
        }
        val checkpoint = dao.contextCheckpoint(conversation.id)
        return AgentChatHomeUiState(
            roleplay = conversation.roleplayJson.takeIf(String::isNotBlank)?.let { json.decodeFromString<RoleplayBinding>(it) },
            roleplayMessages = conversation.revisionsJson.takeIf(String::isNotBlank)?.let {
                json.decodeFromString<RoleplayMessageState>(it)
            } ?: RoleplayMessageState(),
            journal = AgentConversationCodec.decodeTranscript(checkpoint?.journalJson),
            lastModelUsage = conversation.lastModelUsageJson.takeIf(String::isNotBlank)?.let {
                runCatching { json.decodeFromString<TokenUsageUi>(it) }.getOrNull()
            },
            messages = restored,
            history = AgentConversationCodec.decodeTranscript(checkpoint?.historyJson)
                .ifEmpty {
                    restored.toLegacyHistory()
                },
            appliedRuntimeRunIds = conversation.appliedRuntimeRunIdsJson.toStringList(),
            input = "",
            isStreaming = false,
            thinkingEnabled = conversation.reasoningEffortValue.enablesReasoning,
            reasoningEffort = conversation.reasoningEffortValue,
            modelId = conversation.modelId,
            planSteps = io.github.mangi.eta.ui.model.PlanStepsCodec.decode(conversation.planStepsJson),
            runMode = conversation.normalizedRunMode,
            goalText = conversation.goalText,
            goalSteps = io.github.mangi.eta.ui.model.PlanStepsCodec.decode(conversation.goalStepsJson),
            goalCriteria = io.github.mangi.eta.ui.model.PlanStepsCodec.decode(conversation.goalCriteriaJson),
        ).let { original ->
            ExternalConversationHistory.repair(conversation.id, original).also { repaired ->
                if (repaired.history != original.history || repaired.journal != original.journal) unaligned += conversation.id
            }
        }.let(RoleplayConversationReducer::decorate)
    }

    /**
     * 还原消息并顺带做图片落盘迁移（11-22 OOM 修复）。
     *
     * 旧库里 `images_json` 是 base64 data URL，还原进内存就是几十 MB 的常驻字符串。
     * 这里选「按需读取时落盘一次再转路径」：还原时把 data URL 写成文件、
     * 当场回写数据库（storeText 会清掉旧分块），内存里只留路径。
     * 单条迁移失败不影响其它消息，失败的那条保留原 data URL（行为同旧版）。
     */
    private suspend fun restoreMessagesWithImageMigration(
        appContext: Context,
        dao: ConversationDao,
        conversationId: String,
        messages: List<ConversationMessageEntity>,
    ): List<AgentChatMessageUi> {
        val migratedJsonById = mutableMapOf<String, String>()
        val restored = messages.mapNotNull { entity ->
            if (entity.type != TYPE_USER) return@mapNotNull entity.toMessageOrNull()
            val references = entity.imagesJson.toStringList()
            if (references.isEmpty() || references.all(AgentChatImageStore::isPathReference)) {
                return@mapNotNull entity.toMessageOrNull()
            }
            val migrated = AgentChatImageStore.persistImages(appContext, references)
            if (migrated == references) return@mapNotNull entity.toMessageOrNull()
            migratedJsonById[entity.id] = migrated.toJsonArrayString()
            UserMessageUi(
                id = entity.id,
                content = entity.content,
                images = migrated,
                isEdited = entity.isEdited,
                createdAt = entity.createdAt,
            )
        }
        if (migratedJsonById.isEmpty()) return restored
        runCatching {
            migratedJsonById.forEach { (messageId, imagesJson) ->
                dao.setMessageImages(messageId, dao.storeText("conversation_messages", messageId, "images", imagesJson))
            }
        }.onFailure { failure ->
            // 回写失败只影响「下次加载再迁一次」，内存里已经是路径，不阻断会话加载。
            AndroidAgentLogger.error(
                "Conversation image migration write failed: conversation=$conversationId " +
                    "count=${migratedJsonById.size} type=${failure.safeLogType()}",
                failure,
            )
        }
        return restored
    }

    /** 未加载会话的占位状态：只有元数据，messages / journal / history 为空，列表摘要靠 previews。 */
    private fun buildPlaceholderState(conversation: ConversationMetadata) = AgentChatHomeUiState(
        roleplay = conversation.roleplayJson.takeIf(String::isNotBlank)?.let { json.decodeFromString<RoleplayBinding>(it) },
        roleplayMessages = conversation.revisionsJson.takeIf(String::isNotBlank)?.let {
            json.decodeFromString<RoleplayMessageState>(it)
        } ?: RoleplayMessageState(),
        journal = emptyList(),
        lastModelUsage = conversation.lastModelUsageJson.takeIf(String::isNotBlank)?.let {
            runCatching { json.decodeFromString<TokenUsageUi>(it) }.getOrNull()
        },
        messages = emptyList(),
        history = emptyList(),
        appliedRuntimeRunIds = conversation.appliedRuntimeRunIdsJson.toStringList(),
        input = "",
        isStreaming = false,
        thinkingEnabled = conversation.reasoningEffortValue.enablesReasoning,
        reasoningEffort = conversation.reasoningEffortValue,
        modelId = conversation.modelId,
        planSteps = io.github.mangi.eta.ui.model.PlanStepsCodec.decode(conversation.planStepsJson),
        runMode = conversation.normalizedRunMode,
        goalText = conversation.goalText,
        goalSteps = io.github.mangi.eta.ui.model.PlanStepsCodec.decode(conversation.goalStepsJson),
            goalCriteria = io.github.mangi.eta.ui.model.PlanStepsCodec.decode(conversation.goalCriteriaJson),
    )


    /**
     * 旧库归一：schema 39 之前只存二态 `plan_mode`，`run_mode` 是迁移时补的默认 0。
     * 若老会话是计划态（plan_mode=1 而 run_mode=0），直接拿 run_mode 会把状态丢掉，
     * 用户看到的就是「本来就开着计划，升级后变普通，还点不回计划」。这里反向补一次。
     */
    private fun normalizeRunMode(runMode: Int, planMode: Boolean): Int = when {
        // 目标模式已删除：旧会话 run_mode=2（及其它越界值）归一为普通，旧 goal_* 数据忽略不删。
        runMode == AGENT_RUN_MODE_PLAN -> AGENT_RUN_MODE_PLAN
        runMode == AGENT_RUN_MODE_NORMAL && planMode -> AGENT_RUN_MODE_PLAN
        else -> AGENT_RUN_MODE_NORMAL
    }

    private val ConversationEntity.normalizedRunMode: Int
        get() = normalizeRunMode(runMode, planMode)

    private val ConversationMetadata.normalizedRunMode: Int
        get() = normalizeRunMode(runMode, planMode)

    private val ConversationMetadata.reasoningEffortValue: ReasoningEffort
        get() = ReasoningEffort.fromWireValue(reasoningEffort) ?: ReasoningEffort.DEFAULT

    private fun AgentChatMessageUi.toEntityOrNull(
        conversationId: String,
        sortIndex: Int,
        appContext: Context? = null,
        /** 对比用：只在真正写库时落盘图片，前后对比不产生文件 I/O。 */
        materializeImages: Boolean = false,
    ): ConversationMessageEntity? =
        when (this) {
            is UserMessageUi -> ConversationMessageEntity(
                id = id,
                conversationId = conversationId,
                sortIndex = sortIndex,
                type = TYPE_USER,
                content = content,
                imagesJson = when {
                    !materializeImages || appContext == null -> images.toJsonArrayString()
                    else -> AgentChatImageStore.persistImages(appContext, images).toJsonArrayString()
                },
                isEdited = isEdited,
                createdAt = createdAt,
            )

            is AgentMessageUi -> {
                if (content.isBlank() && isStreaming) {
                    null
                } else {
                    ConversationMessageEntity(
                        id = id,
                        conversationId = conversationId,
                        sortIndex = sortIndex,
                        type = TYPE_ASSISTANT,
                        content = content,
                        renderMarkdown = renderMarkdown,
                        contextTokens = usage?.contextTokens,
                        inputTokens = usage?.inputTokens,
                        outputTokens = usage?.outputTokens,
                        reasoningTokens = usage?.reasoningTokens,
                        cachedTokens = usage?.cachedTokens,
                        cacheWriteTokens = usage?.cacheWriteTokens,
                        requestDurationMs = usage?.requestDurationMs,
                        systemPromptTokens = usage?.systemPromptTokens,
                        toolDefinitionTokens = usage?.toolDefinitionTokens,
                        conversationTokens = usage?.conversationTokens,
                        firstTokenMs = usage?.firstTokenMs,
                        toolDurationMs = usage?.toolDurationMs,
                        requestCount = usage?.requestCount,
                        createdAt = createdAt,
                    )
                }
            }

            is SystemNoticeMessageUi -> ConversationMessageEntity(
                id = id,
                conversationId = conversationId,
                sortIndex = sortIndex,
                type = TYPE_SYSTEM_NOTICE,
                content = code.wireValue,
                // 系统通知复用空闲的 argumentsSummary 列持久化压缩摘要、覆盖轮数与显式终态，无需数据库迁移。
                argumentsSummary = when (code) {
                    SystemNoticeCode.ContextCompaction ->
                        encodeCompactionPayload(summaryText, coveredUserTurns, compactionOutcome)
                    SystemNoticeCode.ModelRetry -> encodeRetryPayload(retryInfo)
                    else -> null
                },
                resultSummary = detail,
                contextTokens = contextTokens ?: tokensBefore ?: if (code == SystemNoticeCode.ContextCompaction) null else usage?.contextTokens,
                inputTokens = usage?.inputTokens,
                outputTokens = usage?.outputTokens,
                reasoningTokens = usage?.reasoningTokens,
                cachedTokens = usage?.cachedTokens,
                cacheWriteTokens = usage?.cacheWriteTokens,
                compactionArchiveId = archiveId.takeIf { it.isNotBlank() },
                renderMarkdown = false,
            )

            is ThinkingMessageUi -> ConversationMessageEntity(
                id = id,
                conversationId = conversationId,
                sortIndex = sortIndex,
                type = TYPE_THINKING,
                content = content,
                elapsedSeconds = elapsedSeconds,
            )

            is ToolActivityMessageUi -> ConversationMessageEntity(
                id = id,
                conversationId = conversationId,
                sortIndex = sortIndex,
                type = TYPE_TOOL,
                content = command.orEmpty(),
                toolName = toolName,
                toolStatus = status.name,
                argumentsSummary = argumentsSummary,
                resultSummary = resultSummary,
                imageCount = imageCount,
                // 只持久化运行中的起点：它是「切会话不归零」的唯一跨状态来源。
                toolStartedAt = startedAtMillis,
            )

            is ToolSummaryMessageUi -> ConversationMessageEntity(
                id = id,
                conversationId = conversationId,
                sortIndex = sortIndex,
                type = TYPE_TOOL_SUMMARY,
                content = "",
                toolsJson = tools.toJsonArrayString(),
            )

            else -> null
        }

    private fun ConversationMessageEntity.toMessageOrNull(): AgentChatMessageUi? =
        when (type) {
            TYPE_USER -> UserMessageUi(
                id = id,
                content = content,
                images = imagesJson.toStringList(),
                isEdited = isEdited,
                createdAt = createdAt,
            )

            TYPE_ASSISTANT -> AgentMessageUi(
                id = id,
                content = content,
                isStreaming = false,
                renderMarkdown = renderMarkdown ?: true,
                usage = TokenUsageUi(
                    contextTokens = contextTokens,
                    inputTokens = inputTokens,
                    outputTokens = outputTokens,
                    reasoningTokens = reasoningTokens,
                    cachedTokens = cachedTokens,
                    cacheWriteTokens = cacheWriteTokens,
                    requestDurationMs = requestDurationMs,
                    systemPromptTokens = systemPromptTokens,
                    toolDefinitionTokens = toolDefinitionTokens,
                    conversationTokens = conversationTokens,
                    firstTokenMs = firstTokenMs,
                    toolDurationMs = toolDurationMs,
                    requestCount = requestCount,
                ).takeUnless { it.isEmpty },
                createdAt = createdAt,
            )

            TYPE_SYSTEM_NOTICE -> SystemNoticeCode.fromWireValue(content)?.let { code ->
                val noticeUsage = TokenUsageUi(
                    inputTokens = inputTokens,
                    outputTokens = outputTokens,
                    reasoningTokens = reasoningTokens,
                    cachedTokens = cachedTokens,
                    cacheWriteTokens = cacheWriteTokens,
                    requestKind = if (code == SystemNoticeCode.ContextCompaction) {
                        io.github.mangi.eta.agent.runtime.AgentTokenUsage.REQUEST_KIND_COMPACTION
                    } else null,
                ).takeUnless { it.isEmpty }
                val storedBefore = if (code == SystemNoticeCode.ContextCompaction && noticeUsage != null) {
                    contextTokens
                } else null
                val retryInfo = if (code == SystemNoticeCode.ModelRetry) {
                    decodeRetryPayload(argumentsSummary)
                } else {
                    null
                }
                val payload = if (code == SystemNoticeCode.ContextCompaction) {
                    decodeCompactionPayload(argumentsSummary)
                } else {
                    CompactionPayload.Empty
                }
                SystemNoticeMessageUi(
                    id = id,
                    code = code,
                    detail = resultSummary,
                    contextTokens = if (storedBefore != null) null else contextTokens,
                    usage = noticeUsage,
                    archiveId = compactionArchiveId.orEmpty(),
                    tokensBefore = storedBefore,
                    summaryText = payload.summaryText,
                    coveredUserTurns = payload.coveredUserTurns,
                    retryInfo = retryInfo,
                    compactionOutcome = payload.outcome,
                )
            }

            TYPE_THINKING -> ThinkingMessageUi(
                id = id,
                content = content,
                isStreaming = false,
                elapsedSeconds = elapsedSeconds,
                collapsed = true,
            )

            TYPE_TOOL -> ToolActivityMessageUi(
                id = id,
                toolName = toolName.orEmpty(),
                status = toolStatus.orEmpty().toToolStatus(),
                argumentsSummary = argumentsSummary.orEmpty(),
                command = content.takeIf(String::isNotBlank),
                resultSummary = resultSummary,
                imageCount = imageCount,
                startedAtMillis = toolStartedAt,
            )

            TYPE_TOOL_SUMMARY -> ToolSummaryMessageUi(
                id = id,
                tools = toolsJson.toStringList(),
            )

            else -> null
        }

    private fun String.toToolStatus(): ToolActivityStatusUi =
        runCatching { ToolActivityStatusUi.valueOf(this) }.getOrNull()
            ?.let { status ->
                if (status == ToolActivityStatusUi.Running) ToolActivityStatusUi.Unknown else status
            }
            ?: ToolActivityStatusUi.Unknown

    private fun List<String>.toJsonArrayString(): String =
        JSONArray().also { array ->
            forEach { array.put(it) }
        }.toString()

    private fun String.toStringList(): List<String> =
        runCatching {
            val array = JSONArray(this)
            buildList {
                for (index in 0 until array.length()) {
                    array.optString(index).takeIf { it.isNotBlank() }?.let(::add)
                }
            }
        }.getOrDefault(emptyList())

    /**
     * 无 checkpoint 的旧会话兜底历史：从迁移后的消息（图片为路径引用）生成，
     * 不再碰原始 entity —— 否则旧库 base64 会经这条链再进一次堆（11-22 OOM 修复）。
     */
    private fun List<AgentChatMessageUi>.toLegacyHistory(): List<AgentModelClient.ConversationMessage> =
        mapNotNull { message ->
            when (message) {
                is UserMessageUi -> AgentModelClient.ConversationMessage(
                    role = "user",
                    content = message.content,
                )
                is AgentMessageUi -> message.content
                    .takeIf { it.isNotBlank() }
                    ?.let { content ->
                        AgentModelClient.ConversationMessage(
                            role = "assistant",
                            content = content,
                        )
                    }
                else -> null
            }
        }

    /**
     * 分支归属落库：会话行已经写完（persist 落地）之后调用。
     * 树根取父会话的 `branch_root_id`，父会话若是老数据（null）就退回父会话自身 id。
     */
    suspend fun attachBranch(
        context: Context,
        childConversationId: String,
        parentConversationId: String,
        parentMessageId: String,
    ): String = withContext(Dispatchers.IO) {
        val dao = EtaDatabase.get(context.applicationContext).conversationDao()
        val root = dao.branchRootOf(parentConversationId)?.takeIf(String::isNotBlank) ?: parentConversationId
        dao.setConversationBranch(childConversationId, parentConversationId, parentMessageId, root)
        root
    }

    private data class CompactionPayload(
        val summaryText: String? = null,
        val coveredUserTurns: Int? = null,
        val outcome: CompactionOutcome? = null,
    ) {
        companion object {
            val Empty = CompactionPayload()
        }
    }

    private fun encodeCompactionPayload(
        summaryText: String?,
        coveredUserTurns: Int?,
        outcome: CompactionOutcome?,
    ): String? {
        val cleaned = summaryText?.trim().orEmpty()
        val turns = coveredUserTurns?.takeIf { it > 0 }
        if (cleaned.isEmpty() && turns == null && outcome == null) return null
        return JSONObject().apply {
            put("schema", COMPACTION_PAYLOAD_SCHEMA_V1)
            if (cleaned.isNotEmpty()) put("summary", cleaned)
            if (turns != null) put("covered_turns", turns)
            if (outcome != null) put("outcome", outcome.wireValue)
        }.toString()
    }

    private fun decodeCompactionPayload(raw: String?): CompactionPayload {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return CompactionPayload.Empty
        if (text.startsWith("{") && text.contains("\"$COMPACTION_PAYLOAD_SCHEMA_V1\"")) {
            val parsed = runCatching { JSONObject(text) }.getOrNull()
            if (parsed != null && parsed.optString("schema") == COMPACTION_PAYLOAD_SCHEMA_V1) {
                val summary = parsed.optString("summary").takeIf(String::isNotBlank)
                val turns = parsed.optInt("covered_turns", 0).takeIf { it > 0 }
                val outcome = CompactionOutcome.fromWireValue(
                    parsed.optString("outcome").takeIf(String::isNotBlank),
                )
                return CompactionPayload(summaryText = summary, coveredUserTurns = turns, outcome = outcome)
            }
        }
        return CompactionPayload(summaryText = text)
    }

    private const val COMPACTION_PAYLOAD_SCHEMA_V1 = "eta_compaction_v1"

    private fun encodeRetryPayload(info: ModelRetryInfoUi?): String? {
        info ?: return null
        if (info.attempt <= 0 && info.maxAttempts <= 0) return null
        return JSONObject().apply {
            put("schema", MODEL_RETRY_PAYLOAD_SCHEMA_V1)
            put("attempt", info.attempt)
            put("max_attempts", info.maxAttempts)
            put("delay_ms", info.delayMs)
            if (info.reasonCode.isNotBlank()) put("reason_code", info.reasonCode)
            put("recovered", info.recovered)
        }.toString()
    }

    private fun decodeRetryPayload(raw: String?): ModelRetryInfoUi? {
        val text = raw?.trim().orEmpty()
        if (!text.startsWith("{") || !text.contains("\"$MODEL_RETRY_PAYLOAD_SCHEMA_V1\"")) return null
        val parsed = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (parsed.optString("schema") != MODEL_RETRY_PAYLOAD_SCHEMA_V1) return null
        val attempt = parsed.optInt("attempt", 0).takeIf { it > 0 } ?: return null
        val maxAttempts = parsed.optInt("max_attempts", 0).coerceAtLeast(0)
        val delayMs = parsed.optInt("delay_ms", 0).coerceAtLeast(0)
        val reasonCode = parsed.optString("reason_code").orEmpty()
        val recovered = parsed.optBoolean("recovered", false)
        return ModelRetryInfoUi(
            attempt = attempt,
            maxAttempts = maxAttempts,
            delayMs = delayMs,
            reasonCode = reasonCode,
            recovered = recovered,
        )
    }

    private const val MODEL_RETRY_PAYLOAD_SCHEMA_V1 = "eta_model_retry_v1"
    private const val TYPE_USER = "user"
    private const val TYPE_ASSISTANT = "assistant"
    private const val TYPE_SYSTEM_NOTICE = "system_notice"
    private const val TYPE_THINKING = "thinking"
    private const val TYPE_TOOL = "tool"
    private const val TYPE_TOOL_SUMMARY = "tool_summary"
    private const val MESSAGE_LOAD_PAGE_SIZE = 128
    private const val LEGACY_UNNAMED_TITLE = "新对话"
}
