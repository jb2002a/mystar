package com.mystar.agent.llm

import com.mystar.agent.tool.ToolDefinition
import com.mystar.agent.tool.ToolParameter
import com.mystar.agent.tool.ToolSchemas
import java.util.Locale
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
 * OpenAI Responses API(`/v1/responses`) 요청 직렬화 및 응답 파싱용 순수 Kotlin 코덱.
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

    fun buildResponsesUrl(baseUrl: String): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        if (trimmed.isBlank()) {
            throw LlmException("LLM_BASE_URL 미설정")
        }
        return if (trimmed.endsWith("/responses")) {
            trimmed
        } else {
            "$trimmed/responses"
        }
    }

    fun encodeRequestJson(
        config: LlmConfig,
        messages: List<ChatMessage>,
        tools: List<ToolDefinition> = ToolSchemas.definitions,
    ): JsonObject = buildJsonObject {
        put("model", config.model.trim())
        put("input", encodeInput(messages))
        put("tools", encodeTools(tools))
        put("tool_choice", "required")
        put("parallel_tool_calls", false)
        put("store", false)

        val reasoningEffort = config.reasoningEffort
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }
        if (reasoningEffort != null) {
            put(
                "reasoning",
                buildJsonObject {
                    put("effort", reasoningEffort)
                },
            )
        }
        if (reasoningEffort == "none") {
            put("temperature", config.temperature)
        } else if (reasoningEffort != null) {
            // store=false(Stateless) 환경에서 이전 턴의 추론 맥락을 다음 턴 input으로 재전달하기 위해
            // 암호화된 reasoning 아이템(reasoning.encrypted_content)을 응답에 포함하도록 요청한다.
            put(
                "include",
                JsonArray(listOf(JsonPrimitive("reasoning.encrypted_content"))),
            )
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

        val errorElement = root["error"]
        if (errorElement != null && errorElement !is JsonNull) {
            val errorMsg = ((errorElement as? JsonObject)?.get("message") as? JsonPrimitive)
                ?.contentOrNull
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: errorElement.toString()
            throw LlmException("응답 오류: $errorMsg")
        }

        val status = (root["status"] as? JsonPrimitive)?.contentOrNull?.trim()
        if (status == "failed") {
            throw LlmException("응답 실패(status=failed)")
        }

        val output = root["output"] as? JsonArray
            ?: throw LlmException("응답에 output 배열 없음")
        if (output.isEmpty()) {
            throw LlmException("응답 output 배열이 비어 있음")
        }

        var functionCallItem: JsonObject? = null
        var reasoningItem: ReasoningItem? = null
        val assistantTexts = mutableListOf<String>()

        for (element in output) {
            val item = element as? JsonObject ?: continue
            when ((item["type"] as? JsonPrimitive)?.contentOrNull) {
                "function_call" -> {
                    if (functionCallItem == null) {
                        functionCallItem = item
                    }
                }

                "reasoning" -> {
                    // 응답에 포함된 암호화된 추론 아이템(reasoning.encrypted_content)을 추출해
                    // 다음 턴 요청 시 function_call 직전에 재전달할 수 있도록 보관한다.
                    if (reasoningItem == null) {
                        val encryptedContent = (item["encrypted_content"] as? JsonPrimitive)
                            ?.contentOrNull
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                        if (encryptedContent != null) {
                            val id = (item["id"] as? JsonPrimitive)
                                ?.contentOrNull
                                ?.trim()
                                ?.takeIf { it.isNotEmpty() }
                            reasoningItem = ReasoningItem(
                                id = id,
                                encryptedContent = encryptedContent,
                            )
                        }
                    }
                }

                "message" -> {
                    extractMessageTexts(item, assistantTexts)
                }
            }
        }

        val assistantContent = assistantTexts.takeIf { it.isNotEmpty() }?.joinToString("\n")

        if (functionCallItem == null) {
            val details = mutableListOf<String>()
            if (!status.isNullOrEmpty() && status != "completed") {
                details.add("status=$status")
            }
            val incompleteReason = ((root["incomplete_details"] as? JsonObject)?.get("reason") as? JsonPrimitive)
                ?.contentOrNull
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            if (incompleteReason != null) {
                details.add("incomplete=$incompleteReason")
            }
            val snippet = assistantContent
                ?.replace('\n', ' ')
                ?.trim()
                ?.take(120)
                ?.takeIf { it.isNotEmpty() }
            if (snippet != null) {
                details.add("텍스트 응답: $snippet")
            }
            val detailSuffix = if (details.isNotEmpty()) " (${details.joinToString(", ")})" else ""
            throw LlmException("응답에 function_call 없음$detailSuffix")
        }

        val callId = (functionCallItem["call_id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (callId.isEmpty()) {
            throw LlmException("function_call.call_id 없음")
        }

        val name = (functionCallItem["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (name.isEmpty()) {
            throw LlmException("function_call.name 없음")
        }

        val argumentsJson = parseArgumentsJson(functionCallItem["arguments"])
        val usage = parseUsage(root)

        return LlmToolResponse(
            toolCall = LlmToolCall(
                id = callId,
                name = name,
                argumentsJson = argumentsJson,
            ),
            assistantContent = assistantContent,
            usage = usage,
            reasoningItem = reasoningItem,
        )
    }

    private fun encodeInput(messages: List<ChatMessage>): JsonArray = buildJsonArray {
        for (message in messages) {
            when (message) {
                is ChatMessage.System -> add(
                    buildJsonObject {
                        put("role", "system")
                        put("content", message.content)
                    },
                )

                is ChatMessage.User -> add(
                    buildJsonObject {
                        put("role", "user")
                        put("content", message.content)
                    },
                )

                is ChatMessage.Assistant -> {
                    val reasoning = message.reasoningItem
                    if (reasoning != null && reasoning.encryptedContent.isNotBlank()) {
                        // 이전 턴 응답에서 받은 암호화된 추론 아이템(reasoning.encrypted_content)을
                        // 대응하는 function_call 직전에 재전달해 멀티턴 추론 연속성을 유지한다.
                        add(
                            buildJsonObject {
                                put("type", "reasoning")
                                reasoning.id?.trim()?.takeIf { it.isNotEmpty() }?.let {
                                    put("id", it)
                                }
                                put("summary", buildJsonArray {})
                                put("encrypted_content", reasoning.encryptedContent)
                            },
                        )
                    }
                    if (!message.content.isNullOrBlank()) {
                        add(
                            buildJsonObject {
                                put("role", "assistant")
                                put("content", message.content)
                            },
                        )
                    }
                    add(
                        buildJsonObject {
                            put("type", "function_call")
                            put("call_id", message.toolCallId)
                            put("name", message.toolName)
                            put("arguments", message.argumentsJson)
                        },
                    )
                }

                is ChatMessage.ToolResult -> add(
                    buildJsonObject {
                        put("type", "function_call_output")
                        put("call_id", message.toolCallId)
                        put("output", message.content)
                    },
                )
            }
        }
    }

    private fun encodeTools(defs: List<ToolDefinition>): JsonArray = buildJsonArray {
        for (def in defs) {
            add(
                buildJsonObject {
                    put("type", "function")
                    put("name", def.name)
                    put("description", def.description)
                    put("parameters", encodeParameters(def.parameters))
                    put("strict", false)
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

    private fun extractMessageTexts(messageItem: JsonObject, out: MutableList<String>) {
        val content = messageItem["content"] as? JsonArray ?: return
        for (part in content) {
            val partObj = part as? JsonObject ?: continue
            val partType = (partObj["type"] as? JsonPrimitive)?.contentOrNull
            if (partType == "output_text" || partType == "text") {
                val text = (partObj["text"] as? JsonPrimitive)?.contentOrNull
                    ?.takeIf { it.isNotEmpty() }
                if (text != null) {
                    out.add(text)
                }
            }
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
        val prompt = (usage["input_tokens"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
            ?: (usage["prompt_tokens"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        val completion = (usage["output_tokens"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
            ?: (usage["completion_tokens"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        if (prompt == null && completion == null) return null

        val promptTokens = prompt ?: 0
        val completionTokens = completion ?: 0
        val totalTokens = (usage["total_tokens"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
            ?: (promptTokens + completionTokens)
        val reasoningTokens = ((usage["output_tokens_details"] as? JsonObject)
            ?.get("reasoning_tokens") as? JsonPrimitive)
            ?.contentOrNull
            ?.toIntOrNull()
        return TokenUsage(
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            totalTokens = totalTokens,
            reasoningTokens = reasoningTokens,
        )
    }
}
