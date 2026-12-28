package io.github.mangi.eta.data.provider

import androidx.annotation.StringRes
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.DEFAULT_MIMO_TTS_MODEL_ID
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.TtsProvider

internal data class TtsCapabilities(
    val supportsModelSelection: Boolean,
    val supportsSessionStream: Boolean,
    val usesResourceId: Boolean = false,
    val supportsSubModel: Boolean = false,
    val supportsStyle: Boolean = false,
)

internal data class TtsModelPreset(
    val id: String,
    val provider: TtsProvider,
    @param:StringRes val nameRes: Int,
    @param:StringRes val summaryRes: Int? = null,
    val subModelId: String? = null,
    val voiceGroup: String,
    val capabilities: TtsCapabilities,
)

internal data class ResolvedTtsModel(
    val provider: TtsProvider,
    val preset: TtsModelPreset?,
    val modelId: String,
    val subModelId: String?,
    val voiceGroup: String,
    val capabilities: TtsCapabilities,
)

/**
 * 语音播报的统一模型目录与能力事实源。
 * 协议驱动由 [TtsProvider] 闭合维护，模型与资源标识以开放字符串配置，
 * 内置预设仅提供推荐路由、能力元数据与兼容音色分组，不限制用户填写新发布的同协议模型。
 */
internal object SpeechModelCatalog {
    const val DEFAULT_DOUBAO_TTS_RESOURCE_ID = "seed-tts-2.0"
    const val DOUBAO_TTS_3_MODEL_ID = "doubao-seed-tts-3.0"
    const val DOUBAO_TTS_3_LEGACY_RESOURCE_ID = "seed-tts-3.0"
    const val DOUBAO_TTS_ICL_2_RESOURCE_ID = "seed-icl-2.0"

    private val ttsPresetsByProvider: Map<TtsProvider, List<TtsModelPreset>> = mapOf(
        TtsProvider.NONE to emptyList(),
        TtsProvider.SYSTEM to emptyList(),
        TtsProvider.MIMO to listOf(
            TtsModelPreset(
                id = DEFAULT_MIMO_TTS_MODEL_ID,
                provider = TtsProvider.MIMO,
                nameRes = R.string.speech_model_mimo_tts_v25,
                voiceGroup = SpeechVoiceCatalog.GROUP_MIMO,
                capabilities = TtsCapabilities(
                    supportsModelSelection = true,
                    supportsSessionStream = false,
                    supportsStyle = true,
                ),
            ),
        ),
        TtsProvider.DOUBAO to listOf(
            TtsModelPreset(
                id = DEFAULT_DOUBAO_TTS_RESOURCE_ID,
                provider = TtsProvider.DOUBAO,
                nameRes = R.string.speech_model_doubao_tts_2,
                summaryRes = R.string.speech_model_summary_doubao_2,
                voiceGroup = SpeechVoiceCatalog.GROUP_DOUBAO_V2,
                capabilities = TtsCapabilities(
                    supportsModelSelection = true,
                    supportsSessionStream = true,
                    usesResourceId = true,
                    supportsSubModel = true,
                ),
            ),
            TtsModelPreset(
                id = DOUBAO_TTS_3_MODEL_ID,
                provider = TtsProvider.DOUBAO,
                nameRes = R.string.speech_model_doubao_tts_3,
                summaryRes = R.string.speech_model_summary_doubao_3,
                voiceGroup = SpeechVoiceCatalog.GROUP_DOUBAO_V3,
                capabilities = TtsCapabilities(
                    supportsModelSelection = true,
                    supportsSessionStream = true,
                    usesResourceId = false,
                    supportsSubModel = false,
                ),
            ),
            TtsModelPreset(
                id = DOUBAO_TTS_ICL_2_RESOURCE_ID,
                provider = TtsProvider.DOUBAO,
                nameRes = R.string.speech_model_doubao_tts_icl_2,
                summaryRes = R.string.speech_model_summary_doubao_icl,
                voiceGroup = SpeechVoiceCatalog.GROUP_DOUBAO_ICL,
                capabilities = TtsCapabilities(
                    supportsModelSelection = true,
                    supportsSessionStream = true,
                    usesResourceId = true,
                    supportsSubModel = true,
                ),
            ),
        ),
    )

    fun ttsPresets(provider: TtsProvider): List<TtsModelPreset> = ttsPresetsByProvider[provider].orEmpty()

    /** 兼容旧版落盘的 seed-tts-3.0 标识，统一归一化为官方 3.0 模型 ID。 */
    fun normalizeDoubaoTtsModelId(value: String): String {
        val trimmed = value.trim()
        return when {
            trimmed.isEmpty() -> DEFAULT_DOUBAO_TTS_RESOURCE_ID
            trimmed.equals(DOUBAO_TTS_3_LEGACY_RESOURCE_ID, ignoreCase = true) -> DOUBAO_TTS_3_MODEL_ID
            else -> trimmed
        }
    }

    /** 判断豆包播报模型是否走独立 3.0 协议（/api/v3/text-to-speech/{voice_id}/...，无 X-Api-Resource-Id）。 */
    fun isDoubaoTtsV3(modelId: String): Boolean {
        val normalized = normalizeDoubaoTtsModelId(modelId)
        return normalized.equals(DOUBAO_TTS_3_MODEL_ID, ignoreCase = true) ||
            normalized.startsWith("doubao-seed-tts-3", ignoreCase = true) ||
            normalized.startsWith("dola-seed-tts-3", ignoreCase = true)
    }

