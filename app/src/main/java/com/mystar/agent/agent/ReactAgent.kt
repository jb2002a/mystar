package com.mystar.agent.agent

import android.os.SystemClock
import com.mystar.agent.AgentAccessibilityService
import com.mystar.agent.BuildConfig
import com.mystar.agent.EvalRunRecord
import com.mystar.agent.EvalRunStore
import com.mystar.agent.EvalTag
import com.mystar.agent.EvalToolEntry
import com.mystar.agent.StabilizeOutcome
import com.mystar.agent.llm.LlmClient
import com.mystar.agent.llm.LlmResult
import com.mystar.agent.tool.AppCatalog
import com.mystar.agent.tool.ToolCall
import com.mystar.agent.tool.ToolRegistry
import com.mystar.agent.tool.ToolResult
import com.mystar.agent.tracing.LangSmithClient
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val llmClient: LlmClient = LlmClient.create(),
    private val tracer: LangSmithClient = LangSmithClient.shared,
) {
    private val running = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private val mutex = Mutex()

    /** 실행 중이면 다음 체크 지점에서 루프를 강제 종료한다. */
    fun requestStop(): Boolean {
        if (!running.get()) return false
        stopRequested.set(true)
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
    ): Boolean = mutex.withLock {
        if (!running.compareAndSet(false, true)) {
            onEvent("ReAct: 이미 실행 중")
            return false
        }
        stopRequested.set(false)
        val resolvedAskUser: suspend (AskUserPrompt) -> AskUserAnswer = onAskUser ?: { prompt ->
            askUserDefault(prompt, onSpeakQuestion)
        }
        try {
            execute(goal.trim(), onEvent, onFinishSummary, onSpeakQuestion, resolvedAskUser, evalTag)
        } finally {
            running.set(false)
            stopRequested.set(false)
        }
    }

    private suspend fun execute(
        goal: String,
        onEvent: (String) -> Unit,
        onFinishSummary: (String) -> Unit,
        onSpeakQuestion: suspend (String) -> Unit,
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
        val runStartedAt = SystemClock.elapsedRealtime()
        var shouldRecordEval = false
        var tokensIn = 0
        var tokensOut = 0
        var tokensTotal = 0
        var finishSummary: String? = null
        var hitlCount = 0
        val toolRecords = mutableListOf<EvalToolEntry>()

        fun accumulateTokens(llmResult: LlmResult) {
            when (llmResult) {
                is LlmResult.Success -> {
                    llmResult.inputTokens?.let { tokensIn += it }
                    llmResult.outputTokens?.let { tokensOut += it }
                    llmResult.totalTokens?.let { tokensTotal += it }
                }
                is LlmResult.Failure -> {
                    llmResult.inputTokens?.let { tokensIn += it }
                    llmResult.outputTokens?.let { tokensOut += it }
                    llmResult.totalTokens?.let { tokensTotal += it }
                }
            }
        }

        fun recordTool(
            round: Int,
            toolCall: ToolCall,
            actionResult: ToolResult,
            screen: String?,
            llmResult: LlmResult.Success,
            llmMs: Long,
            toolMs: Long,
        ) {
            val reason = toolCall.args["reason"]?.jsonPrimitive?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
            toolRecords.add(
                EvalToolEntry(
                    round = round,
                    name = toolCall.name,
                    reason = reason,
                    args = toolCall.args,
                    ok = actionResult.success,
                    result = actionResult.message,
                    screen = screen,
                    settle = null,
                    tokensIn = llmResult.inputTokens,
                    tokensOut = llmResult.outputTokens,
                    tokensTotal = llmResult.totalTokens,
                    llmMs = llmMs,
                    toolMs = toolMs,
                ),
            )
            if (toolCall.name == "ask_user" && actionResult.success) {
                hitlCount++
            }
        }

        fun cancelled(): Boolean {
            if (!stopRequested.get()) return false
            onEvent("ReAct: 강제 종료됨")
            endReason = "cancelled"
            endError = "forced stop"
            return true
        }

        try {
            shouldRecordEval = true

            // 초기 트리 주입 임시 비활성. 첫 화면은 행동 후 tool_result로만 본다.
            // val initialTree = withContext(Dispatchers.Default) {
            //     service.getScreenTree()
            // }
            // if (initialTree == null) {
            //     onEvent("ReAct: 초기 화면 트리 null (활성 창 없음?)")
            //     endReason = "initial_tree_null"
            //     endError = "initial screen tree null"
            //     return false
            // }
            // val initialNodes = initialTree.lines().count { it.isNotBlank() }
            // onEvent("ReAct: 초기 트리 1회 주입 준비 ($initialNodes nodes)")

            val appCatalog = withContext(Dispatchers.Default) {
                AppCatalog.buildCatalog(service)
            }
            val catalogLines = appCatalog.lines().count { it.isNotBlank() }
            onEvent("ReAct: 앱 카탈로그 1회 주입 준비 ($catalogLines apps)")

            val messages = mutableListOf<JsonObject>(
                llmClient.buildSystemMessage(),
                llmClient.buildGoalUserMessage(goal),
            )
            val historyMode = com.mystar.agent.EvalExperimentConfig.screenHistoryMode.value
            val initialAppCatalog = llmClient.buildInitialAppCatalogMessage(appCatalog)
            // val initialScreenContext = llmClient.buildInitialScreenContextMessage(initialTree)
            var latestScreen: String? = null

            /** @return 평가 기록용 안정화 결과 라벨 */
            suspend fun refreshLatestScreen(): String {
                onEvent(
                    "ReAct: 안정화 대기 (poll=${AgentAccessibilityService.STABILIZE_POLL_MS}ms" +
                        " match=${AgentAccessibilityService.STABILIZE_MATCH_COUNT}" +
                        " hard=${AgentAccessibilityService.HARD_TIMEOUT_MS}ms)",
                )
                val outcome = service.waitForUiSettle(
                    aborted = { stopRequested.get() },
                )
                val settleLabel = when (outcome) {
                    StabilizeOutcome.QUIET -> "matched"
                    StabilizeOutcome.HARD_TIMEOUT -> "hard timeout"
                    StabilizeOutcome.ABORTED -> "aborted"
                }
                if (cancelled()) return settleLabel
                onEvent("ReAct: 안정화 종료 ($settleLabel)")

                val tree = withContext(Dispatchers.Default) {
                    service.getScreenTree()
                }
                if (tree != null) {
                    val nodes = tree.lines().count { it.isNotBlank() }
                    onEvent("ReAct: 트리 갱신 ($nodes nodes)")
                    latestScreen = tree
                } else {
                    onEvent("ReAct: 트리 null (root 없음)")
                    latestScreen = null
                }
                return settleLabel
            }

            fun buildRequestMessages(round: Int): List<JsonObject> {
                val base = if (round == 1) {
                    onEvent("ReAct: 앱 카탈로그 1회 전달 (히스토리 비누적)")
                    listOf(messages[0], initialAppCatalog) + messages.drop(1)
                } else {
                    messages
                }
                if (historyMode == com.mystar.agent.ScreenHistoryMode.ACCUMULATE) {
                    return base
                }
                val screen = latestScreen ?: return base
                val nodes = screen.lines().count { it.isNotBlank() }
                onEvent("ReAct: 현재 화면 단발 주입 ($nodes nodes)")
                return base + llmClient.buildCurrentScreenMessage(screen)
            }

            for (round in 1..MAX_ROUNDS) {
                if (cancelled()) return false
                completedRounds = round
                onEvent("ReAct: 라운드 $round/$MAX_ROUNDS")

                val screenSeen = latestScreen
                val requestMessages = buildRequestMessages(round)
                val llmStartedAt = SystemClock.elapsedRealtime()
                val llmResult = llmClient.chooseNextTool(requestMessages, parentRunId = rootRunId)
                val llmMs = SystemClock.elapsedRealtime() - llmStartedAt
                accumulateTokens(llmResult)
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

                if (cancelled()) return false

                messages.add(chosen.assistantMessage)
                onEvent(formatToolChoice(toolCall))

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
                val actionResult = when (toolCall.name) {
                    "ask_user" -> executeAskUser(
                        toolCall = toolCall,
                        onEvent = onEvent,
                        onSpeakQuestion = onSpeakQuestion,
                        onAskUser = onAskUser,
                        aborted = { stopRequested.get() },
                    )
                    else -> withContext(Dispatchers.Default) {
                        ToolRegistry.execute(toolCall)
                    }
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

                if (toolCall.name == "finish") {
                    recordTool(round, toolCall, actionResult, screenSeen, chosen, llmMs, toolMs)
                    onEvent("ReAct: 완료 — ${actionResult.message}")
                    val summary = toolCall.args["summary"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val spokenSummary = summary.ifEmpty { DEFAULT_FINISH_SUMMARY }
                    finishSummary = spokenSummary
                    onFinishSummary(spokenSummary)
                    success = actionResult.success
                    endReason = if (success) "finish" else "finish_failed"
                    if (!success) {
                        endError = actionResult.message
                    }
                    return actionResult.success
                }

                recordTool(round, toolCall, actionResult, screenSeen, chosen, llmMs, toolMs)

                if (cancelled()) return false

                if (toolCall.name == "ask_user" &&
                    actionResult.message.contains("사용자가 작업을 중단")
                ) {
                    endReason = "ask_user_abort"
                    endError = actionResult.message.lineSequence().first()
                    return false
                }

                val status = if (actionResult.success) "OK" else "실패"
                onEvent("ReAct: 결과 $status — ${actionResult.message.lineSequence().first()}")

                if (historyMode == com.mystar.agent.ScreenHistoryMode.ACCUMULATE) {
                    if (toolCall.name !in NON_SCREEN_TOOLS) {
                        val settle = refreshLatestScreen()
                        toolRecords[toolRecords.lastIndex] = toolRecords.last().copy(settle = settle)
                    }
                    val toolContent = if (toolCall.name !in NON_SCREEN_TOOLS && latestScreen != null) {
                        "${actionResult.message}\n\n<current_screen>\n$latestScreen\n</current_screen>"
                    } else {
                        actionResult.message
                    }
                    messages.add(llmClient.buildToolResultMessage(toolCall.id, toolContent))
                } else {
                    messages.add(llmClient.buildToolResultMessage(toolCall.id, actionResult.message))
                    if (toolCall.name !in NON_SCREEN_TOOLS) {
                        val settle = refreshLatestScreen()
                        toolRecords[toolRecords.lastIndex] = toolRecords.last().copy(settle = settle)
                    }
                }
                if (cancelled()) return false
            }

            onEvent("ReAct: 최대 라운드($MAX_ROUNDS) 도달 — 중단 (완료 여부 불명확)")
            endReason = "max_rounds"
            endError = "max rounds reached"
            return false
        } finally {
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
                val elapsedS = ((SystemClock.elapsedRealtime() - runStartedAt) / 100.0).roundToInt() / 10.0
                val finalScreen = withContext(Dispatchers.Default) {
                    service.getScreenTree()
                }
                val record = EvalRunRecord(
                    task = goal,
                    elapsedS = elapsedS,
                    rounds = completedRounds,
                    tokensIn = tokensIn,
                    tokensOut = tokensOut,
                    tokensTotal = tokensTotal,
                    costUsd = EvalRunStore.estimateCostUsd(
                        BuildConfig.LLM_MODEL,
                        tokensIn,
                        tokensOut,
                        tokensTotal,
                    ),
                    endReason = endReason,
                    endError = endError,
                    finished = endReason == "finish" || endReason == "finish_failed",
                    finishSummary = finishSummary,
                    hitlCount = hitlCount,
                    tools = toolRecords.toList(),
                    finalScreen = finalScreen,
                    finalPackage = service.activePackageName(),
                    tag = evalTag,
                )
                val fileName = EvalRunStore.save(service, record)
                if (fileName != null) {
                    onEvent("ReAct: 평가 JSON 저장 — $fileName")
                } else {
                    onEvent("ReAct: 평가 JSON 저장 실패")
                }
            }
        }
    }

    private suspend fun executeAskUser(
        toolCall: ToolCall,
        onEvent: (String) -> Unit,
        onSpeakQuestion: suspend (String) -> Unit,
        onAskUser: suspend (AskUserPrompt) -> AskUserAnswer,
        aborted: () -> Boolean,
    ): ToolResult {
        return when (val parsed = ToolRegistry.parseAskUserPrompt(toolCall.args)) {
            is ToolRegistry.AskUserParseResult.Error -> ToolResult(false, parsed.message)
            is ToolRegistry.AskUserParseResult.Ok -> {
                onEvent(
                    "ReAct: 사용자에게 질문 (${AskUserKind.toApiString(parsed.prompt.kind)})",
                )
                val answer = withTimeoutOrNull(ASK_USER_TIMEOUT_MS) {
                    onAskUser(parsed.prompt)
                } ?: AskUserAnswer.Timeout
                AskUserResultFormatter.toToolResult(
                    kind = parsed.prompt.kind,
                    answer = answer,
                    timeoutSeconds = (ASK_USER_TIMEOUT_MS / 1000L).toInt(),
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
            aborted = { stopRequested.get() },
        )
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

        private val NON_SCREEN_TOOLS = emptySet<String>()

        val shared = ReactAgent()
    }
}
