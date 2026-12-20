package com.mystar.agent.tree

import com.mystar.agent.service.AccessibilityConnection
import com.mystar.agent.service.AccessibilityDisconnectedException
import com.mystar.agent.service.AgentAccessibilityService
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UiStabilizerTest {

    @Test
    fun waitForStable_noNewEvents_returnsQuietAfterQuietWindow() = runTest {
        val stabilizer = UiStabilizer(
            quietWindowMs = 600L,
            pollIntervalMs = 100L,
            hardTimeoutMs = 5_000L,
            clockMs = { testScheduler.currentTime },
        )

        val result = stabilizer.waitForStable { 0L }

        assertEquals(StabilizeOutcome.QUIET, result)
        assertEquals(600L, testScheduler.currentTime)
    }

    @Test
    fun waitForStable_eventMidWait_resetsQuietWindow() = runTest {
        var lastEvent = 0L
        val stabilizer = UiStabilizer(
            quietWindowMs = 500L,
            pollIntervalMs = 100L,
            hardTimeoutMs = 5_000L,
            clockMs = { testScheduler.currentTime },
        )

        val deferred = async { stabilizer.waitForStable { lastEvent } }
        advanceTimeBy(300L)
        runCurrent()
        lastEvent = testScheduler.currentTime // 300ms에 새 UI 이벤트 발생

        val result = deferred.await()

        assertEquals(StabilizeOutcome.QUIET, result)
        assertEquals(800L, testScheduler.currentTime)
    }

    @Test
    fun waitForStable_continuousEvents_returnsHardTimeout() = runTest {
        val stabilizer = UiStabilizer(
            quietWindowMs = 500L,
            pollIntervalMs = 100L,
            hardTimeoutMs = 1_000L,
            clockMs = { testScheduler.currentTime },
        )

        // 매 시점마다 방금 이벤트가 발생한 것처럼 반환
        val result = stabilizer.waitForStable { testScheduler.currentTime }

        assertEquals(StabilizeOutcome.HARD_TIMEOUT, result)
        assertEquals(1_000L, testScheduler.currentTime)
    }

    @Test
    fun waitForStable_whenCancelled_propagatesCancellation() = runTest {
        val stabilizer = UiStabilizer(
            quietWindowMs = 500L,
            pollIntervalMs = 100L,
            hardTimeoutMs = 5_000L,
            clockMs = { testScheduler.currentTime },
        )

        val job = launch { stabilizer.waitForStable { testScheduler.currentTime } }
        advanceTimeBy(200L)
        runCurrent()
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
    }

    @Test(expected = AccessibilityDisconnectedException::class)
    fun providerCapture_whenDisconnected_throws() {
        val connection = AccessibilityConnection<AgentAccessibilityService>()
        val provider = AccessibilityScreenTreeProvider(connection)

        provider.capture(TreeMode.COMPRESSED)
    }

    @Test(expected = AccessibilityDisconnectedException::class)
    fun providerWaitForStable_whenDisconnected_throws() = runTest {
        val connection = AccessibilityConnection<AgentAccessibilityService>()
        val provider = AccessibilityScreenTreeProvider(connection)

        provider.waitForStable()
    }
}
