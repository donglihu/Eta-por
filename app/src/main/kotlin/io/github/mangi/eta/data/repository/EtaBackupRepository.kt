package io.github.mangi.eta.data.repository

import android.content.Context
import androidx.room.withTransaction
import io.github.mangi.eta.data.db.ConversationCategoryEntity
import io.github.mangi.eta.data.db.ConversationContextCheckpointEntity
import io.github.mangi.eta.data.db.ConversationEntity
import io.github.mangi.eta.data.db.ConversationMessageEntity
import io.github.mangi.eta.data.db.ConversationStateEntity
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.McpServerEntity
import io.github.mangi.eta.data.db.ProviderEntity
import io.github.mangi.eta.data.db.ProviderModelEntity
import io.github.mangi.eta.data.db.ProviderWithModelsSeed
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.core.safeStackTrace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import java.io.InputStream
import java.io.OutputStream

/** Eta 用户数据备份；旧备份没有角色字段时保留设备上的角色库。 */
@Serializable
internal data class EtaBackupDocument(
    val format: String = FORMAT,
    val schemaVersion: Int = SCHEMA_VERSION,
    val exportedAt: Long,
    val providers: List<EtaBackupProvider> = emptyList(),
    val catalogRevision: Int = 0,
    val selectedProviderId: String? = null,
    val selectedModelId: String? = null,
    val conversations: List<ConversationEntity> = emptyList(),
    val messages: List<ConversationMessageEntity> = emptyList(),
    val contextCheckpoints: List<ConversationContextCheckpointEntity> = emptyList(),
    /** #002：分类表与会话归属一起备份，避免恢复后会话指向不存在的分类而显示未分类。 */
    val conversationCategories: List<ConversationCategoryEntity> = emptyList(),
    val conversationState: ConversationStateEntity? = null,
    val memoryMd: String = "",
    val roleplay: CharacterBackupData? = null,
    /**
     * MCP 服务器配置（schema 5 起）。
     *
     * 以前逻辑备份只含会话/消息/Provider，`mcp_servers` 与凭据完全不在 JSON 里，
     * 导入一份旧备份后 MCP 列表看起来就是被清空。这里把表行与密文凭据一起带上。
     *
     * 可空是为了区分「备份里没有 MCP 字段」（旧备份）与「备份里就是 0 条 MCP」：
     * null 时导入保留设备现有 MCP，不清空。
     */
    val mcpServers: List<McpServerEntity>? = null,
    val mcpSecrets: Map<String, String>? = null,
    /**
     * Provider 凭据密文快照（schema 6 起），与 [mcpSecrets] 同口径：
     * providers 行里的 api_key / custom_headers_json 已清空，明文不落备份文件，
     * 凭据只带 Keystore 密文，同设备还原可解密、换设备按未配置处理。
     * 可空区分旧备份（凭据还在行内明文列，导入时迁移）与新备份。
     */
    val providerSecrets: Map<String, String>? = null,
) {
    companion object {
        const val FORMAT = "eta-backup"
        // 旧版会把未知原生 Provider 当作 OpenAI-compatible，必须通过备份版本阻止错误恢复。
        // 5：新增 mcpServers / mcpSecrets。
        // 6：Provider 凭据改带 providerSecrets 密文快照，行内明文列清空；
        //    旧版 App 读到 6 会拒绝导入，而不是静默丢 key。
        const val SCHEMA_VERSION = 6
    }
}

@Serializable
internal data class EtaBackupProvider(
    val provider: ProviderEntity,
    val models: List<ProviderModelEntity> = emptyList(),
)

internal data class EtaBackupSummary(
    val providerCount: Int,
    val modelCount: Int,
    val conversationCount: Int,
    val messageCount: Int,
    val memoryBytes: Int,
    val characterCount: Int = 0,
    val mcpServerCount: Int = 0,
    /**
     * 导入的包是旧明文备份且行内带明文凭据（schema < 6 的常态）。
     * 界面据此在导入后提示用户清理/轮换旧包里的 Key；新包恒为 false。
     */
    val legacyPlaintextSecrets: Boolean = false,
)

