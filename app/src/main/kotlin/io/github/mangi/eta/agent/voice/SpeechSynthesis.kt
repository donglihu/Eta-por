package io.github.mangi.eta.agent.voice

import io.github.mangi.eta.data.model.SpeechCredentials
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.TtsProvider
import kotlinx.coroutines.withTimeout

/**
 * 逐段语音合成。
 *
 * 云端只剩 MIMO 一条通道（千问/豆包/Gemini/MiniMax 已下线），本机引擎由
 * [SpeechPlaybackController] 的 speakSystemChunk 直接走 TTS，不经过这里。
 */
internal suspend fun synthesizeSpeech(
    settings: SpeechSettings,
    credentials: SpeechCredentials,
    text: String,
    onAudio: (ByteArray) -> Unit,
) = withTimeout(90_000) {
    when (settings.tts) {
        TtsProvider.MIMO -> synthesizeMimo(settings.mimoTts, credentials.mimoTts, text, onAudio)
        TtsProvider.NONE -> throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "请先选择语音播报服务")
        TtsProvider.SYSTEM -> throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "系统语音由本机引擎播报，不走云端合成")
    }
}
