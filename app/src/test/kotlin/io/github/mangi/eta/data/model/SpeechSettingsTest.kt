package io.github.mangi.eta.data.model

import io.github.mangi.eta.agent.voice.SpeechFailure
import io.github.mangi.eta.agent.voice.validateSpeechSettings
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class SpeechSettingsTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test fun oldSettingsPreserveSystemRecognitionAndSilentOutput() {
        val config = json.decodeFromString<SpeechSettings>("{}")
        assertEquals(AsrProvider.SYSTEM, config.asr)
        assertEquals(TtsProvider.SYSTEM, config.tts)
        assertFalse(config.autoSpeak)
        // 语音输入默认关闭：SpeechSettingsStore 里有一次性的 recognition_default_off 迁移，
        // 会把老用户残留的 true 主动改回 false，所以这里的默认值必须是 false。
        assertFalse(config.recognitionEnabled)
        // 关闭状态下 validate 必须直接放行，不能因为没配凭据就报错。
        validateSpeechSettings(config, SpeechCredentials(), synthesis = false)
    }

    @Test fun legacySettingsFromRetiredProvidersDecodeWithoutLosingOtherFields() {
        // 旧版本可能存着已下线服务名；解码必须不抛错，且其余配置原样保留。
        val old = json.decodeFromString<SpeechSettings>(
            """{"asr":"MIMO","tts":"MIMO","chatAutoSpeak":true,"speechRate":1.25}""",
        )
        assertEquals(AsrProvider.MIMO, old.asr)
        assertEquals(TtsProvider.MIMO, old.tts)
        assertTrue(old.chatAutoSpeak)
        assertEquals(1.25f, old.speechRate, 0.001f)
        assertEquals(MimoAsrConfig(), old.mimoAsr)
        assertEquals(MimoTtsConfig(), old.mimoTts)
    }

    @Test fun switchingServicesPreservesIndependentConfigurations() {
        val config = SpeechSettings(
            asr = AsrProvider.MIMO,
            tts = TtsProvider.MIMO,
            mimoAsr = MimoAsrConfig(language = MimoAsrLanguage.CHINESE),
            mimoTts = MimoTtsConfig(voice = "茉莉", style = "自然"),
        )
        val changed = config.copy(asr = AsrProvider.SYSTEM, tts = TtsProvider.NONE)
        assertEquals(changed, json.decodeFromString<SpeechSettings>(json.encodeToString(changed)))
        assertEquals(config.mimoAsr, changed.mimoAsr)
        assertEquals(config.mimoTts, changed.mimoTts)
    }

    @Test fun selectedMimoProviderRequiresItsOwnCredentialsWithoutFallback() {
        // 识别默认关闭，校验会直接放行；要验证凭据约束必须显式打开 recognitionEnabled。
        assertThrows(SpeechFailure::class.java) {
            validateSpeechSettings(
                SpeechSettings(asr = AsrProvider.MIMO, recognitionEnabled = true),
                SpeechCredentials(),
                false,
            )
        }
        validateSpeechSettings(
            SpeechSettings(asr = AsrProvider.MIMO, recognitionEnabled = true),
            SpeechCredentials(mimoAsr = "test"),
            false,
        )
        assertThrows(SpeechFailure::class.java) {
            validateSpeechSettings(SpeechSettings(tts = TtsProvider.MIMO), SpeechCredentials(mimoAsr = "test"), true)
        }
        validateSpeechSettings(SpeechSettings(tts = TtsProvider.MIMO), SpeechCredentials(mimoTts = "test"), true)
    }

    @Test fun systemProviderNeedsNoCredentialsOrAddress() {
        validateSpeechSettings(SpeechSettings(asr = AsrProvider.SYSTEM), SpeechCredentials(), synthesis = false)
        validateSpeechSettings(SpeechSettings(tts = TtsProvider.SYSTEM), SpeechCredentials(), synthesis = true)
        validateSpeechSettings(SpeechSettings(tts = TtsProvider.NONE), SpeechCredentials(), synthesis = false)
    }

    @Test fun mimoRejectsInsecureOrPollutedBaseUrls() {
        for (url in listOf(
            "http://example.invalid/v1",
            "https://key@example.invalid/v1",
            "https://example.invalid/v1?key=secret",
            "not-a-url",
        )) {
            assertEquals(SpeechErrorCodeExpectation.CONFIGURATION, runCatching {
                validateSpeechSettings(
                    SpeechSettings(
                        asr = AsrProvider.MIMO,
                        mimoAsr = MimoAsrConfig(baseUrl = url),
                        recognitionEnabled = true,
                    ),
                    SpeechCredentials(mimoAsr = "test"),
                    synthesis = false,
                )
            }.exceptionOrNull()?.let { (it as SpeechFailure).code })
        }
    }

    @Test fun mimoStyleLengthIsBounded() {
        assertThrows(SpeechFailure::class.java) {
            validateSpeechSettings(
                SpeechSettings(tts = TtsProvider.MIMO, mimoTts = MimoTtsConfig(style = "字".repeat(501))),
                SpeechCredentials(mimoTts = "test"),
                synthesis = true,
            )
        }
    }

    @Test fun credentialsAreRedactedAndNeverPartOfSettings() {
        val secrets = SpeechCredentials(mimoAsr = "private-key")
        assertFalse(secrets.toString().contains("private-key"))
        val updated = secrets.withValue(SpeechCredentialField.MIMO_TTS, "other-key")
        assertEquals("private-key", updated.mimoAsr)
        assertEquals("other-key", updated.mimoTts)
        assertFalse(json.encodeToString(SpeechSettings()).contains("private-key"))
    }

    @Test fun disablingRecognitionPreservesProviderConfigurationAndPlayback() {
        val original = SpeechSettings(
            asr = AsrProvider.MIMO,
            tts = TtsProvider.MIMO,
            refineTranscript = true,
            autoSpeak = true,
            mimoAsr = MimoAsrConfig(language = MimoAsrLanguage.ENGLISH),
        )
        val disabled = original.copy(recognitionEnabled = false)
        val restored = json.decodeFromString<SpeechSettings>(json.encodeToString(disabled))
        assertFalse(restored.recognitionEnabled)
        // 只比较「除识别开关以外」的字段：original 未显式设置 recognitionEnabled，
        // 取默认值 false，与 restored 相同，不能再用 copy(recognitionEnabled = true) 反向对齐。
        assertEquals(original, restored)
        // 识别关闭时不做识别侧校验；播报仍需要凭据。
        validateSpeechSettings(restored, SpeechCredentials(), synthesis = false)
        assertThrows(SpeechFailure::class.java) {
            validateSpeechSettings(restored, SpeechCredentials(), synthesis = true)
        }
    }

    private object SpeechErrorCodeExpectation {
        val CONFIGURATION = io.github.mangi.eta.agent.voice.SpeechErrorCode.CONFIGURATION
    }
}