/**
 * 导出时凭据的处置（H5）。
 *
 * 明文 Key 不再有任何导出路径：要么完全不带（换设备导入后重填），
 * 要么只带 Keystore 密文快照（且包本身应再走外层加密或落应用私有目录）。
 */
internal enum class BackupSecretInclusion {
    /** 不带任何凭据：providerSecrets / mcpSecrets 写空，行内列清空。手动导出默认。 */
    EXCLUDE,

    /** 带 Keystore 密文快照：同机还原可解密。自动备份与加密导出用。 */
    ENCRYPTED_SNAPSHOT,
}

internal class EtaBackupException(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)

internal object EtaBackupRepository {
    private const val EXPORT_PAGE_SIZE = 64

    suspend fun export(
        context: Context,
        output: OutputStream,
        secrets: BackupSecretInclusion = BackupSecretInclusion.ENCRYPTED_SNAPSHOT,
    ): EtaBackupSummary = withContext(Dispatchers.IO) {
        var phase = "prepare_export"
        try {
            val appContext = context.applicationContext
            CharacterRepository.initialize(appContext)
            val database = EtaDatabase.get(appContext)
            val settings = SettingsDataStore.settings()
            val catalogRevision = SettingsDataStore.officialModelCatalogRevision()
            // 先全量读一次 Provider，把可能还留在旧明文列的凭据迁移进加密存储，
            // 否则导出剥列后这部分 key 会丢。
            ProviderRepository.allProviders()
            // 凭据快照读的是 SharedPreferences，放事务外取，缩短 DB 事务持锁时间。
            // EXCLUDE 时写空快照而不是省略字段：导入侧据此明确清掉同 id 的现存凭据，
            // 不让「不含密钥的备份」还原后旧 Key 从加密存储里复活。
            val includeSecrets = secrets == BackupSecretInclusion.ENCRYPTED_SNAPSHOT
            val mcpSecrets = if (includeSecrets) {
                McpSecretStore(appContext).snapshotEncrypted()
            } else {
                emptyMap()
            }
            val providerSecrets = if (includeSecrets) {
                ProviderSecretStore(appContext).snapshotEncrypted()
            } else {
                emptyMap()
            }
            EtaBackupJsonStreams.export(appContext, output, onPhase = { phase = it }) { writer ->
                database.withTransaction {
                    val dao = database.conversationDao()
                    val providers = database.providerDao().providers().map {
                        EtaBackupProvider(
                            it.provider.withoutPlaintextSecrets(),
                            it.models.map { model -> model.withoutPlaintextSecrets() },
                        )
                    }
                    val memory = AgentMemoryRepository.snapshot().content
                    writer.value("format", String.serializer(), EtaBackupDocument.FORMAT)
                    writer.value("schemaVersion", Int.serializer(), EtaBackupDocument.SCHEMA_VERSION)
                    writer.value("exportedAt", Long.serializer(), System.currentTimeMillis())
                    writer.value("providers", ListSerializer(EtaBackupProvider.serializer()), providers)
                    writer.value("catalogRevision", Int.serializer(), catalogRevision)
                    writer.value("selectedProviderId", String.serializer().nullable, settings.selectedProviderId)
                    writer.value("selectedModelId", String.serializer().nullable, settings.selectedModelId)
                    writer.value("conversationState", ConversationStateEntity.serializer().nullable, dao.state())
                    writer.value("memoryMd", String.serializer(), memory)
                    // MCP：表行含完整 tools_json（导出时从分块还原），凭据只带 Keystore 密文快照。
                    val mcpServers = database.mcpServerDao().servers()
                    writer.value("mcpServers", ListSerializer(McpServerEntity.serializer()), mcpServers)
                    writer.value(
                        "mcpSecrets",
                        MapSerializer(String.serializer(), String.serializer()),
                        mcpSecrets,
                    )
                    writer.value(
                        "providerSecrets",
                        MapSerializer(String.serializer(), String.serializer()),
                        providerSecrets,
                    )
                    // #002：分类数量很小，直接放 header，不进记录流。
                    writer.value(
                        "conversationCategories",
                        ListSerializer(ConversationCategoryEntity.serializer()),
                        dao.categories(),
                    )
                    val boundAvatars = linkedMapOf<String, String?>()
                    var conversationCount = 0
                    var messageCount = 0
                    phase = "export_conversations"
                    writer.beginArray(EtaBackupJsonStreams.CONVERSATIONS)
                    exportRows({ dao.conversationEntityRowsPage(EXPORT_PAGE_SIZE, it) }) { raw ->
                        val row = dao.restoreConversation(raw)
                        writer.record(ConversationEntity.serializer(), row)
                        CharacterBackupTransfer.avatarReference(row)?.let { (id, avatar) ->
                            if (id !in boundAvatars) boundAvatars[id] = avatar
                        }
                        conversationCount++
                    }
                    writer.endArray()
                    phase = "export_messages"
                    writer.beginArray(EtaBackupJsonStreams.MESSAGES)
                    exportRows({ dao.allMessageRowsPage(EXPORT_PAGE_SIZE, it) }) { raw ->
                        writer.record(ConversationMessageEntity.serializer(), dao.restoreMessage(raw))
                        messageCount++
                    }
                    writer.endArray()
                    phase = "export_checkpoints"
                    writer.beginArray(EtaBackupJsonStreams.CHECKPOINTS)
                    exportRows({ dao.contextCheckpointRowsPage(EXPORT_PAGE_SIZE, it) }) { raw ->
                        writer.record(ConversationContextCheckpointEntity.serializer(), dao.restoreCheckpoint(raw))
                    }
                    writer.endArray()
                    phase = "export_roleplay"
                    val roleplay = CharacterBackupTransfer.snapshot(appContext, boundAvatars)
                    writer.value("roleplay", CharacterBackupData.serializer().nullable, roleplay)
                    EtaBackupSummary(providers.size, providers.sumOf { it.models.size }, conversationCount,
                        messageCount, memory.toByteArray(Charsets.UTF_8).size, roleplay.characters.size,
                        mcpServers.size)
                }
            }
        } catch (failure: Throwable) {
            logFailure("export", phase, failure)
            throw failure
        }
    }

