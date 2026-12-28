package com.mystar.agent.llm

import com.mystar.agent.tool.ToolDefinition
import com.mystar.agent.tool.ToolSchemas
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * OpenAI Responses API(`/v1/responses`) 전용 [LlmClient] 구현체.
 * 설정 오류·네트워크 오류·HTTP 비정상 응답·파싱 오류 시 [LlmException]을 던진다.
 */
class OpenAiClient(
    private val config: LlmConfig,
    private val tools: List<ToolDefinition> = ToolSchemas.definitions,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : LlmClient {

    override suspend fun send(messages: List<ChatMessage>): LlmToolResponse =
        send(messages, reasoningEffortOverride = null)

    override suspend fun send(
        messages: List<ChatMessage>,
        reasoningEffortOverride: String?,
    ): LlmToolResponse {
        OpenAiCodec.validateConfig(config)
        val endpoint = OpenAiCodec.buildResponsesUrl(config.baseUrl)
        val effectiveConfig = reasoningEffortOverride
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { config.copy(reasoningEffort = it) }
            ?: config
        val bodyText = OpenAiCodec.encodeRequest(effectiveConfig, messages, tools)

        val request = try {
            Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer ${config.apiKey.trim()}")
                .header("Content-Type", "application/json")
                .post(bodyText.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (e: IllegalArgumentException) {
            throw LlmException("잘못된 LLM_BASE_URL: ${e.message}", e)
        }

        return withContext(ioDispatcher) {
            suspendCancellableCoroutine { continuation ->
                val call = httpClient.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }

                call.enqueue(
                    object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            if (continuation.isCancelled || call.isCanceled()) return
                            continuation.resumeWithException(
                                LlmException("네트워크/호출 실패: ${e.message}", e),
                            )
                        }

                        override fun onResponse(call: Call, response: Response) {
                            try {
                                response.use { res ->
                                    if (!continuation.isActive) return
                                    val responseBody = res.body?.string().orEmpty()
                                    if (!res.isSuccessful) {
                                        val snippet = responseBody.take(500).replace('\n', ' ')
                                        continuation.resumeWithException(
                                            LlmException("HTTP ${res.code}: $snippet"),
                                        )
                                        return
                                    }
                                    val parsed = OpenAiCodec.decodeResponse(responseBody)
                                    if (continuation.isActive) {
                                        continuation.resume(parsed)
                                    }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: LlmException) {
                                if (continuation.isActive) {
                                    continuation.resumeWithException(e)
                                }
                            } catch (e: Exception) {
                                if (continuation.isActive) {
                                    continuation.resumeWithException(
                                        LlmException("응답 처리 실패: ${e.message}", e),
                                    )
                                }
                            }
                        }
                    },
                )
            }
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(75, TimeUnit.SECONDS)
            .build()
    }
}
