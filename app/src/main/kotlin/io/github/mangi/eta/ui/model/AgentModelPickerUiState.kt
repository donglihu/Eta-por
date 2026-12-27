package io.github.mangi.eta.ui.model

import androidx.compose.runtime.Immutable
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ProviderSetting
import io.github.mangi.eta.data.provider.ProviderSourceRegistry
import java.text.NumberFormat
import java.util.Locale

@Immutable
internal data class AgentModelPickerUiState(
    val providerGroups: List<AgentModelProviderGroupUi> = emptyList(),
    val selectedModel: AgentModelOptionUi? = null,
    val isChanging: Boolean = false,
    /**
     * 是否已经真正投影过一次（providers 从数据库读出来的结果）。
     *
     * 初值是空 state，冷启动时 provider 表还没读出来，此时「没有模型」和「还没加载完」
     * 长得一模一样。不加这个标志，首帧会闪一条「还没有可用的模型」，DB 慢时能闪一秒。
     */
    val loaded: Boolean = false,
) {
    /**
     * 当前能不能真的把消息发出去。
     *
     * [selectedModel] 只说明「选了一个模型」，不保证它背后的 provider 填了 Key——
     * 投影时 selectedModel 会在所有 enabled provider 里按 id 兜底查找；
     * 只有 [providerGroups] 过滤掉了「Key 为空 / 未授权」的 provider。
     * 两者同时成立才算可用，缺一都会在发送时失败。
     */
    val hasUsableModel: Boolean
        get() = loaded && selectedModel != null && providerGroups.isNotEmpty()
}

@Immutable
internal data class AgentModelProviderGroupUi(
    val providerId: String,
    val providerName: String,
    val providerSourceType: String,
    val models: List<AgentModelOptionUi>,
)

@Immutable
internal data class AgentModelOptionUi(
    val id: String,
    val providerId: String,
    val providerName: String,
    val providerSourceType: String,
    val modelId: String,
    val displayName: String,
    val contextWindow: Int?,
    /** 单次回复的输出上限（token）；无数据为 null，模型列表不画输出徽章。 */
    val outputTokens: Int? = null,
    /** 支持图像输入（vision）→ 列表行「Image」高亮徽章。 */
    val supportsVision: Boolean = false,
    /** 支持工具调用 → 列表行「Tools」徽章。 */
    val supportsTools: Boolean = false,
)

@Immutable
internal data class SessionStatsSummaryUi(
    val turns: Int = 0,
    val steps: Int = 0,
    val llmMs: Long = 0L,
    val toolMs: Long = 0L,
    val ttftMs: Long = 0L,
    val ttftSteps: Int = 0,
    val decodeMs: Long = 0L,
    val decodeTokens: Long = 0L,
    val promptTokens: Long = 0L,
    val uncachedInputTokens: Long = 0L,
    val cacheWriteTokens: Long = 0L,
    val hasCacheWriteTokens: Boolean = false,
    val cachedTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val reasoningTokens: Long = 0L,
    val compactionCount: Int = 0,
    val compactionPromptTokens: Long = 0L,
    val compactionUncachedTokens: Long = 0L,
    val compactionCacheWriteTokens: Long = 0L,
    val compactionCachedTokens: Long = 0L,
    val compactionOutputTokens: Long = 0L,
    val lastCompactionPromptTokens: Long? = null,
    val lastCompactionCachedTokens: Long? = null,
    val lastCompactionCacheWriteTokens: Long? = null,
    val lastCompactionOutputTokens: Long? = null,
    val lastCompactionArchiveId: String = "",
    val lastCompactionPaybackTurns: Int? = null,
    val lastCompactionTurnsAfter: Int = 0,
    val lastCompactionPaidBack: Boolean = false,
    val subagentCount: Int = 0,
    val subagentPromptTokens: Long = 0L,
    val subagentCachedTokens: Long = 0L,
    val subagentOutputTokens: Long = 0L,
    val ttlOrPrefixMissTokens: Long = 0L,
    val compactionRepayTokens: Long = 0L,
    val hasTokenUsage: Boolean = false,
) {
    val totalTokens: Long
        get() = promptTokens +
            outputTokens +
            compactionPromptTokens +
            compactionOutputTokens +
            subagentPromptTokens +
            subagentOutputTokens

    val hasPerformanceStats: Boolean
        get() = llmMs > 0L || toolMs > 0L || ttftSteps > 0 || (decodeMs > 0L && decodeTokens > 0L)
}