    suspend fun import(
        context: Context,
        input: InputStream,
        onCommitted: () -> Unit = {},
        forgetCredentials: (String) -> Unit = ProviderCredentialRepository::forget,
    ): EtaBackupSummary = withContext(Dispatchers.IO) {
        var phase = "stage_import"
        try {
            val appContext = context.applicationContext
            // 加密包先解密再进原有导入链；旧明文包原样兼容，是否带明文凭据
            // 在校验后记进 summary，界面导入后提示清理/轮换。stage 会把流读完，
            // GCM tag 在提交任何数据之前就已校验。
            var plaintextInput = false
            val plainInput = EtaBackupCrypto.maybeDecrypt(input) { plaintextInput = true }
            EtaBackupJsonStreams.stage(appContext, plainInput) { phase = it }.use { staged ->
                phase = "validate_import"
                val summary = EtaBackupValidation.validate(staged)
                val document = staged.header
                val database = EtaDatabase.get(appContext)
                val previousMemory = AgentMemoryRepository.snapshot().content
                val previousRoleMemories = document.roleplay?.assets.orEmpty().associate {
                    it.characterId to CharacterMemoryRepository.snapshot(appContext, it.characterId).content
                }
                phase = "restore_assets"
                val avatarPaths = document.roleplay?.let { CharacterBackupTransfer.restoreAssets(appContext, it) }.orEmpty()
                val cancellation = currentCoroutineContext()
                val oauthProviders = document.providers.map { it.provider }
                    .filter { ProviderAuthModes.isOAuth(it.authMode) }
                val credentialIds = document.providers.mapTo(linkedSetOf()) { it.provider.id }
                // 旧文档没有 mcpServers 字段（null）时不碰 MCP；有字段时按「整表还原」处理，
                // 先记下旧 id 供清理对应凭据。
                val restoredMcpServers = document.mcpServers
                val previousMcpServerIds = linkedSetOf<String>()
                val previousProviderIds = linkedSetOf<String>()
                val previousModelIds = linkedSetOf<String>()
                // 显式检查原任务取消，使 Room 提交到凭据清理之间不留下被取消打断的空隙。
                withContext(NonCancellable) {
                    var memoryWriteStarted = false
                    try {
                        database.withTransaction {
                            cancellation.ensureActive()
                            phase = "restore_providers"
                            val previousProviders = database.providerDao().providers()
                            credentialIds += previousProviders.map { it.provider.id }
                            previousProviderIds += previousProviders.map { it.provider.id }
                            previousModelIds += previousProviders.flatMap { row ->
                                row.models.map { it.id }
                            }
                            database.providerDao().replaceAll(document.providers.map {
                                ProviderWithModelsSeed(it.provider.awaitingCredentialCleanup(), it.models)
                            })
                            val dao = database.conversationDao()
                            phase = "clear_conversations"
                            dao.deleteMessages()
                            dao.deleteContextCheckpoints()
                            dao.deleteConversations()
                            dao.deleteState()
                            phase = "restore_categories"
                            // 旧备份没有分类字段时保留设备现有分类，不做清空。
                            if (document.conversationCategories.isNotEmpty()) {
                                dao.deleteAllCategories()
                                document.conversationCategories.forEach { category ->
                                    cancellation.ensureActive()
                                    dao.upsertCategory(category)
                                }
                            }
                            phase = "restore_conversations"
                            staged.conversations { row ->
                                cancellation.ensureActive()
                                dao.insertConversations(listOf(CharacterBackupTransfer.remapConversation(row, avatarPaths)))
                            }
                            phase = "restore_messages"
                            staged.messages {
                                cancellation.ensureActive()
                                dao.insertMessages(listOf(it))
                            }
                            phase = "restore_checkpoints"
                            staged.checkpoints {
                                cancellation.ensureActive()
                                dao.insertContextCheckpoints(listOf(it))
                            }
                            document.conversationState?.let { dao.insertState(it) }
                            phase = "fast_forward_mind_watermarks"
                            database.mindDao().fastForwardRestoredConversations(System.currentTimeMillis())
                            phase = "restore_roleplay"
                            document.roleplay?.let { roleplay ->
                                database.characterDao().replaceAll(
                                    roleplay.characters.map { it.copy(avatarPath = avatarPaths[it.id]) }, roleplay.persona,
                                )
                            }
                            phase = "restore_mcp"
                            if (restoredMcpServers != null) {
                                val mcpDao = database.mcpServerDao()
                                previousMcpServerIds += mcpDao.serverRows().map { it.id }
                                // 删除行时 mcp_servers_text_cleanup 触发器会级联清掉它的 agent_text_chunks。
                                previousMcpServerIds.forEach { id ->
                                    cancellation.ensureActive()
                                    mcpDao.delete(id)
                                }
                                restoredMcpServers.forEach { server ->
                                    cancellation.ensureActive()
                                    // insert 会走 storeServer，把完整 tools_json 重新切回 agent_text_chunks。
                                    mcpDao.insert(server)
                                }
                            }
                            phase = "restore_memory"
                            cancellation.ensureActive()
                            memoryWriteStarted = true
                            AgentMemoryRepository.restoreAll(document.memoryMd)
                            document.roleplay?.let { CharacterBackupTransfer.restoreMemories(appContext, it) }
                            cancellation.ensureActive()
                        }
                    } catch (failure: Throwable) {
                        if (memoryWriteStarted) {
                            try { AgentMemoryRepository.restoreAll(previousMemory) } catch (restoreFailure: Throwable) {
                                failure.addSuppressed(restoreFailure)
                            }
                            previousRoleMemories.forEach { (id, content) ->
                                try { CharacterMemoryRepository.replaceAll(appContext, id, content) } catch (restoreFailure: Throwable) {
                                    failure.addSuppressed(restoreFailure)
                                }
                            }
                        }
                        CharacterBackupTransfer.discardAssets(avatarPaths, failure)
                        throw failure
                    }
                    // 凭据还原失败不能中断后续清理：此时 MCP 服务器配置已在库里，用户最多重填 token；
                    // 若这里抛出，onCommitted 之后的凭据/OAuth 清理会被整段跳过。
                    document.mcpSecrets?.let { secrets ->
                        phase = "restore_mcp_secrets"
                        runCatching {
                            McpSecretStore(appContext).restoreEncrypted(secrets, previousMcpServerIds)
                        }.onFailure { error ->
                            AndroidAgentLogger.warn(
                                "MCP secrets restore failed: type=${error.safeLogType()}，" +
                                    "服务器配置已恢复，凭据需重新填写",
                            )
                        }
                    }
                    // Provider 凭据与 MCP 同口径：提交后还原密文，失败不中断后续清理，
                    // 用户最多重填 key。旧备份没有 providerSecrets：行内明文列已随
                    // replaceAll 落库，下面全量读一次触发迁移进加密存储并清列；
                    // 同时清掉已被整表替换掉的旧 Provider 孤儿凭据。
                    phase = "restore_provider_secrets"
                    runCatching {
                        val store = ProviderSecretStore(appContext)
                        val snapshot = document.providerSecrets
                        if (snapshot != null) {
                            store.restoreEncrypted(snapshot, previousProviderIds, previousModelIds)
                        } else {
                            val importedIds = document.providers.map { it.provider.id }.toSet()
                            val importedModelIds = document.providers
                                .flatMap { it.models.map { model -> model.id } }.toSet()
                            (previousProviderIds - importedIds).forEach { id ->
                                store.clearProvider(id)
                            }
                            store.clearModelHeaders(previousModelIds - importedModelIds)
                            // 旧备份行内为空 = 导出时未配置：清掉本机同 id 的现存凭据，
                            // 不能让整表替换后旧 key 从加密存储里复活。
                            document.providers.forEach { backup ->
                                val entity = backup.provider
                                if (entity.apiKey.isBlank()) store.setApiKey(entity.id, "")
                                if (entity.customHeadersJson.isBlank() ||
                                    entity.customHeadersJson == "[]"
                                ) {
                                    store.setProviderHeadersJson(entity.id, "[]")
                                }
                                backup.models.forEach { model ->
                                    if (model.customHeadersJson.isBlank() ||
                                        model.customHeadersJson == "[]"
                                    ) {
                                        store.setModelHeadersJson(model.id, "[]")
                                    }
                                }
                            }
                        }
                        // 订阅连接不保留 API Key 残留（备份快照里也不该有）。
                        oauthProviders.forEach { store.setApiKey(it.id, "") }
                        ProviderRepository.allProviders()
                    }.onFailure { error ->
                        AndroidAgentLogger.warn(
                            "Provider secrets restore failed: type=${error.safeLogType()}，" +
                                "服务商配置已恢复，凭据需重新填写",
                        )
                    }
                    onCommitted()
                    try {
                        phase = "clear_provider_credentials"
                        credentialIds.forEach(forgetCredentials)
                        phase = "activate_provider_connections"
                        database.withTransaction {
                            oauthProviders.forEach { provider ->
                                check(database.providerDao().activateRestoredOAuthProvider(
                                    provider.id, provider.authMode, provider.isEnabled,
                                ) == 1)
                            }
                        }
                    } catch (failure: Exception) {
                        throw IllegalStateException(
                            "数据已导入，但订阅登录清理未完成。订阅连接保持停用，请重新选择登录方式并登录。",
                            failure,
                        )
                    }
                    try {
                        phase = "restore_settings"
                        SettingsDataStore.setSelection(document.selectedProviderId, document.selectedModelId)
                        SettingsDataStore.setOfficialModelCatalogRevision(document.catalogRevision)
                        ProviderRepository.ensureBuiltInsMerged()
                        ProviderRepository.repairSelection()
                    } catch (failure: Exception) {
                        throw IllegalStateException("数据已导入，但默认模型设置未完全恢复，请重新选择服务商和模型。", failure)
                    }
                }
                if (plaintextInput && document.hasPlaintextSecrets()) {
                    summary.copy(legacyPlaintextSecrets = true)
                } else {
                    summary
                }
            }
        } catch (failure: Throwable) {
            logFailure("import", phase, failure)
            throw failure
        }
    }

