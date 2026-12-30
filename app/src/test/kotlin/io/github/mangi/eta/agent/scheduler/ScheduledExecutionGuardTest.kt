package io.github.mangi.eta.agent.scheduler

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduledExecutionGuardTest {

    @Test
    fun concurrentDoubleTriggerOnlyOneClaims() {
        val registry = ScheduledExecutionRegistry<String>()
        val threads = 16
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val wins = AtomicInteger(0)
        repeat(threads) { index ->
            pool.execute {
                start.await()
                if (registry.claim("task-1", "run-$index")) wins.incrementAndGet()
                done.countDown()
            }
        }
        start.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals(1, wins.get())
        assertTrue(registry.contains("task-1"))
    }

    @Test
    fun loserReleaseDoesNotRemoveWinner() {
        val registry = ScheduledExecutionRegistry<String>()
        assertTrue(registry.claim("task-1", "winner"))
        assertFalse(registry.claim("task-1", "loser"))
        // 落败者清理路径不得删掉胜者条目（remove(key, value) 语义）。
        assertFalse(registry.release("task-1", "loser"))
        assertSame("winner", registry.get("task-1"))
        assertTrue(registry.release("task-1", "winner"))
        assertFalse(registry.contains("task-1"))
        // 释放后可再次占坑（下一次触发）。
        assertTrue(registry.claim("task-1", "next"))
    }

    @Test
    fun terminalGateOnlyFirstWriterWins() {
        val gate = ScheduledTerminalGate()
        assertTrue(gate.tryClaim())
        assertFalse(gate.tryClaim())
        assertTrue(gate.isClaimed)
    }

    @Test
    fun lateResultAfterTimeoutTerminalIsIgnored() {
        val gate = ScheduledTerminalGate()
        // 看门狗超时先写 TIMEOUT 终态。
        val timeoutWroteTerminal = gate.tryClaim()
        // 宽限期后迟到的正常结果再想写终态，必须被拒。
        val lateResultWroteTerminal = gate.tryClaim()
        assertTrue(timeoutWroteTerminal)
        assertFalse(lateResultWroteTerminal)
    }

    @Test
    fun detachedTerminalCompetesWithCompletion() {
        val gate = ScheduledTerminalGate()
        // Detached 补终态先到，之后崩溃/完成路径不得重复写。
        assertTrue(gate.tryClaim())
        assertFalse(gate.tryClaim())
    }
}
