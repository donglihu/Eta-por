package io.github.mangi.eta.ui.voice

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.MimoAsrLanguage
import io.github.mangi.eta.data.model.SpeechCredentialField
import io.github.mangi.eta.ui.components.EtaOverlayDropdownPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle

/** MIMO 语音识别的连接配置：API Key、基础地址与识别语言。 */
@Composable
internal fun MimoAsrConnectionSection(store: SpeechSettingsStore) {
    val config = store.settings.mimoAsr
    val languages = MimoAsrLanguage.entries
    val items = languages.map { language ->
        stringResource(
            when (language) {
                MimoAsrLanguage.AUTO -> R.string.speech_language_auto
                MimoAsrLanguage.CHINESE -> R.string.speech_language_chinese
                MimoAsrLanguage.ENGLISH -> R.string.speech_language_english
            },
        )
    }
    SpeechApiKeyConnectionSection(
        baseUrl = config.baseUrl,
        apiKey = store.credentials.mimoAsr,
        onBaseUrl = { store.edit(store.settings.copy(mimoAsr = config.copy(baseUrl = it))) },
        onApiKey = { store.credential(SpeechCredentialField.MIMO_ASR, it) },
        note = stringResource(R.string.speech_mimo_asr_connection_note),
        hasOptions = true,
    ) {
        EtaOverlayDropdownPreference(
            title = stringResource(R.string.speech_recognition_language),
            items = items,
            selectedIndex = config.language.ordinal,
            onSelectedIndexChange = { index ->
                languages.getOrNull(index)?.let {
                    store.edit(store.settings.copy(mimoAsr = config.copy(language = it)))
                }
            },
        )
    }
}

/**
 * 云端语音服务共用的连接卡片：模型选择行（可选）、API Key 与基础地址。
 *
 * 两个输入框都做 trim：用户从平台复制密钥时常带尾随空格，不裁会直接 401。
 * [hasOptions] 决定模型行与字段之间是否画分隔线：传 false 时不画，避免空行上方出现一条孤立分隔线。
 */
@Composable
internal fun SpeechApiKeyConnectionSection(
    baseUrl: String,
    apiKey: String,
    onBaseUrl: (String) -> Unit,
    onApiKey: (String) -> Unit,
    note: String,
    hasOptions: Boolean = false,
    options: @Composable () -> Unit = {},
) {
    Column {
        EtaPreferenceGroupTitle(stringResource(R.string.speech_group_connection))
        EtaPreferenceGroup {
            options()
            if (hasOptions) EtaPreferenceDivider(hasLeading = false)
            SpeechFieldColumn {
                SpeechField("API Key", apiKey, secret = true, onChange = { onApiKey(it.trim()) })
                SpeechField(stringResource(R.string.speech_base_url), baseUrl, onChange = { onBaseUrl(it.trim()) })
            }
        }
        SpeechNote(note)
    }
}
