package com.mystar.agent.llm

import com.mystar.agent.BuildConfig
import kotlinx.serialization.json.JsonObject

interface LlmClient {
    fun configErrorOrNull(): String?

    suspend fun chooseNextTool(
        messages: List<JsonObject>,
        parentRunId: String? = null,
    ): LlmResult

    companion object {
        fun create(): LlmClient = when (BuildConfig.LLM_PROVIDER.trim().lowercase()) {
            "gemini_native" -> GeminiNativeClient()
            else -> OpenAiChatClient()
        }
    }
}
