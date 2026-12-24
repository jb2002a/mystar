package com.mystar.agent.logging

import com.mystar.agent.core.AgentRunConfig
import com.mystar.agent.core.AgentRunLogger
import com.mystar.agent.core.RunStatus
import com.mystar.agent.core.safeNotify
import com.mystar.agent.llm.ChatMessage
import com.mystar.agent.llm.LlmToolCall
import com.mystar.agent.llm.LlmToolResponse
import com.mystar.agent.tool.ToolResult
import com.mystar.agent.tree.ScreenSnapshot

/**
 * 등록된 모든 [AgentRunLogger]로 수명주기 이벤트를 팬아웃한다.
 * 개별 로거의 예외는 [safeNotify]로 격리하며, CancellationException은 그대로 전파한다.
 */
class CompositeAgentLogger(
    private val loggers: List<AgentRunLogger>,
) : AgentRunLogger {

    constructor(vararg loggers: AgentRunLogger) : this(loggers.toList())

    private inline fun dispatch(block: AgentRunLogger.() -> Unit) {
        for (logger in loggers) {
            logger.safeNotify(block)
        }
    }

    override fun onRunStarted(goal: String, config: AgentRunConfig) {
        dispatch { onRunStarted(goal, config) }
    }

    override fun onRoundStarted(round: Int) {
        dispatch { onRoundStarted(round) }
    }

    override fun onLlmStarted(round: Int, messages: List<ChatMessage>) {
        dispatch { onLlmStarted(round, messages) }
    }

    override fun onLlmFinished(round: Int, response: LlmToolResponse, durationMs: Long) {
        dispatch { onLlmFinished(round, response, durationMs) }
    }

    override fun onToolStarted(round: Int, call: LlmToolCall) {
        dispatch { onToolStarted(round, call) }
    }

    override fun onToolFinished(
        round: Int,
        call: LlmToolCall,
        result: ToolResult,
        durationMs: Long,
    ) {
        dispatch { onToolFinished(round, call, result, durationMs) }
    }

    override fun onScreenRefreshed(round: Int, snapshot: ScreenSnapshot) {
        dispatch { onScreenRefreshed(round, snapshot) }
    }

    override fun onRunFinished(status: RunStatus, summary: String?, errorMessage: String?) {
        dispatch { onRunFinished(status, summary, errorMessage) }
    }

    override fun onLog(message: String) {
        dispatch { onLog(message) }
    }
}
