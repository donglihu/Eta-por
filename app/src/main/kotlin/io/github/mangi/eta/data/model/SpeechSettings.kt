package io.github.mangi.eta.data.model

import kotlinx.serialization.Serializable

private const val MIMO_SPEECH_BASE_URL = "https://api.xiaomimimo.com/v1"
internal const val DEFAULT_MIMO_ASR_MODEL_ID = "mimo-v2.5-asr"
internal const val DEFAULT_MIMO_TTS_MODEL_ID = "mimo-v2.5-tts"
internal const val DEFAULT_DOUBAO_SPEECH_BASE_URL = "https://openspeech.bytedance.com"
internal const val DEFAULT_DOUBAO_TTS_3_BASE_URL = "https://voice.cn-beijing.volces.com"

/**
 * 语音识别服务。
 *
 * 只保留本机引擎与 MIMO：云端千问/豆包识别接口已下线，新增服务请同步补 [io.github.mangi.eta.agent.voice.validateSpeechSettings]
 * 与 [io.github.mangi.eta.agent.voice.recognizeSpeechFile] 两处分发，否则会在运行期落进默认分支。
 */
@Serializable
enum class AsrProvider { SYSTEM, MIMO }

/** 语音播报服务。NONE 表示关闭播报，SYSTEM 走本机 TTS 引擎。 */
@Serializable
enum class TtsProvider { NONE, SYSTEM, MIMO, DOUBAO }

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
    /** 识别模型 ID；留空使用默认 MiMo 模型。 */
    val model: String = DEFAULT_MIMO_ASR_MODEL_ID,
)

@Serializable
data class MimoTtsConfig(
    val baseUrl: String = MIMO_SPEECH_BASE_URL,
    val voice: String = "mimo_default",
    val style: String = "",
    /** 播报模型 ID；留空使用默认 MiMo 模型。 */
    val model: String = DEFAULT_MIMO_TTS_MODEL_ID,
)

@Serializable
data class DoubaoSpeechConfig(
    val baseUrl: String = DEFAULT_DOUBAO_SPEECH_BASE_URL,
    val legacyAuth: Boolean = false,
    val appId: String = "",
    /** 请求头 X-Api-Resource-Id（2.0 / 复刻）或 3.0 模型 ID；留空时由所选默认预设提供。 */
    val resourceId: String = "",
    /** 可选子模型标识：TTS 2.0 对应 req_params.model。 */
    val model: String = "",
) {
    /**
     * 按豆包 TTS 协议版本解析实际服务地址：
     * 未改写或仍为另一协议官方默认域名时自动切到当前协议默认域名，用户自定义网关地址原样保留。
     */
    fun resolvedTtsBaseUrl(isV3: Boolean): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        if (isV3) {
            return if (trimmed.isEmpty() || trimmed.equals(DEFAULT_DOUBAO_SPEECH_BASE_URL, ignoreCase = true)) {
                DEFAULT_DOUBAO_TTS_3_BASE_URL
            } else {
                trimmed
            }
        }
        return if (trimmed.isEmpty() || trimmed.equals(DEFAULT_DOUBAO_TTS_3_BASE_URL, ignoreCase = true)) {
            DEFAULT_DOUBAO_SPEECH_BASE_URL
        } else {
            trimmed
        }
    }
}

@Serializable
data class SpeechSettings(
    val asr: AsrProvider = AsrProvider.SYSTEM,
    val tts: TtsProvider = TtsProvider.SYSTEM,
    val autoSpeak: Boolean = false,
    /** 聊天页回答完成后自动朗读最终回答；与助手浮窗的自动播报分开保存。 */
    val chatAutoSpeak: Boolean = false,
    val mimoAsr: MimoAsrConfig = MimoAsrConfig(),
    val mimoTts: MimoTtsConfig = MimoTtsConfig(),
    val doubaoTts: DoubaoSpeechConfig = DoubaoSpeechConfig(),
    /** 豆包播报音色 ID；须与所选豆包模型的音色代际匹配。 */
    val doubaoVoice: String = "zh_female_vv_uranus_bigtts",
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

internal enum class SpeechCredentialField { MIMO_ASR, MIMO_TTS, DOUBAO_TTS }

/** 凭据不属于 Settings，避免被普通配置导出或调试输出带出。 */
@Serializable
class SpeechCredentials(
    val mimoAsr: String = "",
    val mimoTts: String = "",
    val doubaoTts: String = "",
) {
    internal fun withValue(field: SpeechCredentialField, value: String): SpeechCredentials = SpeechCredentials(
        mimoAsr = if (field == SpeechCredentialField.MIMO_ASR) value else mimoAsr,
        mimoTts = if (field == SpeechCredentialField.MIMO_TTS) value else mimoTts,
        doubaoTts = if (field == SpeechCredentialField.DOUBAO_TTS) value else doubaoTts,
    )

    override fun toString(): String = "SpeechCredentials(redacted)"
}
