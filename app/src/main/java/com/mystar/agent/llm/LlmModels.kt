package com.mystar.agent.llm

enum class ScreenHistoryMode {
    /** 영구 히스토리에서 화면 트리를 제외하고 매 요청 끝에만 최신 화면을 1회성 주입. */
    EPHEMERAL,

    /** 영구 ToolResult 메시지에 액션 후 화면 트리를 직접 포함해 누적. */
    ACCUMULATE,
}

data class LlmConfig(
    val apiKey: String,
    val baseUrl: String,
    val model: String,
    val reasoningEffort: String? = null,
    val temperature: Double = 0.0,
)

data class TokenUsage(
    val promptTokens: Int,
    val completionTokens: Int,
    val totalTokens: Int,
    val reasoningTokens: Int? = null,
)

/**
 * OpenAI Responses API의 암호화된 추론 아이템.
 * `store=false` 환경에서 `previous_response_id` 없이 멀티턴 추론 맥락을 이어가기 위해
 * `include=["reasoning.encrypted_content"]`로 수신한 값을 메모리 히스토리에만 보관해 다음 턴 `input`에 재전달한다.
 */
data class ReasoningItem(
    val id: String?,
    val encryptedContent: String,
)

data class LlmToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String,
)

data class LlmToolResponse(
    /** 일반 텍스트만 응답 시 LlmException throw → non-null 보장. */
    val toolCall: LlmToolCall,
    val assistantContent: String?,
    val usage: TokenUsage?,
    val reasoningItem: ReasoningItem? = null,
)

class LlmException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

sealed interface ChatMessage {
    data class System(val content: String) : ChatMessage

    data class User(val content: String) : ChatMessage

    data class Assistant(
        val content: String?,
        val toolCallId: String,
        val toolName: String,
        val argumentsJson: String,
        val reasoningItem: ReasoningItem? = null,
    ) : ChatMessage

    data class ToolResult(
        val toolCallId: String,
        val name: String,
        val content: String,
    ) : ChatMessage
}

interface LlmClient {
    /** 설정 오류·네트워크·API·파싱 오류 및 tool call 누락 시 LlmException throw. */
    suspend fun send(messages: List<ChatMessage>): LlmToolResponse

    /** 실행 단위 reasoning_effort 오버라이드가 필요할 때 사용한다. 미구현 시 기본 [send]에 위임. */
    suspend fun send(
        messages: List<ChatMessage>,
        reasoningEffortOverride: String?,
    ): LlmToolResponse = send(messages)
}
