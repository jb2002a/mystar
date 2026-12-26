package com.mystar.agent.tool

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

// llm response - argumentsJson을 파싱하여 tool에 전달하기 위한 파서.

sealed interface ArgsParseResult {
    data class Ok(val args: JsonObject) : ArgsParseResult
    data class Error(val message: String) : ArgsParseResult
}

object ToolArgParser {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parseObject(argumentsJson: String): ArgsParseResult {
        val trimmed = argumentsJson.trim()
        if (trimmed.isEmpty()) return ArgsParseResult.Ok(JsonObject(emptyMap()))
        return try {
            val element = json.parseToJsonElement(trimmed)
            if (element is JsonObject) {
                ArgsParseResult.Ok(element)
            } else {
                ArgsParseResult.Error("arguments가 JSON 객체가 아님")
            }
        } catch (e: Exception) {
            ArgsParseResult.Error("arguments JSON 파싱 실패: ${e.message}")
        }
    }

    fun requireString(args: JsonObject, key: String): String? =
        args[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    fun optionalString(args: JsonObject, key: String): String? =
        args[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    fun requireFloat(args: JsonObject, key: String): Float? =
        args[key]?.jsonPrimitive?.contentOrNull?.trim()?.toFloatOrNull()
            ?.takeIf { !it.isNaN() && !it.isInfinite() }

    /** "n3", "[n3]", "3" 같은 문자열을 양의 정수 node id로 정규화한다. */
    fun parseNodeId(raw: String): Int? {
        val cleaned = raw
            .replace("[", "")
            .replace("]", "")
            .trim()
            .removePrefix("n")
            .removePrefix("N")
        val id = cleaned.toIntOrNull() ?: return null
        return id.takeIf { it > 0 }
    }

    fun extractReason(argumentsJson: String): String? {
        val parsed = parseObject(argumentsJson) as? ArgsParseResult.Ok ?: return null
        return optionalString(parsed.args, "reason")
    }
}
