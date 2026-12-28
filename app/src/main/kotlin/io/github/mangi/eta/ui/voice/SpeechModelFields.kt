package io.github.mangi.eta.ui.voice

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.data.provider.SpeechModelCatalog
import io.github.mangi.eta.ui.components.EtaDropdownPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import top.yukonga.miuix.kmp.basic.DropdownItem

/** 播报模型选择：预设模型或自定义模型/资源 ID。 */
@Composable
internal fun SpeechTtsModelRow(store: SpeechSettingsStore) {
    val settings = store.settings
    val resolved = SpeechModelCatalog.resolveTts(settings)
    if (!resolved.capabilities.supportsModelSelection) return
    val presets = SpeechModelCatalog.ttsPresets(settings.tts)
    val presetIndex = presets.indexOfFirst { it.id == resolved.modelId }
    val hasCustomExtra = resolved.capabilities.supportsSubModel && settings.doubaoTts.model.isNotBlank()
    var editingCustom by rememberSaveable(settings.tts) { mutableStateOf(false) }
    val custom = editingCustom || presetIndex < 0 || hasCustomExtra
    val storedPrimary = when (settings.tts) {
        TtsProvider.DOUBAO -> {
            val raw = settings.doubaoTts.resourceId
            if (raw.trim().equals(SpeechModelCatalog.DOUBAO_TTS_3_LEGACY_RESOURCE_ID, ignoreCase = true)) {
                SpeechModelCatalog.DOUBAO_TTS_3_MODEL_ID
            } else {
                raw
            }
        }
        TtsProvider.MIMO -> settings.mimoTts.model
        TtsProvider.NONE, TtsProvider.SYSTEM -> ""
    }
    val items = presets.map { preset ->
        DropdownItem(
            text = stringResource(preset.nameRes),
            summary = preset.summaryRes?.let { stringResource(it) } ?: preset.id,
        )
    } + DropdownItem(
        text = stringResource(R.string.speech_model_custom),
        summary = stringResource(R.string.speech_model_custom_summary),
    )

    EtaDropdownPreference(
        title = stringResource(R.string.speech_tts_model),
        items = items,
        selectedIndex = if (custom) presets.size else presetIndex,
        useWindow = false,
        onSelectedIndexChange = { index ->
            val preset = presets.getOrNull(index)
            editingCustom = preset == null
            if (preset != null) {
                store.edit(
                    SpeechModelCatalog.applyTtsModel(
                        settings = settings,
                        modelId = preset.id,
                        subModelId = "",
                    ),
                )
            } else if (!custom) {
                store.edit(SpeechModelCatalog.applyTtsModel(settings, resolved.modelId, subModelId = ""))
            }
        },
    )

    AnimatedVisibility(visible = custom) {
        Column {
            EtaPreferenceDivider(hasLeading = false)
            SpeechFieldColumn {
                SpeechField(
                    label = stringResource(
                        if (resolved.capabilities.usesResourceId) R.string.speech_resource_id_hint
                        else R.string.speech_model_id,
                    ),
                    value = storedPrimary,
                    onChange = { value -> store.edit(SpeechModelCatalog.applyTtsModel(settings, value.trim())) },
                )
                if (resolved.capabilities.supportsSubModel) {
                    SpeechField(
                        label = stringResource(R.string.speech_doubao_tts_sub_model_hint),
                        value = settings.doubaoTts.model,
                        onChange = { value ->
                            store.edit(settings.copy(doubaoTts = settings.doubaoTts.copy(model = value.trim())))
                        },
                    )
                }
            }
        }
    }
}