    suspend fun inspect(context: Context, input: InputStream): EtaBackupSummary = withContext(Dispatchers.IO) {
        var plaintextInput = false
        val plainInput = EtaBackupCrypto.maybeDecrypt(input) { plaintextInput = true }
        EtaBackupJsonStreams.stage(context.applicationContext, plainInput).use { staged ->
            val summary = EtaBackupValidation.validate(staged)
            if (plaintextInput && staged.header.hasPlaintextSecrets()) {
                summary.copy(legacyPlaintextSecrets = true)
            } else {
                summary
            }
        }
    }

    /** 旧明文备份的识别：行内凭据列非空（schema 6 起导出恒为空）。 */
    private fun EtaBackupDocument.hasPlaintextSecrets(): Boolean =
        providers.any { backup ->
            backup.provider.apiKey.isNotBlank() ||
                (backup.provider.customHeadersJson.isNotBlank() &&
                    backup.provider.customHeadersJson != "[]") ||
                backup.models.any { model ->
                    model.customHeadersJson.isNotBlank() && model.customHeadersJson != "[]"
                }
        }

    private suspend fun <T> exportRows(load: suspend (Int) -> List<T>, write: suspend (T) -> Unit) {
        var offset = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val page = load(offset)
            for (row in page) {
                currentCoroutineContext().ensureActive()
                write(row)
            }
            if (page.size < EXPORT_PAGE_SIZE) return
            offset += page.size
        }
    }

    private fun ProviderEntity.withoutOAuthSecrets(): ProviderEntity =
        if (authMode == ProviderAuthModes.API_KEY) this else copy(apiKey = "")

    /**
     * 导出剥列（H5 后无例外）：行内明文凭据一律清空，凭据只经 providerSecrets
     * 密文快照走。旧实现为「迁移失败仍留在旧列的明文」保留原样导出，等于在
     * Keystore 恰好出问题时把明文 Key 写进共享目录的备份包——那正是要堵的洞。
     * 代价：迁移失败的那部分 Key 不进备份（本机库里仍在，不受影响），
     * 还原后需重填；宁可重填，不可明文落盘。
     */
    private fun ProviderEntity.withoutPlaintextSecrets(): ProviderEntity =
        copy(apiKey = "", customHeadersJson = "[]")

    private fun ProviderModelEntity.withoutPlaintextSecrets(): ProviderModelEntity =
        copy(customHeadersJson = "[]")

    private fun ProviderEntity.awaitingCredentialCleanup(): ProviderEntity =
        if (ProviderAuthModes.isOAuth(authMode)) {
            // 即使提交后进程中断，导入的相同 ID 也不能接上设备中尚未清除的旧授权。
            copy(authMode = ProviderAuthModes.API_KEY, apiKey = "", isEnabled = false)
        } else withoutOAuthSecrets()

    private fun logFailure(operation: String, phase: String, failure: Throwable) {
        if (failure is CancellationException) return
        AndroidAgentLogger.error("Agent backup failed: operation=$operation phase=$phase " +
            "type=${failure.safeLogType()}\n${failure.safeStackTrace()}")
    }
}
