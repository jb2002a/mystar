package com.mystar.agent.device

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/**
 * 기기 조작 직후 UI가 완전히 멈출 때까지 화면 지문을 폴링해 대기한다.
 * ScreenNodeStore 상태를 건드리지 않고 독립적으로 안정화 여부를 판정해 기존 스냅샷 매핑이 오염되지 않도록 한다.
 */
class UiStabilizer(
    private val pollMs: Long = DEFAULT_POLL_MS,
    private val matchCount: Int = DEFAULT_MATCH_COUNT,
) {

    /**
     * 유의미 노드가 존재하고 ProgressBar가 없는 상태에서 라벨+속성 지문이 연속 일치하면 QUIET를 반환한다.
     * 제한 시간(hardTimeoutMs)을 넘기면 HARD_TIMEOUT을 반환하며, 코루틴 취소 시 즉시 예외를 전파한다.
     */
    suspend fun waitForUiSettle(
        service: AccessibilityService,
        hardTimeoutMs: Long = DEFAULT_HARD_TIMEOUT_MS,
    ): StabilizeOutcome {
        val start = SystemClock.elapsedRealtime()
        logSettle("settle wait poll=${pollMs}ms match=$matchCount hard=${hardTimeoutMs}ms")
        var prevFingerprint: String? = null
        var streak = 0

        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val elapsed = SystemClock.elapsedRealtime() - start
                if (elapsed >= hardTimeoutMs) {
                    logSettle("settle hardTimeout elapsed=${elapsed}ms")
                    return StabilizeOutcome.HARD_TIMEOUT
                }

                val snapshot = captureSettleSnapshot(service)
                val meaningfulCount = snapshot?.meaningfulCount ?: 0
                val hasProgress = snapshot?.hasProgress == true
                if (meaningfulCount == 0 || hasProgress) {
                    val reason = when {
                        meaningfulCount == 0 -> "count=0"
                        else -> "progress=true count=$meaningfulCount"
                    }
                    logSettle("settle meaningful=false $reason")
                    prevFingerprint = null
                    streak = 0
                } else {
                    val fingerprint = snapshot!!.fingerprint
                    logSettle("settle meaningful=true count=$meaningfulCount")
                    if (fingerprint == prevFingerprint) {
                        streak++
                        logSettle("settle check $streak/$matchCount same")
                    } else {
                        streak = 1
                        logSettle("settle check 1/$matchCount reset")
                    }
                    prevFingerprint = fingerprint
                    if (streak >= matchCount) {
                        logSettle("settle matched elapsed=${elapsed}ms count=$meaningfulCount")
                        return StabilizeOutcome.QUIET
                    }
                }

                delay(pollMs)
            }
        } catch (e: CancellationException) {
            logSettle("settle aborted elapsed=${SystemClock.elapsedRealtime() - start}ms")
            throw e
        }
    }

    private fun logSettle(message: String) {
        Log.i(TAG, message)
        Log.i(SETTLE_UI_TAG, message)
    }

    private data class SettleSnapshot(
        val fingerprint: String,
        val meaningfulCount: Int,
        val hasProgress: Boolean,
    )

    private fun captureSettleSnapshot(service: AccessibilityService): SettleSnapshot? {
        val root = service.rootInActiveWindow ?: return null
        val displayMetrics = service.resources.displayMetrics
        val sb = StringBuilder()
        var meaningfulCount = 0
        var hasProgress = false
        try {
            buildSettleFingerprint(
                node = root,
                sb = sb,
                displayMetrics = displayMetrics,
                onMeaningful = { meaningfulCount++ },
                onProgress = { hasProgress = true },
            )
        } finally {
            root.recycle()
        }
        return SettleSnapshot(sb.toString(), meaningfulCount, hasProgress)
    }

    private fun buildSettleFingerprint(
        node: AccessibilityNodeInfo,
        sb: StringBuilder,
        displayMetrics: DisplayMetrics,
        onMeaningful: () -> Unit,
        onProgress: () -> Unit,
    ) {
        if (!node.isVisibleToUser) {
            traverseSettleChildren(node, sb, displayMetrics, onMeaningful, onProgress)
            return
        }

        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.isEmpty || isFullyOffScreen(bounds, displayMetrics)) {
            traverseSettleChildren(node, sb, displayMetrics, onMeaningful, onProgress)
            return
        }

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val hasText = text.isNotEmpty()
        val hasDesc = desc.isNotEmpty()
        val isInteractive = node.isClickable || node.isScrollable || node.isEditable ||
            node.isCheckable || node.isLongClickable
        val isProgress = isProgressNode(node)
        val isMeaningful = hasText || hasDesc || isInteractive || isProgress

        if (isMeaningful) {
            val line = StringBuilder()
            val label = when {
                hasText -> sanitizeLabel(text)
                hasDesc -> sanitizeLabel(desc)
                else -> ""
            }
            if (label.isNotEmpty()) {
                line.append('"').append(label).append('"')
            }
            if (node.isClickable) line.append(" tap")
            if (node.isEditable) line.append(" edit")
            if (isProgress) {
                line.append(" progress")
                onProgress()
            }
            if (node.isScrollable) line.append(" scroll")
            if (node.isCheckable) line.append(if (node.isChecked) " on" else " off")
            sb.append(line).append('\n')
            onMeaningful()
        }

        traverseSettleChildren(node, sb, displayMetrics, onMeaningful, onProgress)
    }

    private fun traverseSettleChildren(
        node: AccessibilityNodeInfo,
        sb: StringBuilder,
        displayMetrics: DisplayMetrics,
        onMeaningful: () -> Unit,
        onProgress: () -> Unit,
    ) {
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                buildSettleFingerprint(child, sb, displayMetrics, onMeaningful, onProgress)
            } finally {
                child.recycle()
            }
        }
    }

    private fun isProgressNode(node: AccessibilityNodeInfo): Boolean {
        val className = node.className?.toString().orEmpty()
        return className.contains("ProgressBar")
    }

    private fun isFullyOffScreen(bounds: Rect, dm: DisplayMetrics): Boolean =
        bounds.right <= 0 ||
            bounds.bottom <= 0 ||
            bounds.left >= dm.widthPixels ||
            bounds.top >= dm.heightPixels

    private fun sanitizeLabel(raw: String): String {
        val cleaned = raw
            .replace('\n', ' ')
            .replace('\r', ' ')
            .replace('"', '\'')
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (cleaned.length > MAX_LABEL_LEN) {
            cleaned.take(MAX_LABEL_LEN) + ".."
        } else {
            cleaned
        }
    }

    companion object {
        private const val TAG = "AgentA11y"
        private const val SETTLE_UI_TAG = "MyStar"
        private const val MAX_LABEL_LEN = 40
        const val DEFAULT_POLL_MS = 200L
        const val DEFAULT_MATCH_COUNT = 4
        const val DEFAULT_HARD_TIMEOUT_MS = 15_000L
    }
}
