package com.mystar.agent.eval

import com.mystar.agent.tool.AskUserAnswer
import com.mystar.agent.tool.HitlFailReason
import com.mystar.agent.tool.HitlPrompter

/**
 * 오버레이·TTS·STT 없이 HITL 요청을 즉시 거절하여 에이전트를 평가하기 위한 구현체.
 */
class AutoRejectHitlPrompter : HitlPrompter {
    override suspend fun ask(question: String): AskUserAnswer =
        AskUserAnswer.Failed(HitlFailReason.REJECTED)
}
