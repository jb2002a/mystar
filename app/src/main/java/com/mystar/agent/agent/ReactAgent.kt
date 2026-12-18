package com.mystar.agent.agent

import android.os.SystemClock
import com.mystar.agent.AgentAccessibilityService
import com.mystar.agent.BuildConfig
import com.mystar.agent.EvalRunRecorder
import com.mystar.agent.EvalRunStore
import com.mystar.agent.EvalTag
import com.mystar.agent.StabilizeOutcome
import com.mystar.agent.llm.LlmConfig
import com.mystar.agent.llm.LlmPrompt
import com.mystar.agent.llm.LlmResult
import com.mystar.agent.llm.OpenAiChatClient
import com.mystar.agent.llm.TokenUsage
import com.mystar.agent.tool.AppCatalog
import com.mystar.agent.tool.ToolCall
import com.mystar.agent.tool.ToolRegistry
import com.mystar.agent.tool.ToolResult
import com.mystar.agent.tracing.LangSmithClient
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * M4: reason → act → (안정화 + 최신 트리 갱신) 반복.
 * 영속 히스토리: system + 목표 + assistant/tool 실행 내역.
 * 현재 화면 트리: latestScreen으로 매 LLM 요청 끝에 단발 주입.
 */
class ReactAgent(
    private val llmClient: OpenAiChatClient = OpenAiChatClient(
        config = LlmConfig(
            apiKey = BuildConfig.LLM_API_KEY,
            baseUrl = BuildConfig.LLM_BASE_URL,
            model = BuildConfig.LLM_MODEL,
            reasoningEffort = BuildConfig.LLM_REASONING_EFFORT,
        ),
    ),
    private val tracer: LangSmithClient = LangSmithClient.shared,
) {
    private val running = AtomicBoolean(false)
    private val activeJob = AtomicReference<Job?>(null)

    /** 실행 중이면 현재 실행 코루틴을 취소한다. */
    fun requestStop(): Boolean {
        val job = activeJob.get() ?: return false
        if (!job.isActive) return false
        job.cancel(CancellationException("forced stop"))
        return true
    }

    /**
     * @param onEvent 라운드/도구/안정화/종료 로그를 UI에 스트리밍
     * @param onFinishSummary finish 호출 시 사용자에게 읽어줄 summary (비어 있으면 기본 문구)
     * @param onSpeakQuestion ask_user 질문 TTS
     * @param onAskUser ask_user 대기 — 사람 응답을 반환한다
     * @param evalTag 평가 큐 실행이면 큐/태스크/시도 번호. 단발 실행이면 null
     * @return true if finish로 정상 종료, false if 실패/최대 라운드/중단
     */
    suspend fun run(
        goal: String,
        onEvent: (String) -> Unit = {},
        onFinishSummary: (String) -> Unit = {},
        onSpeakQuestion: suspend (String) -> Unit = {},
        onAskUser: (suspend (AskUserPrompt) -> AskUserAnswer)? = null,
        evalTag: EvalTag? = null,
    ): Boolean {
        if (!running.compareAndSet(false, true)) {
            onEvent("ReAct: 이미 실행 중")
            return false
        }
        val resolvedAskUser: suspend (AskUserPrompt) -> AskUserAnswer = onAskUser ?: { prompt ->
            askUserDefault(prompt, onSpeakQuestion)
        }
        return try {
            coroutineScope {
                val deferred = async {
                    execute(goal.trim(), onEvent, onFinishSummary, resolvedAskUser, evalTag)
                }
                activeJob.set(deferred)
                try {
                    deferred.await()
                } catch (e: CancellationException) {
                    if (currentCoroutineContext().isActive) false else throw e
                } finally {
                    activeJob.compareAndSet(deferred, null)
                }
            }
        } finally {
            running.set(false)
        }
    }

    private suspend fun execute(
        goal: String,
        onEvent: (String) -> Unit,
        onFinishSummary: (String) -> Unit,
        onAskUser: suspend (AskUserPrompt) -> AskUserAnswer,
        evalTag: EvalTag?,
    ): Boolean {
        if (goal.isEmpty()) {
            onEvent("ReAct: 목표가 비어 있음")
            return false
        }

        val configError = llmClient.configErrorOrNull()
        if (configError != null) {
            onEvent("ReAct: $configError")
            return false
        }

        val service = AgentAccessibilityService.instance
        if (service == null) {
            onEvent("ReAct: 접근성 서비스 미연결")
            return false
        }

        onEvent("ReAct: 시작 — 목표=\"$goal\"")
        if (tracer.enabled) {
            onEvent("ReAct: LangSmith tracing ON (project=${BuildConfig.LANGSMITH_PROJECT})")
        }

        val rootRunId = tracer.startRun(
            name = "react_agent_run",
            runType = "chain",
            inputs = buildJsonObject {
                put("goal", LangSmithClient.redactGoal(goal))
            },
        )

        var completedRounds = 0
        var endError: String? = null
        var success = false
        var endReason = "unknown"
        var shouldRecordEval = false
        var latestScreen: String? = null
        val evalRecorder = EvalRunRecorder(task = goal, tag = evalTag)


        // messages 구성 : 앱카탈로그(최초 1회만) + 메세지(시스템 메세지 + 유저 목표 + 누적{tool_selection 기록}) + 현재 화면
        // 1라운드에서는 앱카탈로그 보고 앱 실행 이후 안정화, 화면 보고 tool selection, tool 고르고 화면 보고 tool selection 반복
        try {
            shouldRecordEval = true

            //앱 카탈로그 (최초 1회)
            val appCatalog = withContext(Dispatchers.Default) {
                AppCatalog.buildCatalog(service)
            }
            val initialAppCatalog = LlmPrompt.buildInitialAppCatalogMessage(appCatalog)
            val catalogLines = appCatalog.lines().count { it.isNotBlank() }
            onEvent("ReAct: 앱 카탈로그 1회 주입 준비 ($catalogLines apps)")

            // 메세지 (시스템 메세지 + 유저 목표) 초기화
            val messages = mutableListOf<JsonObject>(
                LlmPrompt.buildSystemMessage(),
                LlmPrompt.buildGoalUserMessage(goal),
            )
            val historyMode = com.mystar.agent.EvalExperimentConfig.screenHistoryMode.value
            

            for (round in 1..MAX_ROUNDS) {
                currentCoroutineContext().ensureActive()
                completedRounds = round
                onEvent("ReAct: 라운드 $round/$MAX_ROUNDS")

                val screenSeen = latestScreen

                val roundAppCatalog = if (round == 1) {
                    onEvent("ReAct: 앱 카탈로그 1회 전달 (히스토리 비누적)")
                    initialAppCatalog
                } else {
                    null
                }

                // 라운드스크린 누적(기본값 null)
                val roundScreen = if (historyMode == com.mystar.agent.ScreenHistoryMode.ACCUMULATE) {
                    null
                } else {
                    latestScreen?.also { screen ->
                        val nodes = screen.lines().count { it.isNotBlank() }
                        onEvent("ReAct: 현재 화면 단발 주입 ($nodes nodes)")
                    }
                }
                // request용 래퍼
                val requestMessages = LlmPrompt.buildRequestMessages(
                    history = messages,
                    initialAppCatalog = roundAppCatalog,
                    currentScreen = roundScreen,
                )

                // 시간기록
                val llmStartedAt = SystemClock.elapsedRealtime()
                val llmResult = chooseNextToolWithTrace(requestMessages, parentRunId = rootRunId)
                val llmMs = SystemClock.elapsedRealtime() - llmStartedAt
                evalRecorder.recordTokens(llmResult)
                
                val chosen = when (llmResult) {
                    is LlmResult.Success -> llmResult
                    is LlmResult.Failure -> {
                        onEvent("ReAct: LLM 실패 — ${llmResult.message}")
                        endReason = "llm_failure"
                        endError = llmResult.message
                        return false
                    }
                }
                val toolCall = chosen.toolCall

                // tool selection 기록
                messages.add(chosen.assistantMessage)
                onEvent(formatToolChoice(toolCall))

                // 선택된 툴 실행
                val (actionResult, toolMs, abortedByUser) = executeTool(
                    toolCall = toolCall,
                    round = round,
                    rootRunId = rootRunId,
                    onEvent = onEvent,
                    onAskUser = onAskUser,
                )

                if (toolCall.name == "finish") {
                    evalRecorder.recordTool(round, toolCall, actionResult, screenSeen, chosen, llmMs, toolMs)
                    onEvent("ReAct: 완료 — ${actionResult.message}")
                    val summary = toolCall.args["summary"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val spokenSummary = summary.ifEmpty { DEFAULT_FINISH_SUMMARY }
                    evalRecorder.recordFinishSummary(spokenSummary)
                    onFinishSummary(spokenSummary)
                    success = actionResult.success
                    endReason = if (success) "finish" else "finish_failed"
                    if (!success) {
                        endError = actionResult.message
                    }
                    return actionResult.success
                }

                evalRecorder.recordTool(round, toolCall, actionResult, screenSeen, chosen, llmMs, toolMs)

                if (abortedByUser) {
                    endReason = "ask_user_abort"
                    endError = actionResult.message.lineSequence().first()
                    return false
                }

                // 툴 실행 후 화면 읽어오기
                val status = if (actionResult.success) "OK" else "실패"
                onEvent("ReAct: 결과 $status — ${actionResult.message.lineSequence().first()}")

                val refreshed = try {
                    refreshLatestScreen(service, onEvent)
                } catch (e: CancellationException) {
                    evalRecorder.attachLastSettle("aborted")
                    throw e
                }
                evalRecorder.attachLastSettle(refreshed.settleLabel)
                latestScreen = refreshed.screen
                val attachedScreen = if (historyMode == com.mystar.agent.ScreenHistoryMode.ACCUMULATE) {
                    latestScreen
                } else {
                    null
                }
                messages.add(
                    LlmPrompt.buildToolResultMessage(
                        toolCallId = toolCall.id,
                        content = actionResult.message,
                        screenTree = attachedScreen,
                    ),
                )
            }

            onEvent("ReAct: 최대 라운드($MAX_ROUNDS) 도달 — 중단 (완료 여부 불명확)")
            endReason = "max_rounds"
            endError = "max rounds reached"
            return false
        } catch (e: CancellationException) {
            onEvent("ReAct: 강제 종료됨")
            endReason = "cancelled"
            endError = "forced stop"
            throw e
        } catch (t: Throwable) {
            val errorSummary = t.message?.takeIf { it.isNotBlank() } ?: t::class.simpleName ?: "unknown error"
            onEvent("ReAct: 예외 발생 — $errorSummary")
            endReason = "exception"
            endError = errorSummary
            if (t is Error) {
                throw t
            }
            return false
        } finally {
            withContext(NonCancellable) {
                tracer.endRun(
                    rootRunId,
                    outputs = buildJsonObject {
                        put("success", success)
                        put("reason", endReason)
                        put("rounds", completedRounds)
                    },
                    error = endError,
                )
                if (shouldRecordEval) {
                    saveEvalRecord(
                        service = service,
                        evalRecorder = evalRecorder,
                        completedRounds = completedRounds,
                        endReason = endReason,
                        endError = endError,
                        latestScreen = latestScreen,
                        onEvent = onEvent,
                    )
                }
            }
        }
    }

    private data class ExecutedTool(
        val result: ToolResult,
        val elapsedMs: Long,
        val abortedByUser: Boolean = false,
    )

    private data class AskUserExecution(
        val result: ToolResult,
        val abortedByUser: Boolean,
    )

    private suspend fun executeTool(
        toolCall: ToolCall,
        round: Int,
        rootRunId: String?,
        onEvent: (String) -> Unit,
        onAskUser: suspend (AskUserPrompt) -> AskUserAnswer,
    ): ExecutedTool {
        val toolRunId = tracer.startRun(
            name = toolCall.name,
            runType = "tool",
            inputs = buildJsonObject {
                put("name", toolCall.name)
                put("args", LangSmithClient.sanitizeToolArgs(toolCall.name, toolCall.args))
                put("round", round)
            },
            parentRunId = rootRunId,
        )

        val toolStartedAt = SystemClock.elapsedRealtime()
        val (actionResult, abortedByUser) = try {
            when (toolCall.name) {
                "ask_user" -> executeAskUser(
                    toolCall = toolCall,
                    onEvent = onEvent,
                    onAskUser = onAskUser,
                ).let { it.result to it.abortedByUser }
                else -> withContext(Dispatchers.Default) {
                    ToolRegistry.execute(toolCall)
                } to false
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                tracer.endRun(
                    toolRunId,
                    outputs = buildJsonObject { put("error", "cancelled") },
                    error = "cancelled",
                )
            }
            throw e
        }
        val toolMs = SystemClock.elapsedRealtime() - toolStartedAt

        tracer.endRun(
            toolRunId,
            outputs = buildJsonObject {
                put("success", actionResult.success)
                put(
                    "message",
                    LangSmithClient.sanitizeToolResultMessage(actionResult.message),
                )
            },
            error = if (actionResult.success) null else actionResult.message.lineSequence().first(),
        )
        return ExecutedTool(result = actionResult, elapsedMs = toolMs, abortedByUser = abortedByUser)
    }

    private suspend fun saveEvalRecord(
        service: AgentAccessibilityService,
        evalRecorder: EvalRunRecorder,
        completedRounds: Int,
        endReason: String,
        endError: String?,
        latestScreen: String?,
        onEvent: (String) -> Unit,
    ) {
        val finalScreen = withContext(Dispatchers.Default) {
            service.getScreenTree()
        } ?: latestScreen
        val record = evalRecorder.buildRecord(
            rounds = completedRounds,
            endReason = endReason,
            endError = endError,
            finalScreen = finalScreen,
            finalPackage = service.activePackageName(),
        )
        val fileName = EvalRunStore.save(service, record)
        if (fileName != null) {
            onEvent("ReAct: 평가 JSON 저장 — $fileName")
        } else {
            onEvent("ReAct: 평가 JSON 저장 실패")
        }
    }

    private data class ScreenRefreshResult(
        val settleLabel: String,
        val screen: String?,
    )

    private suspend fun refreshLatestScreen(
        service: AgentAccessibilityService,
        onEvent: (String) -> Unit,
    ): ScreenRefreshResult {
        onEvent(
            "ReAct: 안정화 대기 (poll=${AgentAccessibilityService.STABILIZE_POLL_MS}ms" +
                " match=${AgentAccessibilityService.STABILIZE_MATCH_COUNT}" +
                " hard=${AgentAccessibilityService.HARD_TIMEOUT_MS}ms)",
        )
        val outcome = service.waitForUiSettle()
        val settleLabel = when (outcome) {
            StabilizeOutcome.QUIET -> "matched"
            StabilizeOutcome.HARD_TIMEOUT -> "hard timeout"
        }
        onEvent("ReAct: 안정화 종료 ($settleLabel)")

        val tree = withContext(Dispatchers.Default) {
            service.getScreenTree()
        }
        if (tree != null) {
            val nodes = tree.lines().count { it.isNotBlank() }
            onEvent("ReAct: 트리 갱신 ($nodes nodes)")
        } else {
            onEvent("ReAct: 트리 null (root 없음)")
        }
        return ScreenRefreshResult(settleLabel = settleLabel, screen = tree)
    }

    private suspend fun executeAskUser(
        toolCall: ToolCall,
        onEvent: (String) -> Unit,
        onAskUser: suspend (AskUserPrompt) -> AskUserAnswer,
    ): AskUserExecution {
        return when (val parsed = ToolRegistry.parseAskUserPrompt(toolCall.args)) {
            is ToolRegistry.AskUserParseResult.Error -> AskUserExecution(
                result = ToolResult(false, parsed.message),
                abortedByUser = false,
            )
            is ToolRegistry.AskUserParseResult.Ok -> {
                onEvent("ReAct: 사용자에게 승인 요청")
                val answer = withTimeoutOrNull(ASK_USER_TIMEOUT_MS) {
                    onAskUser(parsed.prompt)
                } ?: AskUserAnswer.Timeout
                AskUserExecution(
                    result = AskUserResultFormatter.toToolResult(
                        answer = answer,
                        timeoutSeconds = (ASK_USER_TIMEOUT_MS / 1000L).toInt(),
                    ),
                    abortedByUser = answer is AskUserAnswer.Cancelled,
                )
            }
        }
    }

    private suspend fun askUserDefault(
        prompt: AskUserPrompt,
        speakQuestion: suspend (String) -> Unit,
    ): AskUserAnswer {
        val service = AgentAccessibilityService.instance
            ?: return AskUserAnswer.Timeout
        return service.askUser(
            prompt = prompt,
            speakQuestion = speakQuestion,
        )
    }

    private suspend fun chooseNextToolWithTrace(
        messages: List<JsonObject>,
        parentRunId: String?,
    ): LlmResult {
        val tools = ToolRegistry.definitions
        val model = llmClient.config.model
        val llmRunId = tracer.startRun(
            name = "choose_next_tool",
            runType = "llm",
            inputs = buildJsonObject {
                put("model", model)
                put("messages", LangSmithClient.sanitizeMessages(messages))
                put("message_count", messages.size)
                put("tools", OpenAiChatClient.toolsToJson(tools))
                put("tool_choice", "required")
            },
            parentRunId = parentRunId,
            extra = buildJsonObject {
                put(
                    "metadata",
                    buildJsonObject {
                        put("ls_provider", "openai")
                        put("ls_model_name", model)
                        put("ls_model_type", "chat")
                    },
                )
            },
        )
        val startedAt = SystemClock.elapsedRealtime()
        return try {
            val result = llmClient.chooseNextTool(messages, tools)
            val usageJson = result.usage.toJsonOrNull()
            when (result) {
                is LlmResult.Success -> {
                    tracer.endRun(
                        llmRunId,
                        outputs = buildJsonObject {
                            put("model", model)
                            put("latency_ms", result.latencyMs)
                            put("tool_name", result.toolCall.name)
                            put(
                                "tool_args",
                                LangSmithClient.sanitizeToolArgs(result.toolCall.name, result.toolCall.args),
                            )
                            put("tool_call_id", result.toolCall.id)
                            if (usageJson != null) put("usage_metadata", usageJson)
                        },
                    )
                }
                is LlmResult.Failure -> {
                    tracer.endRun(
                        llmRunId,
                        outputs = buildJsonObject {
                            put("model", model)
                            put("latency_ms", result.latencyMs)
                            put("error", result.message)
                            if (usageJson != null) put("usage_metadata", usageJson)
                        },
                        error = result.message,
                    )
                }
            }
            result
        } catch (e: CancellationException) {
            val latencyMs = SystemClock.elapsedRealtime() - startedAt
            withContext(NonCancellable) {
                tracer.endRun(
                    llmRunId,
                    outputs = buildJsonObject {
                        put("error", "cancelled")
                        put("latency_ms", latencyMs)
                    },
                    error = "cancelled",
                )
            }
            throw e
        }
    }

    private fun TokenUsage.toJsonOrNull(): JsonObject? {
        if (inputTokens == null && outputTokens == null && totalTokens == null) return null
        return buildJsonObject {
            inputTokens?.let { put("input_tokens", it) }
            outputTokens?.let { put("output_tokens", it) }
            totalTokens?.let { put("total_tokens", it) }
        }
    }

    private fun formatToolChoice(toolCall: ToolCall): String {
        val reason = toolCall.args["reason"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "(reason 없음)"
        val otherArgs = buildJsonObject {
            for ((key, value) in toolCall.args) {
                if (key != "reason") {
                    put(key, value)
                }
            }
        }
        val argsSuffix = if (otherArgs.isEmpty()) "" else " $otherArgs"
        return "ReAct: 선택 ${toolCall.name} — $reason$argsSuffix"
    }

    companion object {
        const val MAX_ROUNDS = 20
        const val DEFAULT_FINISH_SUMMARY = "작업을 마쳤습니다."
        const val ASK_USER_TIMEOUT_MS = 15_000L

        val shared = ReactAgent()
    }
}
