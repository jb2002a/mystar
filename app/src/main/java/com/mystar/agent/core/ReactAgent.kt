package com.mystar.agent.core

import com.mystar.agent.llm.ConversationHistory
import com.mystar.agent.llm.LlmClient
import com.mystar.agent.llm.LlmException
import com.mystar.agent.tool.AppCatalog
import com.mystar.agent.tool.StopReason
import com.mystar.agent.tool.ToolResult
import com.mystar.agent.tool.ToolRunner
import com.mystar.agent.tree.ScreenTreeProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

/**
 * 단일 ReAct 메인 루프(reason -> act -> stabilize -> observe).
 * ui/, logging/, service/에 의존하지 않는 순수 오케스트레이터다.
 */
class ReactAgent(
    private val llmClient: LlmClient,
    private val screenTreeProvider: ScreenTreeProvider,
    private val toolRunner: ToolRunner,
    private val appCatalog: AppCatalog,
    private val logger: AgentRunLogger = NoOpAgentRunLogger,
    private val isAccessibilityConnected: () -> Boolean,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val running = AtomicBoolean(false)
    private val activeJob = AtomicReference<Job?>(null)

    val isRunning: Boolean get() = running.get()
    fun requestStop() {
        activeJob.get()?.cancel(CancellationException("사용자가 실행을 중지했습니다."))
    }

    suspend fun run(
        goal: String,
        config: AgentRunConfig = AgentRunConfig(),
    ): AgentRunResult {
        // 1. 사전 조건 검사: 실행 가능 여부 및 중복 실행 방지
        val trimmedGoal = goal.trim()
        if (trimmedGoal.isEmpty()) {
            logger.safeNotify { onLog("실행 거부: empty_goal") }
            return AgentRunResult(status = RunStatus.ERROR, errorMessage = "empty_goal")
        }
        if (!isAccessibilityConnected()) {
            logger.safeNotify { onLog("실행 거부: accessibility_disconnected") }
            return AgentRunResult(status = RunStatus.ERROR, errorMessage = "accessibility_disconnected")
        }
        if (!running.compareAndSet(false, true)) {
            logger.safeNotify { onLog("실행 거부: already_running") }
            return AgentRunResult(status = RunStatus.ERROR, errorMessage = "already_running")
        }

        // 2. 취소 핸들(runJob) 및 최종 결과 상태 초기화
        val parentContext = coroutineContext
        val runJob = Job(parentContext[Job])
        activeJob.set(runJob)

        var finalStatus = RunStatus.ERROR
        var finalSummary: String? = null
        var finalError: String? = null
        var completedRounds = 0

        try {
            withContext(runJob) {
                logger.safeNotify { onRunStarted(trimmedGoal, config) }

                // 3. 초기 상태 수집: 첫 화면 스냅샷(round 0), 앱 카탈로그, 대화 히스토리 준비
                var currentSnapshot = screenTreeProvider.capture(config.treeMode)
                logger.safeNotify { onScreenRefreshed(0, currentSnapshot) }

                val catalog = appCatalog.buildCatalog()
                val history = ConversationHistory(
                    goal = trimmedGoal,
                    mode = config.screenHistoryMode,
                    initialAppCatalog = catalog,
                )

                var consecutiveWaits = 0

                // 4. ReAct 메인 루프 (최대 config.maxRounds회)
                for (round in 1..config.maxRounds) {
                    currentCoroutineContext().ensureActive()
                    completedRounds = round
                    logger.safeNotify { onRoundStarted(round) }

                    // 4-1. [Reason] 현재 화면을 포함한 메시지로 LLM에 다음 도구 호출 요청
                    val requestMessages = history.buildRequestMessages(currentSnapshot.text)
                    logger.safeNotify { onLlmStarted(round, requestMessages) }
                    val llmStart = clockMs()
                    val response = llmClient.send(requestMessages, config.reasoningEffort)
                    val llmDuration = (clockMs() - llmStart).coerceAtLeast(0L)
                    logger.safeNotify { onLlmFinished(round, response, llmDuration) }

                    // 4-2. [Act] LLM이 선택한 도구를 현재 스냅샷 기준으로 실행
                    val call = response.toolCall
                    logger.safeNotify { onToolStarted(round, call) }
                    val toolStart = clockMs()
                    val toolResult = if (call.name == WAIT_TOOL_NAME && consecutiveWaits >= config.maxConsecutiveWaits) {
                        ToolResult.Failed(
                            "wait는 연속 ${config.maxConsecutiveWaits}회까지만 사용할 수 있습니다. " +
                                "다른 도구를 사용하거나 진행할 수 없으면 finish로 종료하라.",
                        )
                    } else {
                        toolRunner.execute(call.name, call.argumentsJson, currentSnapshot)
                    }
                    val toolDuration = (clockMs() - toolStart).coerceAtLeast(0L)
                    logger.safeNotify { onToolFinished(round, call, toolResult, toolDuration) }

                    consecutiveWaits = when {
                        call.name != WAIT_TOOL_NAME -> 0
                        toolResult is ToolResult.Success -> consecutiveWaits + 1
                        else -> consecutiveWaits
                    }

                    // 4-3. [Observe] 다음 라운드용 화면·히스토리 갱신(stop시 종료)
                    when (toolResult) {
                        is ToolResult.Stop -> {
                            // finish / ask_user 중단 -> 루프 즉시 종료
                            when (val reason = toolResult.reason) {
                                is StopReason.Finished -> {
                                    finalStatus = RunStatus.FINISH
                                    finalSummary = reason.summary
                                }
                                is StopReason.Aborted -> {
                                    finalStatus = RunStatus.ASK_USER_ABORT
                                    finalError = reason.reason
                                }
                            }
                            return@withContext
                        }
                        is ToolResult.Success, is ToolResult.Failed -> {
                            // 성공 시에만 안정화 대기 (ask_user 포함). open_app은 타깃 패키지 전환 후 안정화 대기.
                            // 실패 시에도 실제 화면이 달라졌을 수 있으므로 최신 스냅샷 재캡처
                            if (toolResult is ToolResult.Success) {
                                toolResult.expectedPackage?.let {
                                    screenTreeProvider.waitForPackage(it)
                                }
                                screenTreeProvider.waitForStable()
                            }
                            currentSnapshot = screenTreeProvider.capture(config.treeMode)
                            logger.safeNotify { onScreenRefreshed(round, currentSnapshot) }
                            val historyOutput = if (
                                call.name == WAIT_TOOL_NAME &&
                                toolResult is ToolResult.Success &&
                                consecutiveWaits >= config.maxConsecutiveWaits
                            ) {
                                "${toolResult.output} (연속 wait $consecutiveWaits/${config.maxConsecutiveWaits} 도달: 다음 턴에는 wait 대신 다른 행동 또는 finish 선택)"
                            } else {
                                toolResult.output
                            }
                            history.appendTurn(response, historyOutput, currentSnapshot.text)
                        }
                    }
                }

                // 모든 라운드를 소진해도 Stop 결과가 나오지 않음
                finalStatus = RunStatus.MAX_ROUNDS
                finalError = "최대 라운드(${config.maxRounds})에 도달했습니다."
            }
        } catch (e: CancellationException) {
            // 5. 예외 처리: requestStop()이면 CANCELLED 반환, 상위 코루틴 취소면 그대로 전파
            finalStatus = RunStatus.CANCELLED
            finalError = e.message ?: "실행이 취소되었습니다."
            if (!parentContext.isActive) {
                throw e
            }
        } catch (e: LlmException) {
            finalStatus = RunStatus.LLM_FAILURE
            finalError = e.message ?: "LLM 호출 실패"
        } catch (e: Exception) {
            finalStatus = RunStatus.ERROR
            finalError = e.message ?: e::class.simpleName ?: "알 수 없는 오류"
        } finally {
            // 6. 종료 처리: 취소 중에도 onRunFinished를 보장하고 실행 상태를 반드시 해제
            try {
                withContext(NonCancellable) {
                    logger.safeNotify { onRunFinished(finalStatus, finalSummary, finalError) }
                }
            } finally {
                activeJob.compareAndSet(runJob, null)
                runJob.cancel()
                running.set(false)
            }
        }

        return AgentRunResult(
            status = finalStatus,
            summary = finalSummary,
            errorMessage = finalError,
            rounds = completedRounds,
        )
    }

    private companion object {
        const val WAIT_TOOL_NAME = "wait"
    }
}
