package io.github.mangi.eta.ui.voice

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.DEFAULT_DOUBAO_SPEECH_BASE_URL
import io.github.mangi.eta.data.model.DEFAULT_DOUBAO_TTS_3_BASE_URL
import io.github.mangi.eta.data.model.DoubaoSpeechConfig
import io.github.mangi.eta.data.model.SpeechCredentialField
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.data.provider.SpeechModelCatalog
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaSwitchPreference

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

/** 豆包语音合成的连接配置：API Key / 旧版 Access Token、基础地址与旧版鉴权开关。 */
@Composable
internal fun DoubaoConnectionSection(store: SpeechSettingsStore) {
    val settings = store.settings
    val config = settings.doubaoTts
    val isV3 = SpeechModelCatalog.isDoubaoTtsV3(
        SpeechModelCatalog.resolveTts(settings.copy(tts = TtsProvider.DOUBAO)).modelId,
    )
    val legacyAuthActive = !isV3 && config.legacyAuth
    val change: (DoubaoSpeechConfig) -> Unit = { next ->
        store.edit(settings.copy(doubaoTts = next))
    }
    val trimmedBaseUrl = config.baseUrl.trim().trimEnd('/')
    val displayedBaseUrl = when {
        isV3 && trimmedBaseUrl.equals(DEFAULT_DOUBAO_SPEECH_BASE_URL, ignoreCase = true) -> DEFAULT_DOUBAO_TTS_3_BASE_URL
        !isV3 && trimmedBaseUrl.equals(DEFAULT_DOUBAO_TTS_3_BASE_URL, ignoreCase = true) -> DEFAULT_DOUBAO_SPEECH_BASE_URL
        else -> config.baseUrl
    }
    Column {
        EtaPreferenceGroupTitle(stringResource(R.string.speech_group_connection))
        EtaPreferenceGroup {
            SpeechFieldColumn {
                SpeechField(
                    label = stringResource(
                        if (legacyAuthActive) R.string.speech_access_token else R.string.speech_api_key,
                    ),
                    value = store.credentials.doubaoTts,
                    secret = true,
                    onChange = { store.credential(SpeechCredentialField.DOUBAO_TTS, it.trim()) },
                )
                if (legacyAuthActive) {
                    SpeechField(
                        label = stringResource(R.string.speech_app_id),
                        value = config.appId,
                        onChange = { change(config.copy(appId = it.trim())) },
                    )
                }
                SpeechField(
                    label = stringResource(R.string.speech_base_url),
                    value = displayedBaseUrl,
                    onChange = { change(config.copy(baseUrl = it.trim())) },
                )
            }
            if (!isV3) {
                EtaPreferenceDivider(hasLeading = false)
                EtaSwitchPreference(
                    title = stringResource(R.string.speech_legacy_auth),
                    checked = config.legacyAuth,
                    onCheckedChange = { change(config.copy(legacyAuth = it)) },
                )
            }
        }
        SpeechNote(
            stringResource(
                if (isV3) R.string.speech_doubao_v3_connection_note
                else R.string.speech_doubao_tts_connection_note,
            ),
        )
    }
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
        TtsProvider.NONE, TtsProvider.SYSTEM, TtsProvider.DOUBAO -> Unit
    }
}
