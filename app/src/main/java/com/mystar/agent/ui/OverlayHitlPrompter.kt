package com.mystar.agent.ui

import com.mystar.agent.tool.AskUserAnswer
import com.mystar.agent.tool.HitlFailReason
import com.mystar.agent.tool.HitlPrompter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 순수 JVM 테스트를 위한 HITL 오버레이 UI 계약. */
interface HitlOverlay {
    suspend fun prompt(question: String): AskUserAnswer
    fun dismiss()
}

/** HITL 오버레이 표시 중 디버그 오버레이(TreeBoxOverlay) 임시 숨김/복원 계약. */
interface OverlayVisibilityController {
    fun setTemporarilyHidden(hidden: Boolean)
}

/**
 * [HitlPrompter] 프로덕션 구현체.
 * 디버그 오버레이를 숨긴 상태에서 타임아웃(기본 15초) 내에 응답을 받고,
 * 종료·타임아웃·취소 시 반드시 HITL 패널을 닫고 디버그 오버레이를 복원한다.
 */
class OverlayHitlPrompter(
    private val overlay: HitlOverlay,
    private val overlayVisibility: OverlayVisibilityController,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val onLog: (String) -> Unit = {},
) : HitlPrompter {

    init {
        require(timeoutMs > 0L) { "timeoutMs는 1 이상이어야 합니다: $timeoutMs" }
    }

    override suspend fun ask(question: String): AskUserAnswer {
        overlayVisibility.setTemporarilyHidden(true)
        return try {
            val answer = withTimeoutOrNull(timeoutMs) {
                overlay.prompt(question)
            }
            if (answer == null) {
                onLog("HITL: 응답 시간 초과 (${timeoutMs}ms)")
                AskUserAnswer.Failed(HitlFailReason.TIMEOUT)
            } else {
                answer
            }
        } catch (_: CancellationException) {
            onLog("HITL: 사용자/시스템에 의해 취소됨")
            AskUserAnswer.Failed(HitlFailReason.CANCELLED)
        } finally {
            withContext(NonCancellable) {
                overlay.dismiss()
                overlayVisibility.setTemporarilyHidden(false)
            }
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 15_000L
    }
}

