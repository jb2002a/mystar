package com.mystar.agent.llm

import android.util.Log
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * OpenAI 호환 Chat Completions HTTP 클라이언트.
 * 트레이싱·도구 레지스트리·전역 설정에 의존하지 않고 순수 요청/응답 처리만 담당한다.
 */
class OpenAiChatClient(
    val config: LlmConfig,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val parser: OpenAiResponseParser = OpenAiResponseParser(),
) {
    fun configErrorOrNull(): String? = config.configErrorOrNull()

    suspend fun chooseNextTool(
        messages: List<JsonObject>,
        tools: List<ToolDefinition>,
    ): LlmResult {
        config.configErrorOrNull()?.let { return LlmResult.Failure(it) }

        return withContext(Dispatchers.IO) {
            val endpoint = buildChatCompletionsUrl(config.baseUrl)
            val bodyText = buildRequestBody(messages, tools).toString()
            Log.i(TAG, "LLM req → $endpoint model=${config.model} messages=${messages.size}")
            logChunked("LLM req body", bodyText)

            val startedAt = System.currentTimeMillis()
            val request = buildHttpRequest(endpoint, bodyText)

            try {
                httpClient.newCall(request).awaitResponse().use { response ->
                    handleResponse(response, startedAt)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val latencyMs = System.currentTimeMillis() - startedAt
                Log.e(TAG, "LLM call failed: ${e.message}", e)
                LlmResult.Failure(
                    message = "네트워크/호출 실패: ${e.message}",
                    latencyMs = latencyMs,
                )
            }
        }
    }

    private fun buildHttpRequest(endpoint: String, bodyText: String): Request =
        Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer ${config.apiKey}")
            .header("Content-Type", "application/json")
            .post(bodyText.toRequestBody(JSON_MEDIA_TYPE))
            .build()

    private fun handleResponse(response: Response, startedAt: Long): LlmResult {
        val responseBody = response.body?.string().orEmpty()
        val latencyMs = System.currentTimeMillis() - startedAt
        Log.i(TAG, "LLM res ← HTTP ${response.code} (${responseBody.length} chars)")
        logChunked("LLM res body", responseBody)

        val usage = parser.parseUsage(responseBody)
        if (!response.isSuccessful) {
            val snippet = responseBody.take(200).replace('\n', ' ')
            return LlmResult.Failure(
                message = "HTTP ${response.code}: $snippet",
                usage = usage,
                latencyMs = latencyMs,
            )
        }
        return parser.parseToolCall(responseBody, usage = usage, latencyMs = latencyMs)
    }

    private fun buildRequestBody(
        messages: List<JsonObject>,
        tools: List<ToolDefinition>,
    ): JsonObject = buildJsonObject {
        put("model", config.model)
        put("messages", JsonArray(messages))
        put("tools", toolsToJson(tools))
        put("tool_choice", "required")
        put("temperature", config.temperature)
        if (config.reasoningEffort.isNotBlank()) {
            put("reasoning_effort", config.reasoningEffort)
        }
    }

    private fun logChunked(label: String, text: String) {
        if (text.isEmpty()) {
            Log.i(TAG, "$label: <empty>")
            return
        }
        if (text.length <= LOG_CHUNK) {
            Log.i(TAG, "$label:\n$text")
            return
        }
        val chunks = text.chunked(LOG_CHUNK)
        chunks.forEachIndexed { index, chunk ->
            Log.i(TAG, "$label (${index + 1}/${chunks.size}):\n$chunk")
        }
    }

    private suspend fun Call.awaitResponse(): Response =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { cancel() }
            enqueue(object : Callback {
                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response)
                    } else {
                        response.close()
                    }
                }

                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resumeWithException(e)
                    }
                }
            })
        }

    companion object {
        private const val TAG = "AgentA11y"
        private const val LOG_CHUNK = 3500
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(75, TimeUnit.SECONDS)
            .build()

        fun buildChatCompletionsUrl(baseUrl: String): String {
            val trimmed = baseUrl.trimEnd('/')
            return if (trimmed.endsWith("/chat/completions")) {
                trimmed
            } else {
                "$trimmed/chat/completions"
            }
        }

        fun toolsToJson(defs: List<ToolDefinition>): JsonArray = buildJsonArray {
            for (def in defs) {
                add(
                    buildJsonObject {
                        put("type", "function")
                        put(
                            "function",
                            buildJsonObject {
                                put("name", def.name)
                                put("description", def.description)
                                put("parameters", def.parameters)
                            },
                        )
                    },
                )
            }
        }
    }
}
