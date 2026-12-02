package io.github.mangi.eta.ui.voice

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.SpeechCredentialField
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.ui.components.EtaPreferenceDivider

/** MIMO 语音合成的连接配置：API Key 与基础地址。 */
@Composable
internal fun MimoTtsConnectionSection(store: SpeechSettingsStore) {
    val config = store.settings.mimoTts
    SpeechApiKeyConnectionSection(
        baseUrl = config.baseUrl,
        apiKey = store.credentials.mimoTts,
        onBaseUrl = { store.edit(store.settings.copy(mimoTts = config.copy(baseUrl = it))) },
        onApiKey = { store.credential(SpeechCredentialField.MIMO_TTS, it) },
        note = stringResource(R.string.speech_mimo_tts_connection_note),
    )
}

/** 只呈现该服务实际支持的发声参数。 */
@Composable
internal fun SpeechDeliveryFields(store: SpeechSettingsStore) {
    when (store.settings.tts) {
        TtsProvider.MIMO -> {
            val config = store.settings.mimoTts
            EtaPreferenceDivider(hasLeading = false)
            SpeechFieldColumn {
                SpeechField(
                    label = stringResource(R.string.speech_style),
                    value = config.style,
                    singleLine = false,
                    onChange = { store.edit(store.settings.copy(mimoTts = config.copy(style = it))) },
                )
            }
        }
        TtsProvider.NONE, TtsProvider.SYSTEM -> Unit
    }
}
