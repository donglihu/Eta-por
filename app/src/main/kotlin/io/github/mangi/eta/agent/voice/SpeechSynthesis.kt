package io.github.mangi.eta.agent.voice

import io.github.mangi.eta.data.model.SpeechCredentials
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.data.provider.SpeechModelCatalog
import java.io.EOFException
import java.util.Base64
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * 逐段语音合成。
 *
 * 云端支持 MIMO 与豆包（豆包 3.0 走独立协议，2.0 走单向 HTTP 流）；本机引擎由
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
        TtsProvider.DOUBAO -> synthesizeDoubao(settings, credentials, text, onAudio)
        TtsProvider.NONE -> throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "请先选择语音播报服务")
        TtsProvider.SYSTEM -> throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "系统语音由本机引擎播报，不走云端合成")
    }
}

private suspend fun synthesizeDoubao(
    settings: SpeechSettings,
    credentials: SpeechCredentials,
    text: String,
    onAudio: (ByteArray) -> Unit,
) {
    val resolved = SpeechModelCatalog.resolveTts(settings.copy(tts = TtsProvider.DOUBAO))
    if (SpeechModelCatalog.isDoubaoTtsV3(resolved.modelId)) {
        synthesizeDoubaoV3(settings, credentials, text, onAudio)
        return
    }
    val request = doubaoTtsHttpRequest(settings, credentials.doubaoTts, text)
    SpeechHttp.read(request, onErrorResponse = ::parseDoubaoV2HttpError) { response ->
        val decoder = SpeechAudioStreamDecoder(onAudio)
        val source = response.body.source()
        while (!source.exhausted() && !decoder.finished) {
            val line = try {
                source.readUtf8LineStrict(SpeechHttp.MAX_JSON_BYTES)
            } catch (_: EOFException) {
                if (source.buffer.size > SpeechHttp.MAX_JSON_BYTES) {
                    throw SpeechFailure(SpeechErrorCode.PROTOCOL, "语音音频块过大")
                }
                source.readUtf8()
            }
            decoder.line(line)
        }
        decoder.end()
    }
}

internal fun doubaoTtsHttpRequest(settings: SpeechSettings, key: String, text: String): Request {
    val resolved = SpeechModelCatalog.resolveTts(settings.copy(tts = TtsProvider.DOUBAO))
    if (SpeechModelCatalog.isDoubaoTtsV3(resolved.modelId)) {
        return doubaoV3HttpRequest(settings, key, text)
    }
    val reqParams = JSONObject()
        .put("text", text)
        .put("speaker", settings.doubaoVoice.trim())
        .put("audio_params", JSONObject().put("format", "pcm").put("sample_rate", 24000))
    resolved.subModelId?.let { reqParams.put("model", it) }
    return Request.Builder()
        .url(speechBaseUrl(settings.doubaoTts.resolvedTtsBaseUrl(isV3 = false)) + "/api/v3/tts/unidirectional")
        .doubaoHeaders(settings.doubaoTts, key, resolved.modelId)
        .post(
            JSONObject()
                .put("req_params", reqParams)
                .toString()
                .toRequestBody("application/json; charset=utf-8".toMediaType()),
        )
        .build()
}

/** 豆包 2.0 单向流式每行一个 JSON 对象；错误码统一走结构化映射，不透传服务端 message。 */
internal class SpeechAudioStreamDecoder(onAudio: (ByteArray) -> Unit) {
    private val audio = SpeechSegmentAudio(onAudio)
    var finished = false
        private set

    fun line(line: String) {
        if (finished || line.isBlank()) return
        val message = JSONObject(line)
        val encoded: String
        when (val code = message.getInt("code")) {
            0 -> Unit
            20000000 -> finished = true
            else -> throw doubaoV2CodeFailure(code)
        }
        encoded = message.optString("data")
        if (encoded.isNotEmpty()) {
            audio.write(Base64.getDecoder().decode(encoded))
        }
    }

    fun end() {
        audio.end(finished)
    }
}
