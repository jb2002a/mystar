package com.mystar.agent.eval

import com.mystar.agent.tool.AskUserAnswer
import com.mystar.agent.tool.HitlFailReason
import com.mystar.agent.tool.HitlPrompter

/**
 * Evaluates agent runs without overlay/TTS/STT by immediately rejecting HITL prompts.
 */
class AutoRejectHitlPrompter : HitlPrompter {
    override suspend fun ask(question: String): AskUserAnswer =
        AskUserAnswer.Failed(HitlFailReason.REJECTED)
}
