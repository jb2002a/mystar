package com.mystar.agent.logging

import com.mystar.agent.core.AgentRunConfig
import com.mystar.agent.core.AgentRunLogger
import com.mystar.agent.core.RunStatus
import com.mystar.agent.llm.ChatMessage
import com.mystar.agent.llm.LlmToolCall
import com.mystar.agent.llm.LlmToolResponse
import com.mystar.agent.tool.StopReason
import com.mystar.agent.tool.ToolResult
import com.mystar.agent.tree.ScreenSnapshot
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class LangSmithConfig(
    val apiKey: String,
    val projectName: String,
    val endpoint: String = DEFAULT_ENDPOINT,
) {
    val enabled: Boolean
        get() = apiKey.isNotBlank() && projectName.isNotBlank()

    companion object {
        const val DEFAULT_ENDPOINT = "https://api.smith.langchain.com"
    }
}

interface LangSmithTransport {
    suspend fun postRun(body: JsonObject)
    suspend fun patchRun(runId: String, body: JsonObject)
}

class OkHttpLangSmithTransport(
    private val config: LangSmithConfig,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val warningLogger: (String) -> Unit = {},
) : LangSmithTransport {

    private val baseUrl: String
        get() = config.endpoint.ifBlank { LangSmithConfig.DEFAULT_ENDPOINT }.trimEnd('/')

    override suspend fun postRun(body: JsonObject) {
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url("$baseUrl/runs")
                    .header("x-api-key", config.apiKey)
                    .header("Content-Type", "application/json")
                    .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        val snippet = response.body?.string().orEmpty().take(160).replace('\n', ' ')
                        warningLogger("LangSmith POST /runs HTTP ${response.code}: $snippet")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                warningLogger("LangSmith POST /runs failed: ${e.message}")
            }
        }
    }

    override suspend fun patchRun(runId: String, body: JsonObject) {
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url("$baseUrl/runs/$runId")
                    .header("x-api-key", config.apiKey)
                    .header("Content-Type", "application/json")
                    .patch(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        val snippet = response.body?.string().orEmpty().take(160).replace('\n', ' ')
                        warningLogger("LangSmith PATCH /runs/$runId HTTP ${response.code}: $snippet")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                warningLogger("LangSmith PATCH /runs/$runId failed: ${e.message}")
            }
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * [AgentRunLogger] 이벤트를 LangSmith Run API(chain -> llm/tool 스팬)로 비동기 전송한다.
 * Channel 단일 워커를 통해 POST -> PATCH 전송 순서를 보장하며, 예외를 외부로 전파하지 않는다.
 */
class LangSmithLogger(
    private val config: LangSmithConfig,
    private val transport: LangSmithTransport = OkHttpLangSmithTransport(config),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val warningLogger: (String) -> Unit = {},
) : AgentRunLogger {

    val enabled: Boolean get() = config.enabled

    private val lock = Any()
    private val queue = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    private var rootRunId: String? = null
    private var latestScreen: ScreenSnapshot? = null
    private val openLlmSpans = mutableMapOf<Int, String>()
    private val openToolSpans = mutableMapOf<Int, String>()

    init {
        if (config.enabled) {
            scope.launch {
                for (task in queue) {
                    try {
                        task()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        warningLogger("LangSmith worker error: ${e.message}")
                    }
                }
            }
        }
    }

    override fun onRunStarted(goal: String, config: AgentRunConfig) {
        if (!enabled) return
        val runId = idGenerator()
        val startTime = formatIsoUtc(clockMs())
        val safeGoal = LogPayloadTruncator.truncateText(goal)

        synchronized(lock) {
            rootRunId = runId
            latestScreen = null
            openLlmSpans.clear()
            openToolSpans.clear()
        }

        val body = buildJsonObject {
            put("id", runId)
            put("name", "MyStarAgentRun")
            put("run_type", "chain")
            put("session_name", this@LangSmithLogger.config.projectName)
            put("start_time", startTime)
            put(
                "inputs",
                buildJsonObject {
                    put("goal", safeGoal)
                    put("tree_mode", config.treeMode.name)
                    put("screen_history_mode", config.screenHistoryMode.name)
                    put("max_rounds", config.maxRounds)
                    config.reasoningEffort?.let { put("reasoning_effort", it) }
                },
            )
        }
        enqueue { transport.postRun(body) }
    }

    override fun onScreenRefreshed(round: Int, snapshot: ScreenSnapshot) {
        if (!enabled) return
        synchronized(lock) {
            latestScreen = snapshot
        }
    }

    override fun onLlmStarted(round: Int, messages: List<ChatMessage>) {
        if (!enabled) return
        val parentId: String
        val screenSnapshot: ScreenSnapshot?
        val spanId = idGenerator()
        val startTime = formatIsoUtc(clockMs())

        synchronized(lock) {
            parentId = rootRunId ?: return
            screenSnapshot = latestScreen
            openLlmSpans[round] = spanId
        }

        val serializedMessages = serializeMessages(messages)
        val body = buildJsonObject {
            put("id", spanId)
            put("name", "round-$round-llm")
            put("run_type", "llm")
            put("session_name", config.projectName)
            put("parent_run_id", parentId)
            put("start_time", startTime)
            put(
                "inputs",
                buildJsonObject {
                    put("messages", serializedMessages)
                    put("round", round)
                    put("package_name", screenSnapshot?.packageName ?: "")
                    put("node_count", screenSnapshot?.nodes?.size ?: 0)
                    put(
                        "screen_preview",
                        screenSnapshot?.text?.let { LogPayloadTruncator.truncateTree(it) }.orEmpty(),
                    )
                },
            )
        }
        enqueue { transport.postRun(body) }
    }

    private fun serializeMessages(messages: List<ChatMessage>): JsonArray = buildJsonArray {
        for (message in messages) {
            when (message) {
                is ChatMessage.System -> addJsonObject {
                    put("role", "system")
                    put("content", LogPayloadTruncator.truncateTree(message.content, MAX_MESSAGE_CONTENT_CHARS))
                }
                is ChatMessage.User -> addJsonObject {
                    put("role", "user")
                    put("content", LogPayloadTruncator.truncateTree(message.content, MAX_MESSAGE_CONTENT_CHARS))
                }
                is ChatMessage.Assistant -> addJsonObject {
                    put("role", "assistant")
                    put(
                        "content",
                        message.content?.let {
                            LogPayloadTruncator.truncateTree(it, MAX_MESSAGE_CONTENT_CHARS)
                        }.orEmpty(),
                    )
                    put(
                        "tool_calls",
                        buildJsonArray {
                            addJsonObject {
                                put("id", message.toolCallId)
                                put("type", "function")
                                put(
                                    "function",
                                    buildJsonObject {
                                        put("name", message.toolName)
                                        put("arguments", message.argumentsJson)
                                    },
                                )
                            }
                        },
                    )
                }
                is ChatMessage.ToolResult -> addJsonObject {
                    put("role", "tool")
                    put("tool_call_id", message.toolCallId)
                    put("name", message.name)
                    put("content", LogPayloadTruncator.truncateTree(message.content, MAX_MESSAGE_CONTENT_CHARS))
                }
            }
        }
    }

    override fun onLlmFinished(round: Int, response: LlmToolResponse, durationMs: Long) {
        if (!enabled) return
        val spanId = synchronized(lock) { openLlmSpans.remove(round) } ?: return
        val endTime = formatIsoUtc(clockMs())
        val safeArgs = LogPayloadTruncator.truncateToolArgumentsObject(
            response.toolCall.argumentsJson,
        )

        val body = buildJsonObject {
            put("end_time", endTime)
            put(
                "outputs",
                buildJsonObject {
                    put("duration_ms", durationMs)
                    put("tool_call_id", response.toolCall.id)
                    put("tool_name", response.toolCall.name)
                    put("arguments", safeArgs)
                    response.assistantContent?.let {
                        put("assistant_content", LogPayloadTruncator.truncateText(it))
                    }
                    response.usage?.let { usage ->
                        put(
                            "usage",
                            buildJsonObject {
                                put("prompt_tokens", usage.promptTokens)
                                put("completion_tokens", usage.completionTokens)
                                put("total_tokens", usage.totalTokens)
                                usage.reasoningTokens?.let { put("reasoning_tokens", it) }
                            },
                        )
                    }
                },
            )
        }
        enqueue { transport.patchRun(spanId, body) }
    }

    override fun onToolStarted(round: Int, call: LlmToolCall) {
        if (!enabled) return
        val parentId: String
        val spanId = idGenerator()
        val startTime = formatIsoUtc(clockMs())

        synchronized(lock) {
            parentId = rootRunId ?: return
            openToolSpans[round] = spanId
        }

        val safeArgs = LogPayloadTruncator.truncateToolArgumentsObject(call.argumentsJson)
        val body = buildJsonObject {
            put("id", spanId)
            put("name", "round-$round-${call.name}")
            put("run_type", "tool")
            put("session_name", config.projectName)
            put("parent_run_id", parentId)
            put("start_time", startTime)
            put(
                "inputs",
                buildJsonObject {
                    put("round", round)
                    put("tool_call_id", call.id)
                    put("tool_name", call.name)
                    put("arguments", safeArgs)
                },
            )
        }
        enqueue { transport.postRun(body) }
    }

    override fun onToolFinished(
        round: Int,
        call: LlmToolCall,
        result: ToolResult,
        durationMs: Long,
    ) {
        if (!enabled) return
        val spanId = synchronized(lock) { openToolSpans.remove(round) } ?: return
        val endTime = formatIsoUtc(clockMs())
        val errorText = when (result) {
            is ToolResult.Failed -> LogPayloadTruncator.truncateText(result.output)
            is ToolResult.Stop -> (result.reason as? StopReason.Aborted)?.let {
                LogPayloadTruncator.truncateText(it.reason)
            }
            is ToolResult.Success -> null
        }

        val body = buildJsonObject {
            put("end_time", endTime)
            put(
                "outputs",
                buildJsonObject {
                    put("duration_ms", durationMs)
                    put("output", LogPayloadTruncator.truncateText(result.output))
                },
            )
            if (errorText != null) {
                put("error", errorText)
            }
        }
        enqueue { transport.patchRun(spanId, body) }
    }

    override fun onRunFinished(status: RunStatus, summary: String?, errorMessage: String?) {
        if (!enabled) return
        val currentRootId: String
        val danglingLlm: List<String>
        val danglingTool: List<String>
        val endTime = formatIsoUtc(clockMs())

        synchronized(lock) {
            currentRootId = rootRunId ?: return
            rootRunId = null
            danglingLlm = openLlmSpans.values.toList()
            openLlmSpans.clear()
            danglingTool = openToolSpans.values.toList()
            openToolSpans.clear()
            latestScreen = null
        }

        val abortMessage = errorMessage?.let { LogPayloadTruncator.truncateText(it) }
            ?: "실행 종료($status)"

        // 예외나 취소로 닫히지 않은 자식 스팬을 먼저 종료한다.
        for (spanId in danglingLlm + danglingTool) {
            val childBody = buildJsonObject {
                put("end_time", endTime)
                put("outputs", buildJsonObject { put("aborted", true) })
                put("error", abortMessage)
            }
            enqueue { transport.patchRun(spanId, childBody) }
        }

        val rootBody = buildJsonObject {
            put("end_time", endTime)
            put(
                "outputs",
                buildJsonObject {
                    put("status", status.name)
                    summary?.let { put("summary", LogPayloadTruncator.truncateText(it)) }
                },
            )
            if (status != RunStatus.FINISH && errorMessage != null) {
                put("error", LogPayloadTruncator.truncateText(errorMessage))
            }
        }
        enqueue { transport.patchRun(currentRootId, rootBody) }
    }

    private fun enqueue(task: suspend () -> Unit) {
        queue.trySend(task)
    }

    companion object {
        private const val MAX_MESSAGE_CONTENT_CHARS = 8000

        private fun formatIsoUtc(epochMs: Long): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return fmt.format(Date(epochMs))
        }
    }
}
