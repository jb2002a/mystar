package com.mystar.agent.eval

import android.content.Context
import android.util.Log
import com.mystar.agent.AppContainer
import com.mystar.agent.core.AgentRunConfig
import com.mystar.agent.core.AgentRunLogger
import com.mystar.agent.core.ReactAgent
import com.mystar.agent.core.RunStatus
import com.mystar.agent.logging.CompositeAgentLogger
import com.mystar.agent.tool.DeviceToolRunner
import java.io.File
import java.util.WeakHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

data class EvalStatusSnapshot(
    val connected: Boolean,
    val running: Boolean,
    val lastFile: String,
    val lastStatus: String,
)

sealed interface EvalStartResult {
    data object Started : EvalStartResult
    data class Rejected(val reason: String) : EvalStartResult
}

interface EvalRunController {
    fun status(): EvalStatusSnapshot
    fun start(goal: String, taskIndex: Int, attempt: Int, config: AgentRunConfig): EvalStartResult
    fun stop(): Boolean
}

/**
 * Debug-only DI boundary that assembles an isolated [ReactAgent] using [AutoRejectHitlPrompter]
 * and [EvalJsonLogger], coordinates mutual exclusion with [AppContainer.isRunning], and enforces
 * atomic publication of lastFile/lastStatus before running flips back to false.
 */
class EvalRunCoordinator(
    private val appScope: CoroutineScope,
    private val evalDir: File,
    private val isAccessibilityConnected: () -> Boolean,
    private val isProductionRunning: () -> Boolean,
    private val agentFactory: (AgentRunLogger) -> ReactAgent,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val warningLogger: (String) -> Unit = {},
) : EvalRunController {

    private val stateLock = Any()
    private var evalRunning = false
    private var activeAgent: ReactAgent? = null
    private var activeJob: Job? = null
    private var stopRequested = false
    private var lastFile: String = ""
    private var lastStatus: String = ""

    override fun status(): EvalStatusSnapshot = synchronized(stateLock) {
        EvalStatusSnapshot(
            connected = isAccessibilityConnected(),
            running = isProductionRunning() || evalRunning,
            lastFile = lastFile,
            lastStatus = lastStatus,
        )
    }

    override fun start(
        goal: String,
        taskIndex: Int,
        attempt: Int,
        config: AgentRunConfig,
    ): EvalStartResult {
        val trimmedGoal = goal.trim()
        if (trimmedGoal.isEmpty()) {
            return EvalStartResult.Rejected("empty_goal")
        }
        if (!isAccessibilityConnected()) {
            return EvalStartResult.Rejected("accessibility_disconnected")
        }

        synchronized(stateLock) {
            if (isProductionRunning() || evalRunning) {
                return EvalStartResult.Rejected("already_running")
            }
            val evalLogger = EvalJsonLogger(
                evalDir = evalDir,
                taskIndex = taskIndex,
                attempt = attempt,
                clockMs = clockMs,
                warningLogger = warningLogger,
            )
            val agent = agentFactory(evalLogger)
            evalRunning = true
            lastFile = ""
            lastStatus = ""
            activeAgent = agent
            stopRequested = false

            val job = appScope.launch(start = CoroutineStart.LAZY) {
                var resultStatusName = ""
                try {
                    val alreadyStopped = synchronized(stateLock) { stopRequested }
                    if (alreadyStopped) {
                        resultStatusName = RunStatus.CANCELLED.name
                    } else {
                        val result = agent.run(goal = trimmedGoal, config = config)
                        resultStatusName = result.status.name
                    }
                } catch (e: CancellationException) {
                    resultStatusName = evalLogger.lastStatus?.name ?: RunStatus.CANCELLED.name
                    throw e
                } catch (e: Exception) {
                    warningLogger("EvalRunCoordinator: 실행 중 오류: ${e.message ?: e::class.simpleName}")
                    resultStatusName = evalLogger.lastStatus?.name ?: RunStatus.ERROR.name
                } finally {
                    synchronized(stateLock) {
                        lastFile = evalLogger.lastWrittenFile?.name.orEmpty()
                        lastStatus = if (resultStatusName.isNotEmpty()) {
                            resultStatusName
                        } else {
                            evalLogger.lastStatus?.name.orEmpty()
                        }
                        activeAgent = null
                        activeJob = null
                        stopRequested = false
                        evalRunning = false
                    }
                }
            }
            activeJob = job
            job.invokeOnCompletion {
                synchronized(stateLock) {
                    if (activeJob === job) {
                        lastFile = evalLogger.lastWrittenFile?.name.orEmpty()
                        lastStatus = evalLogger.lastStatus?.name ?: RunStatus.CANCELLED.name
                        activeAgent = null
                        activeJob = null
                        stopRequested = false
                        evalRunning = false
                    }
                }
            }
            job.start()
        }
        return EvalStartResult.Started
    }

    override fun stop(): Boolean {
        val agent: ReactAgent?
        val job: Job?
        synchronized(stateLock) {
            if (!evalRunning) return false
            stopRequested = true
            agent = activeAgent
            job = activeJob
        }
        agent?.requestStop()
        job?.cancel()
        return true
    }

    companion object {
        private const val TAG = "MyStarEval"
        private val instances = WeakHashMap<AppContainer, EvalRunCoordinator>()

        fun forContainer(container: AppContainer, appContext: Context): EvalRunCoordinator =
            synchronized(instances) {
                instances.getOrPut(container) {
                    val evalDir = File(appContext.filesDir, "eval")
                    val warn: (String) -> Unit = { Log.w(TAG, it) }
                    EvalRunCoordinator(
                        appScope = container.appScope,
                        evalDir = evalDir,
                        isAccessibilityConnected = { container.accessibilityConnection.connected.value },
                        isProductionRunning = { container.isRunning.value },
                        agentFactory = { evalLogger ->
                            val toolRunner = DeviceToolRunner(
                                connection = container.accessibilityConnection,
                                hitlPrompter = AutoRejectHitlPrompter(),
                            )
                            val compositeLogger = CompositeAgentLogger(
                                container.uiLogStream,
                                evalLogger,
                                container.langSmithLogger,
                            )
                            ReactAgent(
                                llmClient = container.llmClient,
                                screenTreeProvider = container.screenTreeProvider,
                                toolRunner = toolRunner,
                                appCatalog = container.appCatalog,
                                logger = compositeLogger,
                                isAccessibilityConnected = {
                                    container.accessibilityConnection.connected.value
                                },
                            )
                        },
                        warningLogger = warn,
                    )
                }
            }
    }
}