@Immutable
internal data class AgentContextUsageUi(
    val contextTokens: Int?,
    val contextWindow: Int?,
    /** 最近一次响应的平均输出速度（tok/s）；没有数据时为 null。 */
    val averageTokensPerSecond: Double? = null,
    /** 最近一次响应的完整用量；Token 用量面板用它，运行期之外为 null。 */
    val latestUsage: TokenUsageUi? = null,
    /** 上下文构成估算：系统提示词 / 工具定义 / 对话消息（元信息不是实测值）。 */
    val systemPromptTokens: Int? = null,
    val toolDefinitionTokens: Int? = null,
    val conversationTokens: Int? = null,
    /** 最近一次上下文压缩的回本诊断；没有压缩历史时为 null。 */
    val compactionPayback: CompactionPaybackSummary? = null,
    /** 全会话统计投影（当前窗口内消息折叠）；尚未接入分页前缀时为窗口内统计。 */
    val sessionStats: SessionStatsSummaryUi? = null,
) {
    val progress: Float?
        get() = contextUsageProgress(contextTokens, contextWindow)

    /** 头部显示的整数百分比；没有上下文窗口或用量时为 null。 */
    val usedPercent: Int?
        get() = progress?.let { kotlin.math.round(it * 100.0).toInt() }

    /** 三段构成合计；任一为空按 0 计，全空时为 null（面板不画分段条）。 */
    val compositionTotal: Int?
        get() {
            val parts = listOfNotNull(systemPromptTokens, toolDefinitionTokens, conversationTokens)
            return if (parts.isEmpty()) null else parts.sum()
        }
}

internal object AgentModelPickerProjector {
    fun project(
        providers: List<ProviderSetting>,
        selectedProviderId: String?,
        selectedModelId: String?,
        /** 借用厂商助手（小布）是否参与模型列表；由设置里的开关决定。 */
        borrowVendorEnabled: Boolean = false,
    ): AgentModelPickerUiState {
        val enabledProviders = providers
            .asSequence()
            .filter(ProviderSetting::isEnabled)
            .filter {
                it.authMode == ProviderAuthModes.API_KEY ||
                    ProviderAuthModes.isOAuth(it.authMode) ||
                    (borrowVendorEnabled && ProviderAuthModes.isBorrowedVendor(it.authMode))
            }
            .sortedBy(ProviderSetting::sortOrder)
            .toList()
        val selectedProvider = enabledProviders.firstOrNull { it.id == selectedProviderId }
        val selectedModel = selectedProvider
            ?.models
            ?.firstOrNull { it.id == selectedModelId && it.isEnabled }
            ?.let { model -> selectedProvider.toOption(model) }
            ?: enabledProviders.asSequence()
                .flatMap { provider ->
                    provider.models.asSequence()
                        .filter { it.isEnabled }
                        .map { model -> provider.toOption(model) }
                }
                .firstOrNull { it.id == selectedModelId }
        val groups = enabledProviders
            .asSequence()
            .filter {
                ProviderAuthModes.isOAuth(it.authMode) ||
                    ProviderAuthModes.isBorrowedVendor(it.authMode) ||
                    (it.authMode == ProviderAuthModes.API_KEY && it.apiKey.isNotBlank())
            }
            .mapNotNull { provider ->
                val sourceType = ProviderSourceRegistry.resolve(provider)
                val models = provider.models
                    .asSequence()
                    .filter { it.isEnabled }
                    .sortedBy { it.sortOrder }
                    .map { model -> provider.toOption(model) }
                    .toList()
                models.takeIf(List<*>::isNotEmpty)?.let {
                    AgentModelProviderGroupUi(
                        providerId = provider.id,
                        providerName = provider.name,
                        providerSourceType = sourceType,
                        models = models,
                    )
                }
            }
            .toList()
        return AgentModelPickerUiState(
            providerGroups = groups,
            selectedModel = selectedModel,
            loaded = true,
        )
    }

