package com.mystar.agent.logging

import com.mystar.agent.core.AgentRunConfig
import com.mystar.agent.core.AgentRunLogger
import com.mystar.agent.core.RunStatus
import com.mystar.agent.llm.LlmToolCall
import com.mystar.agent.llm.LlmToolResponse
import com.mystar.agent.tool.StopReason
import com.mystar.agent.tool.ToolResult
import com.mystar.agent.tree.ScreenSnapshot
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 실행 1회의 이벤트를 메모리에 수집한 뒤 종료 시 [runsDir] 아래 JSON 파일로 기록한다.
 */
class LocalJsonLogger(
    private val runsDir: File,
    private val maxScreenPreviewChars: Int = DEFAULT_MAX_SCREEN_PREVIEW_CHARS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val warningLogger: (String) -> Unit = {},
) : AgentRunLogger {

    private val lock = Any()
    private val json = Json { prettyPrint = true }

    private var activeRun: RunBuffer? = null

    @Volatile
    var lastWrittenFile: File? = null
        private set

    override fun onRunStarted(goal: String, config: AgentRunConfig) {
        synchronized(lock) {
            val id = idGenerator()
            val now = clockMs()
            activeRun = RunBuffer(
                runId = id,
                goal = goal,
                config = config,
                startedAtMs = now,
                startedAtIso = formatIsoUtc(now),
            )
        }
    }

    override fun onRoundStarted(round: Int) {
        synchronized(lock) {
            val run = activeRun ?: return
            run.getOrCreateRound(round)
        }
    }

    override fun onLlmFinished(round: Int, response: LlmToolResponse, durationMs: Long) {
        synchronized(lock) {
            val run = activeRun ?: return
            val entry = run.getOrCreateRound(round)
            entry.llm = buildJsonObject {
                put("duration_ms", durationMs)
                put("tool_call_id", response.toolCall.id)
                put("tool_name", response.toolCall.name)
                put("arguments_json", response.toolCall.argumentsJson)
                put("assistant_content", response.assistantContent)
                val usage = response.usage
                if (usage != null) {
                    put(
                        "usage",
                        buildJsonObject {
                            put("prompt_tokens", usage.promptTokens)
                            put("completion_tokens", usage.completionTokens)
                            put("total_tokens", usage.totalTokens)
                            usage.reasoningTokens?.let { put("reasoning_tokens", it) }
                        },
                    )
                } else {
                    put("usage", JsonNull)
                }
            }
        }
    }

    override fun onToolFinished(
        round: Int,
        call: LlmToolCall,
        result: ToolResult,
        durationMs: Long,
    ) {
        synchronized(lock) {
            val run = activeRun ?: return
            val entry = run.getOrCreateRound(round)
            val outcome = when (result) {
                is ToolResult.Success -> "SUCCESS"
                is ToolResult.Failed -> "FAILED"
                is ToolResult.Stop -> when (result.reason) {
                    is StopReason.Finished -> "STOP_FINISHED"
                    is StopReason.Aborted -> "STOP_ABORTED"
                }
            }
            entry.tool = buildJsonObject {
                put("duration_ms", durationMs)
                put("tool_name", call.name)
                put("arguments_json", call.argumentsJson)
                put("outcome", outcome)
                put("output", result.output)
            }
        }
    }

    override fun onScreenRefreshed(round: Int, snapshot: ScreenSnapshot) {
        synchronized(lock) {
            val run = activeRun ?: return
            val screenJson = encodeScreen(snapshot)
            if (round <= 0) {
                run.initialScreen = screenJson
            } else {
                run.getOrCreateRound(round).screenAfter = screenJson
            }
        }
    }

    override fun onLog(message: String) {
        synchronized(lock) {
            activeRun?.logs?.add(message)
        }
    }

    override fun onRunFinished(status: RunStatus, summary: String?, errorMessage: String?) {
        val run = synchronized(lock) {
            val current = activeRun ?: return
            activeRun = null
            current
        }

        val finishedAtMs = clockMs()
        val finishedAtIso = formatIsoUtc(finishedAtMs)
        val durationMs = (finishedAtMs - run.startedAtMs).coerceAtLeast(0L)

        val payload = buildJsonObject {
            put("run_id", run.runId)
            put("goal", run.goal)
            put("started_at", run.startedAtIso)
            put("finished_at", finishedAtIso)
            put("duration_ms", durationMs)
            put(
                "config",
                buildJsonObject {
                    put("tree_mode", run.config.treeMode.name)
                    put("screen_history_mode", run.config.screenHistoryMode.name)
                    put("max_rounds", run.config.maxRounds)
                    put("reasoning_effort", run.config.reasoningEffort)
                },
            )
            put("status", status.name)
            put("summary", summary)
            put("error_message", errorMessage)
            put("initial_screen", run.initialScreen ?: JsonNull)
            put(
                "rounds",
                buildJsonArray {
                    for ((roundNumber, entry) in run.rounds.toSortedMap()) {
                        add(
                            buildJsonObject {
                                put("round", roundNumber)
                                put("llm", entry.llm ?: JsonNull)
                                put("tool", entry.tool ?: JsonNull)
                                put("screen_after", entry.screenAfter ?: JsonNull)
                            },
                        )
                    }
                },
            )
            put(
                "logs",
                buildJsonArray {
                    for (line in run.logs) {
                        add(kotlinx.serialization.json.JsonPrimitive(line))
                    }
                },
            )
        }

        try {
            if (!runsDir.exists() && !runsDir.mkdirs()) {
                warningLogger("LocalJsonLogger: 디렉터리 생성 실패: ${runsDir.absolutePath}")
                return
            }
            val fileStamp = formatFileTimestamp(run.startedAtMs)
            val shortId = run.runId.take(8)
            val file = File(runsDir, "run_${fileStamp}_$shortId.json")
            file.writeText(json.encodeToString(JsonObject.serializer(), payload), Charsets.UTF_8)
            lastWrittenFile = file
        } catch (e: Exception) {
            warningLogger("LocalJsonLogger: JSON 파일 저장 실패: ${e.message}")
        }
    }

    private fun encodeScreen(snapshot: ScreenSnapshot): JsonObject = buildJsonObject {
        put("package_name", snapshot.packageName)
        put("mode", snapshot.mode.name)
        put("node_count", snapshot.nodes.size)
        put(
            "text_preview",
            LogPayloadTruncator.truncateTree(snapshot.text, maxScreenPreviewChars),
        )
    }

    private class RoundBuffer {
        var llm: JsonObject? = null
        var tool: JsonObject? = null
        var screenAfter: JsonObject? = null
    }

    private class RunBuffer(
        val runId: String,
        val goal: String,
        val config: AgentRunConfig,
        val startedAtMs: Long,
        val startedAtIso: String,
    ) {
        var initialScreen: JsonObject? = null
        val rounds = mutableMapOf<Int, RoundBuffer>()
        val logs = mutableListOf<String>()

        fun getOrCreateRound(round: Int): RoundBuffer =
            rounds.getOrPut(round) { RoundBuffer() }
    }

    companion object {
        const val DEFAULT_MAX_SCREEN_PREVIEW_CHARS = 4000

        private fun formatIsoUtc(epochMs: Long): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return fmt.format(Date(epochMs))
        }

        private fun formatFileTimestamp(epochMs: Long): String {
            val fmt = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return fmt.format(Date(epochMs))
        }
    }
}
