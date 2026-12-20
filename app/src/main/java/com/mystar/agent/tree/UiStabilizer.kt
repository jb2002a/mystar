package com.mystar.agent.tree

import android.os.SystemClock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

enum class StabilizeOutcome {
    QUIET,
    HARD_TIMEOUT,
}

/**
 * UI 이벤트 타임스탬프가 quietWindowMs 동안 조용해지거나 hardTimeoutMs에 도달할 때까지 대기한다.
 * waitForStable() 시작 직후 최소 한 번의 quiet window를 확보하여 애니메이션 시작 전 조기 종료를 막는다.
 */
class UiStabilizer(
    private val quietWindowMs: Long = DEFAULT_QUIET_WINDOW_MS,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val hardTimeoutMs: Long = DEFAULT_HARD_TIMEOUT_MS,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    suspend fun waitForStable(lastEventElapsedMs: () -> Long): StabilizeOutcome {
        val startedAt = clockMs()
        while (true) {
            currentCoroutineContext().ensureActive()
            val now = clockMs()
            val elapsed = now - startedAt
            if (elapsed >= hardTimeoutMs) return StabilizeOutcome.HARD_TIMEOUT

            val lastActivityAt = maxOf(startedAt, lastEventElapsedMs())
            val quietFor = now - lastActivityAt
            if (quietFor >= quietWindowMs) return StabilizeOutcome.QUIET

            val waitMs = minOf(
                pollIntervalMs,
                quietWindowMs - quietFor,
                hardTimeoutMs - elapsed,
            ).coerceAtLeast(1L)
            delay(waitMs)
        }
    }

    companion object {
        const val DEFAULT_QUIET_WINDOW_MS = 600L
        const val DEFAULT_POLL_INTERVAL_MS = 100L
        const val DEFAULT_HARD_TIMEOUT_MS = 5_000L
    }
}