    private fun ProviderSetting.toOption(model: Model): AgentModelOptionUi =
        AgentModelOptionUi(
            id = model.id,
            providerId = id,
            providerName = name,
            providerSourceType = ProviderSourceRegistry.resolve(this),
            modelId = model.modelId,
            displayName = model.displayName.ifBlank { model.modelId },
            contextWindow = model.effectiveContextWindow,
            outputTokens = model.outputTokens,
            supportsVision = model.supportsVision,
            supportsTools = model.supportsTools,
        )
}

internal val AgentModelPickerUiState.modelCount: Int
    get() = providerGroups.sumOf { it.models.size }

/** 服务商名称也参与匹配：搜索服务商时列出它的全部模型。 */
internal fun AgentModelPickerUiState.filterGroups(query: String): List<AgentModelProviderGroupUi> {
    val search = ModelSearchQuery(query)
    if (search.isEmpty) return providerGroups
    return providerGroups.mapNotNull { group ->
        val models = group.models.filter { model ->
            search.matches(model.displayName, model.modelId, group.providerName)
        }
        models.takeIf(List<*>::isNotEmpty)?.let { group.copy(models = it) }
    }
}

internal fun latestContextUsage(
    messages: List<AgentChatMessageUi>,
    selectedModel: AgentModelOptionUi?,
): AgentContextUsageUi {
    val window = selectedModel?.contextWindow
    val payback = CacheUsageDiagnostics.analyze(messages).lastCompactionPayback
    val summary = SessionStatsFold().acceptMessages(messages).toSummary()
    for (message in messages.asReversed()) {
        when (message) {
            is AgentMessageUi -> {
                val usage = message.usage
                val tokens = usage?.contextTokens
                if (usage != null && tokens != null) {
                    return AgentContextUsageUi(
                        contextTokens = tokens,
                        contextWindow = window,
                        latestUsage = usage,
                        systemPromptTokens = usage.systemPromptTokens,
                        toolDefinitionTokens = usage.toolDefinitionTokens,
                        conversationTokens = usage.conversationTokens,
                        compactionPayback = payback,
                        sessionStats = summary,
                    )
                }
            }
            is SystemNoticeMessageUi -> if (message.code == SystemNoticeCode.ContextCompaction &&
                message.compactionStatus() == CompactionStatus.Succeeded) {
                return AgentContextUsageUi(null, window, compactionPayback = payback, sessionStats = summary)
            }
            else -> Unit
        }
    }
    return AgentContextUsageUi(null, window, compactionPayback = payback, sessionStats = summary)
}

internal fun contextUsageProgress(contextTokens: Int?, contextWindow: Int?): Float? {
    if (contextTokens == null || contextTokens < 0 || contextWindow == null || contextWindow <= 0) {
        return null
    }
    return (contextTokens.toFloat() / contextWindow.toFloat()).coerceIn(0f, 1f)
}

internal fun formatContextUsage(
    usage: AgentContextUsageUi,
    noUsageText: String = "No usage data yet",
    noLimitText: String = "Context window unknown, so automatic compaction is off",
    locale: Locale = Locale.getDefault(),
): String = when {
    usage.contextWindow == null || usage.contextWindow <= 0 -> noLimitText
    usage.contextTokens == null -> noUsageText
    else -> {
        val percent = usage.contextTokens.toDouble() / usage.contextWindow.toDouble() * 100.0
        val percentFormat = NumberFormat.getNumberInstance(locale).apply {
            minimumFractionDigits = 1
            maximumFractionDigits = 1
        }
        "${formatCompactTokenCount(usage.contextTokens, locale)} / " +
            "${formatCompactTokenCount(usage.contextWindow, locale)} tokens · " +
            "${percentFormat.format(percent)}%"
    }
}

internal fun formatCompactTokenCount(value: Int, locale: Locale = Locale.getDefault()): String {
    val absolute = kotlin.math.abs(value.toLong())
    val divisor = when {
        absolute >= 1_000_000 -> 1_000_000.0
        absolute >= 1_000 -> 1_000.0
        else -> return NumberFormat.getIntegerInstance(locale).format(value)
    }
    val suffix = if (divisor == 1_000_000.0) "M" else "K"
    val formatted = NumberFormat.getNumberInstance(locale).apply {
        minimumFractionDigits = 0
        maximumFractionDigits = 2
        isGroupingUsed = false
    }.format(value / divisor)
    return "$formatted$suffix"
}
