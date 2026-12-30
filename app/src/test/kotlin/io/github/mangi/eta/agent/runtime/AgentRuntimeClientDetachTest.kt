package io.github.mangi.eta.agent.runtime

import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.core.AgentLogger
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentRuntimeClientDetachTest {
    private val noOpLogger = object : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }

    @Test
    fun interruptingRunWaitDetachesWithoutCancellingRuntimeRun() {
        val serviceThread = HandlerThread("fake-runtime-run").apply { start() }
        try {
            val receivedWhats = CopyOnWriteArrayList<Int>()
            val startedLatch = CountDownLatch(1)
            val replyToRef = AtomicReference<Messenger?>()
            val serviceMessenger = Messenger(object : Handler(serviceThread.looper) {
                override fun handleMessage(msg: Message) {
                    receivedWhats += msg.what
                    if (msg.what == AgentRuntimeWire.MSG_START_RUN) {
                        replyToRef.set(msg.replyTo)
                        startedLatch.countDown()
                    }
                }
            })
            val leaseClosed = AtomicBoolean(false)
            val client = AgentRuntimeClient(
                context = RuntimeEnvironment.getApplication(),
                logger = noOpLogger,
                acquireLease = {
                    AgentRuntimeConnection.Lease(serviceMessenger) { leaseClosed.set(true) }
                },
            )
            val observedEvents = CopyOnWriteArrayList<AgentEvent>()
            val outcomeRef = AtomicReference<AgentRuntimeClient.RunOutcome?>()
            val interruptedFlagAfterReturn = AtomicBoolean(false)
            val worker = Thread {
                outcomeRef.set(
                    client.run(sampleRequest("run-detach-1")) { event ->
                        observedEvents += event
                    },
                )
                interruptedFlagAfterReturn.set(Thread.currentThread().isInterrupted)
            }.apply { start() }

            assertTrue(startedLatch.await(3, TimeUnit.SECONDS))
            worker.interrupt()
            worker.join(3_000)
            assertFalse(worker.isAlive)
            assertTrue(leaseClosed.get())
            assertTrue(interruptedFlagAfterReturn.get())
            assertEquals(AgentRuntimeClient.RunOutcome.Detached, outcomeRef.get())

            // 等待服务端 Looper 排空，确保没有补发 MSG_CANCEL。
            val drainLatch = CountDownLatch(1)
            Handler(serviceThread.looper).post { drainLatch.countDown() }
            assertTrue(drainLatch.await(3, TimeUnit.SECONDS))
            assertEquals(listOf(AgentRuntimeWire.MSG_START_RUN), receivedWhats.toList())

            // 脱离后晚到的事件不得再投递给已脱离的观察者回调。
            replyToRef.get()!!.send(
                Message.obtain(null, AgentRuntimeWire.MSG_EVENT).apply {
                    data = AgentRuntimeWire.eventToBundle(AgentEvent.RoundStarted(round = 1, messageCount = 1))
                },
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(observedEvents.isEmpty())
        } finally {
            serviceThread.quitSafely()
        }
    }

    @Test
    fun terminalLatchTimeoutDetachesInsteadOfWaitingForever() {
        val serviceThread = HandlerThread("fake-runtime-silent").apply { start() }
        try {
            val serviceMessenger = Messenger(object : Handler(serviceThread.looper) {
                override fun handleMessage(msg: Message) = Unit // 永不回终态
            })
            val leaseClosed = AtomicBoolean(false)
            val client = AgentRuntimeClient(
                context = RuntimeEnvironment.getApplication(),
                logger = noOpLogger,
                acquireLease = {
                    AgentRuntimeConnection.Lease(serviceMessenger) { leaseClosed.set(true) }
                },
            )
            val startedAt = System.currentTimeMillis()
            val outcome = client.run(sampleRequest("run-timeout-1"), terminalTimeoutMs = 200L) { }
            val elapsed = System.currentTimeMillis() - startedAt
            assertEquals(AgentRuntimeClient.RunOutcome.Detached, outcome)
            assertTrue(leaseClosed.get())
            assertTrue("latch 超时应在上限附近返回，实际 ${elapsed}ms", elapsed < 3_000)
        } finally {
            serviceThread.quitSafely()
        }
    }

    private fun sampleRequest(runId: String) = AgentRuntimeWire.RunRequest(
        runId = runId,
        prompt = "继续执行",
        config = AgentModelClient.ModelConfig(
            baseUrl = "https://example.invalid/v1",
            apiKey = "test-key",
            model = "test-model",
            systemPrompt = "",
        ),
        images = emptyList(),
        history = emptyList(),
    )
}
