package com.mystar.agent.llm

import com.mystar.agent.tool.ToolDefinition
import com.mystar.agent.tool.ToolParameter
import com.mystar.agent.tool.ToolSchemas
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * OpenAI Chat Completions API 요청 직렬화 및 응답 파싱용 순수 Kotlin 코덱.
 */
object OpenAiCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun validateConfig(config: LlmConfig) {
        when {
            config.apiKey.isBlank() -> throw LlmException("LLM_API_KEY 미설정")
            config.baseUrl.isBlank() -> throw LlmException("LLM_BASE_URL 미설정")
            config.model.isBlank() -> throw LlmException("LLM_MODEL 미설정")
        }
    }

    fun buildChatCompletionsUrl(baseUrl: String): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        if (trimmed.isBlank()) {
            throw LlmException("LLM_BASE_URL 미설정")
        }
        return if (trimmed.endsWith("/chat/completions")) {
            trimmed
        } else {
            "$trimmed/chat/completions"
        }
    }

    fun encodeRequestJson(
        config: LlmConfig,
        messages: List<ChatMessage>,
        tools: List<ToolDefinition> = ToolSchemas.definitions,
    ): JsonObject = buildJsonObject {
        put("model", config.model.trim())
        put(
            "messages",
            buildJsonArray {
                for (msg in messages) {
                    add(encodeMessage(msg))
                }
            },
        )
        put("tools", encodeTools(tools))
        put("tool_choice", "required")
        put("temperature", config.temperature)
        val reasoningEffort = config.reasoningEffort?.trim()
        if (!reasoningEffort.isNullOrEmpty()) {
            put("reasoning_effort", reasoningEffort)
        }
    }

    fun encodeRequest(
        config: LlmConfig,
        messages: List<ChatMessage>,
        tools: List<ToolDefinition> = ToolSchemas.definitions,
    ): String = encodeRequestJson(config, messages, tools).toString()

    fun decodeResponse(responseBody: String): LlmToolResponse {
        val root = try {
            json.parseToJsonElement(responseBody) as? JsonObject
        } catch (e: Exception) {
            throw LlmException("응답 JSON 파싱 실패: ${e.message}", e)
        } ?: throw LlmException("응답 루트가 JSON 객체가 아님")

        val choices = root["choices"] as? JsonArray
            ?: throw LlmException("응답에 choices 배열 없음")
        if (choices.isEmpty()) {
            throw LlmException("응답 choices 배열이 비어 있음")
        }

        val firstChoice = choices[0] as? JsonObject
            ?: throw LlmException("choices[0]이 JSON 객체가 아님")
        val message = firstChoice["message"] as? JsonObject
            ?: throw LlmException("choices[0].message 없음")

        val assistantContent = (message["content"] as? JsonPrimitive)?.contentOrNull

        val toolCalls = message["tool_calls"] as? JsonArray
        if (toolCalls == null || toolCalls.isEmpty()) {
            val snippet = assistantContent
                ?.replace('\n', ' ')
                ?.trim()
                ?.take(120)
                ?.takeIf { it.isNotEmpty() }
            val detail = if (snippet != null) " (텍스트 응답: $snippet)" else ""
            throw LlmException("응답에 tool_calls 없음$detail")
        }

        val firstToolCall = toolCalls[0] as? JsonObject
            ?: throw LlmException("tool_calls[0]이 JSON 객체가 아님")
        val id = (firstToolCall["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (id.isEmpty()) {
            throw LlmException("tool_calls[0].id 없음")
        }

        val function = firstToolCall["function"] as? JsonObject
            ?: throw LlmException("tool_calls[0].function 없음")
        val name = (function["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (name.isEmpty()) {
            throw LlmException("tool_calls[0].function.name 없음")
        }

        val argumentsJson = parseArgumentsJson(function["arguments"])
        val usage = parseUsage(root)

        return LlmToolResponse(
            toolCall = LlmToolCall(
                id = id,
                name = name,
                argumentsJson = argumentsJson,
            ),
            assistantContent = assistantContent,
            usage = usage,
        )
    }

    private fun encodeMessage(message: ChatMessage): JsonObject = when (message) {
        is ChatMessage.System -> buildJsonObject {
            put("role", "system")
            put("content", message.content)
        }

        is ChatMessage.User -> buildJsonObject {
            put("role", "user")
            put("content", message.content)
        }

        is ChatMessage.Assistant -> buildJsonObject {
            put("role", "assistant")
            if (message.content != null) {
                put("content", message.content)
            } else {
                put("content", JsonNull)
            }
            put(
                "tool_calls",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("id", message.toolCallId)
                            put("type", "function")
                            put(
                                "function",
                                buildJsonObject {
                                    put("name", message.toolName)
                                    put("arguments", message.argumentsJson)
                                },
                            )
                        },
                    )
                },
            )
        }

        is ChatMessage.ToolResult -> buildJsonObject {
            put("role", "tool")
            put("tool_call_id", message.toolCallId)
            put("name", message.name)
            put("content", message.content)
        }
    }

    private fun encodeTools(defs: List<ToolDefinition>): JsonArray = buildJsonArray {
        for (def in defs) {
            add(
                buildJsonObject {
                    put("type", "function")
                    put(
                        "function",
                        buildJsonObject {
                            put("name", def.name)
                            put("description", def.description)
                            put("parameters", encodeParameters(def.parameters))
                        },
                    )
                },
            )
        }
    }

    private fun encodeParameters(params: List<ToolParameter>): JsonObject {
        val requiredNames = params.filter { it.required }.map { it.name }
        return buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    for (param in params) {
                        put(
                            param.name,
                            buildJsonObject {
                                put("type", "string")
                                put("description", param.description)
                                if (!param.enumValues.isNullOrEmpty()) {
                                    put(
                                        "enum",
                                        JsonArray(param.enumValues.map { JsonPrimitive(it) }),
                                    )
                                }
                            },
                        )
                    }
                },
            )
            if (requiredNames.isNotEmpty()) {
                put("required", JsonArray(requiredNames.map { JsonPrimitive(it) }))
            }
            put("additionalProperties", false)
        }
    }

    private fun parseArgumentsJson(raw: kotlinx.serialization.json.JsonElement?): String = when (raw) {
        null, JsonNull -> "{}"
        is JsonObject -> raw.toString()
        is JsonPrimitive -> {
            if (!raw.isString) {
                throw LlmException("arguments 형식 오류: 문자열 또는 JSON 객체여야 함")
            }
            val text = raw.content
            if (text.isBlank()) {
                "{}"
            } else {
                val parsed = try {
                    json.parseToJsonElement(text)
                } catch (e: Exception) {
                    throw LlmException("arguments JSON 파싱 실패: ${e.message}", e)
                }
                val obj = parsed as? JsonObject
                    ?: throw LlmException("arguments가 JSON 객체가 아님")
                obj.toString()
            }
        }
        else -> throw LlmException("arguments 형식 오류")
    }

    private fun parseUsage(root: JsonObject): TokenUsage? {
        val usage = root["usage"] as? JsonObject ?: return null
        val prompt = (usage["prompt_tokens"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
            ?: (usage["input_tokens"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        val completion = (usage["completion_tokens"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
            ?: (usage["output_tokens"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        if (prompt == null && completion == null) return null

        val promptTokens = prompt ?: 0
        val completionTokens = completion ?: 0
        val totalTokens = (usage["total_tokens"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
            ?: (promptTokens + completionTokens)
        return TokenUsage(
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            totalTokens = totalTokens,
        )
    }
}
