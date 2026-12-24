package com.mystar.agent.core

import com.mystar.agent.llm.ChatMessage
import com.mystar.agent.llm.LlmToolCall
import com.mystar.agent.llm.LlmToolResponse
import com.mystar.agent.tool.ToolResult
import com.mystar.agent.tree.ScreenSnapshot
import kotlinx.coroutines.CancellationException

/**
 * 실행 수명주기 이벤트를 외부(로깅, 트레이싱, 오버레이, UI, eval)로 발행하는 경계 인터페이스.
 * 구현체는 logging/, ui/, eval/에 위치하며 core/는 이들을 참조하지 않는다.
 */
interface AgentRunLogger {
    fun onRunStarted(goal: String, config: AgentRunConfig) {}
    fun onRoundStarted(round: Int) {}
    fun onLlmStarted(round: Int, messages: List<ChatMessage> = emptyList()) {}
    fun onLlmFinished(round: Int, response: LlmToolResponse, durationMs: Long) {}
    fun onToolStarted(round: Int, call: LlmToolCall) {}
    fun onToolFinished(round: Int, call: LlmToolCall, result: ToolResult, durationMs: Long) {}
    fun onScreenRefreshed(round: Int, snapshot: ScreenSnapshot) {}
    fun onRunFinished(status: RunStatus, summary: String?, errorMessage: String?) {}
    fun onLog(message: String) {}
}

object NoOpAgentRunLogger : AgentRunLogger

/** 로거 내부 예외가 에이전트 루프를 중단시키지 않도록 격리한다(CancellationException 제외). */
inline fun AgentRunLogger.safeNotify(block: AgentRunLogger.() -> Unit) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // 관측 실패는 에이전트 실행 실패로 전파하지 않는다.
    }
}
