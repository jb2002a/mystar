package com.mystar.agent

import android.content.Context
import android.util.Log
import com.mystar.agent.core.AgentRunConfig
import com.mystar.agent.core.AgentRunLogger
import com.mystar.agent.core.ReactAgent
import com.mystar.agent.llm.LlmClient
import com.mystar.agent.llm.LlmConfig
import com.mystar.agent.llm.OpenAiClient
import com.mystar.agent.logging.CompositeAgentLogger
import com.mystar.agent.logging.LangSmithConfig
import com.mystar.agent.logging.LangSmithLogger
import com.mystar.agent.logging.LocalJsonLogger
import com.mystar.agent.logging.UiLogStream
import com.mystar.agent.service.AccessibilityConnection
import com.mystar.agent.service.AgentAccessibilityService
import com.mystar.agent.tool.AndroidAppCatalog
import com.mystar.agent.tool.AppCatalog
import com.mystar.agent.tool.DeviceToolRunner
import com.mystar.agent.tool.HitlPrompter
import com.mystar.agent.tool.ToolRunner
import com.mystar.agent.tree.AccessibilityScreenTreeProvider
import com.mystar.agent.tree.ScreenTreeProvider
import com.mystar.agent.tree.TreeMode
import com.mystar.agent.ui.HitlOverlayHost
import com.mystar.agent.ui.HitlSpeechRecognizer
import com.mystar.agent.ui.OverlayHitlPrompter
import com.mystar.agent.ui.TreeBoxOverlay
import com.mystar.agent.ui.TtsHelper
import com.mystar.agent.ui.TtsRunLogger
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 8개 패키지의 모든 프로덕션 구현체를 명시적 생성자로 조립하는 단일 조합 루트.
 * 전역 싱글톤이나 DI 프레임워크 없이 전체 의존성 그래프를 한 곳에서 관리한다.
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val accessibilityConnection = AccessibilityConnection<AgentAccessibilityService>()

    val uiLogStream = UiLogStream(logcatSink = { Log.i(TAG, it) })

    val localJsonLogger = LocalJsonLogger(
        runsDir = File(appContext.filesDir, "runs"),
        warningLogger = { Log.w(TAG, it) },
    )

    val langSmithLogger = LangSmithLogger(
        config = LangSmithConfig(
            apiKey = BuildConfig.LANGSMITH_API_KEY,
            projectName = BuildConfig.LANGSMITH_PROJECT,
            endpoint = BuildConfig.LANGSMITH_ENDPOINT,
        ),
        scope = appScope,
        warningLogger = { Log.w(TAG, it) },
    )

    val screenTreeProvider: ScreenTreeProvider =
        AccessibilityScreenTreeProvider(accessibilityConnection)

    val ttsHelper = TtsHelper(appContext, onLog = uiLogStream::onLog).apply { init() }

    val ttsRunLogger = TtsRunLogger(ttsHelper)

    val hitlSpeechRecognizer = HitlSpeechRecognizer(appContext, onLog = uiLogStream::onLog)

    val hitlOverlayHost = HitlOverlayHost(
        connection = accessibilityConnection,
        ttsSpeaker = ttsHelper,
        speechRecognizer = hitlSpeechRecognizer,
        onLog = uiLogStream::onLog,
    )

    val treeBoxOverlay = TreeBoxOverlay(
        context = appContext,
        connection = accessibilityConnection,
        scope = appScope,
        onDumpClick = ::dumpCurrentScreen,
        onFinishClick = ::stopRun,
        onLog = uiLogStream::onLog,
    )

    val hitlPrompter: HitlPrompter = OverlayHitlPrompter(
        overlay = hitlOverlayHost,
        overlayVisibility = treeBoxOverlay,
        onLog = uiLogStream::onLog,
    )

    val appCatalog: AppCatalog = AndroidAppCatalog(appContext)

    val toolRunner: ToolRunner = DeviceToolRunner(
        connection = accessibilityConnection,
        hitlPrompter = hitlPrompter,
    )

    val llmClient: LlmClient = OpenAiClient(
        config = LlmConfig(
            apiKey = BuildConfig.LLM_API_KEY,
            baseUrl = BuildConfig.LLM_BASE_URL,
            model = BuildConfig.LLM_MODEL,
            reasoningEffort = BuildConfig.LLM_REASONING_EFFORT.takeIf { it.isNotBlank() },
        ),
    )

    val agentRunLogger: AgentRunLogger = CompositeAgentLogger(
        uiLogStream,
        localJsonLogger,
        langSmithLogger,
        treeBoxOverlay,
        ttsRunLogger,
    )

    val reactAgent = ReactAgent(
        llmClient = llmClient,
        screenTreeProvider = screenTreeProvider,
        toolRunner = toolRunner,
        appCatalog = appCatalog,
        logger = agentRunLogger,
        isAccessibilityConnected = { accessibilityConnection.connected.value },
    )

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    val accessibilityConnected: StateFlow<Boolean>
        get() = accessibilityConnection.connected

    val overlayEnabled: StateFlow<Boolean>
        get() = treeBoxOverlay.enabled

    fun startRun(goal: String, config: AgentRunConfig = AgentRunConfig()) {
        if (!_isRunning.compareAndSet(false, true)) {
            uiLogStream.onLog("ReAct: 이미 실행 중입니다.")
            return
        }
        appScope.launch {
            try {
                reactAgent.run(goal = goal, config = config)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                uiLogStream.onLog("ReAct 오류: ${e.message ?: e::class.simpleName}")
            } finally {
                _isRunning.value = false
            }
        }
    }

    fun stopRun() {
        if (reactAgent.isRunning || _isRunning.value) {
            reactAgent.requestStop()
            uiLogStream.onLog("ReAct: 중지 요청")
        } else {
            uiLogStream.onLog("ReAct: 실행 중이 아님")
        }
    }

    fun setOverlayEnabled(enabled: Boolean) {
        treeBoxOverlay.setEnabled(enabled)
        if (enabled && accessibilityConnection.connected.value) {
            appScope.launch {
                try {
                    val snapshot = screenTreeProvider.capture(TreeMode.COMPRESSED)
                    treeBoxOverlay.updateSnapshot(snapshot)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    uiLogStream.onLog("오버레이 초기 캡처 실패: ${e.message}")
                }
            }
        }
    }

    fun dumpCurrentScreen() {
        if (!accessibilityConnection.connected.value) {
            uiLogStream.onLog("덤프 실패: 접근성 서비스가 연결되어 있지 않습니다.")
            return
        }
        appScope.launch {
            try {
                val snapshot = screenTreeProvider.capture(TreeMode.COMPRESSED)
                treeBoxOverlay.updateSnapshot(snapshot)
                val pkg = snapshot.packageName ?: "unknown"
                uiLogStream.onLog("덤프: pkg=$pkg, nodes=${snapshot.nodes.size}\n${snapshot.text}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                uiLogStream.onLog("덤프 실패: ${e.message}")
            }
        }
    }

    companion object {
        private const val TAG = "MyStar"
    }
}

