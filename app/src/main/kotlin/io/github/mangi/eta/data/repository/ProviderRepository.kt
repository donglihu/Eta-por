package io.github.mangi.eta.data.repository

import android.content.Context
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.ProviderJson
import io.github.mangi.eta.data.db.ProviderWithModels
import io.github.mangi.eta.data.db.ProviderWithModelsSeed
import io.github.mangi.eta.data.db.hasLegacyApiKey
import io.github.mangi.eta.data.db.hasLegacyHeaders
import io.github.mangi.eta.data.db.toDomain
import io.github.mangi.eta.data.db.toEntity
import io.github.mangi.eta.data.db.toModelEntities
import io.github.mangi.eta.data.db.withCustomHeaders
import io.github.mangi.eta.data.model.GeminiProviderSetting
import io.github.mangi.eta.data.model.AnthropicProviderSetting
import io.github.mangi.eta.data.model.CustomProviderSetting
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.ModelSource
import io.github.mangi.eta.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.eta.data.model.ProviderSetting
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.model.Settings
import io.github.mangi.eta.data.model.selectedOrFirstModel
import io.github.mangi.eta.data.model.withApiKey
import io.github.mangi.eta.data.model.withModels
import io.github.mangi.eta.data.model.withSortOrder
import io.github.mangi.eta.data.provider.BuiltinProviders
import io.github.mangi.eta.data.provider.OfficialModelCatalog
import io.github.mangi.eta.data.provider.ProviderSourceRegistry
import io.github.mangi.eta.data.model.ProviderSourceTypes
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object ProviderRepository {
    /** 配置与模型共用修改锁，避免旧连接的目录在认证方式切换后落库。 */
    internal val mutationMutex = Mutex()

    @Volatile
    private lateinit var applicationContext: Context

    fun init(context: Context) {
        applicationContext = context.applicationContext
        ProviderCredentialRepository.init(context)
    }

    fun providersFlow(): Flow<List<ProviderSetting>> =
        dao().providersFlow().map { providers ->
            providers
                .map { hydrate(it) }
                .sortedBy(ProviderSetting::sortOrder)
        }

    fun settingsFlow(): Flow<Settings> =
        SettingsDataStore.settingsFlow()

    suspend fun settings(): Settings =
        SettingsDataStore.settings()

    suspend fun allProviders(): List<ProviderSetting> =
        dao().providers()
            .map { hydrate(it) }
            .sortedBy(ProviderSetting::sortOrder)

    suspend fun providerById(id: String): ProviderSetting? =
        dao().providerById(id)?.let { hydrate(it) }

    suspend fun providerByModelId(modelId: String): ProviderSetting? =
        dao().providerByModelId(modelId)?.let { hydrate(it) }

    suspend fun addProvider(provider: ProviderSetting): ProviderSetting {
        val added = mutationMutex.withLock {
            val nextOrder = (allProviders().maxOfOrNull { it.sortOrder } ?: -1) + 1
            provider.withSortOrder(nextOrder).also { replaceProvider(it) }
        }
        repairSelection()
        return added
    }

    suspend fun updateProvider(provider: ProviderSetting) {
        mutationMutex.withLock {
            val previous = requireNotNull(providerById(provider.id)) { "Provider 不存在" }
            if (previous.authMode != provider.authMode) {
                forgetCredentials(provider.id)
            }
            val persisted = persistSecrets(provider)
            require(
                dao().updateProvider(
                    provider.toEntity(
                        includeLegacyApiKey = !persisted.apiKeyStored,
                        includeLegacyHeaders = !persisted.headersStored,
                    )
                ) == 1
            ) { "Provider 不存在" }
        }
        repairSelection()
    }

    internal suspend fun replaceModels(providerId: String, models: List<Model>) {
        val provider = requireNotNull(providerById(providerId)) { "Provider 不存在" }
        val legacyHeaderModelIds = persistModelSecrets(models)
        dao().replaceModels(
            providerId = providerId,
            models = provider.withModels(models).toModelEntities(legacyHeaderModelIds),
        )
        val removedModelIds = provider.models.map { it.id }.toSet() - models.map { it.id }.toSet()
        if (removedModelIds.isNotEmpty()) {
            runCatching { secrets().clearModelHeaders(removedModelIds) }
                .onFailure { logSecretFailure("clear removed model headers", it) }
        }
    }

    suspend fun deleteProvider(id: String) {
        val deleted = mutationMutex.withLock {
            val provider = providerById(id) ?: return@withLock false
            if (provider.isBuiltIn) return@withLock false
            dao().deleteProvider(id)
            forgetCredentials(id)
            runCatching { secrets().clearProvider(id, provider.models.map { it.id }) }
                .onFailure { logSecretFailure("clear deleted provider secrets", it) }
            true
        }
        if (!deleted) return
        SettingsDataStore.clearSelectedModelIdForProvider(id)
        repairSelection()
    }

    suspend fun copyProvider(id: String): ProviderSetting? {
        val copy = mutationMutex.withLock {
            val source = providerById(id) ?: return@withLock null
            val nextOrder = (allProviders().maxOfOrNull { it.sortOrder } ?: -1) + 1
            source.deepCopy(
                id = newId(),
                name = "${source.name} 副本",
                sortOrder = nextOrder,
                builtIn = false,
            ).also { replaceProvider(it) }
        } ?: return null
        repairSelection()
        return copy
    }

    suspend fun resetBuiltIn(id: String) {
        val builtIn = BuiltinProviders.providerById(id) ?: return
        mutationMutex.withLock {
            val current = providerById(id)
            forgetCredentials(id)
            val restored = seedOfficialModelsIfEmpty(
                current
                    ?.let { existing ->
                        builtIn.withApiKey(existing.apiKey.takeIf { existing.authMode == ProviderAuthModes.API_KEY }.orEmpty())
                            .withSortOrder(existing.sortOrder)
                    }
                    ?: builtIn
            )
            replaceProvider(restored)
            val removedModelIds = current?.models.orEmpty().map { it.id }.toSet() -
                restored.models.map { it.id }.toSet()
            if (removedModelIds.isNotEmpty()) {
                runCatching { secrets().clearModelHeaders(removedModelIds) }
                    .onFailure { logSecretFailure("clear reset model headers", it) }
            }
        }
        repairSelection()
    }

    suspend fun ensureBuiltInsMerged(): Unit = mutationMutex.withLock {
        // 注入全部预置内置项（常见大厂），开箱即可在「已配置提供商」里看到；
        // 没填过 Key 的条目只是占位。填过 Key 的会被转成自定义项保留，不会重复。
        val kept = BuiltinProviders.SEEDED_PROVIDER_IDS
        // 先全量读一次：旧明文列在此迁移进加密存储并回填，之后才能按真实 Key 判定
        // 哪些内置项已被用户配置（旧列已空，只查旧列会把它们误删）。
        val before = allProviders()
        val promoteIds = before
            .filter { it.isBuiltIn && it.id !in kept && it.apiKey.isNotBlank() }
            .map { it.id }
        if (promoteIds.isNotEmpty()) dao().promoteBuiltInProviders(promoteIds)
        // 迁移失败时旧列仍有明文，这条旧判定继续兜底。
        dao().promoteConfiguredBuiltInProviders()
        val deletedBuiltIns = before.filter {
            it.isBuiltIn && it.id !in kept && it.id !in promoteIds && it.apiKey.isBlank()
        }
        dao().deleteBuiltInProvidersExcept(kept)
        deletedBuiltIns.forEach { deleted ->
            runCatching { secrets().clearProvider(deleted.id, deleted.models.map { it.id }) }
                .onFailure { logSecretFailure("clear deleted built-in secrets", it) }
        }
        cleanupLegacySecretArtifactsOnce()
        val current = allProviders()
        val existing = current.mapTo(mutableSetOf()) { it.id }
        val missing = BuiltinProviders.PROVIDERS.filter { it.id in kept && it.id !in existing }
        // 首次插入必须带官方模型：BuiltinProviders 里只声明提供商，模型来自 OfficialModelCatalog。
        // 少了这一步，全新安装的 OpenAI 条目模型列表为空，模型选择器里一个 OpenAI 模型都看不到。
        if (missing.isNotEmpty()) insertProviders(missing.map(::seedOfficialModelsIfEmpty))
        // 目录修订号增量补齐（取自上游 3.3.4）：只对保留下来的内置条目做增量，
        // 不改变「不注入普通内置提供商」的定制口径。
        val appliedRevision = SettingsDataStore.officialModelCatalogRevision()
        if (appliedRevision < OfficialModelCatalog.CURRENT_REVISION) {
            // 重新读一次：刚插入的条目不在上面的 current 快照里，漏掉它们会让新装的
            // 内置项错过修订号补模型与 OpenAI 上下文窗口回填。
            allProviders().filter {
                it.isBuiltIn && it.authMode == ProviderAuthModes.API_KEY && BuiltinProviders.providerById(it.id) != null
            }.forEach { provider ->
                val additions = if (ProviderSourceRegistry.resolve(provider) == ProviderSourceTypes.OPENAI) {
                    emptyList()
                } else OfficialModelCatalog.modelsAddedSince(provider, appliedRevision)
                dao().appendModelsIfAbsent(
                    providerId = provider.id,
                    candidates = provider.withModels(additions).toModelEntities(),
                )
                if (appliedRevision < 1) {
                    refreshLegacyCatalogReasoningCapabilities(provider)
                }
            }
            if (appliedRevision < 3) {
                allProviders().filter { ProviderSourceRegistry.resolve(it) == ProviderSourceTypes.OPENAI }.forEach { provider ->
                    providerById(provider.id)?.let { fillOpenAiContextWindows(it) }
                }
            }
            SettingsDataStore.setOfficialModelCatalogRevision(OfficialModelCatalog.CURRENT_REVISION)
        }
        repairSelection()
    }

    private suspend fun refreshOpenAiPresets(provider: ProviderSetting, revision: Int) {
        val currentPresets = OfficialModelCatalog.modelsForProvider(provider)
        val currentIds = currentPresets.mapTo(mutableSetOf()) { it.modelId.normalizedModelId() }
        val retained = provider.models.filter { it.source != ModelSource.CATALOG || it.modelId.normalizedModelId() in currentIds }
        // 已有远端目录或用户清空的连接不能再由预设填充。
        val additions = if (provider.models.any { it.source == ModelSource.CATALOG } &&
            provider.models.none { it.source == ModelSource.REMOTE }
        ) OfficialModelCatalog.modelsAddedSince(provider, revision) else emptyList()
        val existingIds = retained.mapTo(mutableSetOf()) { it.modelId.normalizedModelId() }
        val nextOrder = (retained.maxOfOrNull { it.sortOrder } ?: -1) + 1
        val updated = retained + additions.filterNot { it.modelId.normalizedModelId() in existingIds }
            .mapIndexed { index, model -> model.copy(id = newId(), sortOrder = nextOrder + index) }
        if (updated != provider.models) replaceModels(provider.id, updated)
    }

    private suspend fun fillOpenAiContextWindows(provider: ProviderSetting) {
        val presets = OfficialModelCatalog.modelsForProvider(provider).associateBy { it.modelId.normalizedModelId() }
        val updated = provider.models.map { model ->
            if (model.contextWindowOverride != null || model.source == ModelSource.MANUAL) return@map model
            val preset = presets[model.modelId.normalizedModelId()] ?: return@map model
            val window = model.contextWindow
                ?: preset.contextWindow.takeIf { model.source == ModelSource.CATALOG }
                ?: return@map model
            model.copy(contextWindow = window, contextWindowOverride = window)
        }
        if (updated != provider.models) replaceModels(provider.id, updated)
    }

    suspend fun repairSelection(): Settings {
        val providers = allProviders()
        val settings = SettingsDataStore.settings()
        val selectedProvider = providers.firstOrNull { it.id == settings.selectedProviderId && it.isEnabled }
            ?: providers.firstOrNull { it.isEnabled }
        val activeModel = selectedProvider
            ?.takeIf { it.id == settings.selectedProviderId }
            ?.models
            ?.firstOrNull { it.id == settings.selectedModelId && it.isEnabled }
        val rememberedModelId = selectedProvider?.let {
            SettingsDataStore.selectedModelIdForProvider(it.id)
        }
        val selectedModel = activeModel ?: selectedProvider?.selectedOrFirstModel(rememberedModelId)
        val repaired = settings.copy(
            selectedProviderId = selectedProvider?.id,
            selectedModelId = selectedModel?.id,
        )
        SettingsDataStore.setSelection(repaired.selectedProviderId, repaired.selectedModelId)
        return repaired
    }

    fun newId(): String = UUID.randomUUID().toString()

    private suspend fun forgetCredentials(providerId: String) = withContext(Dispatchers.IO) {
        ProviderCredentialRepository.forget(providerId)
    }

    private fun dao() =
        EtaDatabase.get(appContext()).providerDao()

    private fun appContext(): Context {
        check(::applicationContext.isInitialized) {
            "ProviderRepository.init(context) must be called in Application.onCreate()"
        }
        return applicationContext
    }

    private suspend fun replaceProvider(provider: ProviderSetting) {
        val persisted = persistSecrets(provider)
        dao().replaceProvider(
            provider = provider.toEntity(
                includeLegacyApiKey = !persisted.apiKeyStored,
                includeLegacyHeaders = !persisted.headersStored,
            ),
            models = provider.toModelEntities(persisted.legacyHeaderModelIds),
        )
    }

    private suspend fun insertProviders(providers: List<ProviderSetting>) {
        dao().insertProvidersWithModels(
            providers.map { provider ->
                val persisted = persistSecrets(provider)
                ProviderWithModelsSeed(
                    provider = provider.toEntity(
                        includeLegacyApiKey = !persisted.apiKeyStored,
                        includeLegacyHeaders = !persisted.headersStored,
                    ),
                    models = provider.toModelEntities(persisted.legacyHeaderModelIds),
                )
            }
        )
    }

    private fun secrets(): ProviderSecretStore = ProviderSecretStore(appContext())

    private data class PersistedSecrets(
        val apiKeyStored: Boolean,
        val headersStored: Boolean,
        val legacyHeaderModelIds: Set<String>,
    )

    /**
     * 先把凭据写进 Keystore 加密存储，再落 Room（Room 只存清空后的列）。
     *
     * 任一字段写失败时返回对应标记，调用方把该字段暂存回旧明文列，
     * 下次读取时 [hydrate] 会重试迁移——失败不丢 key，也不让保存动作整体失败。
     */
    private fun persistSecrets(provider: ProviderSetting): PersistedSecrets {
        val store = secrets()
        val apiKeyStored = runCatching {
            if (provider.authMode == ProviderAuthModes.API_KEY) {
                store.setApiKey(provider.id, provider.apiKey)
            } else {
                // 订阅/借用模式不保留 API Key 残留，切换认证方式后旧 key 不得复活。
                store.setApiKey(provider.id, "")
            }
        }.onFailure { logSecretFailure("store provider api key", it) }.isSuccess
        val headersStored = runCatching {
            store.setProviderHeadersJson(
                provider.id,
                ProviderJson.encodeHeaders(provider.customHeaders),
            )
        }.onFailure { logSecretFailure("store provider headers", it) }.isSuccess
        return PersistedSecrets(
            apiKeyStored = apiKeyStored,
            headersStored = headersStored,
            legacyHeaderModelIds = persistModelSecrets(provider.models),
        )
    }

    /** 返回加密写失败、需暂存旧列的模型 id 集合。 */
    private fun persistModelSecrets(models: List<Model>): Set<String> {
        val store = secrets()
        return models.mapNotNull { model ->
            val stored = runCatching {
                store.setModelHeadersJson(model.id, ProviderJson.encodeHeaders(model.customHeaders))
            }.onFailure { logSecretFailure("store model headers", it) }.isSuccess
            if (stored) null else model.id
        }.toSet()
    }

    /**
     * Room 行 -> 领域对象：回填加密存储中的凭据，并迁移旧明文列。
     *
     * 旧列有明文时它就是最新值（旧版本写入、旧备份导入、或加密写失败暂存），
     * 先加密写入再清列；加密失败则保留旧列原样，领域对象仍拿到明文，
     * 下次读取重试。清列后标记待 VACUUM，旧页不长期留在 freelist/WAL。
     */
    private suspend fun hydrate(row: ProviderWithModels): ProviderSetting {
        val entity = row.provider
        val store = secrets()
        val legacyApiKey = entity.apiKey.takeIf {
            entity.hasLegacyApiKey && entity.authMode == ProviderAuthModes.API_KEY
        }
        val apiKeyMigrated = legacyApiKey == null || runCatching {
            store.setApiKey(entity.id, legacyApiKey)
        }.onFailure { logSecretFailure("migrate provider api key", it) }.isSuccess
        val legacyHeadersJson = entity.customHeadersJson.takeIf { entity.hasLegacyHeaders }
        val headersMigrated = legacyHeadersJson == null || runCatching {
            store.setProviderHeadersJson(entity.id, legacyHeadersJson)
        }.onFailure { logSecretFailure("migrate provider headers", it) }.isSuccess
        if ((entity.hasLegacyApiKey || entity.hasLegacyHeaders) && apiKeyMigrated && headersMigrated) {
            runCatching {
                dao().clearLegacyProviderSecrets(entity.id)
                store.markLegacyMigrationPendingVacuum()
            }.onFailure { logSecretFailure("clear legacy provider columns", it) }
        }
        val domain = row.toDomain()
        val apiKey = when {
            entity.authMode != ProviderAuthModes.API_KEY -> ""
            legacyApiKey != null && !apiKeyMigrated -> legacyApiKey
            else -> store.apiKey(entity.id) ?: legacyApiKey.orEmpty()
        }
        val headersJson = store.providerHeadersJson(entity.id) ?: legacyHeadersJson
        val headers = headersJson?.let { ProviderJson.decodeHeaders(it) }.orEmpty()
        val legacyModelHeaders = row.models.associate { it.id to it }
        val models = domain.models.map { model ->
            val modelEntity = legacyModelHeaders[model.id]
            val legacyModelHeadersJson = modelEntity?.customHeadersJson
                ?.takeIf { modelEntity.hasLegacyHeaders }
            val modelMigrated = legacyModelHeadersJson == null || runCatching {
                store.setModelHeadersJson(model.id, legacyModelHeadersJson)
            }.onFailure { logSecretFailure("migrate model headers", it) }.isSuccess
            if (legacyModelHeadersJson != null && modelMigrated) {
                runCatching {
                    dao().clearLegacyModelSecrets(model.id)
                    store.markLegacyMigrationPendingVacuum()
                }.onFailure { logSecretFailure("clear legacy model columns", it) }
            }
            val modelHeadersJson = store.modelHeadersJson(model.id) ?: legacyModelHeadersJson
            model.copy(
                customHeaders = modelHeadersJson
                    ?.let { ProviderJson.decodeHeaders(it) }
                    .orEmpty(),
            )
        }
        return domain.withApiKey(apiKey).withCustomHeaders(headers).withModels(models)
    }

    @Volatile
    private var legacyCleanupDone = false

    /**
     * 每进程一次：清隔离坏库里的旧明文凭据列，迁移过旧列时 VACUUM 活库。
     * 失败只记日志，下次启动重试（待 VACUUM 标记在加密偏好里持久化）。
     */
    private suspend fun cleanupLegacySecretArtifactsOnce() {
        if (legacyCleanupDone) return
        legacyCleanupDone = true
        withContext(Dispatchers.IO) {
            runCatching { EtaDatabase.scrubQuarantinedProviderSecrets(appContext()) }
                .onFailure { logSecretFailure("scrub quarantined databases", it) }
            val store = secrets()
            if (store.legacyMigrationPendingVacuum()) {
                runCatching {
                    EtaDatabase.vacuumAfterProviderSecretMigration(appContext())
                    store.clearLegacyMigrationPendingVacuum()
                }.onFailure { logSecretFailure("vacuum after secret migration", it) }
            }
        }
    }

    private fun logSecretFailure(action: String, error: Throwable) {
        AndroidAgentLogger.warn(
            "Provider secret $action failed: type=${error.safeLogType()}，" +
                "旧列明文保留并将在下次读取时重试迁移",
        )
    }

    private fun seedOfficialModelsIfEmpty(provider: ProviderSetting): ProviderSetting {
        if (provider.models.isNotEmpty() || ProviderAuthModes.isOAuth(provider.authMode)) return provider
        val seededModels = OfficialModelCatalog.modelsForProvider(provider)
        return if (seededModels.isEmpty()) provider else provider.withModels(seededModels)
    }

    private suspend fun refreshLegacyCatalogReasoningCapabilities(provider: ProviderSetting) {
        val legacyCapabilities = when (provider.id) {
            BuiltinProviders.ANTHROPIC_ID -> mapOf("claude-fable-5" to ModelReasoningCapabilities(
                supportedEfforts = listOf(
                    ReasoningEffort.LOW,
                    ReasoningEffort.MEDIUM,
                    ReasoningEffort.HIGH,
                    ReasoningEffort.XHIGH,
                    ReasoningEffort.MAX,
                ),
                defaultEffort = ReasoningEffort.HIGH,
                defaultEnabled = true,
                canDisable = true,
            ))
            BuiltinProviders.STEPFUN_ID -> mapOf("step-3.7-flash" to ModelReasoningCapabilities(
                defaultEnabled = true,
                mandatory = true,
            ))
            else -> return
        }
        val updatedJsonByModelId = provider.withModels(OfficialModelCatalog.modelsForProvider(provider))
            .toModelEntities()
            .associate { it.modelId to it.reasoningCapabilitiesJson }
        val storedRowsById = dao().models(provider.id).associateBy { it.id }
        provider.models.forEach { storedModel ->
            val previousCapabilities = legacyCapabilities[storedModel.modelId] ?: return@forEach
            if (storedModel.source != ModelSource.CATALOG ||
                storedModel.reasoningCapabilities != previousCapabilities
            ) return@forEach
            val updatedJson = updatedJsonByModelId[storedModel.modelId] ?: return@forEach
            val storedRow = storedRowsById[storedModel.id] ?: return@forEach
            if (updatedJson == storedRow.reasoningCapabilitiesJson) return@forEach
            dao().updateCatalogReasoningCapabilitiesIfUnchanged(
                providerId = provider.id,
                modelId = storedModel.id,
                apiModelId = storedModel.modelId,
                previousJson = storedRow.reasoningCapabilitiesJson,
                updatedJson = updatedJson,
            )
        }
    }

    private fun ProviderSetting.deepCopy(
        id: String,
        name: String,
        sortOrder: Int,
        builtIn: Boolean,
    ): ProviderSetting {
        val copiedModels = models.mapIndexed { index, model ->
            model.copy(id = newId(), isBuiltIn = builtIn, sortOrder = index)
        }
        return when (this) {
            is OpenAiCompatibleProviderSetting -> copy(
                id = id,
                name = name,
                sortOrder = sortOrder,
                isBuiltIn = builtIn,
                models = copiedModels,
            )

            is GeminiProviderSetting -> copy(
                id = id,
                name = name,
                sortOrder = sortOrder,
                isBuiltIn = builtIn,
                models = copiedModels,
            )

            is AnthropicProviderSetting -> copy(
                id = id,
                name = name,
                sortOrder = sortOrder,
                isBuiltIn = builtIn,
                models = copiedModels,
            )

            is CustomProviderSetting -> copy(
                id = id,
                name = name,
                sortOrder = sortOrder,
                isBuiltIn = builtIn,
                models = copiedModels,
            )
        }
    }
}
