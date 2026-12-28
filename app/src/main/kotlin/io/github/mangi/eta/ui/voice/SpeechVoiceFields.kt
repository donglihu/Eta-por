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
import io.github.mangi.eta.data.provider.SpeechVoiceCatalog
import io.github.mangi.eta.ui.components.EtaDropdownPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import top.yukonga.miuix.kmp.basic.DropdownItem

/** 播报音色：预设音色或自定义音色 ID。 */
@Composable
internal fun SpeechVoiceSection(store: SpeechSettingsStore) {
    val settings = store.settings
    if (settings.tts == TtsProvider.NONE || settings.tts == TtsProvider.SYSTEM) return
    val resolved = SpeechModelCatalog.resolveTts(settings)
    val voice = SpeechModelCatalog.voiceFor(settings, settings.tts)
    val presets = SpeechVoiceCatalog.presetsForGroup(resolved.voiceGroup)
    val presetIndex = presets.indexOfFirst { it.id == voice }
    var editingCustom by rememberSaveable(settings.tts, resolved.voiceGroup) { mutableStateOf(false) }
    val custom = presets.isEmpty() || editingCustom || presetIndex < 0
    val change: (String) -> Unit = { next ->
        store.edit(SpeechModelCatalog.withVoice(settings, settings.tts, next))
    }
    val customLabel = stringResource(
        if (settings.tts == TtsProvider.MIMO) R.string.speech_voice_manual else R.string.speech_voice_custom,
    )

    Column {
        EtaPreferenceGroupTitle(stringResource(R.string.speech_group_voice))
        EtaPreferenceGroup {
            if (presets.isNotEmpty()) {
                EtaDropdownPreference(
                    title = stringResource(R.string.speech_voice),
                    items = presets.map { preset ->
                        DropdownItem(
                            text = stringResource(preset.name),
                            summary = preset.summary?.let { stringResource(it) },
                        )
                    } + DropdownItem(text = customLabel),
                    selectedIndex = if (custom) presets.size else presetIndex,
                    useWindow = false,
                    onSelectedIndexChange = { index ->
                        val preset = presets.getOrNull(index)
                        editingCustom = preset == null
                        if (preset != null) change(preset.id) else if (!custom) change("")
                    },
                )
            }
            AnimatedVisibility(visible = custom) {
                Column {
                    if (presets.isNotEmpty()) EtaPreferenceDivider(hasLeading = false)
                    SpeechFieldColumn {
                        SpeechField(
                            label = stringResource(R.string.speech_voice_id),
                            value = voice,
                            onChange = { change(it.trim()) },
                        )
                    }
                }
            }
            SpeechDeliveryFields(store)
        }
        SpeechNote(voiceNoteText(settings.tts, resolved.modelId, resolved.voiceGroup))
    }
}

@Composable
private fun voiceNoteText(provider: TtsProvider, modelId: String, voiceGroup: String): String = when (provider) {
    TtsProvider.DOUBAO -> when (voiceGroup) {
        SpeechVoiceCatalog.GROUP_DOUBAO_V3 -> stringResource(
            R.string.speech_doubao_v3_voice_note,
            modelId.ifBlank { SpeechModelCatalog.DOUBAO_TTS_3_MODEL_ID },
        )
        SpeechVoiceCatalog.GROUP_DOUBAO_ICL -> stringResource(
            R.string.speech_doubao_icl_voice_note,
            modelId.ifBlank { SpeechModelCatalog.DOUBAO_TTS_ICL_2_RESOURCE_ID },
        )
        else -> stringResource(
            R.string.speech_doubao_voice_note_dynamic,
            modelId.ifBlank { SpeechModelCatalog.DEFAULT_DOUBAO_TTS_RESOURCE_ID },
        )
    }
    TtsProvider.MIMO -> stringResource(R.string.speech_mimo_voice_note)
    TtsProvider.NONE, TtsProvider.SYSTEM -> ""
}
