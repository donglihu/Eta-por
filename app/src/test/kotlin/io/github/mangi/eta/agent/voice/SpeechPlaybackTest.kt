package io.github.mangi.eta.agent.voice

import android.app.Application
import android.os.Looper
import io.github.mangi.eta.data.model.DoubaoSpeechConfig
import io.github.mangi.eta.data.model.MimoTtsConfig
import io.github.mangi.eta.data.provider.SpeechModelCatalog
import io.github.mangi.eta.data.model.SpeechCredentials
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.TtsProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import io.github.mangi.eta.testsupport.EtaRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(EtaRobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SpeechPlaybackTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val outputs = mutableListOf<FakeOutput>()
    private var canceled = 0
    private val playback = SpeechPlaybackController(
        context, scope,
        synthesize = { _, _, _, audio ->
            try { audio(byteArrayOf(1, 2)); awaitCancellation() } finally { canceled++ }
        },
        createOutput = { FakeOutput().also(outputs::add) },
    )

    @After fun close() { playback.stop(); scope.cancel() }

    private fun start(id: String) {
        playback.speak(id, "回答正文", mimoSettings(), SpeechCredentials(mimoTts = "test-key"))
        val deadline = System.nanoTime() + 3_000_000_000
        while (playback.state.value.loading && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1)
        }
        assertNull(playback.state.value.error)
        assertFalse(playback.state.value.loading)
        assertEquals(id, playback.state.value.messageId)
    }

    @Test fun newPlaybackCancelsOldSynthesisAndClosesItsPlayer() {
        start("old")
        start("new")
        assertEquals(1, canceled)
        assertTrue(outputs.first().closed)
        assertFalse(outputs.last().closed)
        playback.stop()
        assertEquals(2, canceled)
    }

    @Test fun segmentsAreRequestedInOrderAndStopAtEnd() {
        val output = FakeOutput()
        val segments = java.util.concurrent.CopyOnWriteArrayList<String>()
        val release = java.util.concurrent.CountDownLatch(1)
        val controller = SpeechPlaybackController(
            context, scope,
            synthesize = { _, _, text, audio ->
                segments += text
                audio(byteArrayOf(1, 2))
                if (segments.size >= SpeechText.chunks(SpeechText.readable("第一句。第二句。")).size) release.countDown()
                awaitCancellation()
            },
            createOutput = { output },
        )
        try {
            controller.speak("short", "第一句。第二句。", mimoSettings(), SpeechCredentials(mimoTts = "test-key"))
            idleUntil { output.finished }
            assertEquals(SpeechText.chunks(SpeechText.readable("第一句。第二句。")), segments)
            assertNull(controller.state.value.error)
        } finally { release.countDown(); controller.stop() }
    }

    @Test fun synthesisFailureReportsErrorWithoutRetrying() {
        val output = FakeOutput()
        var attempts = 0
        val controller = SpeechPlaybackController(
            context, scope,
            synthesize = { _, _, _, audio ->
                attempts++
                audio(byteArrayOf(1, 2))
                throw SpeechFailure(SpeechErrorCode.NETWORK, "连接中断")
            },
            createOutput = { output },
        )
        try {
            speakUntilClosed(controller, output, "回答正文。".repeat(150))
            assertEquals(1, attempts)
            assertEquals("连接中断", controller.state.value.error)
            assertFalse(output.finished)
        } finally { controller.stop() }
    }

    @Test fun systemProviderUsesLocalEngineAndNeverCallsCloudSynthesis() {
        val output = FakeOutput()
        var cloudCalls = 0
        val controller = SpeechPlaybackController(
            context, scope,
            synthesize = { _, _, _, _ -> cloudCalls++ },
            createOutput = { output },
        )
        try {
            // 系统引擎分支在 Robolectric 下会报错，这里只断言它没有落入云端合成。
            controller.speak("system", "短句。", SpeechSettings(tts = TtsProvider.SYSTEM), SpeechCredentials())
            val deadline = System.nanoTime() + 3_000_000_000
            while (controller.state.value.loading && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(1)
            }
            assertEquals(0, cloudCalls)
            assertFalse(output.finished)
        } finally { controller.stop() }
    }

    @Test fun disabledPlaybackRejectsWithoutSynthesis() {
        var calls = 0
        val controller = SpeechPlaybackController(
            context, scope,
            synthesize = { _, _, _, _ -> calls++ },
            createOutput = { FakeOutput() },
        )
        try {
            controller.speak("none", "回答正文", SpeechSettings(tts = TtsProvider.NONE), SpeechCredentials())
            idleUntil { controller.state.value.error != null }
            assertEquals(0, calls)
            assertNotNull(controller.state.value.error)
        } finally { controller.stop() }
    }

    private fun mimoSettings(voice: String = "mimo_default") = SpeechSettings(
        tts = TtsProvider.MIMO,
        mimoTts = MimoTtsConfig(voice = voice),
    )

    private fun idleUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 3_000_000_000
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1)
        }
    }

    private fun speakUntilClosed(
        controller: SpeechPlaybackController,
        output: FakeOutput,
        text: String,
    ) {
        controller.speak("stream", text, mimoSettings(), SpeechCredentials(mimoTts = "test-key"))
        idleUntil { output.closed }
    }

    private class FakeOutput : SpeechAudioOutput {
        var closed = false
        var finished = false
        override fun write(bytes: ByteArray) { check(!closed) }
        override fun finish() { check(!closed); finished = true }
        override fun drained(): Boolean { check(finished); return true }
        override fun close() { closed = true }
    }

    @Test fun streamingSessionReceivesWholeAnswerOnce() {
        val output = FakeOutput()
        val sessions = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val segments = java.util.concurrent.atomic.AtomicInteger()
        val controller = SpeechPlaybackController(
            context, scope,
            streamSynthesize = { _, _, chunks, audio -> sessions += chunks; audio(byteArrayOf(1, 2)) },
            synthesize = { _, _, _, _ -> segments.incrementAndGet() },
            createOutput = { output },
        )
        try {
            val text = "很长的回答。".repeat(250)
            speakDoubaoUntilClosed(controller, output, text)
            assertEquals(1, sessions.size)
            assertEquals(SpeechText.chunks(SpeechText.readable(text)), sessions.single())
            assertEquals(0, segments.get())
            assertTrue(output.finished)
            assertNull(controller.state.value.error)
        } finally { controller.stop() }
    }

    @Test fun streamingFailureBeforeAudioFallsBackToSegments() {
        val output = FakeOutput()
        val segments = java.util.concurrent.atomic.AtomicInteger()
        val controller = SpeechPlaybackController(
            context, scope,
            streamSynthesize = { _, _, _, _ -> throw SpeechFailure(SpeechErrorCode.NETWORK, "unavailable") },
            synthesize = { _, _, _, audio -> segments.incrementAndGet(); audio(byteArrayOf(1, 2)) },
            createOutput = { output },
        )
        try {
            speakDoubaoUntilClosed(controller, output, "第一句。第二句。")
            assertEquals(1, segments.get())
            assertTrue(output.finished)
            assertNull(controller.state.value.error)
        } finally { controller.stop() }
    }

    @Test fun streamingAuthOrConfigFailureDoesNotFallBackToSegments() {
        for (code in listOf(SpeechErrorCode.AUTHENTICATION, SpeechErrorCode.CONFIGURATION, SpeechErrorCode.RATE_LIMITED)) {
            val output = FakeOutput()
            val segments = java.util.concurrent.atomic.AtomicInteger()
            val controller = SpeechPlaybackController(
                context, scope,
                streamSynthesize = { _, _, _, _ -> throw SpeechFailure(code, "terminal-$code") },
                synthesize = { _, _, _, audio -> segments.incrementAndGet(); audio(byteArrayOf(1, 2)) },
                createOutput = { output },
            )
            try {
                speakDoubaoUntilClosed(controller, output, "第一句。第二句。")
                assertEquals(0, segments.get())
                assertEquals("terminal-$code", controller.state.value.error)
                assertFalse(output.finished)
            } finally { controller.stop() }
        }
    }

    @Test fun streamingFailureAfterAudioReportsErrorWithoutRestarting() {
        val output = FakeOutput()
        val segments = java.util.concurrent.atomic.AtomicInteger()
        val controller = SpeechPlaybackController(
            context, scope,
            streamSynthesize = { _, _, _, audio ->
                audio(byteArrayOf(1, 2))
                throw SpeechFailure(SpeechErrorCode.NETWORK, "dropped")
            },
            synthesize = { _, _, _, audio -> segments.incrementAndGet(); audio(byteArrayOf(1, 2)) },
            createOutput = { output },
        )
        try {
            speakDoubaoUntilClosed(controller, output, "第一句。第二句。")
            assertEquals(0, segments.get())
            assertEquals("dropped", controller.state.value.error)
        } finally { controller.stop() }
    }

    private fun doubaoSettings() = SpeechSettings(
        tts = TtsProvider.DOUBAO,
        doubaoTts = DoubaoSpeechConfig(resourceId = SpeechModelCatalog.DOUBAO_TTS_3_MODEL_ID),
        doubaoVoice = "multi_female_tuanzi_v3_uranus_bigtts",
    )

    private fun speakDoubaoUntilClosed(
        controller: SpeechPlaybackController,
        output: FakeOutput,
        text: String,
    ) {
        controller.speak("stream", text, doubaoSettings(), SpeechCredentials(doubaoTts = "test-key"))
        idleUntil { output.closed }
    }
}
