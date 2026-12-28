package io.github.mangi.eta.agent.voice

import io.github.mangi.eta.data.model.SpeechCredentials
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.data.provider.SpeechModelCatalog
import io.github.mangi.eta.data.provider.SpeechVoiceCatalog
import java.io.EOFException
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

private const val DOUBAO_V3_SAMPLE_RATE = 24_000
private const val DOUBAO_V3_MAX_AUDIO_BYTES = DOUBAO_V3_SAMPLE_RATE * 2L * 60 * 20
private const val DOUBAO_V3_FINAL_CLOSED = "TTS_STREAM_FINAL_REASON_CLOSED"
private val SAFE_DOUBAO_ERROR_CODE = Regex("[a-zA-Z0-9_.-]{1,48}")

/**
 * 豆包语音合成 3.0 HTTP 单向流式请求：
 * POST https://{host}/api/v3/text-to-speech/{voice_id}/streaming
 * 仅使用 X-Api-Key 鉴权，不传 X-Api-Resource-Id，pcm 输出按规范省略 bit_rate，
 * 省略 language_code 以走服务端默认 auto 自动语种识别。
 */
internal fun doubaoV3HttpRequest(settings: SpeechSettings, key: String, text: String): Request {
    val resolved = SpeechModelCatalog.resolveTts(settings.copy(tts = TtsProvider.DOUBAO))
    val voiceId = SpeechVoiceCatalog.normalizeDoubaoVoice(settings.doubaoVoice, resolved.voiceGroup)
    val url = speechBaseUrl(settings.doubaoTts.resolvedTtsBaseUrl(isV3 = true)).toHttpUrl().newBuilder()
        .addPathSegments("api/v3/text-to-speech")
        .addPathSegment(voiceId)
        .addPathSegment("streaming")
        .build()
    val body = JSONObject()
        .put("text", text)
        .put("model_id", resolved.modelId)
        .put(
            "output_format",
            JSONObject()
                .put("format", "pcm")
                .put("sample_rate", DOUBAO_V3_SAMPLE_RATE),
        )
        .put("enable_subtitle", false)
    return Request.Builder()
        .url(url)
        .header("X-Api-Key", key.trim())
        .header("X-Request-Id", UUID.randomUUID().toString())
        .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        .build()
}

/**
 * 豆包语音合成 3.0 WebSocket 双向流式握手请求：
 * WSS wss://{host}/api/v3/text-to-speech/{voice_id}/streaming-input
 */
internal fun doubaoV3StreamRequest(settings: SpeechSettings, key: String): Request {
    val resolved = SpeechModelCatalog.resolveTts(settings.copy(tts = TtsProvider.DOUBAO))
    val voiceId = SpeechVoiceCatalog.normalizeDoubaoVoice(settings.doubaoVoice, resolved.voiceGroup)
    val httpUrl = speechBaseUrl(settings.doubaoTts.resolvedTtsBaseUrl(isV3 = true)).toHttpUrl().newBuilder()
        .addPathSegments("api/v3/text-to-speech")
        .addPathSegment(voiceId)
        .addPathSegment("streaming-input")
        .build()
    return Request.Builder()
        .url(httpUrl.toString().replaceFirst("https://", "wss://"))
        .header("X-Api-Key", key.trim())
        .header("X-Request-Id", UUID.randomUUID().toString())
        .build()
}

internal fun doubaoV3InitEvent(settings: SpeechSettings, sessionId: String): JSONObject {
    val resolved = SpeechModelCatalog.resolveTts(settings.copy(tts = TtsProvider.DOUBAO))
    return JSONObject()
        .put("event", "init")
        .put("session_id", sessionId)
        .put("model_id", resolved.modelId)
        .put(
            "output_format",
            JSONObject()
                .put("format", "pcm")
                .put("sample_rate", DOUBAO_V3_SAMPLE_RATE),
        )
        .put("enable_subtitle", false)
}

