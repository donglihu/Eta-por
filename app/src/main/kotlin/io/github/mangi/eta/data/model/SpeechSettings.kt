package io.github.mangi.eta.data.model

import kotlinx.serialization.Serializable

private const val MIMO_SPEECH_BASE_URL = "https://api.xiaomimimo.com/v1"

/**
 * 语音识别服务。
 *
 * 只保留本机引擎与 MIMO：云端千问/豆包接口已下线，新增服务请同步补 [io.github.mangi.eta.agent.voice.validateSpeechSettings]
 * 与 [io.github.mangi.eta.agent.voice.recognizeSpeechFile] 两处分发，否则会在运行期落进默认分支。
 */
@Serializable
enum class AsrProvider { SYSTEM, MIMO }

/** 语音播报服务。NONE 表示关闭播报，SYSTEM 走本机 TTS 引擎。 */
@Serializable
enum class TtsProvider { NONE, SYSTEM, MIMO }

/** 区域端点选择：北京 / 新加坡（供生图等 Qwen 兼容服务复用）。 */
@Serializable
enum class SpeechRegion { BEIJING, SINGAPORE }

@Serializable
enum class MimoAsrLanguage(val apiId: String) {
    AUTO("auto"),
    CHINESE("zh"),
    ENGLISH("en"),
}

@Serializable
data class MimoAsrConfig(
    val baseUrl: String = MIMO_SPEECH_BASE_URL,
    val language: MimoAsrLanguage = MimoAsrLanguage.AUTO,
)

@Serializable
data class MimoTtsConfig(
    val baseUrl: String = MIMO_SPEECH_BASE_URL,
    val voice: String = "mimo_default",
    val style: String = "",
)

@Serializable
data class SpeechSettings(
    val asr: AsrProvider = AsrProvider.SYSTEM,
    val tts: TtsProvider = TtsProvider.SYSTEM,
    val autoSpeak: Boolean = false,
    /** 聊天页回答完成后自动朗读最终回答；与助手浮窗的自动播报分开保存。 */
    val chatAutoSpeak: Boolean = false,
    val mimoAsr: MimoAsrConfig = MimoAsrConfig(),
    val mimoTts: MimoTtsConfig = MimoTtsConfig(),
    /** 助手浮窗停顿多久后自动发送；0 表示只在用户点击完成或松手时发送。 */
    val autoSendSilenceMs: Int = DEFAULT_AUTO_SEND_SILENCE_MS,
    /** 识别结果交付前使用当前对话模型保守纠错。 */
    val refineTranscript: Boolean = false,
    /** 语速倍率，1.0 为正常。云端服务商暂不支持，只有手机自带语音会用到。 */
    val speechRate: Float = 1.0f,
    /** 音调倍率，1.0 为正常。同上，只有手机自带语音会用到。 */
    val speechPitch: Float = 1.0f,
    /** 熄屏后继续朗读，而不是被系统息屏打断。 */
    val speakOnScreenOff: Boolean = true,
    /** 只控制 Eta 自身的语音输入，关闭时保留服务配置以便再次开启。 */
    val recognitionEnabled: Boolean = false,
) {
    companion object {
        const val DEFAULT_AUTO_SEND_SILENCE_MS = 2_000
        val AUTO_SEND_SILENCE_OPTIONS = listOf(1_000, 1_500, 2_000, 3_000, 0)
        /** 语速与音调取值；与系统语音引擎的实际可用范围对齐。 */
        val SPEECH_TONE_OPTIONS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    }
}

internal enum class SpeechCredentialField { MIMO_ASR, MIMO_TTS }

/** 凭据不属于 Settings，避免被普通配置导出或调试输出带出。 */
@Serializable
class SpeechCredentials(
    val mimoAsr: String = "",
    val mimoTts: String = "",
) {
    internal fun withValue(field: SpeechCredentialField, value: String): SpeechCredentials = SpeechCredentials(
        mimoAsr = if (field == SpeechCredentialField.MIMO_ASR) value else mimoAsr,
        mimoTts = if (field == SpeechCredentialField.MIMO_TTS) value else mimoTts,
    )

    override fun toString(): String = "SpeechCredentials(redacted)"
}