    fun resolveTts(settings: SpeechSettings): ResolvedTtsModel {
        val presets = ttsPresets(settings.tts)
        return when (settings.tts) {
            TtsProvider.NONE, TtsProvider.SYSTEM -> ResolvedTtsModel(
                provider = settings.tts,
                preset = null,
                modelId = "",
                subModelId = null,
                voiceGroup = "",
                capabilities = TtsCapabilities(supportsModelSelection = false, supportsSessionStream = false),
            )
            TtsProvider.MIMO -> {
                val id = settings.mimoTts.model.trim().ifEmpty { DEFAULT_MIMO_TTS_MODEL_ID }
                val preset = presets.firstOrNull { it.id == id }
                ResolvedTtsModel(
                    provider = TtsProvider.MIMO,
                    preset = preset,
                    modelId = id,
                    subModelId = null,
                    voiceGroup = SpeechVoiceCatalog.GROUP_MIMO,
                    capabilities = preset?.capabilities ?: TtsCapabilities(
                        supportsModelSelection = true,
                        supportsSessionStream = false,
                        supportsStyle = true,
                    ),
                )
            }
            TtsProvider.DOUBAO -> {
                val id = normalizeDoubaoTtsModelId(settings.doubaoTts.resourceId)
                val v3 = isDoubaoTtsV3(id)
                val preset = presets.firstOrNull { it.id == id }
                val sub = if (v3) null else settings.doubaoTts.model.trim().ifEmpty { null }
                val voiceGroup = preset?.voiceGroup ?: inferDoubaoVoiceGroup(id)
                val caps = preset?.capabilities ?: TtsCapabilities(
                    supportsModelSelection = true,
                    supportsSessionStream = true,
                    usesResourceId = !v3,
                    supportsSubModel = !v3,
                )
                ResolvedTtsModel(
                    provider = TtsProvider.DOUBAO,
                    preset = preset,
                    modelId = id,
                    subModelId = sub,
                    voiceGroup = voiceGroup,
                    capabilities = caps,
                )
            }
        }
    }

    /**
     * 更新当前播报服务的模型选择；若新模型切换了音色分组（如豆包 2.0 ↔ 3.0 / 声音复刻），
     * 自动迁移旧分组的内置预置音色，同时完整保留用户的自定义音色 ID。
     */
    fun applyTtsModel(
        settings: SpeechSettings,
        modelId: String,
        subModelId: String? = null,
    ): SpeechSettings {
        val before = resolveTts(settings)
        val trimmed = modelId.trim()
        val updated = when (settings.tts) {
            TtsProvider.NONE, TtsProvider.SYSTEM -> settings
            TtsProvider.MIMO -> settings.copy(mimoTts = settings.mimoTts.copy(model = trimmed))
            TtsProvider.DOUBAO -> {
                val normalized = if (trimmed.equals(DOUBAO_TTS_3_LEGACY_RESOURCE_ID, ignoreCase = true)) {
                    DOUBAO_TTS_3_MODEL_ID
                } else {
                    trimmed
                }
                val nextV3 = isDoubaoTtsV3(normalized)
                settings.copy(
                    doubaoTts = settings.doubaoTts.copy(
                        baseUrl = settings.doubaoTts.resolvedTtsBaseUrl(nextV3),
                        resourceId = normalized,
                        model = if (nextV3) "" else (subModelId?.trim() ?: settings.doubaoTts.model),
                    ),
                )
            }
        }
        val after = resolveTts(updated)
        if (before.voiceGroup == after.voiceGroup) return updated
        val currentVoice = voiceFor(updated, updated.tts)
        val reconciledVoice = SpeechVoiceCatalog.reconcileVoiceForGroup(
            currentVoice = currentVoice,
            previousGroup = before.voiceGroup,
            nextGroup = after.voiceGroup,
        )
        return withVoice(updated, updated.tts, reconciledVoice)
    }

    fun voiceFor(settings: SpeechSettings, provider: TtsProvider): String = when (provider) {
        TtsProvider.NONE, TtsProvider.SYSTEM -> ""
        TtsProvider.MIMO -> settings.mimoTts.voice
        TtsProvider.DOUBAO -> {
            val group = resolveTts(settings.copy(tts = TtsProvider.DOUBAO)).voiceGroup
            SpeechVoiceCatalog.normalizeDoubaoVoice(settings.doubaoVoice, group)
        }
    }

    fun withVoice(settings: SpeechSettings, provider: TtsProvider, voice: String): SpeechSettings = when (provider) {
        TtsProvider.NONE, TtsProvider.SYSTEM -> settings
        TtsProvider.MIMO -> settings.copy(mimoTts = settings.mimoTts.copy(voice = voice))
        TtsProvider.DOUBAO -> settings.copy(doubaoVoice = voice)
    }

    private fun inferDoubaoVoiceGroup(resourceId: String): String = when {
        resourceId.contains("icl", ignoreCase = true) -> SpeechVoiceCatalog.GROUP_DOUBAO_ICL
        resourceId.contains("3.0") || resourceId.contains("v3", ignoreCase = true) -> SpeechVoiceCatalog.GROUP_DOUBAO_V3
        else -> SpeechVoiceCatalog.GROUP_DOUBAO_V2
    }
}
