package com.mystar.agent.logging

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 원격 트레이스 및 로컬/UI 로그 출력 전 페이로드 절단 유틸리티.
 */
object LogPayloadTruncator {
    const val DEFAULT_MAX_TREE_CHARS = 2000
    const val DEFAULT_MAX_CONTENT_CHARS = 400

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun truncateToolArgumentsJson(
        argumentsJson: String,
        maxValueChars: Int = DEFAULT_MAX_CONTENT_CHARS,
    ): String {
        val obj = truncateToolArgumentsObject(argumentsJson, maxValueChars)
        return obj.toString()
    }

    fun truncateToolArgumentsObject(
        argumentsJson: String,
        maxValueChars: Int = DEFAULT_MAX_CONTENT_CHARS,
    ): JsonObject {
        val parsed = try {
            json.parseToJsonElement(argumentsJson) as? JsonObject
        } catch (_: Exception) {
            null
        }

        if (parsed == null) {
            return buildJsonObject { put("raw", truncateText(argumentsJson, maxValueChars)) }
        }

        return buildJsonObject {
            for ((key, value) in parsed) {
                if (value is JsonPrimitive && value.isString) {
                    put(key, truncateText(value.content, maxValueChars))
                } else {
                    put(key, value)
                }
            }
        }
    }

    fun truncateTree(tree: String, maxChars: Int = DEFAULT_MAX_TREE_CHARS): String {
        if (tree.length <= maxChars) return tree
        val omitted = tree.length - maxChars
        return tree.take(maxChars) + "\n…[truncated $omitted chars]"
    }

    fun truncateText(text: String, maxChars: Int = DEFAULT_MAX_CONTENT_CHARS): String {
        if (text.length <= maxChars) return text
        return text.take(maxChars) + "…[truncated]"
    }
}
