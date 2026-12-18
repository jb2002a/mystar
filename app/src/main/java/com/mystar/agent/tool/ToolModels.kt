package com.mystar.agent.tool

/**
 * 도구 스키마·호출 모델은 llm-client 경계(com.mystar.agent.llm)가 소유한다.
 * 구버전 호출부 호환을 위해 V1 전환 기간 동안 typealias로 연결한다.
 */
typealias ToolDefinition = com.mystar.agent.llm.ToolDefinition
typealias ToolCall = com.mystar.agent.llm.ToolCall

data class ToolResult(
    val success: Boolean,
    val message: String,
)
