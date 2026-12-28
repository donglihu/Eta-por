package io.github.mangi.eta.agent.voice

import io.github.mangi.eta.data.model.AsrProvider
import io.github.mangi.eta.data.model.SpeechCredentials
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.data.provider.SpeechModelCatalog
import io.github.mangi.eta.data.repository.SpeechCredentialsUnavailable
import java.io.IOException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal enum class SpeechErrorCode {
    CONFIGURATION, CREDENTIALS, PERMISSION, AUDIO, NETWORK, TIMEOUT, AUTHENTICATION,
    RATE_LIMITED, SERVER, PROTOCOL, NO_SPEECH, BACKPRESSURE, STORAGE,
}

internal class SpeechFailure(
    val code: SpeechErrorCode,
    val userMessage: String,
    /** 引擎/服务端的原始失败信息，只进日志，不给用户看。 */
    val detail: String? = null,
) : IOException(code.name)

internal fun Throwable.speechFailure(): SpeechFailure = when (this) {
    is SpeechFailure -> this
    is SpeechCredentialsUnavailable -> SpeechFailure(SpeechErrorCode.CREDENTIALS, "语音凭据无法解密，请重新填写并保存")
    is SecurityException -> SpeechFailure(SpeechErrorCode.PERMISSION, "请允许 Eta 使用麦克风")
    is kotlinx.coroutines.TimeoutCancellationException -> SpeechFailure(SpeechErrorCode.TIMEOUT, "语音服务响应超时，请重试")
    is IOException -> SpeechFailure(SpeechErrorCode.NETWORK, "无法连接语音服务，请检查网络")
    else -> SpeechFailure(SpeechErrorCode.PROTOCOL, "语音服务返回了无法处理的数据")
}

internal fun validateSpeechSettings(settings: SpeechSettings, secrets: SpeechCredentials, synthesis: Boolean) {
    if (!synthesis && !settings.recognitionEnabled) return
    fun required(value: String, name: String) {
        if (value.isBlank()) throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "请先配置$name")
    }
    if (synthesis) {
        val resolved = SpeechModelCatalog.resolveTts(settings)
        when (settings.tts) {
            TtsProvider.NONE -> throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "请先在设置中配置语音播报")
            TtsProvider.SYSTEM -> Unit
            TtsProvider.MIMO -> {
                required(secrets.mimoTts, "MiMo 播报 API Key")
                required(resolved.modelId, "语音模型")
                required(settings.mimoTts.voice, "音色")
                speechBaseUrl(settings.mimoTts.baseUrl)
                if (settings.mimoTts.style.length > 500) {
                    throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "朗读风格请控制在 500 字以内")
                }
            }
            TtsProvider.DOUBAO -> {
                val isV3 = SpeechModelCatalog.isDoubaoTtsV3(resolved.modelId)
                required(secrets.doubaoTts, "豆包播报凭据")
                if (isV3) {
                    required(resolved.modelId, "语音模型")
                } else {
                    required(resolved.modelId, "资源 ID")
                }
                required(SpeechModelCatalog.voiceFor(settings, TtsProvider.DOUBAO), "音色")
                speechBaseUrl(settings.doubaoTts.resolvedTtsBaseUrl(isV3))
                if (!isV3 && settings.doubaoTts.legacyAuth) {
                    required(settings.doubaoTts.appId, "豆包 App ID")
                }
            }
        }
    } else when (settings.asr) {
        AsrProvider.SYSTEM -> Unit
        AsrProvider.MIMO -> {
            required(secrets.mimoAsr, "MiMo 识别 API Key")
            speechBaseUrl(settings.mimoAsr.baseUrl)
        }
    }
}

internal fun speechBaseUrl(value: String): String {
    val url = value.trim().toHttpUrlOrNull()
    if (url == null || !url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
        url.query != null || url.fragment != null
    ) throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "服务地址须为不含认证信息和查询参数的 HTTPS 地址")
    return url.toString().trimEnd('/')
}
