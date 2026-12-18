package com.mystar.agent.llm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** HTTP 응답 본문에서 OpenAI 형식의 토큰 사용량과 tool_calls[0]을 추출한다. */
class OpenAiResponseParser(
    private val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    },
) {
    fun parseUsage(responseBody: String): TokenUsage {
        val root = runCatching { json.parseToJsonElement(responseBody).jsonObject }.getOrNull()
            ?: return TokenUsage()
        val usage = root["usage"]?.jsonObject ?: return TokenUsage()
        val input = usage["prompt_tokens"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        val output = usage["completion_tokens"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        if (input == null && output == null) return TokenUsage()
        val total = usage["total_tokens"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            ?: listOfNotNull(input, output).sum()
        return TokenUsage(inputTokens = input, outputTokens = output, totalTokens = total)
    }

    fun parseToolCall(
        responseBody: String,
        usage: TokenUsage = TokenUsage(),
        latencyMs: Long = 0L,
    ): LlmResult {
        fun fail(message: String) = LlmResult.Failure(message, usage = usage, latencyMs = latencyMs)

        val root = try {
            json.parseToJsonElement(responseBody).jsonObject
        } catch (e: Exception) {
            return fail("응답 JSON 파싱 실패: ${e.message}")
        }

        val choices = root["choices"]?.jsonArray ?: return fail("응답에 choices 없음")
        if (choices.isEmpty()) return fail("choices가 비어 있음")

        val message = choices[0].jsonObject["message"]?.jsonObject ?: return fail("message 없음")
        val toolCalls = message["tool_calls"]?.jsonArray
        if (toolCalls.isNullOrEmpty()) {
            val text = message["content"]?.jsonPrimitive?.contentOrNull?.take(120)
            return fail(
                if (text.isNullOrBlank()) "tool_calls 없음" else "tool_calls 없음 (텍스트: $text)",
            )
        }

        val first = toolCalls[0].jsonObject
        val id = first["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (id.isEmpty()) return fail("tool_calls[0].id 없음")

        val function = first["function"]?.jsonObject ?: return fail("tool_calls[0].function 없음")
        val name = function["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (name.isEmpty()) return fail("도구 이름이 비어 있음")

        val args = parseArguments(function["arguments"]).getOrElse { err ->
            return fail(err.message ?: "arguments 형식 오류")
        }

        val assistantMessage = buildJsonObject {
            put("role", "assistant")
            put("content", message["content"] ?: JsonNull)
            put("tool_calls", buildJsonArray { add(first) })
        }

        return LlmResult.Success(
            toolCall = ToolCall(name = name, args = args, id = id),
            assistantMessage = assistantMessage,
            usage = usage,
            latencyMs = latencyMs,
        )
    }

    private fun parseArguments(argsRaw: JsonElement?): Result<JsonObject> = when (argsRaw) {
        null -> Result.success(JsonObject(emptyMap()))
        is JsonObject -> Result.success(argsRaw)
        is JsonPrimitive -> {
            val text = argsRaw.content
            if (text.isBlank()) {
                Result.success(JsonObject(emptyMap()))
            } else {
                try {
                    Result.success(json.parseToJsonElement(text).jsonObject)
                } catch (e: Exception) {
                    Result.failure(IllegalArgumentException("arguments JSON 파싱 실패: ${e.message}", e))
                }
            }
        }
        else -> Result.failure(IllegalArgumentException("arguments 형식 오류"))
    }
}
