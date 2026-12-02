package io.github.mangi.eta.agent.voice

import android.content.Context
import io.github.mangi.eta.data.model.AsrProvider
import io.github.mangi.eta.data.model.SpeechCredentials
import io.github.mangi.eta.data.model.SpeechSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * 录音结束后的整段识别。
 *
 * 当前只保留 MIMO 一条云端通道：本机引擎由 [SpeechInputController] 走系统识别服务，不会进到这里。
 * 新增服务时把分发补在 [when] 里，不要在外部再加一层判断，否则取消保护（见 SpeechInputController）会绕过。
 */
internal suspend fun recognizeSpeechFile(
    context: Context,
    settings: SpeechSettings,
    credentials: SpeechCredentials,
    wav: ByteArray,
    onProgress: (String) -> Unit,
): String = withContext(Dispatchers.IO) {
    withTimeout(300_000) {
        when (settings.asr) {
            AsrProvider.MIMO -> {
                onProgress("正在识别")
                recognizeMimoSpeech(settings.mimoAsr, credentials.mimoAsr, wav)
            }
            AsrProvider.SYSTEM ->
                throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "本机语音识别不接受整段音频，请改用流式入口")
        }
    }
}