internal suspend fun synthesizeDoubaoV3(
    settings: SpeechSettings,
    credentials: SpeechCredentials,
    text: String,
    onAudio: (ByteArray) -> Unit,
) {
    val request = doubaoV3HttpRequest(settings, credentials.doubaoTts, text)
    SpeechHttp.read(request, onErrorResponse = ::parseDoubaoV3HttpError) { response ->
        val decoder = DoubaoV3StreamDecoder(onAudio)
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

/** 豆包 3.0 HTTP 单向流式 JSONL 解码器：每行一个带 event 字段的 JSON 对象。 */
internal class DoubaoV3StreamDecoder(onAudio: (ByteArray) -> Unit) {
    private val audio = SpeechSegmentAudio(onAudio)
    var finished = false
        private set

    fun line(line: String) {
        if (finished || line.isBlank()) return
        val message = JSONObject(line)
        when (message.optString("event")) {
            "ready", "alignment" -> Unit
            "audio" -> {
                val encoded = message.optString("audio")
                if (encoded.isNotEmpty()) {
                    audio.write(Base64.getDecoder().decode(encoded))
                }
            }
            "final" -> {
                if (message.optBoolean("is_final", false) &&
                    message.optString("reason") == DOUBAO_V3_FINAL_CLOSED
                ) {
                    finished = true
                }
            }
            "error" -> throw doubaoV3ErrorFailure(message.optJSONObject("error"))
        }
    }

    fun end() {
        audio.end(finished)
    }
}

internal suspend fun streamDoubaoV3(
    settings: SpeechSettings,
    credentials: SpeechCredentials,
    chunks: List<String>,
    onAudio: (ByteArray) -> Unit,
) = coroutineScope {
    val request = doubaoV3StreamRequest(settings, credentials.doubaoTts)
    SpeechSocket(request, onErrorResponse = ::parseDoubaoV3HttpError).use { socket ->
        socket.awaitReady()
        val ready = CompletableDeferred<Unit>()
        val sender = launch {
            ready.await()
            chunks.forEach { chunk ->
                if (chunk.isNotBlank()) {
                    socket.text(JSONObject().put("event", "text").put("content", chunk).toString())
                }
            }
            socket.text(JSONObject().put("event", "close").toString())
        }
        socket.text(doubaoV3InitEvent(settings, UUID.randomUUID().toString()).toString())
        var audioBytes = 0L
        try {
            for (bytes in socket.messages) {
                val message = JSONObject(bytes.toString(Charsets.UTF_8))
                when (message.optString("event")) {
                    "ready" -> ready.complete(Unit)
                    "alignment" -> Unit
                    "audio" -> {
                        val encoded = message.optString("audio")
                        if (encoded.isNotEmpty()) {
                            val decoded = Base64.getDecoder().decode(encoded)
                            val next = audioBytes + decoded.size
                            if (next > DOUBAO_V3_MAX_AUDIO_BYTES) {
                                throw SpeechFailure(SpeechErrorCode.PROTOCOL, "语音音频格式或长度无效")
                            }
                            audioBytes = next
                            onAudio(decoded)
                        }
                    }
                    "error" -> throw doubaoV3ErrorFailure(message.optJSONObject("error"))
                    "final" -> {
                        if (message.optBoolean("is_final", false) &&
                            message.optString("reason") == DOUBAO_V3_FINAL_CLOSED
                        ) {
                            if (audioBytes == 0L) {
                                throw SpeechFailure(SpeechErrorCode.PROTOCOL, "语音音频不完整，请重试")
                            }
                            return@coroutineScope
                        }
                    }
                }
            }
            throw SpeechFailure(SpeechErrorCode.PROTOCOL, "豆包语音合成连接提前结束")
        } finally {
            sender.cancel()
        }
    }
}

/**
 * 解析豆包 3.0 非 2xx 响应中的结构化错误码。
 * 严格遵循脱敏红线：仅读取白名单/标识符形式的 code 与 type，不透传服务端原始 message。
 */
internal fun parseDoubaoV3HttpError(status: Int, body: String): SpeechFailure? {
    val json = runCatching { JSONObject(body) }.getOrNull()
    if (json != null) {
        val errorObj = json.optJSONObject("error")
        if (errorObj != null || json.optString("event") == "error") {
            return doubaoV3ErrorFailure(errorObj, httpStatus = status)
        }
        val legacyCode = extractDoubaoNumericCode(json)
        if (legacyCode != 0) {
            return doubaoV2CodeFailure(legacyCode)
        }
    }
    if (status == 402) {
        return SpeechFailure(SpeechErrorCode.RATE_LIMITED, "豆包语音服务余额不足，请检查账号额度")
    }
    return null
}

internal fun doubaoV3ErrorFailure(errorObj: JSONObject?, httpStatus: Int? = null): SpeechFailure {
    val rawCode = errorObj?.optString("code").orEmpty().trim()
    val rawType = errorObj?.optString("type").orEmpty().trim()
    val safeCode = rawCode.takeIf { SAFE_DOUBAO_ERROR_CODE.matches(it) }
    return when (safeCode) {
        "invalid_api_key", "missing_api_key", "invalid_authorization_header", "unauthorized" -> SpeechFailure(
            SpeechErrorCode.AUTHENTICATION,
            "豆包 API Key 无效或格式错误，请检查凭据",
        )
        "voice_access_denied" -> SpeechFailure(
            SpeechErrorCode.AUTHENTICATION,
            "当前账号无权使用该豆包音色（voice_access_denied）",
        )
        "model_access_denied" -> SpeechFailure(
            SpeechErrorCode.AUTHENTICATION,
            "当前账号未开通该豆包模型权限（model_access_denied）",
        )
        "forbidden", "insufficient_permissions" -> SpeechFailure(
            SpeechErrorCode.AUTHENTICATION,
            "当前账号无该豆包服务权限（$safeCode）",
        )
        "insufficient_credits" -> SpeechFailure(
            SpeechErrorCode.RATE_LIMITED,
            "豆包语音服务余额不足，请检查账号额度",
        )
        "voice_not_found", "invalid_voice_id" -> SpeechFailure(
            SpeechErrorCode.CONFIGURATION,
            "未找到该豆包音色，请检查音色 ID 是否匹配 3.0",
        )
        "model_not_found", "unsupported_model" -> SpeechFailure(
            SpeechErrorCode.CONFIGURATION,
            "当前豆包模型不可用，请检查模型 ID 配置",
        )
        "rate_limit_exceeded", "concurrent_limit_exceeded" -> SpeechFailure(
            SpeechErrorCode.RATE_LIMITED,
            "豆包语音服务请求过于频繁或并发已达上限，请稍后重试",
        )
        "invalid_parameters",
        "missing_required_field",
        "invalid_voice_settings",
        "invalid_output_format",
        "text_too_long",
        "empty_text",
        "invalid_text",
        "bad_request",
        "malformed_json",
        "invalid_content_type",
        "request_too_large",
        -> SpeechFailure(
            SpeechErrorCode.CONFIGURATION,
            "豆包语音合成参数无效（$safeCode）",
        )
        else -> when {
            rawType == "authentication_error" || rawType == "authorization_error" || httpStatus in setOf(401, 403) ->
                SpeechFailure(
                    SpeechErrorCode.AUTHENTICATION,
                    if (safeCode != null) {
                        "当前账号无该豆包服务权限（$safeCode）"
                    } else {
                        "语音服务认证失败，请检查凭据和服务权限"
                    },
                )
            rawType == "payment_required" || httpStatus == 402 -> SpeechFailure(
                SpeechErrorCode.RATE_LIMITED,
                "豆包语音服务余额不足，请检查账号额度",
            )
            rawType == "rate_limit_error" || httpStatus == 429 -> SpeechFailure(
                SpeechErrorCode.RATE_LIMITED,
                "豆包语音服务请求过于频繁或并发已达上限，请稍后重试",
            )
            safeCode != null -> SpeechFailure(
                SpeechErrorCode.SERVER,
                "豆包语音合成失败（$safeCode）",
            )
            else -> SpeechFailure(
                SpeechErrorCode.SERVER,
                "豆包语音合成失败，请检查音色和服务配置",
            )
        }
    }
}

/** 解析豆包 2.0 HTTP/WS 非 2xx 响应中的数字业务码（如 45000030、55000000），不透传原始 message。 */
internal fun parseDoubaoV2HttpError(status: Int, body: String): SpeechFailure? {
    val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
    val code = extractDoubaoNumericCode(json)
    return if (code != 0) doubaoV2CodeFailure(code) else null
}

internal fun doubaoV2CodeFailure(code: Int): SpeechFailure = when (code) {
    45000030 -> SpeechFailure(
        SpeechErrorCode.AUTHENTICATION,
        "豆包资源未授权或资源 ID 无效（45000030），请检查服务开通状态与模型版本",
    )
    45000000 -> SpeechFailure(
        SpeechErrorCode.AUTHENTICATION,
        "豆包音色或资源鉴权失败（45000000），请检查音色权限与模型版本",
    )
    55000000 -> SpeechFailure(
        SpeechErrorCode.SERVER,
        "豆包语音合成失败（55000000），请检查音色与模型版本是否匹配",
    )
    else -> SpeechFailure(
        SpeechErrorCode.SERVER,
        "豆包语音合成失败（$code）",
    )
}

private fun extractDoubaoNumericCode(json: JSONObject): Int {
    val headerCode = json.optJSONObject("header")?.optInt("code", 0) ?: 0
    if (headerCode != 0) return headerCode
    return json.optInt("code", 0)
}
