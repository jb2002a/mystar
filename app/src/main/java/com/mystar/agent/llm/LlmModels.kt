package com.mystar.agent.llm

import kotlinx.serialization.json.JsonObject

/**
 * LLM API 호출에 필요한 접속·모델 설정.
 * 전역 BuildConfig 직접 참조를 피하기 위해 상위 모듈에서 조립해 주입한다.
 */
data class LlmConfig(
    val apiKey: String,
    val baseUrl: String,
    val model: String,
    val reasoningEffort: String = "",
    val temperature: Int = LlmPrompt.TEMPERATURE,
) {
    fun configErrorOrNull(): String? = when {
        apiKey.isBlank() -> "LLM_API_KEY 미설정 (local.properties)"
        baseUrl.isBlank() -> "LLM_BASE_URL 미설정 (local.properties)"
        model.isBlank() -> "LLM_MODEL 미설정 (local.properties)"
        else -> null
    }
}

/** OpenAI Chat Completions 함수 도구 스키마 정의. */
data class ToolDefinition(
    val name: String,
    val description: String,
    val parameters: JsonObject,
)

/** LLM이 선택한 단일 도구 호출 정보. */
data class ToolCall(
    val name: String,
    val args: JsonObject,
    /** OpenAI tool_calls[].id — 히스토리의 role:tool 메시지와 연결할 때 사용. */
    val id: String = "",
)

/** 응답 usage에서 파싱한 토큰 사용량. */
data class TokenUsage(
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    /** 응답 usage.total_tokens (reasoning 토큰 포함). 없으면 input+output 합계 폴백. */
    val totalTokens: Int? = null,
)

/**
 * LLM 단일 호출 결과.
 * 트레이싱·평가 계층이 llm-client 내부에 의존하지 않도록 usage와 latencyMs를 함께 반환한다.
 */
sealed class LlmResult {
    abstract val usage: TokenUsage
    abstract val latencyMs: Long

    data class Success(
        val toolCall: ToolCall,
        /** 영속 히스토리에 그대로 넣을 assistant message (첫 번째 tool_call만 포함). */
        val assistantMessage: JsonObject,
        override val usage: TokenUsage = TokenUsage(),
        override val latencyMs: Long = 0L,
    ) : LlmResult()

    data class Failure(
        val message: String,
        override val usage: TokenUsage = TokenUsage(),
        override val latencyMs: Long = 0L,
    ) : LlmResult()
}
