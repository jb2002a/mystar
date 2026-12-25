package com.mystar.agent.tree

import android.os.SystemClock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

enum class StabilizeOutcome {
    QUIET,
    HARD_TIMEOUT,
}

data class SettleSnapshot(
    val fingerprint: String,
    val meaningfulCount: Int,
    val hasProgress: Boolean,
)

/**
 * 행동 직후 UI 안정화를 트리 지문 폴링으로 대기한다.
 * 유의미 노드가 있고 ProgressBar가 없으며, 라벨+종류 지문이 pollIntervalMs 간격으로
 * matchCount회 연속 일치하면 QUIET, hardTimeoutMs에 도달하면 HARD_TIMEOUT을 반환한다.
 */
class UiStabilizer(
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val matchCount: Int = DEFAULT_MATCH_COUNT,
    private val hardTimeoutMs: Long = DEFAULT_HARD_TIMEOUT_MS,
    private val packageTimeoutMs: Long = DEFAULT_PACKAGE_TIMEOUT_MS,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    /**
     * 앱 실행 직후 활성 윈도우 패키지가 targetPackage로 전환될 때까지 폴링 대기한다.
     * 전환되면 QUIET, packageTimeoutMs에 도달하면 HARD_TIMEOUT을 반환한다.
     */
    suspend fun waitForPackage(
        targetPackage: String,
        capturePackageName: () -> String?,
    ): StabilizeOutcome {
        val startedAt = clockMs()

        while (true) {
            currentCoroutineContext().ensureActive()
            if (capturePackageName() == targetPackage) return StabilizeOutcome.QUIET

            val elapsed = clockMs() - startedAt
            if (elapsed >= packageTimeoutMs) return StabilizeOutcome.HARD_TIMEOUT

            val waitMs = minOf(pollIntervalMs, packageTimeoutMs - elapsed).coerceAtLeast(1L)
            delay(waitMs)
        }
    }

    suspend fun waitForStable(captureSnapshot: () -> SettleSnapshot?): StabilizeOutcome {
        val startedAt = clockMs()
        var prevFingerprint: String? = null
        var streak = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            val elapsed = clockMs() - startedAt
            if (elapsed >= hardTimeoutMs) return StabilizeOutcome.HARD_TIMEOUT

            val snapshot = captureSnapshot()
            val meaningfulCount = snapshot?.meaningfulCount ?: 0
            val hasProgress = snapshot?.hasProgress == true

            if (meaningfulCount == 0 || hasProgress) {
                prevFingerprint = null
                streak = 0
            } else {
                val fingerprint = snapshot!!.fingerprint
                streak = if (fingerprint == prevFingerprint) streak + 1 else 1
                prevFingerprint = fingerprint
                if (streak >= matchCount) return StabilizeOutcome.QUIET
            }

            val waitMs = minOf(pollIntervalMs, hardTimeoutMs - elapsed).coerceAtLeast(1L)
            delay(waitMs)
        }
    }

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS = 200L
        const val DEFAULT_MATCH_COUNT = 4
        const val DEFAULT_HARD_TIMEOUT_MS = 15_000L
        const val DEFAULT_PACKAGE_TIMEOUT_MS = 10_000L
    }
}
