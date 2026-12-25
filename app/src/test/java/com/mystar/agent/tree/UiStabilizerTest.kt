package com.mystar.agent.tree

import com.mystar.agent.service.AccessibilityConnection
import com.mystar.agent.service.AccessibilityDisconnectedException
import com.mystar.agent.service.AgentAccessibilityService
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UiStabilizerTest {

    @Test
    fun waitForStable_consecutiveIdenticalFingerprints_returnsQuiet() = runTest {
        val stabilizer = UiStabilizer(
            pollIntervalMs = 200L,
            matchCount = 4,
            hardTimeoutMs = 15_000L,
            clockMs = { testScheduler.currentTime },
        )
        val stable = SettleSnapshot(fingerprint = "\"홈\" tap\n", meaningfulCount = 1, hasProgress = false)

        val result = stabilizer.waitForStable { stable }

        assertEquals(StabilizeOutcome.QUIET, result)
        // 4회 일치: t=0, 200, 400, 600ms
        assertEquals(600L, testScheduler.currentTime)
    }

    @Test
    fun waitForStable_fingerprintChangesMidway_resetsStreak() = runTest {
        var polls = 0
        val stabilizer = UiStabilizer(
            pollIntervalMs = 200L,
            matchCount = 3,
            hardTimeoutMs = 15_000L,
            clockMs = { testScheduler.currentTime },
        )

        val result = stabilizer.waitForStable {
            polls++
            if (polls <= 2) {
                SettleSnapshot(fingerprint = "\"로딩 전\"\n", meaningfulCount = 1, hasProgress = false)
            } else {
                SettleSnapshot(fingerprint = "\"완료 화면\" tap\n", meaningfulCount = 2, hasProgress = false)
            }
        }

        assertEquals(StabilizeOutcome.QUIET, result)
        assertEquals(5, polls)
        assertEquals(800L, testScheduler.currentTime)
    }

    @Test
    fun waitForStable_nullOrEmptySnapshot_waitsUntilMeaningful() = runTest {
        var polls = 0
        val stabilizer = UiStabilizer(
            pollIntervalMs = 200L,
            matchCount = 2,
            hardTimeoutMs = 5_000L,
            clockMs = { testScheduler.currentTime },
        )

        val result = stabilizer.waitForStable {
            polls++
            when (polls) {
                1 -> null
                2 -> SettleSnapshot(fingerprint = "", meaningfulCount = 0, hasProgress = false)
                else -> SettleSnapshot(fingerprint = "\"배달의민족\" tap\n", meaningfulCount = 1, hasProgress = false)
            }
        }

        assertEquals(StabilizeOutcome.QUIET, result)
        assertEquals(4, polls)
        assertEquals(600L, testScheduler.currentTime)
    }

    @Test
    fun waitForStable_progressPresent_waitsUntilProgressDisappears() = runTest {
        var polls = 0
        val stabilizer = UiStabilizer(
            pollIntervalMs = 200L,
            matchCount = 2,
            hardTimeoutMs = 5_000L,
            clockMs = { testScheduler.currentTime },
        )

        val result = stabilizer.waitForStable {
            polls++
            if (polls <= 2) {
                SettleSnapshot(fingerprint = "\"로딩\" progress\n", meaningfulCount = 2, hasProgress = true)
            } else {
                SettleSnapshot(fingerprint = "\"메뉴 목록\" tap\n", meaningfulCount = 3, hasProgress = false)
            }
        }

        assertEquals(StabilizeOutcome.QUIET, result)
        assertEquals(4, polls)
        assertEquals(600L, testScheduler.currentTime)
    }

    @Test
    fun waitForStable_continuousChanges_returnsHardTimeout() = runTest {
        var polls = 0
        val stabilizer = UiStabilizer(
            pollIntervalMs = 200L,
            matchCount = 4,
            hardTimeoutMs = 1_000L,
            clockMs = { testScheduler.currentTime },
        )

        val result = stabilizer.waitForStable {
            polls++
            SettleSnapshot(fingerprint = "\"변화 $polls\"\n", meaningfulCount = 1, hasProgress = false)
        }

        assertEquals(StabilizeOutcome.HARD_TIMEOUT, result)
        assertEquals(1_000L, testScheduler.currentTime)
    }

    @Test
    fun waitForStable_whenCancelled_propagatesCancellation() = runTest {
        val stabilizer = UiStabilizer(
            pollIntervalMs = 200L,
            matchCount = 4,
            hardTimeoutMs = 15_000L,
            clockMs = { testScheduler.currentTime },
        )

        val job = launch {
            stabilizer.waitForStable {
                SettleSnapshot(fingerprint = "", meaningfulCount = 0, hasProgress = false)
            }
        }
        advanceTimeBy(300L)
        runCurrent()
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
    }

    @Test
    fun buildSettleSnapshot_detectsMeaningfulNodesAndProgressBar() {
        val root = TreeNodeData(
            className = "android.widget.FrameLayout",
            bounds = NodeBounds(0, 0, 1080, 2400),
            isVisibleToUser = true,
            children = listOf(
                TreeNodeData(
                    className = "android.widget.TextView",
                    text = "주문하기",
                    bounds = NodeBounds(100, 100, 300, 200),
                    isVisibleToUser = true,
                    isClickable = true,
                ),
                TreeNodeData(
                    className = "android.widget.ProgressBar",
                    bounds = NodeBounds(400, 400, 500, 500),
                    isVisibleToUser = true,
                ),
                TreeNodeData(
                    className = "android.widget.TextView",
                    text = "화면 밖",
                    bounds = NodeBounds(2000, 100, 2200, 200),
                    isVisibleToUser = true,
                ),
            ),
        )

        val snapshot = ScreenTreeBuilder.buildSettleSnapshot(root, 1080, 2400)
        assertNotNull(snapshot)
        assertEquals(2, snapshot!!.meaningfulCount)
        assertTrue(snapshot.hasProgress)
        assertTrue(snapshot.fingerprint.contains("\"주문하기\" tap"))
        assertTrue(snapshot.fingerprint.contains(" progress"))
        assertFalse(snapshot.fingerprint.contains("화면 밖"))
        assertNull(ScreenTreeBuilder.buildSettleSnapshot(null, 1080, 2400))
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

    @Test(expected = AccessibilityDisconnectedException::class)
    fun providerWaitForPackage_whenDisconnected_throws() = runTest {
        val connection = AccessibilityConnection<AgentAccessibilityService>()
        val provider = AccessibilityScreenTreeProvider(connection)

        provider.waitForPackage("com.sampleapp")
    }

    @Test
    fun waitForPackage_alreadyActive_returnsQuietImmediately() = runTest {
        val stabilizer = UiStabilizer(
            pollIntervalMs = 200L,
            packageTimeoutMs = 5_000L,
            clockMs = { testScheduler.currentTime },
        )

        val result = stabilizer.waitForPackage("com.sampleapp") { "com.sampleapp" }

        assertEquals(StabilizeOutcome.QUIET, result)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun waitForPackage_pollsUntilTargetPackageBecomesActive() = runTest {
        var polls = 0
        val stabilizer = UiStabilizer(
            pollIntervalMs = 200L,
            packageTimeoutMs = 5_000L,
            clockMs = { testScheduler.currentTime },
        )

        val result = stabilizer.waitForPackage("com.sampleapp") {
            polls++
            when (polls) {
                1, 2 -> "com.google.android.apps.nexuslauncher"
                3 -> null
                else -> "com.sampleapp"
            }
        }

        assertEquals(StabilizeOutcome.QUIET, result)
        assertEquals(4, polls)
        assertEquals(600L, testScheduler.currentTime)
    }

    @Test
    fun waitForPackage_neverMatches_returnsHardTimeout() = runTest {
        val stabilizer = UiStabilizer(
            pollIntervalMs = 200L,
            packageTimeoutMs = 1_000L,
            clockMs = { testScheduler.currentTime },
        )

        val result = stabilizer.waitForPackage("com.sampleapp") {
            "com.google.android.apps.nexuslauncher"
        }

        assertEquals(StabilizeOutcome.HARD_TIMEOUT, result)
        assertEquals(1_000L, testScheduler.currentTime)
    }

    @Test
    fun waitForPackage_whenCancelled_propagatesCancellation() = runTest {
        val stabilizer = UiStabilizer(
            pollIntervalMs = 200L,
            packageTimeoutMs = 10_000L,
            clockMs = { testScheduler.currentTime },
        )

        val job = launch {
            stabilizer.waitForPackage("com.sampleapp") { "com.google.android.apps.nexuslauncher" }
        }
        advanceTimeBy(300L)
        runCurrent()
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
    }
}
