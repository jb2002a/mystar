package com.mystar.agent.tool

/**
 * HITL 승인 음성 발화 파서.
 * "안 보내"가 "보내"로 오인되지 않도록 거절 키워드를 반드시 먼저 검사한다.
 */
object HitlSpeechParser {
    private val rejectKeywords = listOf(
        "취소", "아니", "아니요", "안돼", "안 돼", "안 보내", "안보내",
        "보내지 마", "보내지마", "하지 마", "하지마", "거절", "싫어",
        "중단", "멈춰", "no", "cancel",
    )

    private val approveKeywords = listOf(
        "보내", "보내줘", "예", "응", "네", "승인", "확인", "좋아", "ok", "okay", "yes",
    )

    fun parse(spoken: String): AskUserAnswer? {
        val normalized = spoken.trim().lowercase()
        if (normalized.isEmpty()) return null
        if (rejectKeywords.any { normalized.contains(it) }) {
            return AskUserAnswer.Failed(HitlFailReason.REJECTED)
        }
        if (approveKeywords.any { normalized.contains(it) }) {
            return AskUserAnswer.Success()
        }
        return null
    }
}
