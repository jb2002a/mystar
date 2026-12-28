package com.mystar.agent.logging

import com.mystar.agent.core.AgentRunConfig
import com.mystar.agent.core.AgentRunLogger
import com.mystar.agent.core.RunStatus
import com.mystar.agent.llm.ChatMessage
import com.mystar.agent.llm.LlmToolCall
import com.mystar.agent.llm.LlmToolResponse
import com.mystar.agent.tool.ToolResult
import com.mystar.agent.tree.ScreenSnapshot
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 실시간 UI 로그 뷰어를 위한 고정 크기 링 버퍼(StateFlow) 및 선택적 Logcat 출력기.
 */
class UiLogStream(
    private val maxLines: Int = DEFAULT_MAX_LINES,
    private val logcatSink: ((String) -> Unit)? = null,
    private val timestampProvider: () -> String = { defaultTimestamp() },
) : AgentRunLogger {

    init {
        require(maxLines > 0) { "maxLines는 1 이상이어야 합니다: $maxLines" }
    }

    private val lock = Any()
    private val buffer = ArrayDeque<String>()
    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _logs.value = emptyList()
        }
    }

    override fun onRunStarted(goal: String, config: AgentRunConfig) {
        val effortText = config.reasoningEffort?.let { ", reasoningEffort=$it" }.orEmpty()
        append(
            "▶ 실행 시작: ${LogPayloadTruncator.truncateText(goal, 160)} " +
                "(tree=${config.treeMode}, history=${config.screenHistoryMode}, maxRounds=${config.maxRounds}$effortText)",
        )
    }

    override fun onRoundStarted(round: Int) {
        append("--- Round $round ---")
    }

    override fun onLlmStarted(round: Int, messages: List<ChatMessage>) {
        append("[R$round] LLM 호출 중...")
    }

    override fun onLlmFinished(round: Int, response: LlmToolResponse, durationMs: Long) {
        val safeArgs = LogPayloadTruncator.truncateToolArgumentsJson(
            argumentsJson = response.toolCall.argumentsJson,
            maxValueChars = 120,
        )
        val usageText = response.usage?.let { " [tokens=${it.totalTokens}]" }.orEmpty()
        append("[R$round] LLM 응답 (${durationMs}ms): ${response.toolCall.name}($safeArgs)$usageText")
    }

    override fun onToolStarted(round: Int, call: LlmToolCall) {
        append("[R$round] 도구 실행: ${call.name}")
    }

    override fun onToolFinished(
        round: Int,
        call: LlmToolCall,
        result: ToolResult,
        durationMs: Long,
    ) {
        val tag = when (result) {
            is ToolResult.Success -> "OK"
            is ToolResult.Failed -> "FAIL"
            is ToolResult.Stop -> "STOP"
        }
        val preview = singleLinePreview(result.output, 160)
        append("[R$round] 도구 결과 (${durationMs}ms) [$tag]: $preview")
    }

    override fun onScreenRefreshed(round: Int, snapshot: ScreenSnapshot) {
        val pkg = snapshot.packageName ?: "unknown"
        append("[R$round] 화면 캡처: pkg=$pkg, nodes=${snapshot.nodes.size}")
    }

    override fun onRunFinished(status: RunStatus, summary: String?, errorMessage: String?) {
        val detail = summary?.takeIf { it.isNotBlank() }
            ?: errorMessage?.takeIf { it.isNotBlank() }
            ?: ""
        val suffix = if (detail.isNotEmpty()) ": ${singleLinePreview(detail, 200)}" else ""
        append("■ 실행 종료 [$status]$suffix")
    }

    override fun onLog(message: String) {
        append(message)
    }

    private fun append(message: String) {
        val line = "[${timestampProvider()}] $message"
        synchronized(lock) {
            while (buffer.size >= maxLines) {
                buffer.removeFirst()
            }
            buffer.addLast(line)
            _logs.value = buffer.toList()
        }
        logcatSink?.invoke(line)
    }

    private fun singleLinePreview(text: String, maxChars: Int): String {
        val compact = text.replace('\n', ' ').replace('\r', ' ').trim()
        return LogPayloadTruncator.truncateText(compact, maxChars)
    }

    companion object {
        const val DEFAULT_MAX_LINES = 500

        private fun defaultTimestamp(): String {
            val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
            return fmt.format(Date())
        }
    }
}
